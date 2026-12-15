package com.samwan.kibetipay.lending.internal;

import com.samwan.kibetipay.agent.AgentApi;
import com.samwan.kibetipay.agent.AgentApi.AgentView;
import com.samwan.kibetipay.customer.CustomerDirectory;
import com.samwan.kibetipay.lending.LendingEvents.LoanRequestDeclined;
import com.samwan.kibetipay.lending.LendingEvents.LoanRequested;
import com.samwan.kibetipay.lending.internal.EligibilityChecks.ProductLimit;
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
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Customer-initiated loans. The customer sees their own limit, picks a product, an amount within it
 * and an agent; the request lets that agent see the limit and offer (the customer's consent, see
 * {@link EligibilityChecks}). The agent makes the offer or declines. The offer still goes through
 * {@link LoanOrigination} and the customer still accepts it after seeing the full cost.
 */
@Service
class LoanRequests {

    /** How long an agent has to act; also how long the agent may see the customer's limit. */
    static final Duration VALID_FOR = EligibilityChecks.ACCESS_FOR;

    enum Status { PENDING, OFFERED, DECLINED, CANCELLED, EXPIRED }

    /** {@code preferred}: the customer's preferred agent, listed first. */
    record AgentOption(UUID id, String code, String name, String region, boolean preferred) {}

    record CustomerRequest(UUID id, String agentName, String agentCode, String productCode, String productName,
                           Money principal, Status status, Instant requestedAt, Instant expiresAt, UUID loanId) {}

    /** What the agent sees: who asked (they chose this agent), for what, and what they may offer now. */
    record AgentRequest(UUID id, String borrower, String borrowerName, String borrowerPhone, String productCode,
                        String productName, Money principal, Money maxOffer, Status status, Instant requestedAt,
                        Instant expiresAt, UUID loanId) {}

    private final JdbcClient jdbc;
    private final AgentApi agents;
    private final WalletApi wallets;
    private final CustomerDirectory customers;
    private final ProductCatalog products;
    private final EligibilityChecks eligibility;
    private final LoanOrigination origination;
    private final ApplicationEventPublisher events;
    private final TransactionTemplate tx;
    private final Clock clock;

    LoanRequests(JdbcClient jdbc, AgentApi agents, WalletApi wallets, CustomerDirectory customers,
                 ProductCatalog products, EligibilityChecks eligibility, LoanOrigination origination,
                 ApplicationEventPublisher events, TransactionTemplate tx, Clock clock) {
        this.jdbc = jdbc;
        this.agents = agents;
        this.wallets = wallets;
        this.customers = customers;
        this.products = products;
        this.eligibility = eligibility;
        this.origination = origination;
        this.events = events;
        this.tx = tx;
        this.clock = clock;
    }

    List<AgentOption> agentsFor(String borrowerId) {
        UUID preferred = preferredAgentId(borrowerId);
        return agents.active().stream().filter(a -> !a.userId().equals(borrowerId))
                .map(a -> new AgentOption(a.id(), a.code(), a.displayName(), a.region(), a.id().equals(preferred)))
                .sorted(Comparator.comparing(AgentOption::preferred).reversed())
                .toList();
    }

    // ---- Preferred agent -------------------------------------------------------------------

    /** The customer's preferred agent, if set and still active. */
    Optional<AgentOption> preferredAgent(String borrowerId) {
        UUID preferred = preferredAgentId(borrowerId);
        if (preferred == null) {
            return Optional.empty();
        }
        AgentView agent;
        try {
            agent = agents.get(preferred);
        } catch (DomainException.NotFound missing) {
            return Optional.empty();
        }
        if (!agent.isActive() || agent.userId().equals(borrowerId)) {
            return Optional.empty();
        }
        return Optional.of(new AgentOption(agent.id(), agent.code(), agent.displayName(), agent.region(), true));
    }

