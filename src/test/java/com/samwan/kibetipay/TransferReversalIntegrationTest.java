package com.samwan.kibetipay;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.is;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.samwan.kibetipay.shared.error.DomainException;
import com.samwan.kibetipay.shared.money.Money;
import com.samwan.kibetipay.shared.paging.Page;
import com.samwan.kibetipay.support.Race;
import com.samwan.kibetipay.transfer.TransferQueries;
import com.samwan.kibetipay.transfer.TransferStatus;
import com.samwan.kibetipay.transfer.internal.command.ReversalHandler;
import com.samwan.kibetipay.transfer.internal.command.ReversalHandler.Decision;
import com.samwan.kibetipay.transfer.internal.command.ReversalHandler.Receipt;
import com.samwan.kibetipay.transfer.internal.command.TransferCommandHandler;
import com.samwan.kibetipay.transfer.internal.command.TransferCommandHandler.InitiateTransfer;
import com.samwan.kibetipay.transfer.internal.command.TransferReviewHandler;
import com.samwan.kibetipay.wallet.WalletApi;
import com.samwan.kibetipay.wallet.WalletApi.Posting;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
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
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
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
class TransferReversalIntegrationTest {
    private static final String ROOT = "/api/admin/transfers";
    private static final String REQUEST = ROOT + "/{id}/reversals";
    private static final String REVIEW = ROOT + "/reversals/{id}";
    private static final Money AMOUNT = Money.of(10_000, "KES");
    private static final Page.Query PAGE = new Page.Query(null, null, null, 10);

    @MockitoBean EmbeddingModel embeddingModel;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired TransferCommandHandler commands;
    @Autowired TransferReviewHandler review;
    @Autowired TransferQueries queries;
    @Autowired ReversalHandler reversals;
    @Autowired JdbcClient jdbc;
    @MockitoSpyBean WalletApi wallets;

    private final String sender = "sender-" + UUID.randomUUID();
    private final String recipient = "recipient-" + UUID.randomUUID();

