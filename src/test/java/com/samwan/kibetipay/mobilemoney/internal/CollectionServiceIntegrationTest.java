package com.samwan.kibetipay.mobilemoney.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.is;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.samwan.kibetipay.TestcontainersConfig;
import com.samwan.kibetipay.mobilemoney.MobileMoneyEvents.TopUpSettled;
import com.samwan.kibetipay.mobilemoney.MobileMoneyGateway;
import com.samwan.kibetipay.mobilemoney.MobileMoneyGateway.CollectionOutcome;
import com.samwan.kibetipay.mobilemoney.MobileMoneyGateway.CollectionReport;
import com.samwan.kibetipay.mobilemoney.MobileMoneyGateway.CollectionRequest;
import com.samwan.kibetipay.shared.error.DomainException;
import com.samwan.kibetipay.shared.money.Money;
import com.samwan.kibetipay.shared.paging.Page;
import com.samwan.kibetipay.shared.time.TimeConfig;
import com.samwan.kibetipay.support.Race;
import com.samwan.kibetipay.wallet.WalletApi;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.junit.jupiter.Testcontainers;

@Tag("financial")
@RecordApplicationEvents
@AutoConfigureMockMvc
@SpringBootTest(properties = {
        "app.ai.enabled=false", "app.insights.enabled=false", "app.assistant.ingest-on-startup=false",
        "spring.docker.compose.enabled=false", "app.mobile-money.recovery-cron=-"
})
@ActiveProfiles("test")
@Import(TestcontainersConfig.class)
@Testcontainers(disabledWithoutDocker = true)
class CollectionServiceIntegrationTest {

    /** The RAG assistant's vector store needs an embedding model; it plays no part in this test. */
    @MockitoBean EmbeddingModel embeddingModel;
    @Autowired CollectionService collections;
    @MockitoSpyBean WalletApi wallets;
    @Autowired JdbcClient jdbc;
    @Autowired MockMvc mvc;
    @MockitoSpyBean MobileMoneyGateway gateway;
    @Autowired CollectionRecovery recovery;
    @Autowired SuspenseService suspense;
    @Autowired Clock clock;
    @Autowired ApplicationEvents events;