    AgentOption setPreferredAgent(String borrowerId, UUID agentId) {
        AgentView agent = agents.get(agentId);
        if (!agent.isActive()) {
            throw new DomainException.RuleViolation("agent_unavailable", "That agent isn't taking loan requests right now.");
        }
        if (agent.userId().equals(borrowerId)) {
            throw new DomainException.RuleViolation("self_lending", "Agents can't lend to themselves.");
        }
        jdbc.sql("""
                        INSERT INTO lending_preferred_agent (borrower_id, agent_id, updated_at) VALUES (:b, :a, :now)
                        ON CONFLICT (borrower_id) DO UPDATE SET agent_id = :a, updated_at = :now
                        """)
                .param("b", borrowerId).param("a", agentId).param("now", Timestamp.from(Instant.now(clock))).update();
        return new AgentOption(agent.id(), agent.code(), agent.displayName(), agent.region(), true);
    }

    void clearPreferredAgent(String borrowerId) {
        jdbc.sql("DELETE FROM lending_preferred_agent WHERE borrower_id = :b").param("b", borrowerId).update();
    }

    private UUID preferredAgentId(String borrowerId) {
        return jdbc.sql("SELECT agent_id FROM lending_preferred_agent WHERE borrower_id = :b")
                .param("b", borrowerId).query(UUID.class).optional().orElse(null);
    }

    // ---- Customer side ---------------------------------------------------------------------

    CustomerRequest request(String borrowerId, UUID agentId, String productCode, Money principal) {
        return request(borrowerId, agentId, productCode, principal, false);
    }

    /** {@code rememberAgent}: also make this agent the customer's preferred one, in the same transaction. */
    CustomerRequest request(String borrowerId, UUID agentId, String productCode, Money principal, boolean rememberAgent) {
        AgentView agent = agents.get(agentId);
        if (!agent.isActive()) {
            throw new DomainException.RuleViolation("agent_unavailable", "That agent isn't taking loan requests right now.");
        }
        if (agent.userId().equals(borrowerId)) {
            throw new DomainException.RuleViolation("self_lending", "Agents can't lend to themselves.");
        }
        if (!wallets.exists(borrowerId, principal.currencyCode())) {
            throw new WalletApi.WalletNotFoundException(borrowerId, principal.currencyCode());
        }
        Product product = products.require(productCode);
        var limits = eligibility.customerLimits(borrowerId);
        if (!limits.eligible()) {
            throw new DomainException.RuleViolation("customer_not_eligible", limits.message());
        }
        ProductLimit limit = limits.products().stream().filter(p -> p.code().equals(product.code())).findFirst()
                .orElseThrow(() -> new DomainException.RuleViolation("not_eligible_for_product",
                        "You can't borrow on " + product.name() + " right now."));
        if (principal.minor() < limit.min().minor() || principal.minor() > limit.max().minor()) {
            throw new DomainException.RuleViolation("above_borrowing_limit",
                    "You can borrow " + display(limit.min()) + " to " + display(limit.max()) + " on " + product.name() + ".");
        }
        try {
            return tx.execute(s -> {
                Instant now = Instant.now(clock);
                jdbc.sql("""
                                UPDATE lending_loan_request SET status = 'EXPIRED'
                                WHERE borrower_id = :b AND status = 'PENDING' AND expires_at <= :now
                                """)
                        .param("b", borrowerId).param("now", Timestamp.from(now)).update();
                UUID id = Ids.newId();
                Instant expires = now.plus(VALID_FOR);
                jdbc.sql("""
                                INSERT INTO lending_loan_request (id, borrower_id, agent_id, agent_user_id, product_code,
                                    principal_minor, currency, status, requested_at, expires_at)
                                VALUES (:id, :b, :a, :au, :p, :amount, :cur, 'PENDING', :now, :exp)
                                """)
                        .param("id", id).param("b", borrowerId).param("a", agent.id()).param("au", agent.userId())
                        .param("p", product.code()).param("amount", principal.minor()).param("cur", principal.currencyCode())
                        .param("now", Timestamp.from(now)).param("exp", Timestamp.from(expires)).update();
                eligibility.grant(agent, borrowerId, expires);
                if (rememberAgent) {
                    setPreferredAgent(borrowerId, agent.id());
                }
                String name = customers.profile(borrowerId).map(CustomerDirectory.Profile::fullName).orElse(borrowerId);
                events.publishEvent(new LoanRequested(id, agent.userId(), name, product.name(), principal.minor(),
                        principal.currencyCode(), now));
                return toCustomer(row(id), now);
            });
        } catch (DuplicateKeyException pending) {
            throw new DomainException.Conflict("request_pending",
                    "You already have a loan request waiting. Cancel it to ask another agent.");
        }
    }

