package com.samwan.kibetipay.lending.internal;

import com.samwan.kibetipay.agent.AgentApi;
import com.samwan.kibetipay.agent.AgentApi.AgentView;
import com.samwan.kibetipay.lending.LendingEvents.EligibilityCheckRequested;
import com.samwan.kibetipay.shared.error.DomainException;
import com.samwan.kibetipay.shared.id.Ids;
import com.samwan.kibetipay.shared.money.Money;
import com.samwan.kibetipay.wallet.WalletApi;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Customer consent before an agent sees how much they can borrow. The agent asks; the customer
 * allows or denies in their app; only while access is allowed can the agent see the limit and
 * offer a loan, and only up to that limit. So a customer never receives an offer that the
 * borrowing rules are bound to decline.
 *
 * <p>The agent sees amounts, never reasons: a customer who can't borrow shows as "not eligible right
 * now", whether that's a past default or a loan with another agent. The customer sees their own
 * reason. Credit scores and fraud signals are shown to neither; they come later, in the decision.
 */
@Service
class EligibilityChecks {

    /** How long the customer has to answer a request. */
    static final Duration RESPOND_WITHIN = Duration.ofMinutes(15);
    /** How long an allowed request lets the agent see the limit and make offers. */
    static final Duration ACCESS_FOR = Duration.ofHours(24);

    enum Status { PENDING, APPROVED, DENIED, EXPIRED }

    record ProductLimit(String code, String name, Money min, Money max) {}

    /**
     * What the agent sees. {@code eligibility} is set only while the customer's permission lasts.
     */
    record AgentCheck(UUID id, String borrower, Status status, Instant requestedAt, Instant respondBy,
                      Instant accessUntil, AgentEligibility eligibility) {}

    /** {@code reason}: null when eligible, else {@code customer_not_eligible} or {@code agent_limit_reached}. */
    record AgentEligibility(boolean eligible, String reason, String message, List<ProductLimit> products) {}

    /** What the customer sees about one request, including their own limit once they've allowed it. */
    record CustomerRequest(UUID id, String agentName, String agentCode, Status status, Instant requestedAt,
                           Instant respondBy, Instant accessUntil, CustomerEligibility eligibility) {}

    record CustomerEligibility(boolean eligible, String message, List<ProductLimit> products) {}

    private final JdbcClient jdbc;
    private final AgentApi agents;
    private final WalletApi wallets;
    private final ProductCatalog products;
    private final BorrowingLimits limits;
    private final ApplicationEventPublisher events;
    private final TransactionTemplate tx;
    private final Clock clock;

    EligibilityChecks(JdbcClient jdbc, AgentApi agents, WalletApi wallets, ProductCatalog products,
                      BorrowingLimits limits, ApplicationEventPublisher events, TransactionTemplate tx, Clock clock) {
        this.jdbc = jdbc;
        this.agents = agents;
        this.wallets = wallets;
        this.products = products;
        this.limits = limits;
        this.events = events;
        this.tx = tx;
        this.clock = clock;
    }

    // ---- Agent side ------------------------------------------------------------------------

    /**
     * Asks the customer for permission. An open request or a permission that's still valid is
     * returned as it is, so asking twice never sends the customer a second prompt.
     */
    AgentCheck request(String agentUserId, String borrowerId) {
        AgentView agent = agents.requireAgent(agentUserId);
        if (!agent.isActive()) {
            throw new DomainException.RuleViolation("agent_suspended", "Agent is suspended");
        }
        if (borrowerId.equals(agent.userId())) {
            throw new DomainException.RuleViolation("self_lending", "Agents can't lend to themselves");
        }
        if (!wallets.exists(borrowerId, wallets.defaultCurrency())) {
            throw new WalletApi.WalletNotFoundException(borrowerId, wallets.defaultCurrency());
        }
        try {
            return tx.execute(s -> {
                Instant now = Instant.now(clock);
                jdbc.sql("""
                                UPDATE lending_eligibility_check SET status = 'EXPIRED'
                                WHERE agent_id = :a AND borrower_id = :b AND status = 'PENDING' AND respond_by <= :now
                                """)
                        .param("a", agent.id()).param("b", borrowerId).param("now", Timestamp.from(now)).update();
                Optional<Row> current = current(agent.id(), borrowerId, now);
                if (current.isPresent()) {
                    return toAgent(current.get(), agent, now);
                }
                UUID id = Ids.newId();
                jdbc.sql("""
                                INSERT INTO lending_eligibility_check
                                    (id, agent_id, agent_user_id, borrower_id, status, requested_at, respond_by)
                                VALUES (:id, :a, :au, :b, 'PENDING', :now, :by)
                                """)
                        .param("id", id).param("a", agent.id()).param("au", agent.userId()).param("b", borrowerId)
                        .param("now", Timestamp.from(now)).param("by", Timestamp.from(now.plus(RESPOND_WITHIN)))
                        .update();
                events.publishEvent(new EligibilityCheckRequested(id, borrowerId, agent.displayName(), now));
                return toAgent(row(id).orElseThrow(), agent, now);
            });
        } catch (DataIntegrityViolationException concurrentRequest) {
            Instant now = Instant.now(clock);
            return current(agent.id(), borrowerId, now).map(r -> toAgent(r, agent, now)).orElseThrow(() -> concurrentRequest);
        }
    }

