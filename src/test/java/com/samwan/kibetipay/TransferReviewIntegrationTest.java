package com.samwan.kibetipay;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.samwan.kibetipay.shared.error.DomainException;
import com.samwan.kibetipay.shared.money.Money;
import com.samwan.kibetipay.support.Race;
import com.samwan.kibetipay.transfer.TransferEvents.TransferCompleted;
import com.samwan.kibetipay.transfer.TransferEvents.TransferFailed;
import com.samwan.kibetipay.transfer.internal.command.TransferCommandHandler;
import com.samwan.kibetipay.transfer.internal.command.TransferCommandHandler.InitiateTransfer;
import com.samwan.kibetipay.transfer.internal.command.TransferReviewHandler;
import com.samwan.kibetipay.wallet.WalletApi;
import com.samwan.kibetipay.wallet.WalletApi.Posting;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * Spec 002: an analyst's approve posts the money and completes the transfer in one transaction,
 * under a lock on the transfer row, so approve, decline and failures can never leave a transfer
 * REJECTED or FAILED with its money moved, or COMPLETED without it.
 *
 * <p>{@code approve-below=0} sends every transfer to human review; the velocity limit is raised so
 * repeated transfers from one sender are not rejected by the velocity rule instead.
 */
@Tag("financial")
@SpringBootTest(properties = {
        "app.ai.enabled=false",
        "app.insights.enabled=false",
        "app.assistant.ingest-on-startup=false",
        "spring.docker.compose.enabled=false",
        "app.risk.approve-below=0",
        "app.risk.velocity-max-transfers=1000"
})
@ActiveProfiles("test")
@Import({TestcontainersConfig.class, TransferReviewIntegrationTest.FailOnce.class,
        TransferReviewIntegrationTest.FailedEvents.class})
class TransferReviewIntegrationTest {

    private static final int RACE_ROUNDS = 20;

    @MockitoBean EmbeddingModel embeddingModel;

    @Autowired WalletApi wallets;
    @Autowired TransferCommandHandler commands;
    @Autowired TransferReviewHandler review;
    @Autowired JdbcClient jdbc;

    /**
     * Runs synchronously inside the settling transaction when armed, so throwing rolls that
     * transaction back: a stand-in for a crash after the ledger posting but before commit.
     */
    @TestConfiguration
    static class FailOnce {
        static final AtomicBoolean ARMED = new AtomicBoolean();

        @EventListener
        void on(TransferCompleted e) {
            if (ARMED.compareAndSet(true, false)) {
                throw new IllegalStateException("injected failure after posting " + e.transferId());
            }
        }
    }

    /** Records published {@link TransferFailed} events; search and other read models depend on them. */
    @TestConfiguration
    static class FailedEvents {
        static final ConcurrentLinkedQueue<TransferFailed> RECEIVED = new ConcurrentLinkedQueue<>();

        @EventListener
        void on(TransferFailed e) {
            RECEIVED.add(e);
        }
    }

    record Parties(String sender, String recipient) {}

    @Test
    void approveAndDeclineRaceNeverLeaveARejectedTransferWithMovedMoney() throws Exception {
        List<UUID> transfers = new ArrayList<>();
        List<String> owners = new ArrayList<>();
        for (int round = 0; round < RACE_ROUNDS; round++) {
            var parties = parties(1_000_00);
            UUID id = inReview(parties, 100_00);
            transfers.add(id);
            owners.add(parties.sender());
            owners.add(parties.recipient());

            var outcomes = Race.run(2, 2, i -> i == 0
                    ? () -> { review.approve(id); return "approved"; }
                    : () -> { review.decline(id, "race"); return "declined"; });

            assertThat(Race.successes(outcomes, String.class)).as("round %d winners", round).hasSize(1);
            assertThat(Race.failures(outcomes)).as("round %d losers", round).singleElement()
                    .satisfies(e -> assertNotInReview(e));

            String status = status(id);
            boolean posted = journals(id) == 1;
            if ("COMPLETED".equals(status)) {
                assertThat(posted).as("round %d: COMPLETED needs its journal", round).isTrue();
                assertThat(balance(parties.sender())).isEqualTo(900_00);
                assertThat(balance(parties.recipient())).isEqualTo(100_00);
            } else {
                assertThat(status).as("round %d", round).isEqualTo("REJECTED");
                assertThat(posted).as("round %d: REJECTED must have no journal", round).isFalse();
                assertThat(balance(parties.sender())).isEqualTo(1_000_00);
                assertThat(balance(parties.recipient())).isZero();
            }
        }
        assertLedgerInvariants(transfers, owners);
    }