    @AfterEach
    void ledgerStillBalances() throws Exception {
        mvc.perform(post("/api/admin/ledger/reconciliation").with(user("operator").roles("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.samples").isEmpty())
                .andExpect(jsonPath("$.mismatches.*").isNotEmpty())
                .andExpect(jsonPath("$.mismatches.*").value(everyItem(is(0))));
    }

    @Test
    void simulatorPreservesIndependentEvidenceAcrossRestartsAndRejectsTestNumbers() {
        var sim = new SimulatedMobileMoneyGateway(jdbc, false);
        var kes = Money.of(100_00, "KES");
        var request = new CollectionRequest("key-1", "254700000001", kes, "wallet", "deposit");
        assertThat(sim.collectionStatus(request.idempotencyKey())).isEmpty();
        var first = sim.requestCollection(request);
        var retry = sim.requestCollection(request);
        var rejected = sim.requestCollection(new CollectionRequest("key-2", "254712340000", kes, "wallet", "deposit"));

        assertThat(retry.providerRequestId()).isEqualTo(first.providerRequestId());
        assertThat(first.status()).isEqualTo(MobileMoneyGateway.Status.ACCEPTED);
        assertThat(rejected.status()).isEqualTo(MobileMoneyGateway.Status.REJECTED);
        var restarted = new SimulatedMobileMoneyGateway(jdbc, false);
        assertThat(restarted.collectionStatus("key-1").orElseThrow().outcome()).isEqualTo(CollectionOutcome.PENDING);
        assertThat(restarted.collectionStatus("key-2").orElseThrow().outcome()).isEqualTo(CollectionOutcome.REJECTED);
    }

    @Test
    void adminCanRecoverLostAcknowledgementWithoutAnotherPrompt() throws Exception {
        String owner = "timeout-" + UUID.randomUUID();
        wallets.open(owner, "KES");
        var amount = Money.of(10_000, "KES");
        doAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return call.callRealMethod();
        }).when(gateway).requestCollection(any());
        var first = collections.initiate(owner, "timeout-key", "254700000001", amount);
        assertThat(first.status()).isEqualTo("UNKNOWN");
        assertThat(first.providerRequestId()).isNull();
        assertThat(wallets.get(owner, "KES").balance()).isEqualTo(Money.zero("KES"));
        assertThat(collections.initiate(owner, "timeout-key", "254700000001", amount).status()).isEqualTo("UNKNOWN");
        doAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return call.callRealMethod();
        }).when(gateway).collectionStatus(first.id().toString());
        var path = "/api/admin/mobile-money/collections/{id}/check";
        mvc.perform(post(path, first.id()).with(user(owner))).andExpect(status().isForbidden());
        mvc.perform(get("/api/admin/mobile-money/collections/unresolved").with(user(owner)))
                .andExpect(status().isForbidden());
        mvc.perform(post(path, first.id()).with(user("operator").roles("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.providerRequestId").isNotEmpty())
                .andExpect(jsonPath("$.receipt").isNotEmpty());
        var retry = collections.initiate(owner, "timeout-key", "254700000001", amount);
        assertThat(retry.id()).isEqualTo(first.id());
        assertThat(retry.replayed()).isTrue();
        assertThat(retry.journalId()).isNotNull();
        assertThat(wallets.get(owner, "KES").balance()).isEqualTo(amount);
        verify(gateway).requestCollection(any());
        verify(gateway).collectionStatus(first.id().toString());
    }

    @Test
    void scheduledChecksRespectAgeAndDistinguishRejectionFailureAndPending() {
        String owner = "stale-" + UUID.randomUUID();
        wallets.open(owner, "KES");
        var amount = Money.of(10_000, "KES");
        var pending = collections.initiate(owner, "pending-key", "254700000003", amount);
        var failed = collections.initiate(owner, "failed-key", "254700000002", amount);
        var rejected = collections.initiate(owner, "rejected-key", "254700000000", amount);
        var lost = collections.initiate(owner, "lost-key", "254700000001", amount);
        var missedCallback = collections.initiate(owner, "callback-key", "254700000004", amount);
        for (var id : List.of(rejected.id(), lost.id())) {
            jdbc.sql("""
                    UPDATE mobilemoney_collection SET status = 'SUBMITTING', provider_request_id = NULL WHERE id = :id
                    """)
                    .param("id", id).update();
        }
        recovery.recover();
        var restored = collections.get(pending.id(), owner);
        assertThat(restored.status()).isEqualTo("PENDING");
        assertThat(restored.providerRequestId()).isNotBlank();
        assertThat(collections.get(failed.id(), owner).status()).isEqualTo("FAILED");
        assertThat(collections.get(lost.id(), owner).status()).isEqualTo("SUBMITTING");
        assertThat(collections.get(missedCallback.id(), owner).status()).isEqualTo("PENDING");
        assertThat(wallets.get(owner, "KES").balance()).isEqualTo(Money.zero("KES"));

        recoveryAfter(31).recover();
        assertThat(collections.get(rejected.id(), owner).status()).isEqualTo("REJECTED");
        assertThat(collections.get(lost.id(), owner).status()).isEqualTo("COMPLETED");
        assertThat(collections.get(missedCallback.id(), owner).status()).isEqualTo("COMPLETED");
        assertThat(wallets.get(owner, "KES").balance()).isEqualTo(amount.plus(amount));
        verify(gateway, times(2)).collectionStatus(pending.id().toString());
        verify(gateway).collectionStatus(lost.id().toString());
        assertThat(collections.complete(restored.id(), restored.providerRequestId(), amount.minor(),
                "KES", false, null).status()).isEqualTo("FAILED");
    }

    @Test
    void competingSchedulersShareTheRetryBudgetAndLeaveManualChecksAvailable() throws Exception {
        String owner = "budget-" + UUID.randomUUID();
        wallets.open(owner, "KES");
        var amount = Money.of(10_000, "KES");
        var id = collections.initiate(owner, "budget-key", "254700000001", amount).id();
        String key = id.toString();
        doThrow(new DomainException.Unavailable("provider_timeout", "Timed out", null))
                .doReturn(Optional.empty(), Optional.empty()).doCallRealMethod().when(gateway).collectionStatus(key);
        var results = Race.run(8, 8, i -> () -> {
            recovery.recover();
            return true;
        });
        assertThat(Race.failures(results)).isEmpty();
        recoveryAfter(4).recover();
        verify(gateway).collectionStatus(key);
        recoveryAfter(6).recover();
        recoveryAfter(12).recover();
        recoveryAfter(60).recover();
        verify(gateway, times(3)).collectionStatus(key);
        assertThat(collections.get(id, owner).status()).isEqualTo("UNKNOWN");
        assertThat(wallets.get(owner, "KES").balance()).isEqualTo(Money.zero("KES"));
        String exhausted = "$[?(@.id == '" + id + "' && @.exhausted == true && @.automaticChecks == 3)]";
        mvc.perform(get("/api/admin/mobile-money/collections/unresolved").with(user("ops").roles("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath(exhausted).exists())
                .andExpect(jsonPath("$[*].msisdn").doesNotExist())
                .andExpect(jsonPath("$[*].key").doesNotExist());
        assertThat(collections.check(id).status()).isEqualTo("COMPLETED");
        assertThat(collections.check(id).replayed()).isTrue();
        verify(gateway, times(4)).collectionStatus(key);
        verify(gateway).requestCollection(any());
        assertThat(wallets.get(owner, "KES").balance()).isEqualTo(amount);
    }

    private CollectionRecovery recoveryAfter(int minutes) {
        return new CollectionRecovery(jdbc, Clock.offset(clock, Duration.ofMinutes(minutes)), collections);
    }

    @Test
    void interruptionAfterDepositRollsBackTheRecoveredIdAndLedgerTogether() {
        String owner = "rollback-" + UUID.randomUUID();
        wallets.open(owner, "KES");
        var amount = Money.of(10_000, "KES");
        var id = collections.initiate(owner, "rollback-key", "254700000001", amount).id();
        String reference = "mobilemoney:collection:" + id;
        doAnswer(call -> {
            call.callRealMethod();
            throw new IllegalStateException("interrupted after deposit");
        }).when(wallets).deposit(owner, amount, reference);

        assertThatThrownBy(() -> collections.check(id)).hasMessage("interrupted after deposit");
        var interrupted = collections.get(id, owner);
        assertThat(interrupted.status()).isEqualTo("UNKNOWN");
        assertThat(interrupted.providerRequestId()).isNull();
        assertThat(interrupted.journalId()).isNull();
        assertThat(wallets.get(owner, "KES").balance()).isEqualTo(Money.zero("KES"));
        assertThat(wallets.statement(owner, "KES", new Page.Query(null, null, null, 5)).items()).isEmpty();

        doCallRealMethod().when(wallets).deposit(owner, amount, reference);
        assertThat(collections.check(id).status()).isEqualTo("COMPLETED");
        assertThat(wallets.get(owner, "KES").balance()).isEqualTo(amount);
        verify(gateway).requestCollection(any());
    }

    @Test
    void staleInquiryCannotReopenTheCollectionIfACallbackWins() {
        String owner = "late-" + UUID.randomUUID();
        wallets.open(owner, "KES");
        var amount = Money.of(10_000, "KES");
        var pending = collections.initiate(owner, "stale-key", "254712345678", amount);
        String key = pending.id().toString();
        doReturn(Optional.of(new CollectionReport("simulator", key, "wrong", amount,
                CollectionOutcome.SUCCEEDED, "other-receipt"))).when(gateway).collectionStatus(key);
        assertThatThrownBy(() -> collections.check(pending.id())).isInstanceOf(DomainException.Conflict.class);
        doAnswer(call -> {
            var stale = call.callRealMethod();
            collections.complete(pending.id(), pending.providerRequestId(), amount.minor(),
                    "KES", true, "late-" + key);
            return stale;
        }).when(gateway).collectionStatus(key);
        var result = collections.check(pending.id());
        assertThat(result.status()).isEqualTo("COMPLETED");
        assertThat(result.receipt()).isEqualTo("late-" + key);
        assertThat(result.replayed()).isTrue();
        assertThat(wallets.get(owner, "KES").balance()).isEqualTo(amount);
    }

    @Test
    void callbackAndStatusChecksShareExactlyOneJournalAndSettlementEvent() throws Exception {
        String owner = "race-" + UUID.randomUUID();
        wallets.open(owner, "KES");
        var amount = Money.of(10_000, "KES");
        var pending = collections.initiate(owner, "racing-key", "254700000004", amount);
        UUID id = pending.id();
        String receipt = gateway.collectionStatus(id.toString()).orElseThrow().receipt();
        var outcomes = Race.run(10, 10, i -> i % 2 == 0
                ? () -> collections.check(id)
                : () -> collections.complete(id, pending.providerRequestId(), amount.minor(), "KES", true, receipt));
        assertThat(Race.failures(outcomes)).isEmpty();
        var results = Race.successes(outcomes, CollectionService.Result.class);
        var journal = collections.get(id, owner).journalId();
        assertThat(journal).isNotNull();
        assertThat(results).hasSize(10).allSatisfy(result -> assertThat(result.journalId()).isEqualTo(journal));
        assertThat(results).filteredOn(result -> !result.replayed()).hasSize(1);
        assertThat(events.stream(TopUpSettled.class).filter(e -> e.collectionId().equals(id))).hasSize(1);
        assertThat(wallets.get(owner, "KES").balance()).isEqualTo(amount);
        assertThat(wallets.statement(owner, "KES", new Page.Query(null, null, null, 5)).items())
                .singleElement().satisfies(entry -> assertThat(entry.journalId()).isEqualTo(journal));
    }

    @Test
    void mismatchedEvidenceAndMissingReceiptCannotBindAnIdOrCreditTheWallet() {
        String owner = "evidence-" + UUID.randomUUID();
        wallets.open(owner, "KES");
        var amount = Money.of(10_000, "KES");
        UUID id = collections.initiate(owner, "evidence-key", "254700000001", amount).id();
        String key = id.toString();
        var success = CollectionOutcome.SUCCEEDED;
        for (var bad : List.of(
                new CollectionReport("other", key, "request", amount, success, "receipt"),
                new CollectionReport("simulator", "wrong", "request", amount, success, "receipt"),
                new CollectionReport("simulator", key, "", amount, success, "receipt"),
                new CollectionReport("simulator", key, "request", Money.of(1, "KES"), success, "receipt"),
                new CollectionReport("simulator", key, "request", Money.of(10_000, "USD"), success, "receipt"),
                new CollectionReport("simulator", key, "request", amount, success, null))) {
            doReturn(Optional.of(bad)).when(gateway).collectionStatus(key);
            assertThatThrownBy(() -> collections.check(id)).isInstanceOf(DomainException.class);
            assertThat(collections.get(id, owner).status()).isEqualTo("UNKNOWN");
            assertThat(collections.get(id, owner).providerRequestId()).isNull();
        }
        assertThat(wallets.get(owner, "KES").balance()).isEqualTo(Money.zero("KES"));
    }

    @Test
    void suspenseAndRecoveryCannotBothBookTheSameReceipt() throws Exception {
        String owner = "suspense-" + UUID.randomUUID();
        wallets.open(owner, "KES");
        var amount = Money.of(10_000, "KES");
        var id = collections.initiate(owner, "suspense-key", "254700000001", amount).id();
        var receipt = gateway.collectionStatus(id.toString()).orElseThrow().receipt();
        var line = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO mobilemoney_provider_transaction
                    (id, provider, provider_reference, direction, amount_minor, currency, occurred_at, imported_by)
                VALUES (:id, 'simulator', :receipt, 'COLLECTION', 10000, 'KES', now(), 'ops')
                """).param("id", line).param("receipt", receipt).update();
        var outcomes = Race.run(2, 2, i -> i == 0
                ? () -> collections.check(id)
                : () -> suspense.open(line, "Missing reference", "ops"));
        assertThat(Race.failures(outcomes)).singleElement().isInstanceOf(DomainException.Conflict.class);
        if (collections.get(id, owner).journalId() == null) {
            assertThat(wallets.get(owner, "KES").balance()).isEqualTo(Money.zero("KES"));
            assertThat(collections.get(id, owner).status()).isEqualTo("UNKNOWN");
            assertThat(suspense.open(line, "Missing reference", "ops").replayed()).isTrue();
        } else {
            assertThat(wallets.get(owner, "KES").balance()).isEqualTo(amount);
            assertThatThrownBy(() -> suspense.open(line, "Missing reference", "ops"))
                    .isInstanceOf(DomainException.Conflict.class);
        }
    }

    @Test
    void collectionCreditsOnceOnlyAfterMatchingSuccessfulResult() {
        String owner = "collection-" + UUID.randomUUID();
        wallets.open(owner, "KES");
        var amount = Money.of(10000, "KES");
        var first = collections.initiate(owner, "collection-key", "254712345678", amount);
        assertThat(first.status()).isEqualTo("PENDING");
        assertThat(wallets.get(owner, "KES").balance()).isEqualTo(Money.of(0, "KES"));
        assertThat(collections.initiate(owner, "collection-key", "254712345678", amount).replayed()).isTrue();
        assertThatThrownBy(() -> collections.initiate(owner, "collection-key", "254712345678", Money.of(20000, "KES")))
                .isInstanceOf(DomainException.Conflict.class);
        assertThatThrownBy(() -> collections.get(first.id(), "other")).isInstanceOf(DomainException.NotFound.class);
        assertThatThrownBy(() -> collections.complete(first.id(), first.providerRequestId(), 9999, "KES", true, "receipt-1"))
                .isInstanceOf(DomainException.Conflict.class);
        var settled = collections.complete(first.id(), first.providerRequestId(), 10000, "KES", true, "receipt-1");
        assertThat(settled.status()).isEqualTo("COMPLETED");
        assertThat(collections.complete(first.id(), first.providerRequestId(), 10000, "KES", true, "receipt-1").replayed()).isTrue();
        assertThatThrownBy(() -> collections.complete(first.id(), first.providerRequestId(), 10000, "KES", true, "other-receipt"))
                .isInstanceOf(DomainException.Conflict.class);
        assertThat(wallets.get(owner, "KES").balance()).isEqualTo(amount);
    }

    @Test
    void failedTopUpStaysVisibleInHistoryAndNotifiesTheOwner() throws InterruptedException {
        String owner = "history-" + UUID.randomUUID();
        wallets.open(owner, "KES");
        var ok = collections.initiate(owner, "history-ok", "254712345678", Money.of(500_00, "KES"));
        var bad = collections.initiate(owner, "history-bad", "254712345678", Money.of(200_00, "KES"));
        collections.complete(ok.id(), ok.providerRequestId(), 500_00, "KES", true, "receipt-" + ok.id());
        collections.complete(bad.id(), bad.providerRequestId(), 200_00, "KES", false, null);

        var page = collections.history(owner, new Page.Query(null, null, null, 1));
        assertThat(page.items()).singleElement().satisfies(c -> {
            assertThat(c.id()).isEqualTo(bad.id());
            assertThat(c.status()).isEqualTo("FAILED");
            assertThat(c.msisdn()).isEqualTo("2547••••5678");
        });
        var rest = collections.history(owner, Page.Query.of(null, null, page.nextCursor(), 10,
                TimeConfig.BUSINESS_ZONE));
        assertThat(rest.items()).extracting(CollectionService.CollectionView::status).containsExactly("COMPLETED");
        assertThat(rest.nextCursor()).isNull();
        assertThat(collections.history("someone-else", new Page.Query(null, null, null, 10)).items()).isEmpty();

        // Both outcomes reach the inbox (async listener), the failure included.
        Instant deadline = Instant.now().plus(Duration.ofSeconds(10));
        var kinds = List.<String>of();
        while (Instant.now().isBefore(deadline) && kinds.size() < 2) {
            kinds = jdbc.sql("SELECT kind FROM notification_message WHERE recipient_id = :owner ORDER BY kind")
                    .param("owner", owner).query(String.class).list();
            Thread.sleep(100);
        }
        assertThat(kinds).containsExactly("TOPUP_COMPLETED", "TOPUP_FAILED");
    }
}