    AgentCheck forAgent(String agentUserId, UUID id) {
        AgentView agent = agents.requireAgent(agentUserId);
        Row row = row(id).filter(r -> r.agentId().equals(agent.id())).orElseThrow(() -> notFound(id));
        return toAgent(row, agent, Instant.now(clock));
    }

    /**
     * The gate for an offer: the customer must have allowed this agent to check, and the amount must
     * be within what they can borrow on this product right now.
     */
    void requireOfferAllowed(AgentView agent, String borrowerId, Product product, Money principal) {
        Instant now = Instant.now(clock);
        if (current(agent.id(), borrowerId, now).filter(r -> r.grantsAccess(now)).isEmpty()) {
            throw new DomainException.RuleViolation("eligibility_check_required",
                    "Ask the customer to allow an eligibility check before making an offer.");
        }
        AgentEligibility eligibility = forAgent(agent, borrowerId);
        if (!eligibility.eligible()) {
            throw new DomainException.RuleViolation(eligibility.reason(), eligibility.message());
        }
        ProductLimit limit = eligibility.products().stream().filter(p -> p.code().equals(product.code())).findFirst()
                .orElseThrow(() -> new DomainException.RuleViolation("not_eligible_for_product",
                        "This customer can't borrow on " + product.name() + " right now."));
        if (principal.minor() > limit.max().minor()) {
            throw new DomainException.RuleViolation("above_borrowing_limit",
                    "This customer can borrow up to " + display(limit.max()) + " on " + product.name() + ".");
        }
    }

    // ---- Customer side ---------------------------------------------------------------------

    /** Requests waiting for an answer, and agents who can currently see the customer's limit. */
    List<CustomerRequest> forCustomer(String borrowerId) {
        Instant now = Instant.now(clock);
        return jdbc.sql("""
                        SELECT * FROM lending_eligibility_check
                        WHERE borrower_id = :b
                          AND ((status = 'PENDING' AND respond_by > :now) OR (status = 'APPROVED' AND access_until > :now))
                        ORDER BY requested_at DESC
                        """)
                .param("b", borrowerId).param("now", Timestamp.from(now))
                .query(EligibilityChecks::map).list().stream()
                .map(r -> toCustomer(r, now)).toList();
    }

    CustomerRequest allow(String borrowerId, UUID id) {
        return tx.execute(s -> {
            Instant now = Instant.now(clock);
            Row row = lockForBorrower(id, borrowerId);
            switch (row.effectiveStatus(now)) {
                case EXPIRED -> throw new DomainException.Conflict("check_expired",
                        "This request has expired. Ask your agent to send a new one.");
                case DENIED -> throw new DomainException.Conflict("check_already_answered",
                        "You already denied this request. Ask your agent to send a new one.");
                case APPROVED -> {
                    return toCustomer(row, now);   // replay
                }
                case PENDING -> jdbc.sql("""
                                UPDATE lending_eligibility_check
                                SET status = 'APPROVED', decided_at = :now, access_until = :until WHERE id = :id
                                """)
                        .param("now", Timestamp.from(now)).param("until", Timestamp.from(now.plus(ACCESS_FOR)))
                        .param("id", id).update();
            }
            return toCustomer(row(id).orElseThrow(), now);
        });
    }