    @Test
    void failureAfterPostingRollsBackBothAndApproveCanBeRetried() throws Exception {
        var parties = parties(1_000_00);
        UUID id = inReview(parties, 250_00);

        FailOnce.ARMED.set(true);
        assertThatThrownBy(() -> review.approve(id)).hasMessageContaining("injected failure");

        assertThat(status(id)).isEqualTo("IN_REVIEW");
        assertThat(journals(id)).isZero();
        assertThat(balance(parties.sender())).isEqualTo(1_000_00);

        review.approve(id);

        assertThat(status(id)).isEqualTo("COMPLETED");
        assertThat(journals(id)).isEqualTo(1);
        assertThat(balance(parties.sender())).isEqualTo(750_00);
        assertThat(balance(parties.recipient())).isEqualTo(250_00);
        assertLedgerInvariants(List.of(id), List.of(parties.sender(), parties.recipient()));
    }

    @Test
    void approveWithoutFundsFailsTheTransferAndMovesNothing() throws Exception {
        var parties = parties(100_00);
        UUID id = inReview(parties, 80_00);
        // The money is spent elsewhere while the transfer waits for an analyst.
        String elsewhere = "elsewhere-" + UUID.randomUUID();
        wallets.open(elsewhere, "KES");
        wallets.post(new Posting("drain:" + id, parties.sender(), elsewhere, Money.of(50_00, "KES"),
                Posting.Kind.TRANSFER));

        review.approve(id);   // returns normally (204), as today; the outcome is in the status

        assertThat(status(id)).isEqualTo("FAILED");
        assertThat(FailedEvents.RECEIVED).filteredOn(e -> e.transferId().equals(id)).singleElement()
                .satisfies(e -> {
                    assertThat(e.initiatorId()).isEqualTo(parties.sender());
                    assertThat(e.reason()).isEqualTo(failureReason(id));
                });
        assertThat(journals(id)).isZero();
        assertThat(balance(parties.sender())).isEqualTo(50_00);
        assertThat(balance(parties.recipient())).isZero();
        assertLedgerInvariants(List.of(id), List.of(parties.sender(), parties.recipient(), elsewhere));
    }

    @Test
    void secondApproveIsRefusedAndMoneyMovesOnce() throws Exception {
        var parties = parties(1_000_00);
        UUID id = inReview(parties, 300_00);

        review.approve(id);
        assertThatThrownBy(() -> review.approve(id)).satisfies(this::assertNotInReview);

        assertThat(status(id)).isEqualTo("COMPLETED");
        assertThat(journals(id)).isEqualTo(1);
        assertThat(balance(parties.sender())).isEqualTo(700_00);
        assertThat(balance(parties.recipient())).isEqualTo(300_00);
    }

    @Test
    void concurrentApprovesPostOnce() throws Exception {
        List<UUID> transfers = new ArrayList<>();
        List<String> owners = new ArrayList<>();
        for (int round = 0; round < RACE_ROUNDS; round++) {
            var parties = parties(1_000_00);
            UUID id = inReview(parties, 400_00);
            transfers.add(id);
            owners.add(parties.sender());
            owners.add(parties.recipient());

            var outcomes = Race.run(2, 2, i -> () -> { review.approve(id); return "approved"; });

            assertThat(Race.successes(outcomes, String.class)).as("round %d winners", round).hasSize(1);
            assertThat(Race.failures(outcomes)).as("round %d losers", round).singleElement()
                    .satisfies(e -> assertNotInReview(e));
            assertThat(status(id)).isEqualTo("COMPLETED");
            assertThat(journals(id)).isEqualTo(1);
            assertThat(balance(parties.sender())).isEqualTo(600_00);
        }
        assertLedgerInvariants(transfers, owners);
    }

