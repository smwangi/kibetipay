package com.samwan.kibetipay.lending;

import java.time.Instant;
import java.util.UUID;

/** Public lending events. A notifications module, CRB reporting or analytics can subscribe later. */
public final class LendingEvents {

    public static final String BORROWER_DECLINED = "borrower_declined";

    private LendingEvents() {
    }

    /** Internal kick-off of the async approval/disbursement saga. */
    public record LoanApplied(UUID loanId) {}

    /** An agent asked to see how much the customer can borrow; the customer must allow or deny it. */
    public record EligibilityCheckRequested(UUID checkId, String borrowerId, String agentName, Instant at) {}

    /** A customer asked an agent for a loan. Names are for the agent's notification. */
    public record LoanRequested(UUID requestId, String agentUserId, String borrowerName, String productName,
                                long principalMinor, String currency, Instant at) {}

    /** The agent turned the customer's request down. */
    public record LoanRequestDeclined(UUID requestId, String borrowerId, String agentName, String productName,
                                      Instant at) {}

    public record LoanOffered(UUID loanId, String borrowerId, Instant at) {}

    public record LoanDisbursed(UUID loanId, String borrowerId, UUID agentId, long principalMinor,
                                String currency, Instant at) {}

    public record LoanDeclined(UUID loanId, String borrowerId, String reasons, Instant at) {}

    public record RepaymentReceived(UUID loanId, UUID repaymentId, String borrowerId, String channel,
                                    long amountMinor, String currency, Instant at) {
        public RepaymentReceived {
            requireCurrency(currency);
        }
    }

    public record LoanRepaid(UUID loanId, String borrowerId, UUID agentId, Instant at) {}

    public record LoanDefaulted(UUID loanId, String borrowerId, UUID agentId, long outstandingMinor,
                                String currency, Instant at) {
        public LoanDefaulted {
            requireCurrency(currency);
        }
    }

    /**
     * Presence only, not the currency registry: an event must still deserialize from the outbox
     * after configuration changes.
     */
    private static void requireCurrency(String currency) {
        if (currency == null || currency.isBlank()) {
            throw new IllegalArgumentException("Event amount needs a currency");
        }
    }
}
