package com.samwan.kibetipay;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.samwan.kibetipay.shared.error.DomainException;
import com.samwan.kibetipay.shared.id.Ids;
import com.samwan.kibetipay.shared.money.Money;
import com.samwan.kibetipay.shared.paging.Page;
import com.samwan.kibetipay.support.Race;
import com.samwan.kibetipay.transfer.TransferQueries;
import com.samwan.kibetipay.transfer.TransferStatus;
import com.samwan.kibetipay.transfer.internal.command.DisputeHandler;
import com.samwan.kibetipay.transfer.internal.command.DisputeHandler.Receipt;
import com.samwan.kibetipay.transfer.internal.command.TransferCommandHandler;
import com.samwan.kibetipay.transfer.internal.command.TransferCommandHandler.InitiateTransfer;
import com.samwan.kibetipay.transfer.internal.command.TransferReviewHandler;
import com.samwan.kibetipay.wallet.WalletApi;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.ObjectMapper;

@Tag("financial")
@SpringBootTest(properties = {
        "app.ai.enabled=false", "app.insights.enabled=false",
        "app.assistant.ingest-on-startup=false", "spring.docker.compose.enabled=false", "app.risk.approve-below=0"
})
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Import(TestcontainersConfig.class)
class TransferDisputeIntegrationTest {
    private static final String PARTY = "/api/transfers/{id}/dispute";
    private static final String QUEUE = "/api/admin/transfers/disputes";
    private static final String AUDIT = QUEUE + "/{id}";
    private static final String CLAIM = AUDIT + "/claim";
    private static final String RESOLVE = AUDIT + "/resolve";
    private static final String ADMIN = "reviewer";
    private static final String REPORT = "private report";
    private static final String CLAIM_NOTE = "private assignment";
    private static final String RESOLUTION = "private conclusion";

    @MockitoBean EmbeddingModel embeddingModel;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired DisputeHandler disputes;
    @Autowired TransferCommandHandler transfers;
    @Autowired TransferReviewHandler review;
    @Autowired TransferQueries queries;
    @Autowired WalletApi wallets;
    @Autowired JdbcClient jdbc;

    private final String sender = "sender-" + UUID.randomUUID();
    private final String recipient = "recipient-" + UUID.randomUUID();

