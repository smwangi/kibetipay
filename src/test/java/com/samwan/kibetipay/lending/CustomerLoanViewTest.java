package com.samwan.kibetipay.lending;

import static org.assertj.core.api.Assertions.assertThat;

import com.samwan.kibetipay.lending.LendingQueries.CustomerLoanDetail;
import com.samwan.kibetipay.lending.LendingQueries.CustomerLoanSummary;
import com.samwan.kibetipay.lending.LendingQueries.LoanDetail;
import com.samwan.kibetipay.lending.LendingQueries.LoanSummary;
import java.lang.reflect.RecordComponent;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class CustomerLoanViewTest {

    private static LoanDetail loan(String status, Integer score, String reasons) {
        var summary = new LoanSummary(UUID.randomUUID(), "Soko 4-week loan", "3000.00", "3390.00", "3390.00",
                status, score, 0, null, Instant.now());
        return new LoanDetail(summary, "alice", "otieno", reasons, List.of());
    }

    private static String message(String reasons) {
        return CustomerLoanDetail.of(loan("DECLINED", 41, reasons), "KES").decisionMessage();
    }

    @Test
    void customerViewsHaveNoScoreOrRawReasons() {
        var summaryFields = Arrays.stream(CustomerLoanSummary.class.getRecordComponents()).map(RecordComponent::getName);
        assertThat(summaryFields).doesNotContain("creditScore");
        var detailFields = Arrays.stream(CustomerLoanDetail.class.getRecordComponents()).map(RecordComponent::getName);
        assertThat(detailFields).doesNotContain("decisionReasons", "borrowerId");
    }

    @Test
    void fraudSignalsAndAnalystNotesAreNeverNamed() {
        assertThat(message("fraud: velocity_exceeded, new_device"))
                .doesNotContain("fraud").doesNotContain("velocity").doesNotContain("device")
                .contains("wasn't approved after a review");
        assertThat(message("analyst: borrower shares phone with defaulter"))
                .doesNotContain("phone").doesNotContain("defaulter").doesNotContain("analyst");
    }

    @Test
    void ownHistoryAndLimitAreExplainedInPlainWords() {
        assertThat(message("credit: scorecard: above_ladder_limit:200000"))
                .isEqualTo("This is more than you can borrow yet: your current limit is KES 2000.00. "
                        + "Your limit grows as you repay loans on time.");
        assertThat(message("credit: scorecard: prior_default")).contains("earlier loan is in default");
        assertThat(message("credit: scorecard: no_wallet")).contains("open KibetiPay wallet");
        assertThat(message("credit: scorecard: repaid_loans:1")).contains("credit check").doesNotContain("scorecard");
    }

    @Test
    void capacityDeclinesSayItIsNotTheBorrowersFault() {
        assertThat(message("lending_pool_exhausted")).contains("isn't about your record");
        assertThat(message("agent_limit_exceeded")).contains("isn't about your record").doesNotContain("agent_limit");
        assertThat(message(LendingEvents.BORROWER_DECLINED)).isEqualTo("You declined this offer.");
    }

    @Test
    void onlyDeclinedLoansCarryAMessage() {
        // An active loan's stored reasons are its scorecard output; the borrower doesn't see them.
        var active = CustomerLoanDetail.of(loan("ACTIVE", 70, "scorecard: repaid_loans:2, savings_buffer"), "KES");
        assertThat(active.decisionMessage()).isNull();
        assertThat(active.summary().status()).isEqualTo("ACTIVE");
    }
}
