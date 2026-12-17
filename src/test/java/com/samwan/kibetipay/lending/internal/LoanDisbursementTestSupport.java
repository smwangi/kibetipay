package com.samwan.kibetipay.lending.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.is;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.samwan.kibetipay.TestcontainersConfig;
import com.samwan.kibetipay.agent.AgentApi;
import com.samwan.kibetipay.agent.AgentApi.AgentView;
import com.samwan.kibetipay.agent.AgentApi.NewAgent;
import com.samwan.kibetipay.shared.money.Money;
import com.samwan.kibetipay.shared.paging.Page;
import com.samwan.kibetipay.wallet.WalletApi;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

@Tag("financial")
@SpringBootTest(properties = {
        "app.ai.enabled=false",
        "app.insights.enabled=false",
        "app.assistant.ingest-on-startup=false",
        "spring.docker.compose.enabled=false"
})
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Import(TestcontainersConfig.class)
abstract class LoanDisbursementTestSupport {

    static final Money PRINCIPAL = Money.of(3_000_00, "KES");

    @MockitoBean EmbeddingModel embeddingModel;
    @Autowired AgentApi agents;
    @Autowired WalletApi wallets;
    @Autowired PoolFundingService pool;
    @Autowired LoanRepository loans;
    @Autowired ProductCatalog products;
    @Autowired LoanDecisionSaga saga;
    @Autowired LendingAdminController admin;
    @Autowired BorrowingLimits limits;
    @Autowired RepaymentService repayments;
    @Autowired TransactionTemplate tx;
    @Autowired JdbcClient jdbc;
    @Autowired MockMvc mvc;

    AgentView registerAgent(Money limit) {
        return agents.registerTopAgent(new NewAgent("agent-" + UUID.randomUUID(), "Agent", "Nairobi", limit));
    }

    // Start at the decision boundary without publishing an asynchronous LoanApplied event.
    Loan accepted(AgentView owner, boolean review) {
        String borrower = "borrower-" + UUID.randomUUID();
        wallets.open(borrower, "KES");
        var loan = Loan.apply(borrower, owner.id(), owner.userId(), products.require("SOKO-28"), PRINCIPAL, borrower);
        loan.borrowerRespond(true, Instant.now());
        if (review) {
            loan.holdForReview();
        }
        return loans.saveAndFlush(loan);
    }

    Money balance(String owner) {
        return wallets.get(owner, "KES").balance();
    }

    Money fundRepayment(Loan loan) {
        long outstanding = tx.execute(s -> loans.findById(loan.id()).orElseThrow().outstanding());
        var total = Money.of(outstanding, "KES");
        wallets.deposit(loan.borrowerId(), total.minus(PRINCIPAL), "fees:" + loan.id());
        return total;
    }

    Loan.Status checkedOutcome(Loan loan, String expectedDecline) {
        record Decision(Loan.Status status, String reason, UUID journalId) {}
        var decision = jdbc.sql("SELECT status, decision_reasons, disbursement_journal_id FROM lending_loan WHERE id = :id")
                .param("id", loan.id())
                .query((rs, i) -> new Decision(Loan.Status.valueOf(rs.getString("status")),
                        rs.getString("decision_reasons"), rs.getObject("disbursement_journal_id", UUID.class)))
                .single();
        var entries = wallets.statement(loan.borrowerId(), "KES", new Page.Query(null, null, null, 5)).items();
        if (decision.status() == Loan.Status.ACTIVE) {
            assertThat(balance(loan.borrowerId())).isEqualTo(PRINCIPAL);
            assertThat(entries).singleElement().satisfies(entry -> {
                assertThat(entry.journalId()).isEqualTo(decision.journalId());
                assertThat(entry.reference()).isEqualTo("loan:disburse:" + loan.id());
                assertThat(entry.direction()).isEqualTo(WalletApi.Leg.Side.CREDIT);
                assertThat(entry.amount()).isEqualTo(PRINCIPAL);
                assertThat(entry.balanceAfter()).isEqualTo(PRINCIPAL);
            });
        } else {
            assertThat(decision.status()).as("loan %s", loan.id()).isEqualTo(Loan.Status.DECLINED);
            assertThat(decision.reason()).isEqualTo(expectedDecline);
            assertThat(decision.journalId()).isNull();
            assertThat(entries).isEmpty();
            assertThat(balance(loan.borrowerId())).isEqualTo(Money.zero("KES"));
        }
        return decision.status();
    }

    @AfterEach
    void assertLedgerClean() throws Exception {
        mvc.perform(post("/api/admin/ledger/reconciliation").with(user("reviewer").roles("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.samples").isEmpty())
                .andExpect(jsonPath("$.mismatches.*").isNotEmpty())
                .andExpect(jsonPath("$.mismatches.*").value(everyItem(is(0))));
    }
}
