package com.samwan.kibetipay.lending.internal;

import com.samwan.kibetipay.agent.AgentApi;
import com.samwan.kibetipay.agent.AgentApi.AgentView;
import com.samwan.kibetipay.shared.error.DomainException;
import com.samwan.kibetipay.shared.money.Money;
import com.samwan.kibetipay.shared.paging.Cursor;
import com.samwan.kibetipay.shared.paging.Page;
import com.samwan.kibetipay.wallet.WalletApi;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Collection;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Read model for the agent portal. Everything is scoped to the calling agent's subtree (itself and
 * every agent below it), the same scope the agent already has for cash collection, so an agent
 * never sees loans outside its own network.
 *
 * <p>Agents see loan status and amounts, not credit scores or decision reasons: those stay with
 * the credit and risk teams.
 */
@Service
@Transactional(readOnly = true)
class AgentPortalQueries {

    /** Statuses an agent can filter the loan book by; PENDING groups accepted offers awaiting a decision. */
    enum BookFilter { ALL, OFFERED, PENDING, ACTIVE, OVERDUE, DEFAULTED, REPAID, DECLINED }

    record AgentRef(UUID id, String code, String displayName, String region, int depth, String status,
                    UUID parentId, boolean you) {}

    /** Book figures for one agent's own loans (not including its sub-agents). */
    record AgentPerformance(AgentRef agent, Money lendingLimit, int activeLoans, int overdueLoans, int defaultedLoans,
                            int pendingLoans, Money outstandingPrincipal, Money par30Principal, double par30Ratio,
                            int disbursedInPeriod, Money disbursedAmountInPeriod, Money collectedInPeriod,
                            Money yourCommissionInPeriod) {}

    record DailyPoint(LocalDate date, Money collected, Money commission) {}

    record Overview(AgentRef you, int subAgents, int days, int activeLoans, int overdueLoans, int defaultedLoans,
                    int pendingLoans, Money outstandingPrincipal, Money par30Principal, double par30Ratio,
                    int disbursedInPeriod, Money disbursedAmountInPeriod, Money collectedInPeriod,
                    Money commissionInPeriod, Money commissionLifetime, List<DailyPoint> daily) {}

    record BookLoan(UUID id, String borrowerId, AgentRef agent, String product, Money principal, Money outstanding,
                    String status, boolean overdue, int daysPastDue, LocalDate nextDueDate, Instant appliedAt,
                    Instant disbursedAt) {}

    private final JdbcClient jdbc;
    private final AgentApi agents;
    private final WalletApi wallets;
    private final Clock clock;

    AgentPortalQueries(JdbcClient jdbc, AgentApi agents, WalletApi wallets, Clock clock) {
        this.jdbc = jdbc;
        this.agents = agents;
        this.wallets = wallets;
        this.clock = clock;
    }