    /** Denies an open request, or withdraws a permission already given. */
    CustomerRequest deny(String borrowerId, UUID id) {
        return tx.execute(s -> {
            Instant now = Instant.now(clock);
            Row row = lockForBorrower(id, borrowerId);
            if (row.effectiveStatus(now) == Status.PENDING) {
                jdbc.sql("UPDATE lending_eligibility_check SET status = 'DENIED', decided_at = :now WHERE id = :id")
                        .param("now", Timestamp.from(now)).param("id", id).update();
            } else if (row.grantsAccess(now)) {
                jdbc.sql("UPDATE lending_eligibility_check SET access_until = :now WHERE id = :id")
                        .param("now", Timestamp.from(now)).param("id", id).update();
            }
            return toCustomer(row(id).orElseThrow(), now);
        });
    }

    // ---- Loan requests ---------------------------------------------------------------------------

    /** What the customer can borrow, in their own words. Used before they ask an agent for a loan. */
    CustomerEligibility customerLimits(String borrowerId) {
        return customerEligibility(borrowerId);
    }

    /** What this agent may offer the customer: the customer's limit, capped by the agent's unused limit. */
    AgentEligibility agentLimits(AgentView agent, String borrowerId) {
        return forAgent(agent, borrowerId);
    }

    /**
     * A customer who asks an agent for a loan lets that agent see their limit and offer, until
     * {@code until}. Recorded as an allowed check, so it shows in the customer's list and can be withdrawn.
     */
    void grant(AgentView agent, String borrowerId, Instant until) {
        Instant now = Instant.now(clock);
        jdbc.sql("""
                        INSERT INTO lending_eligibility_check (id, agent_id, agent_user_id, borrower_id, status,
                            requested_at, respond_by, decided_at, access_until)
                        VALUES (:id, :a, :au, :b, 'APPROVED', :now, :now, :now, :until)
                        """)
                .param("id", Ids.newId()).param("a", agent.id()).param("au", agent.userId()).param("b", borrowerId)
                .param("now", Timestamp.from(now)).param("until", Timestamp.from(until)).update();
    }

    /** Ends every permission this customer gave this agent. */
    void revoke(UUID agentId, String borrowerId) {
        jdbc.sql("""
                        UPDATE lending_eligibility_check SET access_until = :now
                        WHERE agent_id = :a AND borrower_id = :b AND status = 'APPROVED' AND access_until > :now
                        """)
                .param("now", Timestamp.from(Instant.now(clock))).param("a", agentId).param("b", borrowerId).update();
    }

    // ---- Limits ------------------------------------------------------------------------------

    private AgentEligibility forAgent(AgentView agent, String borrowerId) {
        Optional<String> blocked = customerBlock(borrowerId);
        if (blocked.isPresent()) {
            return new AgentEligibility(false, "customer_not_eligible",
                    "This customer can't take a new loan right now.", List.of());
        }
        long headroom = agent.lendingLimit().minor() - limits.agentExposure(agent.id());
        List<ProductLimit> offerable = productLimits(borrowerId, headroom);
        if (offerable.isEmpty()) {
            return new AgentEligibility(false, "agent_limit_reached",
                    "Your lending limit is fully used. Collecting repayments frees it up again.", List.of());
        }
        return new AgentEligibility(true, null, null, offerable);
    }

    private CustomerEligibility customerEligibility(String borrowerId) {
        Optional<String> blocked = customerBlock(borrowerId);
        if (blocked.isPresent()) {
            return new CustomerEligibility(false, blocked.get(), List.of());
        }
        return new CustomerEligibility(true, "Your limit grows as you repay loans on time.",
                productLimits(borrowerId, Long.MAX_VALUE));
    }

    /** A reason the customer can't borrow at all, in their own words; never shown to the agent. */
    private Optional<String> customerBlock(String borrowerId) {
        if (limits.history(borrowerId).defaulted() > 0) {
            return Optional.of("You can't take new credit while an earlier loan is in default.");
        }
        if (limits.hasOpenLoan(borrowerId)) {
            return Optional.of("You already have an open loan or offer. You can borrow again once it's closed.");
        }
        return Optional.empty();
    }

