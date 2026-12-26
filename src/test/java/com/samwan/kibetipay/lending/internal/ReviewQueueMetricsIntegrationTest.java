package com.samwan.kibetipay.lending.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.samwan.kibetipay.shared.observability.ReviewQueueMetrics;
import com.samwan.kibetipay.transfer.TransferQueries;
import com.samwan.kibetipay.transfer.TransferStatus;
import com.samwan.kibetipay.transfer.internal.command.ReversalHandler;
import com.samwan.kibetipay.transfer.internal.command.TransferCommandHandler;
import com.samwan.kibetipay.transfer.internal.command.TransferReviewHandler;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

@TestPropertySource(properties = "app.risk.approve-below=0")
class ReviewQueueMetricsIntegrationTest extends LoanDisbursementTestSupport {
    @Autowired List<ReviewQueueMetrics> queues;
    @Autowired MeterRegistry registry;
    @Autowired TransferCommandHandler transfers;
    @Autowired TransferQueries queries;
    @Autowired TransferReviewHandler review;
    @Autowired ReversalHandler reversals;

    @Test
    void loanAgeStartsAtReviewNotOriginationAndEndsOnDecline() {
        var loan = accepted(registerAgent(PRINCIPAL), true);
        jdbc.sql("UPDATE lending_loan SET applied_at = now() - interval '1 day' WHERE id = :id")
                .param("id", loan.id()).update();
        sample();
        assertThat(depth("loan")).isEqualTo(1);
        assertThat(age("loan")).isBetween(0.0, 60.0);

        jdbc.sql("UPDATE lending_loan SET review_started_at = now() - interval '2 hours' WHERE id = :id")
                .param("id", loan.id()).update();
        sample();
        assertThat(age("loan")).isGreaterThanOrEqualTo(7200);
        admin.decline(loan.id(), new LendingAdminController.DeclineRequest("not eligible"));
        sample();
        assertThat(depth("loan")).isZero();
        assertThat(age("loan")).isZero();
    }

    @Test
    void approvalAndReversalHaveIndependentQueueClocks() throws InterruptedException {
        String sender = "sender-" + UUID.randomUUID();
        String recipient = "recipient-" + UUID.randomUUID();
        wallets.open(sender, "KES");
        wallets.open(recipient, "KES");
        wallets.deposit(sender, PRINCIPAL, "deposit:" + sender);
        var id = transfers.initiate(new TransferCommandHandler.InitiateTransfer(
                sender, recipient, PRINCIPAL, "review", UUID.randomUUID().toString())).transferId();
        var deadline = Instant.now().plusSeconds(10);
        while (queries.byId(id, sender).orElseThrow().status() != TransferStatus.IN_REVIEW) {
            assertThat(Instant.now()).isBefore(deadline);
            Thread.sleep(50);
        }
        jdbc.sql("UPDATE transfer SET updated_at = now() - interval '5 minutes' WHERE id = :id")
                .param("id", id).update();
        sample();
        assertThat(depth("transfer")).isEqualTo(1);
        assertThat(age("transfer")).isGreaterThanOrEqualTo(300);
        review.approve(id);
        var reversal = reversals.request(id, "maker", id.toString(), "duplicate");
        jdbc.sql("UPDATE transfer_reversal SET requested_at = now() - interval '1 hour' WHERE id = :id")
                .param("id", reversal.id()).update();
        sample();
        assertThat(depth("transfer")).isZero();
        assertThat(age("transfer")).isZero();
        assertThat(depth("reversal")).isEqualTo(1);
        assertThat(age("reversal")).isGreaterThanOrEqualTo(3600);
        reversals.decide(reversal.id(), "checker", id.toString(), ReversalHandler.Decision.REJECT, "not duplicate");
        sample();
        assertThat(depth("reversal")).isZero();
        assertThat(age("reversal")).isZero();
    }

    private void sample() {
        queues.forEach(ReviewQueueMetrics::refresh);
    }

    private double depth(String queue) {
        return registry.get("kibetipay.review.pending").tag("queue", queue).gauge().value();
    }

    private double age(String queue) {
        return registry.get("kibetipay.review.oldest").tag("queue", queue).gauge().value();
    }
}