    @Test
    void recipientCanOpenAndTrackWithoutLeakingReasonsOrChangingSettlement() throws Exception {
        var transfer = settle();
        var original = queries.byId(transfer, sender).orElseThrow();
        var page = new Page.Query(null, null, null, 10);
        var sent = wallets.statement(sender, "KES", page);
        var received = wallets.statement(recipient, "KES", page);

        var id = submit(PARTY, transfer, recipient, REPORT, "OPEN", false);
        var queue = mvc.perform(get(QUEUE).with(user(ADMIN).roles("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[?(@.id == '" + id + "')]").exists())
                .andReturn().getResponse().getContentAsString();
        assertThat(queue).doesNotContain(REPORT);
        submit(CLAIM, id, ADMIN, CLAIM_NOTE, "CLAIMED", false);
        submit(RESOLVE, id, ADMIN, RESOLUTION, "RESOLVED", false);
        assertThat(submit(PARTY, transfer, recipient, REPORT, "OPEN", true)).isEqualTo(id);
        assertThat(submit(CLAIM, id, ADMIN, CLAIM_NOTE, "CLAIMED", true)).isEqualTo(id);
        assertThat(submit(RESOLVE, id, ADMIN, RESOLUTION, "RESOLVED", true)).isEqualTo(id);

        mvc.perform(get(AUDIT, id).with(user(ADMIN).roles("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.txnRef").value(original.txnRef()))
                .andExpect(jsonPath("$.openedBy").value(recipient))
                .andExpect(jsonPath("$.openedAt").isNotEmpty())
                .andExpect(jsonPath("$.openReason").value(REPORT))
                .andExpect(jsonPath("$.claimedBy").value(ADMIN))
                .andExpect(jsonPath("$.claimedAt").isNotEmpty())
                .andExpect(jsonPath("$.claimReason").value(CLAIM_NOTE))
                .andExpect(jsonPath("$.resolvedBy").value(ADMIN))
                .andExpect(jsonPath("$.resolvedAt").isNotEmpty())
                .andExpect(jsonPath("$.resolutionReason").value(RESOLUTION))
                .andExpect(jsonPath("$.openKey").doesNotHaveJsonPath());
        for (var actor : List.of(sender, recipient)) {
            var summary = mvc.perform(get(PARTY, transfer).with(user(actor)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("RESOLVED"))
                    .andReturn().getResponse().getContentAsString();
            assertThat(mapper.readTree(summary).propertyNames())
                    .containsExactlyInAnyOrder("id", "transferId", "status", "openedAt", "resolvedAt");
            assertThat(summary).doesNotContain(REPORT, CLAIM_NOTE, RESOLUTION, ADMIN, recipient);
        }
        assertThat(queries.byId(transfer, sender)).contains(original);
        assertThat(wallets.statement(sender, "KES", page)).isEqualTo(sent);
        assertThat(wallets.statement(recipient, "KES", page)).isEqualTo(received);
        assertThat(wallets.get(sender, "KES").balance()).isEqualTo(Money.zero("KES"));
        assertThat(wallets.get(recipient, "KES").balance()).isEqualTo(Money.of(10_000, "KES"));
        assertThat(jdbc.sql("SELECT count(*) FROM transfer_reversal WHERE transfer_id = :id")
                .param("id", transfer).query(Long.class).single()).isZero();
    }

    @Test
    void outsidersCannotDiscoverOrOpenCasesAndCustomersCannotUseStaffRoutes() throws Exception {
        var transfer = fixture();
        mvc.perform(get(PARTY, transfer)).andExpect(status().isUnauthorized());
        mvc.perform(command(PARTY, transfer, "outsider", REPORT)).andExpect(status().isNotFound());
        var id = submit(PARTY, transfer, sender, REPORT, "OPEN", false);
        mvc.perform(command(PARTY, transfer, "outsider", REPORT)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("transfer_not_found"));
        mvc.perform(get(PARTY, transfer).with(user("outsider"))).andExpect(status().isNotFound());
        mvc.perform(get(QUEUE).with(user(sender))).andExpect(status().isForbidden());
        mvc.perform(get(AUDIT, id).with(user(recipient))).andExpect(status().isForbidden());
        mvc.perform(command(CLAIM, id, sender, CLAIM_NOTE)).andExpect(status().isForbidden());
        mvc.perform(command(RESOLVE, id, recipient, RESOLUTION)).andExpect(status().isForbidden());
        mvc.perform(command(CLAIM, UUID.randomUUID(), ADMIN, CLAIM_NOTE)).andExpect(status().isNotFound());
    }

    @Test
    void onlySettledP2pTransfersQualifyAndRequestsMustBeExplicit() throws Exception {
        for (var status : List.of("PENDING_RISK", "IN_REVIEW", "FAILED", "REJECTED", "COMPLETED")) {
            var noJournal = fixture(recipient, status, null);
            mvc.perform(command(PARTY, noJournal, sender, REPORT)).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("not_disputable"));
        }
        var system = fixture("system:float", "COMPLETED", UUID.randomUUID());
        mvc.perform(command(PARTY, system, sender, REPORT)).andExpect(status().isConflict());
        mvc.perform(command(PARTY, UUID.randomUUID(), sender, REPORT)).andExpect(status().isNotFound());
        var transfer = fixture();
        mvc.perform(post(PARTY, transfer).with(user(sender)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"reason\":\"test\"}")).andExpect(status().isBadRequest());
        mvc.perform(command(PARTY, transfer, sender, " ")).andExpect(status().isBadRequest());
        mvc.perform(command(PARTY, transfer, sender, "x".repeat(501))).andExpect(status().isBadRequest());
        mvc.perform(command(PARTY, transfer, sender, REPORT).content("{\"reason\":\"test\",\"actor\":\"other\"}"))
                .andExpect(status().isBadRequest());
        var id = submit(PARTY, transfer, sender, REPORT, "OPEN", false);
        mvc.perform(command(CLAIM, id, ADMIN, "")).andExpect(status().isBadRequest());
        submit(CLAIM, id, ADMIN, CLAIM_NOTE, "CLAIMED", false);
        mvc.perform(command(RESOLVE, id, ADMIN, " ")).andExpect(status().isBadRequest());
        mvc.perform(command(RESOLVE, id, ADMIN, RESOLUTION).content("{\"reason\":\"test\",\"reverse\":true}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void onlyAssigneeCanResolveAndConflictingRetriesCannotRewriteHistory() throws Exception {
        var transfer = fixture();
        var id = submit(PARTY, transfer, sender, REPORT, "OPEN", false);
        mvc.perform(command(PARTY, transfer, sender, "changed")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("idempotency_key_reused"));
        mvc.perform(command(RESOLVE, id, ADMIN, RESOLUTION)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("dispute_not_claimed"));
        submit(CLAIM, id, ADMIN, CLAIM_NOTE, "CLAIMED", false);
        mvc.perform(command(CLAIM, id, ADMIN, "changed")).andExpect(status().isConflict());
        mvc.perform(command(CLAIM, id, ADMIN, CLAIM_NOTE).with(user("other").roles("ADMIN")))
                .andExpect(status().isConflict());
        mvc.perform(command(RESOLVE, id, ADMIN, RESOLUTION).with(user("other").roles("ADMIN")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("dispute_not_owned"));
        submit(RESOLVE, id, ADMIN, RESOLUTION, "RESOLVED", false);
        mvc.perform(command(RESOLVE, id, ADMIN, RESOLUTION, UUID.randomUUID().toString()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("dispute_not_claimed"));
        mvc.perform(command(RESOLVE, id, ADMIN, "changed")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("idempotency_key_reused"));
        mvc.perform(command(PARTY, transfer, recipient, REPORT)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("dispute_exists"));
        mvc.perform(get(AUDIT, id).with(user(ADMIN).roles("ADMIN")))
                .andExpect(jsonPath("$.resolutionReason").value(RESOLUTION));
    }

    @Test
    void staffCanPageThroughClaimsWithoutExposingReasonsOrReusingAnActionKey() throws Exception {
        var first = submit(PARTY, fixture(), sender, REPORT, "OPEN", false);
        var second = submit(PARTY, fixture(), sender, REPORT, "OPEN", false);
        submit(CLAIM, first, ADMIN, CLAIM_NOTE, "CLAIMED", false);
        submit(CLAIM, second, ADMIN, CLAIM_NOTE, "CLAIMED", false);

        var page = mvc.perform(get(QUEUE).param("status", "CLAIMED").param("limit", "1")
                        .with(user(ADMIN).roles("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].id").value(second.toString()))
                .andExpect(jsonPath("$.items[0].claimedBy").value(ADMIN))
                .andReturn().getResponse().getContentAsString();
        assertThat(page).doesNotContain(REPORT, CLAIM_NOTE);
        mvc.perform(get(QUEUE).param("status", "CLAIMED").param("limit", "1")
                        .param("cursor", mapper.readTree(page).get("nextCursor").asString())
                        .with(user(ADMIN).roles("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].id").value(first.toString()));

        submit(RESOLVE, first, ADMIN, RESOLUTION, "RESOLVED", false);
        mvc.perform(command(RESOLVE, second, ADMIN, RESOLUTION, first.toString()))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("idempotency_key_reused"));
        mvc.perform(command(RESOLVE, first, ADMIN, RESOLUTION, "fresh-key"))
                .andExpect(status().isConflict());
        submit(RESOLVE, second, ADMIN, RESOLUTION, "RESOLVED", false);
    }

    @Test
    void competingPartiesClaimsAndResolutionsHaveOneWinnerAtEachStep() throws Exception {
        var transfer = fixture();
        var opened = Race.run(2, 2, i -> () -> disputes.open(transfer, i == 0 ? sender : recipient,
                transfer.toString(), REPORT));
        var id = winner(opened).id();
        var claims = Race.run(2, 2, i -> () -> disputes.claim(id, "admin-" + i, id.toString(), CLAIM_NOTE));
        winner(claims);
        var owner = jdbc.sql("SELECT claimed_by FROM transfer_dispute WHERE id = :id")
                .param("id", id).query(String.class).single();
        var resolutions = Race.run(2, 2, i -> () -> disputes.resolve(id, owner, id.toString(), "conclusion " + i));
        winner(resolutions);
        var reason = jdbc.sql("SELECT resolution_reason FROM transfer_dispute WHERE id = :id")
                .param("id", id).query(String.class).single();
        assertThat(disputes.resolve(id, owner, id.toString(), reason).replayed()).isTrue();
    }

    @Test
    void concurrentIdenticalRetriesReturnOneReceiptAndOneKeyCannotTargetMultipleCases() throws Exception {
        var transfer = fixture();
        var results = Race.run(6, 6, i -> () -> disputes.open(transfer, sender, transfer.toString(), REPORT));
        assertThat(Race.failures(results)).isEmpty();
        var receipts = Race.successes(results, Receipt.class);
        var first = receipts.getFirst().id();
        assertThat(receipts).allMatch(receipt -> receipt.id().equals(first));
        assertThat(receipts).filteredOn(receipt -> !receipt.replayed()).hasSize(1);

        var other = fixture();
        var second = disputes.open(other, sender, other.toString(), REPORT).id();
        var key = UUID.randomUUID().toString();
        var claims = Race.run(2, 2, i -> () -> disputes.claim(i == 0 ? first : second, ADMIN, key, CLAIM_NOTE));
        var claimed = winner(claims).id();
        assertThat(Race.failures(claims)).singleElement().isInstanceOfSatisfying(DomainException.Conflict.class,
                error -> assertThat(error.code()).isEqualTo("idempotency_key_reused"));
        var unclaimed = claimed.equals(first) ? second : first;
        assertThat(disputes.claim(unclaimed, ADMIN, unclaimed.toString(), CLAIM_NOTE).replayed()).isFalse();
    }

    private Receipt winner(List<Object> outcomes) {
        assertThat(Race.failures(outcomes)).singleElement().isInstanceOf(DomainException.Conflict.class);
        return Race.successes(outcomes, Receipt.class).getFirst();
    }

    private MockHttpServletRequestBuilder command(String path, UUID id, String actor, String reason) {
        return command(path, id, actor, reason, id.toString());
    }

    private MockHttpServletRequestBuilder command(String path, UUID id, String actor, String reason, String key) {
        var principal = user(actor);
        if (ADMIN.equals(actor)) {
            principal.roles("ADMIN");
        }
        return post(path, id).with(principal).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"" + reason + "\"}");
    }

    private UUID submit(String path, UUID id, String actor, String reason, String expected, boolean replayed)
            throws Exception {
        var body = mvc.perform(command(path, id, actor, reason)).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value(expected))
                .andExpect(jsonPath("$.replayed").value(replayed))
                .andReturn().getResponse().getContentAsString();
        assertThat(body).doesNotContain(REPORT, CLAIM_NOTE, RESOLUTION, ADMIN, actor);
        return mapper.readValue(body, Receipt.class).id();
    }

    private UUID fixture() {
        return fixture(recipient, "COMPLETED", UUID.randomUUID());
    }

    private UUID fixture(String payee, String state, UUID journal) {
        var id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO transfer (id, txn_ref, initiator_id, recipient_id, amount_minor, currency,
                                      status, journal_id, idempotency_key, created_at, updated_at)
                VALUES (:id, :ref, :sender, :payee, 10000, 'KES', :state, :journal, :key, now(), now())
                """).param("id", id).param("ref", Ids.newTxnRef()).param("sender", sender).param("payee", payee)
                .param("state", state).param("journal", journal).param("key", id.toString()).update();
        return id;
    }

    private UUID settle() throws Exception {
        var amount = Money.of(10_000, "KES");
        wallets.open(sender, "KES");
        wallets.open(recipient, "KES");
        wallets.deposit(sender, amount, "deposit:" + sender);
        var id = transfers.initiate(new InitiateTransfer(sender, recipient, amount, "lunch",
                UUID.randomUUID().toString())).transferId();
        var deadline = Instant.now().plusSeconds(10);
        while (Instant.now().isBefore(deadline)) {
            if (queries.byId(id, sender).orElseThrow().status() == TransferStatus.IN_REVIEW) {
                review.approve(id);
                return id;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("Transfer did not reach review: " + id);
    }
}