    private List<ProductLimit> productLimits(String borrowerId, long agentHeadroom) {
        String currency = wallets.defaultCurrency();
        var history = limits.history(borrowerId);
        List<ProductLimit> result = new ArrayList<>();
        for (Product p : products.active()) {
            long max = Math.min(Math.min(p.maxPrincipalMinor(), BorrowingLimits.ladderCap(p, history)), agentHeadroom);
            if (max >= p.minPrincipalMinor()) {
                result.add(new ProductLimit(p.code(), p.name(), Money.of(p.minPrincipalMinor(), currency),
                        Money.of(max, currency)));
            }
        }
        return result;
    }

    // ---- Views and rows ----------------------------------------------------------------------

    private AgentCheck toAgent(Row r, AgentView agent, Instant now) {
        boolean access = r.grantsAccess(now);
        return new AgentCheck(r.id(), r.borrowerId(), r.effectiveStatus(now), r.requestedAt(), r.respondBy(),
                access ? r.accessUntil() : null, access ? forAgent(agent, r.borrowerId()) : null);
    }

    private CustomerRequest toCustomer(Row r, Instant now) {
        AgentView agent = agents.get(r.agentId());
        boolean access = r.grantsAccess(now);
        return new CustomerRequest(r.id(), agent.displayName(), agent.code(), r.effectiveStatus(now), r.requestedAt(),
                r.respondBy(), access ? r.accessUntil() : null, access ? customerEligibility(r.borrowerId()) : null);
    }

    /** The open request or the valid permission for this pair, if any. */
    private Optional<Row> current(UUID agentId, String borrowerId, Instant now) {
        return jdbc.sql("""
                        SELECT * FROM lending_eligibility_check
                        WHERE agent_id = :a AND borrower_id = :b
                          AND ((status = 'PENDING' AND respond_by > :now) OR (status = 'APPROVED' AND access_until > :now))
                        ORDER BY requested_at DESC LIMIT 1
                        """)
                .param("a", agentId).param("b", borrowerId).param("now", Timestamp.from(now))
                .query(EligibilityChecks::map).optional();
    }

    private Optional<Row> row(UUID id) {
        return jdbc.sql("SELECT * FROM lending_eligibility_check WHERE id = :id")
                .param("id", id).query(EligibilityChecks::map).optional();
    }

    private Row lockForBorrower(UUID id, String borrowerId) {
        return jdbc.sql("SELECT * FROM lending_eligibility_check WHERE id = :id AND borrower_id = :b FOR UPDATE")
                .param("id", id).param("b", borrowerId).query(EligibilityChecks::map).optional()
                .orElseThrow(() -> notFound(id));
    }

    private record Row(UUID id, UUID agentId, String borrowerId, Status status, Instant requestedAt,
                       Instant respondBy, Instant accessUntil) {

        /** An unanswered request past its deadline, or a permission that ran out or was withdrawn, is EXPIRED. */
        Status effectiveStatus(Instant now) {
            if (status == Status.PENDING && !respondBy.isAfter(now)) {
                return Status.EXPIRED;
            }
            if (status == Status.APPROVED && !grantsAccess(now)) {
                return Status.EXPIRED;
            }
            return status;
        }

        boolean grantsAccess(Instant now) {
            return status == Status.APPROVED && accessUntil != null && accessUntil.isAfter(now);
        }
    }

    private static Row map(ResultSet rs, int i) throws SQLException {
        Timestamp until = rs.getTimestamp("access_until");
        return new Row(rs.getObject("id", UUID.class), rs.getObject("agent_id", UUID.class), rs.getString("borrower_id"),
                Status.valueOf(rs.getString("status")), rs.getTimestamp("requested_at").toInstant(),
                rs.getTimestamp("respond_by").toInstant(), until == null ? null : until.toInstant());
    }

    private static DomainException.NotFound notFound(UUID id) {
        return new DomainException.NotFound("eligibility_check_not_found", "No eligibility check " + id);
    }

    private static String display(Money money) {
        var format = new DecimalFormat("#,##0.00", DecimalFormatSymbols.getInstance(Locale.ROOT));
        return money.currencyCode() + " " + format.format(money.toMajor());
    }
}