    List<CustomerRequest> forCustomer(String borrowerId) {
        Instant now = Instant.now(clock);
        return jdbc.sql("SELECT * FROM lending_loan_request WHERE borrower_id = :b ORDER BY requested_at DESC LIMIT 20")
                .param("b", borrowerId).query(LoanRequests::map).list().stream().map(r -> toCustomer(r, now)).toList();
    }

    CustomerRequest cancel(String borrowerId, UUID id) {
        return tx.execute(s -> {
            Instant now = Instant.now(clock);
            Row r = lock(id, "borrower_id", borrowerId);
            if (r.effectiveStatus(now) == Status.PENDING) {
                close(id, Status.CANCELLED, now);
                eligibility.revoke(r.agentId(), borrowerId);
            }
            return toCustomer(row(id), now);
        });
    }

    // ---- Agent side ------------------------------------------------------------------------

    List<AgentRequest> forAgent(String agentUserId, boolean pendingOnly) {
        AgentView agent = agents.requireAgent(agentUserId);
        Instant now = Instant.now(clock);
        String filter = pendingOnly ? "AND status = 'PENDING' AND expires_at > :t" : "AND requested_at > :t";
        Instant t = pendingOnly ? now : now.minus(Duration.ofDays(30));
        return jdbc.sql("SELECT * FROM lending_loan_request WHERE agent_id = :a " + filter + " ORDER BY requested_at DESC LIMIT 50")
                .param("a", agent.id()).param("t", Timestamp.from(t))
                .query(LoanRequests::map).list().stream().map(r -> toAgent(r, agent, now)).toList();
    }

    /**
     * Turns the request into an offer of the requested amount, or less (an agent short of lending
     * limit can offer what it can). The customer still reviews and accepts the offer.
     */
    AgentRequest offer(String agentUserId, UUID id, Money lowerAmount) {
        AgentView agent = agents.requireAgent(agentUserId);
        return tx.execute(s -> {
            Instant now = Instant.now(clock);
            Row r = lock(id, "agent_id", agent.id());
            requirePending(r, now);
            long amount = lowerAmount == null ? r.principalMinor() : lowerAmount.minor();
            if (amount > r.principalMinor()) {
                throw new DomainException.RuleViolation("above_requested_amount",
                        "You can't offer more than the customer asked for.");
            }
            UUID loanId = origination.originate(new LoanOrigination.Originate(agentUserId, r.borrowerId(),
                    r.productCode(), Money.of(amount, r.currency()), "request:" + id)).loanId();
            jdbc.sql("UPDATE lending_loan_request SET status = 'OFFERED', decided_at = :now, loan_id = :loan WHERE id = :id")
                    .param("now", Timestamp.from(now)).param("loan", loanId).param("id", id).update();
            return toAgent(row(id), agent, now);
        });
    }

    AgentRequest decline(String agentUserId, UUID id) {
        AgentView agent = agents.requireAgent(agentUserId);
        return tx.execute(s -> {
            Instant now = Instant.now(clock);
            Row r = lock(id, "agent_id", agent.id());
            requirePending(r, now);
            close(id, Status.DECLINED, now);
            eligibility.revoke(agent.id(), r.borrowerId());
            events.publishEvent(new LoanRequestDeclined(id, r.borrowerId(), agent.displayName(),
                    products.require(r.productCode()).name(), now));
            return toAgent(row(id), agent, now);
        });
    }

