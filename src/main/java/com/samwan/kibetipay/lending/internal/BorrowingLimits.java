package com.samwan.kibetipay.lending.internal;

import com.samwan.kibetipay.agent.AgentApi.AgentView;
import com.samwan.kibetipay.shared.money.Money;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * The lending rules that depend only on recorded history, not on a model: the borrower's loan
 * ladder, prior defaults, open loans, and the agent's remaining lending limit. Eligibility checks
 * (before an offer exists), origination and the credit decision (after acceptance) all read them
 * here, so the limit an agent is shown is the limit the decision applies.
 */
@Component
class BorrowingLimits {

    private final JdbcClient jdbc;

    BorrowingLimits(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    record History(long repaid, long defaulted, long largestRepaidMinor) {}

    History history(String borrowerId) {
        return jdbc.sql("""
                        SELECT
                          count(*) FILTER (WHERE status = 'REPAID')    AS repaid,
                          count(*) FILTER (WHERE status = 'DEFAULTED') AS defaulted,
                          coalesce(max(principal_minor) FILTER (WHERE status = 'REPAID'), 0) AS largest_repaid
                        FROM lending_loan WHERE borrower_id = :b
                        """)
                .param("b", borrowerId)
                .query((rs, i) -> new History(rs.getLong("repaid"), rs.getLong("defaulted"), rs.getLong("largest_repaid")))
                .single();
    }

    /** Loan ladder: the first loan is capped; afterwards at most 2x the largest loan repaid so far. */
    static long ladderCap(Product product, History history) {
        return history.repaid() == 0
                ? product.firstLoanMaxMinor()
                : Math.max(product.firstLoanMaxMinor(), Math.multiplyExact(history.largestRepaidMinor(), 2));
    }

    /** Offered, in decision, active or defaulted: the borrower may hold only one of these at a time. */
    boolean hasOpenLoan(String borrowerId) {
        return jdbc.sql("""
                        SELECT count(*) FROM lending_loan
                        WHERE borrower_id = :b AND status IN ('OFFERED', 'APPLIED', 'IN_REVIEW', 'ACTIVE', 'DEFAULTED')
                        """)
                .param("b", borrowerId).query(Long.class).single() > 0;
    }

    Money agentHeadroom(AgentView agent) {
        var limit = agent.lendingLimit();
        return limit.minus(Money.of(agentExposure(agent.id()), limit.currencyCode()));
    }

    /** Principal still outstanding on the agent's own active and defaulted loans. */
    long agentExposure(UUID agentId) {
        return jdbc.sql("""
                        SELECT coalesce(sum(i.principal_due - i.principal_paid), 0)
                        FROM lending_installment i JOIN lending_loan l ON l.id = i.loan_id
                        WHERE l.agent_id = :a AND l.status IN ('ACTIVE', 'DEFAULTED')
                        """)
                .param("a", agentId).query(Long.class).single();
    }
}