    /** Per-agent figures for the caller and every sub-agent, caller first, then by depth and code. */
    List<AgentPerformance> network(String userId, int days) {
        var me = agents.requireAgent(userId);
        Map<UUID, AgentView> views = network(me);
        Map<UUID, AgentRef> refs = refs(me, views);
        String currency = wallets.defaultCurrency();
        LocalDate today = LocalDate.now(clock);
        var p = params(refs.keySet(), today, days, userId);

        record Book(int active, int overdue, int defaulted, int pending, long principalOut, long par30) {}
        Map<UUID, Book> book = jdbc.sql("""
                        WITH book AS (
                            SELECT l.id, l.agent_id, l.status,
                                   coalesce(sum(i.principal_due - i.principal_paid), 0) AS principal_out,
                                   coalesce(bool_or(i.status = 'OVERDUE'), false) AS overdue,
                                   coalesce(bool_or(i.status = 'OVERDUE' AND i.due_date < :par30Cutoff), false) AS par30
                            FROM lending_loan l LEFT JOIN lending_installment i ON i.loan_id = l.id
                            WHERE l.agent_id IN (:agents)
                            GROUP BY l.id)
                        SELECT agent_id,
                               count(*) FILTER (WHERE status = 'ACTIVE') AS active,
                               count(*) FILTER (WHERE status = 'ACTIVE' AND overdue) AS overdue,
                               count(*) FILTER (WHERE status = 'DEFAULTED') AS defaulted,
                               count(*) FILTER (WHERE status IN ('OFFERED', 'APPLIED', 'IN_REVIEW')) AS pending,
                               coalesce(sum(principal_out) FILTER (WHERE status IN ('ACTIVE', 'DEFAULTED')), 0) AS principal_out,
                               coalesce(sum(principal_out) FILTER (WHERE par30 AND status IN ('ACTIVE', 'DEFAULTED')), 0) AS par30
                        FROM book GROUP BY agent_id
                        """)
                .paramSource(p)
                .query((rs, i) -> Map.entry(rs.getObject("agent_id", UUID.class), new Book(rs.getInt("active"),
                        rs.getInt("overdue"), rs.getInt("defaulted"), rs.getInt("pending"), rs.getLong("principal_out"),
                        rs.getLong("par30"))))
                .list().stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));

        Map<UUID, long[]> disbursed = perAgent("""
                SELECT agent_id, count(*) AS n, coalesce(sum(principal_minor), 0) AS amount
                FROM lending_loan WHERE agent_id IN (:agents) AND disbursed_at >= :from GROUP BY agent_id
                """, p, "n", "amount");
        Map<UUID, long[]> collected = perAgent("""
                SELECT l.agent_id, coalesce(sum(r.amount_minor), 0) AS amount
                FROM lending_repayment r JOIN lending_loan l ON l.id = r.loan_id
                WHERE l.agent_id IN (:agents) AND r.created_at >= :from GROUP BY l.agent_id
                """, p, "amount");
        Map<UUID, long[]> commission = perAgent("""
                SELECT l.agent_id, coalesce(sum(c.amount_minor), 0) AS amount
                FROM lending_commission c JOIN lending_repayment r ON r.id = c.repayment_id
                JOIN lending_loan l ON l.id = r.loan_id
                WHERE c.agent_user_id = :me AND l.agent_id IN (:agents) AND c.created_at >= :from GROUP BY l.agent_id
                """, p, "amount");

        List<AgentPerformance> rows = new ArrayList<>();
        for (AgentRef ref : refs.values()) {
            Book b = book.getOrDefault(ref.id(), new Book(0, 0, 0, 0, 0, 0));
            long[] d = disbursed.getOrDefault(ref.id(), new long[] {0, 0});
            rows.add(new AgentPerformance(ref, views.get(ref.id()).lendingLimit(), b.active(), b.overdue(),
                    b.defaulted(), b.pending(), Money.of(b.principalOut(), currency), Money.of(b.par30(), currency),
                    ratio(b.par30(), b.principalOut()), (int) d[0], Money.of(d[1], currency),
                    Money.of(collected.getOrDefault(ref.id(), new long[] {0})[0], currency),
                    Money.of(commission.getOrDefault(ref.id(), new long[] {0})[0], currency)));
        }
        rows.sort(Comparator.comparing((AgentPerformance r) -> !r.agent().you())
                .thenComparingInt(r -> r.agent().depth()).thenComparing(r -> r.agent().code()));
        return rows;
    }

    /** Network totals for the period plus a daily series of money collected and the caller's commission. */
    Overview overview(String userId, int days) {
        int span = clampDays(days);
        var rows = network(userId, span);
        String currency = wallets.defaultCurrency();
        LocalDate today = LocalDate.now(clock);
        var p = params(rows.stream().map(r -> r.agent().id()).toList(), today, span, userId);
        ZoneId zone = clock.getZone();
        p.addValue("zone", zone.getId());

        Map<LocalDate, Long> collectedByDay = byDay("""
                SELECT (r.created_at AT TIME ZONE :zone)::date AS d, sum(r.amount_minor) AS amount
                FROM lending_repayment r JOIN lending_loan l ON l.id = r.loan_id
                WHERE l.agent_id IN (:agents) AND r.created_at >= :from GROUP BY d
                """, p);
        Map<LocalDate, Long> commissionByDay = byDay("""
                SELECT (created_at AT TIME ZONE :zone)::date AS d, sum(amount_minor) AS amount
                FROM lending_commission WHERE agent_user_id = :me AND created_at >= :from GROUP BY d
                """, p);
        List<DailyPoint> daily = new ArrayList<>(span);
        for (LocalDate d = today.minusDays(span - 1L); !d.isAfter(today); d = d.plusDays(1)) {
            daily.add(new DailyPoint(d, Money.of(collectedByDay.getOrDefault(d, 0L), currency),
                    Money.of(commissionByDay.getOrDefault(d, 0L), currency)));
        }
        long lifetime = jdbc.sql("SELECT coalesce(sum(amount_minor), 0) FROM lending_commission WHERE agent_user_id = :me")
                .param("me", userId).query(Long.class).single();

        long principalOut = sum(rows, r -> r.outstandingPrincipal().minor());
        long par30 = sum(rows, r -> r.par30Principal().minor());
        return new Overview(rows.getFirst().agent(), rows.size() - 1, span,
                (int) sum(rows, AgentPerformance::activeLoans), (int) sum(rows, AgentPerformance::overdueLoans),
                (int) sum(rows, AgentPerformance::defaultedLoans), (int) sum(rows, AgentPerformance::pendingLoans),
                Money.of(principalOut, currency), Money.of(par30, currency), ratio(par30, principalOut),
                (int) sum(rows, AgentPerformance::disbursedInPeriod),
                Money.of(sum(rows, r -> r.disbursedAmountInPeriod().minor()), currency),
                Money.of(sum(rows, r -> r.collectedInPeriod().minor()), currency),
                Money.of(daily.stream().mapToLong(d -> d.commission().minor()).sum(), currency),
                Money.of(lifetime, currency), daily);
    }

    /**
     * Loans in the caller's network, newest application first, one keyset page at a time.
     *
     * @param agentId narrow to one agent of the network; an agent outside it is "not found"
     */
    Page<BookLoan> book(String userId, BookFilter filter, UUID agentId, String cursor, int limit) {
        var me = agents.requireAgent(userId);
        Map<UUID, AgentRef> refs = refs(me, network(me));
        if (agentId != null && !refs.containsKey(agentId)) {
            throw new DomainException.NotFound("agent_not_found", "No agent " + agentId + " in your network");
        }
        var before = Cursor.decode(cursor);
        int size = Page.clampLimit(limit);
        var p = new MapSqlParameterSource("agents", agentId == null ? refs.keySet() : List.of(agentId))
                .addValue("limit", size + 1);

        var sql = new StringBuilder("""
                SELECT l.id, l.borrower_id, l.agent_id, p.name AS product, l.principal_minor, l.currency, l.status,
                       l.applied_at, l.disbursed_at,
                       coalesce(sum(i.principal_due + i.interest_due + i.fee_due + i.penalty_due
                                    - i.principal_paid - i.interest_paid - i.fee_paid - i.penalty_paid), 0) AS outstanding,
                       min(i.due_date) FILTER (WHERE i.status <> 'PAID') AS next_due,
                       min(i.due_date) FILTER (WHERE i.status = 'OVERDUE') AS oldest_overdue
                FROM lending_loan l
                JOIN lending_product p ON p.code = l.product_code
                LEFT JOIN lending_installment i ON i.loan_id = l.id
                WHERE l.agent_id IN (:agents)
                """);
        switch (filter) {
            case OFFERED -> sql.append(" AND l.status = 'OFFERED'");
            case PENDING -> sql.append(" AND l.status IN ('APPLIED', 'IN_REVIEW')");
            case ACTIVE, OVERDUE -> sql.append(" AND l.status = 'ACTIVE'");
            case DEFAULTED -> sql.append(" AND l.status = 'DEFAULTED'");
            case REPAID -> sql.append(" AND l.status = 'REPAID'");
            case DECLINED -> sql.append(" AND l.status = 'DECLINED'");
            case ALL -> { }
        }
        if (before != null) {
            sql.append(" AND (l.applied_at, l.id) < (:beforeAt, :beforeId)");
            p.addValue("beforeAt", Timestamp.from(before.at())).addValue("beforeId", before.id());
        }
        sql.append(" GROUP BY l.id, p.name");
        if (filter == BookFilter.OVERDUE) {
            sql.append(" HAVING bool_or(i.status = 'OVERDUE')");
        }
        sql.append(" ORDER BY l.applied_at DESC, l.id DESC LIMIT :limit");

        LocalDate today = LocalDate.now(clock);
        var rows = jdbc.sql(sql.toString()).paramSource(p).query((rs, i) -> {
            String cur = rs.getString("currency").trim();
            Date nextDue = rs.getDate("next_due");
            Date oldest = rs.getDate("oldest_overdue");
            Timestamp disbursed = rs.getTimestamp("disbursed_at");
            return new BookLoan(rs.getObject("id", UUID.class), rs.getString("borrower_id"),
                    refs.get(rs.getObject("agent_id", UUID.class)), rs.getString("product"),
                    Money.of(rs.getLong("principal_minor"), cur), Money.of(rs.getLong("outstanding"), cur),
                    rs.getString("status"), oldest != null,
                    oldest == null ? 0 : (int) Math.max(ChronoUnit.DAYS.between(oldest.toLocalDate(), today), 0),
                    nextDue == null ? null : nextDue.toLocalDate(), rs.getTimestamp("applied_at").toInstant(),
                    disbursed == null ? null : disbursed.toInstant());
        }).list();
        return Page.fromOverfetch(rows, size, l -> new Cursor(l.appliedAt(), l.id()));
    }

    // ---------- helpers ----------

    /** The caller and every agent below it. */
    private Map<UUID, AgentView> network(AgentView me) {
        Map<UUID, AgentView> views = new LinkedHashMap<>();
        for (UUID id : agents.subtree(me.id())) {
            views.put(id, id.equals(me.id()) ? me : agents.get(id));
        }
        return views;
    }

    private static Map<UUID, AgentRef> refs(AgentView me, Map<UUID, AgentView> views) {
        Map<UUID, AgentRef> refs = new LinkedHashMap<>();
        views.forEach((id, a) -> refs.put(id, new AgentRef(a.id(), a.code(), a.displayName(), a.region(), a.depth(),
                a.status(), a.parentId(), id.equals(me.id()))));
        return refs;
    }

    private MapSqlParameterSource params(Collection<UUID> agentIds, LocalDate today, int days, String me) {
        ZoneId zone = clock.getZone();
        return new MapSqlParameterSource("agents", agentIds)
                .addValue("par30Cutoff", Date.valueOf(today.minusDays(30)))
                .addValue("from", Timestamp.from(today.minusDays(clampDays(days) - 1L).atStartOfDay(zone).toInstant()))
                .addValue("me", me);
    }

    private Map<LocalDate, Long> byDay(String sql, MapSqlParameterSource p) {
        return jdbc.sql(sql).paramSource(p)
                .query((rs, i) -> Map.entry(rs.getObject("d", LocalDate.class), rs.getLong("amount"))).list().stream()
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    private Map<UUID, long[]> perAgent(String sql, MapSqlParameterSource p, String... columns) {
        return jdbc.sql(sql).paramSource(p).query((rs, i) -> {
            long[] values = new long[columns.length];
            for (int c = 0; c < columns.length; c++) {
                values[c] = rs.getLong(columns[c]);
            }
            return Map.entry(rs.getObject("agent_id", UUID.class), values);
        }).list().stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    static int clampDays(int days) {
        return Math.min(Math.max(days, 7), 365);
    }

    private static double ratio(long part, long whole) {
        return whole == 0 ? 0 : Math.round(10_000.0 * part / whole) / 10_000.0;
    }

    private static <T> long sum(List<T> rows, Function<T, ? extends Number> f) {
        return rows.stream().mapToLong(r -> f.apply(r).longValue()).sum();
    }
}