    // ---- Rows and views ----------------------------------------------------------------------

    private static void requirePending(Row r, Instant now) {
        switch (r.effectiveStatus(now)) {
            case PENDING -> { }
            case EXPIRED -> throw new DomainException.Conflict("request_expired",
                    "This request has expired. The customer can send a new one.");
            default -> throw new DomainException.Conflict("request_closed", "This request is already " +
                    r.status().name().toLowerCase(Locale.ROOT) + ".");
        }
    }

    private void close(UUID id, Status status, Instant now) {
        jdbc.sql("UPDATE lending_loan_request SET status = :s, decided_at = :now WHERE id = :id")
                .param("s", status.name()).param("now", Timestamp.from(now)).param("id", id).update();
    }

    private CustomerRequest toCustomer(Row r, Instant now) {
        AgentView agent = agents.get(r.agentId());
        return new CustomerRequest(r.id(), agent.displayName(), agent.code(), r.productCode(),
                products.require(r.productCode()).name(), Money.of(r.principalMinor(), r.currency()),
                r.effectiveStatus(now), r.requestedAt(), r.expiresAt(), r.loanId());
    }

    private AgentRequest toAgent(Row r, AgentView agent, Instant now) {
        var profile = customers.profile(r.borrowerId());
        Status status = r.effectiveStatus(now);
        Money maxOffer = null;
        if (status == Status.PENDING) {
            var limits = eligibility.agentLimits(agent, r.borrowerId());
            maxOffer = limits.products().stream().filter(p -> p.code().equals(r.productCode())).findFirst()
                    .map(p -> Money.of(Math.min(p.max().minor(), r.principalMinor()), r.currency())).orElse(null);
        }
        return new AgentRequest(r.id(), r.borrowerId(), profile.map(CustomerDirectory.Profile::fullName).orElse(null),
                profile.map(CustomerDirectory.Profile::phone).orElse(null), r.productCode(),
                products.require(r.productCode()).name(), Money.of(r.principalMinor(), r.currency()), maxOffer, status,
                r.requestedAt(), r.expiresAt(), r.loanId());
    }

    private Row row(UUID id) {
        return jdbc.sql("SELECT * FROM lending_loan_request WHERE id = :id").param("id", id)
                .query(LoanRequests::map).single();
    }

    private Row lock(UUID id, String ownerColumn, Object owner) {
        return jdbc.sql("SELECT * FROM lending_loan_request WHERE id = :id AND " + ownerColumn + " = :o FOR UPDATE")
                .param("id", id).param("o", owner).query(LoanRequests::map).optional()
                .orElseThrow(() -> new DomainException.NotFound("loan_request_not_found", "No loan request " + id));
    }

    private record Row(UUID id, String borrowerId, UUID agentId, String productCode, long principalMinor,
                       String currency, Status status, Instant requestedAt, Instant expiresAt, UUID loanId) {

        Status effectiveStatus(Instant now) {
            return status == Status.PENDING && !expiresAt.isAfter(now) ? Status.EXPIRED : status;
        }
    }

    private static Row map(ResultSet rs, int i) throws SQLException {
        return new Row(rs.getObject("id", UUID.class), rs.getString("borrower_id"), rs.getObject("agent_id", UUID.class),
                rs.getString("product_code"), rs.getLong("principal_minor"), rs.getString("currency"),
                Status.valueOf(rs.getString("status")), rs.getTimestamp("requested_at").toInstant(),
                rs.getTimestamp("expires_at").toInstant(), rs.getObject("loan_id", UUID.class));
    }

    private static String display(Money money) {
        var format = new DecimalFormat("#,##0.00", DecimalFormatSymbols.getInstance(Locale.ROOT));
        return money.currencyCode() + " " + format.format(money.toMajor());
    }
}