    @Test
    void declineOfAMissingTransferIsNotFound() {
        assertThatThrownBy(() -> review.decline(UUID.randomUUID(), "gone"))
                .isInstanceOf(DomainException.NotFound.class);
        assertThatThrownBy(() -> review.approve(UUID.randomUUID()))
                .isInstanceOf(DomainException.NotFound.class);
    }

    // ---------------------------------------------------------------- helpers

    private Parties parties(long senderFundsMinor) {
        String run = UUID.randomUUID().toString();
        var p = new Parties("review-sender-" + run, "review-recipient-" + run);
        wallets.open(p.sender(), "KES");
        wallets.open(p.recipient(), "KES");
        wallets.deposit(p.sender(), Money.of(senderFundsMinor, "KES"), "deposit:" + p.sender());
        return p;
    }

    private UUID inReview(Parties p, long amountMinor) throws InterruptedException {
        UUID id = commands.initiate(new InitiateTransfer(p.sender(), p.recipient(), Money.of(amountMinor, "KES"),
                "review", "idem-" + UUID.randomUUID())).transferId();
        awaitStatus(id, "IN_REVIEW");
        return id;
    }

    private void assertNotInReview(Throwable e) {
        assertThat(e).isInstanceOf(DomainException.Conflict.class);
        assertThat(((DomainException) e).code()).isEqualTo("not_in_review");
    }

    private String status(UUID id) {
        return jdbc.sql("SELECT status FROM transfer WHERE id = :id").param("id", id).query(String.class).single();
    }

    private String failureReason(UUID id) {
        return jdbc.sql("SELECT failure_reason FROM transfer WHERE id = :id").param("id", id).query(String.class).single();
    }

    private long journals(UUID id) {
        return jdbc.sql("SELECT count(*) FROM wallet_journal WHERE reference = :ref")
                .param("ref", "transfer:" + id).query(Long.class).single();
    }

    private long balance(String owner) {
        return wallets.get(owner, "KES").balance().minor();
    }

    /**
     * The ledger invariants, checked with SQL because LedgerReconciliation is internal to the wallet
     * module: each wallet's balance equals the sum of its entries, all entries sum to zero, and a
     * transfer is COMPLETED if and only if its journal exists.
     */
    private void assertLedgerInvariants(List<UUID> transfers, List<String> owners) {
        for (String owner : owners) {
            long fromEntries = jdbc.sql("""
                            SELECT coalesce(sum(CASE e.direction WHEN 'CREDIT' THEN e.amount_minor ELSE -e.amount_minor END), 0)
                            FROM wallet_ledger_entry e JOIN wallet_account w ON w.id = e.wallet_id
                            WHERE w.owner_id = :owner
                            """).param("owner", owner).query(Long.class).single();
            assertThat(balance(owner)).as("balance of %s equals its entries", owner).isEqualTo(fromEntries);
        }
        long total = jdbc.sql("""
                SELECT coalesce(sum(CASE direction WHEN 'CREDIT' THEN amount_minor ELSE -amount_minor END), 0)
                FROM wallet_ledger_entry
                """).query(Long.class).single();
        assertThat(total).as("all ledger entries sum to zero").isZero();
        for (UUID id : transfers) {
            assertThat(journals(id) == 1).as("transfer %s: COMPLETED iff journal", id)
                    .isEqualTo("COMPLETED".equals(status(id)));
        }
    }

    private void awaitStatus(UUID id, String expected) throws InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(10));
        String status = null;
        while (Instant.now().isBefore(deadline)) {
            status = jdbc.sql("SELECT status FROM transfer WHERE id = :id").param("id", id)
                    .query(String.class).optional().orElse(null);
            if (expected.equals(status)) {
                return;
            }
            Thread.sleep(50);
        }
        assertThat(status).as("transfer status").isEqualTo(expected);
    }
}
