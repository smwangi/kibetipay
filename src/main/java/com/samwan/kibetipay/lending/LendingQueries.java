package com.samwan.kibetipay.lending;

import com.samwan.kibetipay.shared.money.Money;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Read side of lending, used by REST and by the AI assistant's tools. */
public interface LendingQueries {

    List<LoanSummary> loansOf(String borrowerId);

    Optional<LoanDetail> loan(UUID loanId, String viewerId);

    /**
     * Internal view, including the credit score. For staff, agents and internal processing only:
     * a borrower gets {@link CustomerLoanSummary}.
     */
    record LoanSummary(UUID id, String product, String principal, String totalDue, String outstanding,
                       String status, Integer creditScore, int daysPastDue, LocalDate nextDueDate,
                       Instant appliedAt) {}

    record InstallmentView(int seq, LocalDate dueDate, String due, String paid, String penalty, String status) {}

    /**
     * Internal view. {@code decisionReasons} is raw decision output: credit-model codes, fraud rules
     * that fired, analyst notes. Never return it to a borrower; use {@link CustomerLoanDetail#of}.
     */
    record LoanDetail(LoanSummary summary, String borrowerId, String agentUserId, String decisionReasons,
                      List<InstallmentView> schedule) {}

    /** What a borrower may see about their loan: no credit score. */
    record CustomerLoanSummary(UUID id, String product, String principal, String totalDue, String outstanding,
                               String status, int daysPastDue, LocalDate nextDueDate, Instant appliedAt) {

        public static CustomerLoanSummary of(LoanSummary s) {
            return new CustomerLoanSummary(s.id(), s.product(), s.principal(), s.totalDue(), s.outstanding(),
                    s.status(), s.daysPastDue(), s.nextDueDate(), s.appliedAt());
        }
    }

    /**
     * What a borrower may see about one loan. The raw decision reasons are replaced by a fixed
     * plain-language {@code decisionMessage}, set only for a declined loan.
     */
    record CustomerLoanDetail(CustomerLoanSummary summary, String agentUserId, String decisionMessage,
                              List<InstallmentView> schedule) {

        public static CustomerLoanDetail of(LoanDetail d, String currency) {
            String message = "DECLINED".equals(d.summary().status())
                    ? declineMessage(d.decisionReasons(), currency)
                    : null;
            return new CustomerLoanDetail(CustomerLoanSummary.of(d.summary()), d.agentUserId(), message, d.schedule());
        }
    }

    /**
     * Why a loan was declined, in words the borrower can act on. Reasons about the borrower's own
     * history and limit are explained; fraud signals and analyst notes never are, because naming
     * them shows how to get around the checks. {@code reasons} only selects a fixed message; its
     * text is never passed through, except the borrowing limit, which is a product rule.
     */
    static String declineMessage(String reasons, String currency) {
        String r = reasons == null ? "" : reasons;
        if (r.equals(LendingEvents.BORROWER_DECLINED)) {
            return "You declined this offer.";
        }
        if (r.startsWith("fraud:") || r.startsWith("analyst:")) {
            return "This loan wasn't approved after a review. If you think this is a mistake, contact support.";
        }
        if (r.equals("agent_limit_exceeded") || r.equals("lending_pool_exhausted")) {
            return "We can't fund this loan right now. This isn't about your record; ask your agent to try again later.";
        }
        if (r.startsWith("credit:")) {
            if (r.contains("prior_default")) {
                return "We can't offer new credit while an earlier loan is in default.";
            }
            if (r.contains("no_wallet")) {
                return "You need an open KibetiPay wallet to borrow.";
            }
            int at = r.indexOf("above_ladder_limit:");
            if (at >= 0) {
                String limit = borrowingLimit(r.substring(at + "above_ladder_limit:".length()), currency);
                return "This is more than you can borrow yet"
                        + (limit == null ? "" : ": your current limit is " + limit)
                        + ". Your limit grows as you repay loans on time.";
            }
            return "This loan wasn't approved after a credit check. Repaying loans on time and keeping some savings "
                    + "in your wallet improve future decisions.";
        }
        return "This loan wasn't approved.";
    }

    private static String borrowingLimit(String raw, String currency) {
        String digits = raw.replaceAll("[^0-9].*$", "");
        if (digits.isEmpty() || currency == null) {
            return null;
        }
        try {
            return Money.of(Long.parseLong(digits), currency).toString();
        } catch (RuntimeException e) {
            return null;
        }
    }
}