    @AfterEach
    void reconcile() throws Exception {
        mvc.perform(post("/api/admin/ledger/reconciliation").with(user("reviewer").roles("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.samples").isEmpty())
                .andExpect(jsonPath("$.mismatches.*").isNotEmpty())
                .andExpect(jsonPath("$.mismatches.*").value(everyItem(is(0))));
    }

    @Test
    void separateAdminsReverseOnceAndOriginalReceiptsRemainValid() throws Exception {
        UUID transfer = settled();
        var original = wallets.statement(recipient, "KES", PAGE).items().getFirst();
        UUID id = request(transfer);
        mvc.perform(get(REVIEW, id).with(user("reviewer").roles("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.originalJournalId").value(original.journalId().toString()))
                .andExpect(jsonPath("$.amountMinor").value(10_000))
                .andExpect(jsonPath("$.currency").value("KES"))
                .andExpect(jsonPath("$.reason").value("duplicate payment"));
        assertThat(balance(recipient)).isEqualTo(AMOUNT);
        mvc.perform(decision(id, "checker", "APPROVE")).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.replayed").value(false));
        var lines = wallets.statement(recipient, "KES", PAGE).items();
        assertThat(lines).hasSize(2).contains(original);
        var reversal = lines.getFirst();
        assertThat(reversal.kind()).isEqualTo("REVERSAL");
        assertThat(reversal.direction()).isEqualTo(WalletApi.Leg.Side.DEBIT);
        assertThat(reversal.amount()).isEqualTo(AMOUNT);
        assertThat(reversal.counterparty()).isEqualTo(sender);
        assertThat(reversal.journalId()).isNotEqualTo(original.journalId());
        var credit = wallets.statement(sender, "KES", PAGE).items().getFirst();
        assertThat(credit.journalId()).isEqualTo(reversal.journalId());
        assertThat(credit.direction()).isEqualTo(WalletApi.Leg.Side.CREDIT);
        assertThat(credit.counterparty()).isEqualTo(recipient);
        assertThat(balance(sender)).isEqualTo(AMOUNT);
        assertThat(balance(recipient)).isEqualTo(Money.zero("KES"));
        assertThat(queries.byId(transfer, sender).orElseThrow().status()).isEqualTo(TransferStatus.COMPLETED);
        assertThat(request(transfer)).isEqualTo(id);
        mvc.perform(decision(id, "checker", "APPROVE")).andExpect(status().isOk())
                .andExpect(jsonPath("$.journalId").value(reversal.journalId().toString()))
                .andExpect(jsonPath("$.replayed").value(true));
        mvc.perform(get(REVIEW, id).with(user("reviewer").roles("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.requestedBy").value("maker"))
                .andExpect(jsonPath("$.decidedBy").value("checker"))
                .andExpect(jsonPath("$.decisionReason").value("evidence reviewed"))
                .andExpect(jsonPath("$.decidedAt").isNotEmpty());
        mvc.perform(requestBody(transfer).header("Idempotency-Key", UUID.randomUUID()))
                .andExpect(status().isConflict());
    }

    @Test
    void onlyAdminsCanRequestFullReversalsAndTheMakerCannotDecide() throws Exception {
        var transfer = settled();
        mvc.perform(requestBody(transfer).with(user(sender)).header("Idempotency-Key", transfer))
                .andExpect(status().isForbidden());
        mvc.perform(requestBody(transfer)).andExpect(status().isBadRequest());
        mvc.perform(requestBody(transfer).header("Idempotency-Key", "short")).andExpect(status().isBadRequest());
        mvc.perform(requestBody(transfer).header("Idempotency-Key", transfer).content("{\"reason\":\"   \"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(requestBody(transfer).header("Idempotency-Key", transfer)
                        .content("{\"reason\":\"partial\",\"amountMinor\":50}"))
                .andExpect(status().isBadRequest());
        var id = request(transfer);
        mvc.perform(get(REVIEW, id).with(user(recipient))).andExpect(status().isForbidden());
        mvc.perform(get(ROOT + "/reversals").with(user("checker").roles("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.id == '" + id + "')]").exists());
        mvc.perform(decision(id, "checker", "APPROVE").with(user(recipient))).andExpect(status().isForbidden());
        mvc.perform(decision(id, "maker", "APPROVE")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("self_review"));
        mvc.perform(decision(id, "MAKER", "REJECT")).andExpect(status().isConflict());
        mvc.perform(decision(id, "checker", "APPROVE").content("{\"decision\":\"APPROVE\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(decision(id, "checker", "APPROVE").content("{\"decision\":0,\"reason\":\"not explicit\"}"))
                .andExpect(status().isBadRequest());
        assertThat(balance(recipient)).isEqualTo(AMOUNT);
    }

    @Test
    void unsettledAndMissingTransfersCannotBeReversed() throws Exception {
        var id = held();
        mvc.perform(requestBody(id).header("Idempotency-Key", id)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("not_reversible"));
        review.decline(id, "rejected original");
        mvc.perform(requestBody(id).header("Idempotency-Key", id)).andExpect(status().isConflict());
        mvc.perform(requestBody(UUID.randomUUID()).header("Idempotency-Key", id)).andExpect(status().isNotFound());
        assertThat(balance(sender)).isEqualTo(AMOUNT);
        assertThat(balance(recipient)).isEqualTo(Money.zero("KES"));
    }

    @Test
    void rejectionIsAuditedAndAnOldDecisionCannotApplyToANewRequest() throws Exception {
        var transfer = settled();
        var id = request(transfer);
        mvc.perform(requestBody(transfer).header("Idempotency-Key", transfer).content("{\"reason\":\"changed\"}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("idempotency_key_reused"));
        mvc.perform(decision(id, "checker", "REJECT")).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"));
        mvc.perform(decision(id, "checker", "REJECT")).andExpect(status().isOk())
                .andExpect(jsonPath("$.replayed").value(true));
        mvc.perform(decision(id, "checker", "APPROVE")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("idempotency_key_reused"));
        var next = reversals.request(transfer, "maker", UUID.randomUUID().toString(), "new evidence");
        assertThat(next.id()).isNotEqualTo(id);
        assertThat(request(transfer)).isEqualTo(id);
        assertThatThrownBy(() -> reversals.decide(next.id(), "checker", id.toString(), Decision.APPROVE, "verified"))
                .isInstanceOfSatisfying(DomainException.Conflict.class,
                        e -> assertThat(e.code()).isEqualTo("idempotency_key_reused"));
        mvc.perform(decision(id, "other", "APPROVE")).andExpect(status().isConflict());
        assertThat(balance(recipient)).isEqualTo(AMOUNT);
        assertThat(balance(sender)).isEqualTo(Money.zero("KES"));
    }

    @Test
    void spendingBeforeApprovalRefusesTheDebitWithoutOverdraft() throws Exception {
        var id = request(settled());
        wallets.post(spending());
        mvc.perform(decision(id, "checker", "APPROVE")).andExpect(status().is(422))
                .andExpect(jsonPath("$.code").value("insufficient_funds"));
        mvc.perform(get(REVIEW, id).with(user("checker").roles("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.journalId").doesNotExist());
        assertThat(balance(sender)).isEqualTo(Money.zero("KES"));
        assertThat(balance(recipient)).isEqualTo(Money.zero("KES"));
        mvc.perform(decision(id, "checker", "REJECT")).andExpect(status().isOk());
    }

    @Test
    void frozenSenderRollsBackTheRecipientsDebit() throws Exception {
        var id = request(settled());
        jdbc.sql("UPDATE wallet_account SET status = 'FROZEN' WHERE owner_id = :sender")
                .param("sender", sender).update();
        mvc.perform(decision(id, "checker", "APPROVE")).andExpect(status().is(422))
                .andExpect(jsonPath("$.code").value("wallet_frozen"));
        assertThat(balance(sender)).isEqualTo(Money.zero("KES"));
        assertThat(balance(recipient)).isEqualTo(AMOUNT);
        assertThat(wallets.statement(recipient, "KES", PAGE).items()).hasSize(1);
    }

    @Test
    void failureAfterPostingRollsBackLedgerAndDecisionAndAllowsExplicitRetry() throws Exception {
        var transfer = settled();
        var id = request(transfer);
        var posting = new Posting("reversal:" + transfer, recipient, sender, AMOUNT, Posting.Kind.REVERSAL);
        doAnswer(call -> {
            call.callRealMethod();
            throw new IllegalStateException("interrupted reversal");
        }).when(wallets).post(posting);

        assertThatThrownBy(() -> approve(id)).hasMessage("interrupted reversal");
        assertThat(wallets.statement(recipient, "KES", PAGE).items()).hasSize(1);
        assertThat(balance(recipient)).isEqualTo(AMOUNT);
        assertThat(balance(sender)).isEqualTo(Money.zero("KES"));
        mvc.perform(get(REVIEW, id).with(user("checker").roles("ADMIN")))
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.decidedBy").doesNotExist());
        doCallRealMethod().when(wallets).post(posting);
        assertThat(approve(id).status()).isEqualTo("COMPLETED");
        assertThat(balance(sender)).isEqualTo(AMOUNT);
    }

    @Test
    void concurrentRetriesCreateOneRequestAndOneReversal() throws Exception {
        var transfer = settled();
        var submissions = Race.run(8, 8, i -> () -> reversals.request(transfer, "maker", transfer.toString(), "error"));
        assertThat(Race.failures(submissions)).isEmpty();
        var requests = Race.successes(submissions, Receipt.class);
        var id = requests.getFirst().id();
        assertThat(requests).allSatisfy(r -> assertThat(r.id()).isEqualTo(id));
        assertThat(requests).filteredOn(r -> !r.replayed()).hasSize(1);

        var approvals = Race.run(8, 8, i -> () -> approve(id));
        assertThat(Race.failures(approvals)).isEmpty();
        var decisions = Race.successes(approvals, Receipt.class);
        var journal = decisions.getFirst().journalId();
        assertThat(journal).isNotNull();
        assertThat(decisions).allSatisfy(r -> assertThat(r.journalId()).isEqualTo(journal));
        assertThat(decisions).filteredOn(r -> !r.replayed()).hasSize(1);
        assertThat(wallets.statement(recipient, "KES", PAGE).items()).hasSize(2);
        assertThat(balance(sender)).isEqualTo(AMOUNT);
    }

    @Test
    void oneAdminKeyCannotApproveDifferentTransfersEvenWhenBothPostingsRace() throws Exception {
        var first = request(settled());
        String other = "other-" + UUID.randomUUID();
        String payee = "payee-" + UUID.randomUUID();
        var secondTransfer = held(other, payee);
        review.approve(secondTransfer);
        var second = request(secondTransfer);
        String key = UUID.randomUUID().toString();
        var outcomes = Race.run(2, 2, i -> () -> reversals.decide(i == 0 ? first : second, "checker", key,
                Decision.APPROVE, "verified"));
        assertThat(Race.failures(outcomes)).singleElement().isInstanceOfSatisfying(DomainException.Conflict.class,
                e -> assertThat(e.code()).isEqualTo("idempotency_key_reused"));
        assertThat(Race.successes(outcomes, Receipt.class)).hasSize(1);
        assertThat(balance(sender).plus(balance(other))).isEqualTo(AMOUNT);
        assertThat(balance(recipient).plus(balance(payee))).isEqualTo(AMOUNT);
    }

    @Test
    void differentKeysAndOpposingDecisionsEachHaveOneWinner() throws Exception {
        var transfer = settled();
        var submissions = Race.run(6, 6, i -> () -> reversals.request(transfer, "maker", "unique-key-" + transfer + i,
                "duplicate"));
        assertThat(Race.failures(submissions)).hasSize(5).allMatch(DomainException.Conflict.class::isInstance);
        var id = Race.successes(submissions, Receipt.class).getFirst().id();
        var decisions = Race.run(2, 2, i -> i == 0
                ? () -> approve(id)
                : () -> reversals.decide(id, "other", id.toString(), Decision.REJECT, "not justified"));
        assertThat(Race.failures(decisions)).singleElement().isInstanceOf(DomainException.Conflict.class);
        var winner = Race.successes(decisions, Receipt.class).getFirst();
        boolean approved = winner.status().equals("COMPLETED");
        assertThat(winner.journalId() != null).isEqualTo(approved);
        assertThat(balance(sender)).isEqualTo(approved ? AMOUNT : Money.zero("KES"));
        assertThat(balance(recipient)).isEqualTo(approved ? Money.zero("KES") : AMOUNT);
    }

    @Test
    void reversalAndConcurrentSpendingCompeteForTheSameFunds() throws Exception {
        var id = request(settled());
        var spend = spending();
        var outcomes = Race.run(2, 2, i -> i == 0 ? () -> approve(id) : () -> wallets.post(spend));
        assertThat(Race.failures(outcomes)).singleElement().isInstanceOf(WalletApi.InsufficientFundsException.class);
        assertThat(balance(recipient)).isEqualTo(Money.zero("KES"));
        assertThat(balance(sender).plus(balance(spend.toOwnerId()))).isEqualTo(AMOUNT);
        boolean reversed = !Race.successes(outcomes, Receipt.class).isEmpty();
        mvc.perform(get(REVIEW, id).with(user("checker").roles("ADMIN")))
                .andExpect(jsonPath("$.status").value(reversed ? "COMPLETED" : "PENDING"));
        assertThat(balance(sender)).isEqualTo(reversed ? AMOUNT : Money.zero("KES"));
    }

    private Receipt approve(UUID id) {
        return reversals.decide(id, "checker", id.toString(), Decision.APPROVE, "verified");
    }

    private Posting spending() {
        var other = "other-" + UUID.randomUUID();
        wallets.open(other, "KES");
        return new Posting("spending:" + other, recipient, other, AMOUNT, Posting.Kind.TRANSFER);
    }

    private UUID settled() throws Exception {
        var id = held();
        review.approve(id);
        return id;
    }

    private UUID held() throws Exception {
        return held(sender, recipient);
    }

    private UUID held(String sender, String recipient) throws Exception {
        wallets.open(sender, "KES");
        wallets.open(recipient, "KES");
        wallets.deposit(sender, AMOUNT, "deposit:" + sender);
        var accepted = commands.initiate(new InitiateTransfer(sender, recipient, AMOUNT, "lunch",
                UUID.randomUUID().toString()));
        var id = accepted.transferId();
        var deadline = Instant.now().plusSeconds(10);
        while (Instant.now().isBefore(deadline)) {
            if (queries.byId(id, sender).orElseThrow().status() == TransferStatus.IN_REVIEW) {
                return id;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("Transfer did not reach review: " + id);
    }

    private Money balance(String owner) {
        return wallets.get(owner, "KES").balance();
    }

    private MockHttpServletRequestBuilder requestBody(UUID transfer) {
        return post(REQUEST, transfer).with(user("maker").roles("ADMIN"))
                .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"duplicate payment\"}");
    }

    private UUID request(UUID transfer) throws Exception {
        var response = mvc.perform(requestBody(transfer).header("Idempotency-Key", transfer))
                .andExpect(status().isOk()).andReturn().getResponse();
        return UUID.fromString(mapper.readTree(response.getContentAsByteArray()).get("id").asString());
    }

    private MockHttpServletRequestBuilder decision(UUID id, String actor, String choice) {
        return post(REVIEW + "/decision", id).with(user(actor).roles("ADMIN"))
                .header("Idempotency-Key", id).contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"" + choice + "\",\"reason\":\"evidence reviewed\"}");
    }
}
