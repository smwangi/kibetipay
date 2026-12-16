package com.samwan.kibetipay.notification.internal;

import com.samwan.kibetipay.lending.LendingEvents;
import com.samwan.kibetipay.lending.LendingEvents.EligibilityCheckRequested;
import com.samwan.kibetipay.lending.LendingEvents.LoanDeclined;
import com.samwan.kibetipay.lending.LendingEvents.LoanRequestDeclined;
import com.samwan.kibetipay.lending.LendingEvents.LoanRequested;
import com.samwan.kibetipay.lending.LendingEvents.LoanDisbursed;
import com.samwan.kibetipay.lending.LendingEvents.LoanOffered;
import com.samwan.kibetipay.lending.LendingEvents.LoanRepaid;
import com.samwan.kibetipay.lending.LendingEvents.RepaymentReceived;
import com.samwan.kibetipay.lending.LendingQueries;
import com.samwan.kibetipay.lending.LendingQueries.LoanSummary;
import com.samwan.kibetipay.shared.id.Ids;
import com.samwan.kibetipay.shared.money.Money;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

/**
 * Inbox messages for the borrower's loan lifecycle. The events carry ids; the product name and
 * amounts come from the lending module's read API, so messages say "your Soko 4-week loan of
 * KES 3,000.00" rather than an internal loan id.
 */
@Component
class LendingNotifications {
    private final JdbcClient jdbc;
    private final LendingQueries loans;
    private final String currency;

    LendingNotifications(JdbcClient jdbc, LendingQueries loans,
                         @Value("${app.ledger.default-currency}") String currency) {
        this.jdbc = jdbc;
        this.loans = loans;
        this.currency = currency;
    }

    @ApplicationModuleListener
    void eligibilityRequested(EligibilityCheckRequested e) {
        insert(e.borrowerId(), "eligibility:" + e.checkId(), "ELIGIBILITY_CHECK",
                LoanMessages.eligibilityRequested(e.agentName()), e.at());
    }

    @ApplicationModuleListener
    void requested(LoanRequested e) {
        insert(e.agentUserId(), "requested:" + e.requestId(), "LOAN_REQUESTED",
                LoanMessages.requested(e.borrowerName(), e.productName(),
                        Amounts.display(Money.of(e.principalMinor(), e.currency()))), e.at());
    }

    @ApplicationModuleListener
    void requestDeclined(LoanRequestDeclined e) {
        insert(e.borrowerId(), "request-declined:" + e.requestId(), "LOAN_REQUEST_DECLINED",
                LoanMessages.requestDeclined(e.agentName(), e.productName()), e.at());
    }

    @ApplicationModuleListener
    void offered(LoanOffered e) {
        var loan = lookup(e.loanId(), e.borrowerId());
        insert(e.borrowerId(), "offered:" + e.loanId(), "LOAN_OFFERED",
                LoanMessages.offered(product(loan), principal(loan)), e.at());
    }

    @ApplicationModuleListener
    void disbursed(LoanDisbursed e) {
        var loan = lookup(e.loanId(), e.borrowerId());
        insert(e.borrowerId(), "disbursed:" + e.loanId(), "LOAN_DISBURSED",
                LoanMessages.disbursed(product(loan), Amounts.display(Money.of(e.principalMinor(), e.currency()))),
                e.at());
    }

    @ApplicationModuleListener
    void declined(LoanDeclined e) {
        String product = product(lookup(e.loanId(), e.borrowerId()));
        insert(e.borrowerId(), "declined:" + e.loanId(), "LOAN_DECLINED",
                LendingEvents.BORROWER_DECLINED.equals(e.reasons())
                        ? LoanMessages.declinedByBorrower(product)
                        : LoanMessages.declined(product), e.at());
    }

    @ApplicationModuleListener
    void repayment(RepaymentReceived e) {
        insert(e.borrowerId(), "repayment:" + e.repaymentId(), "REPAYMENT_RECEIVED",
                LoanMessages.repaymentReceived(product(lookup(e.loanId(), e.borrowerId())),
                        Amounts.display(Money.of(e.amountMinor(), e.currency()))), e.at());
    }

    @ApplicationModuleListener
    void repaid(LoanRepaid e) {
        insert(e.borrowerId(), "repaid:" + e.loanId(), "LOAN_REPAID",
                LoanMessages.repaid(product(lookup(e.loanId(), e.borrowerId()))), e.at());
    }

    private Optional<LoanSummary> lookup(UUID loanId, String borrowerId) {
        return loans.loan(loanId, borrowerId).map(LendingQueries.LoanDetail::summary);
    }

    private static String product(Optional<LoanSummary> loan) {
        return loan.map(LoanSummary::product).orElse(null);
    }

    private String principal(Optional<LoanSummary> loan) {
        return loan.map(l -> Amounts.display(l.principal(), currency)).orElse(null);
    }

    private void insert(String recipient, String key, String kind, String message, Instant at) {
        jdbc.sql("""
                INSERT INTO notification_message (id, recipient_id, event_key, kind, message, created_at)
                VALUES (:id, :recipient, :key, :kind, :message, :at)
                ON CONFLICT (event_key) DO NOTHING
                """).param("id", Ids.newId()).param("recipient", recipient).param("key", key)
                .param("kind", kind).param("message", message).param("at", Timestamp.from(at)).update();
    }
}
