package com.samwan.kibetipay.lending.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.samwan.kibetipay.TestcontainersConfig;
import com.samwan.kibetipay.agent.AgentApi;
import com.samwan.kibetipay.agent.AgentApi.NewAgent;
import com.samwan.kibetipay.lending.internal.AgentPortalQueries.AgentPerformance;
import com.samwan.kibetipay.lending.internal.AgentPortalQueries.BookFilter;
import com.samwan.kibetipay.lending.internal.AgentPortalQueries.BookLoan;
import com.samwan.kibetipay.shared.error.DomainException;
import com.samwan.kibetipay.shared.money.Money;
import com.samwan.kibetipay.wallet.WalletApi;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * A top agent with one sub-agent, one active loan each. The top agent sees both, per agent; the
 * sub-agent sees only its own; commission from the sub-agent's repayment shows against it.
 */
@SpringBootTest(properties = {
        "app.ai.enabled=false",
        "app.insights.enabled=false",
        "app.assistant.ingest-on-startup=false",
        "spring.docker.compose.enabled=false"
})
@ActiveProfiles("test")
@Import(TestcontainersConfig.class)
@Testcontainers(disabledWithoutDocker = true)
class AgentPortalIntegrationTest {

    @MockitoBean EmbeddingModel embeddingModel;

    @Autowired AgentApi agents;
    @Autowired WalletApi wallets;
    @Autowired PoolFundingService pool;
    @Autowired LoanOrigination origination;
    @Autowired EligibilityChecks eligibility;
    @Autowired LoanOfferService offers;
    @Autowired LoanRepository loans;
    @Autowired RepaymentService repayments;
    @Autowired AgentPortalQueries portal;
    @Autowired JdbcClient jdbc;

    @Test
    void topAgentSeesNetworkPerAgentAndSubAgentSeesOnlyItsOwn() throws InterruptedException {
        String run = UUID.randomUUID().toString().substring(0, 8);
        String top = "portal-top-" + run;
        String sub = "portal-sub-" + run;
        var topAgent = agents.registerTopAgent(new NewAgent(top, "Top " + run, "Nairobi", kes(50_000_000)));
        var subAgent = agents.registerSubAgent(top, new NewAgent(sub, "Sub " + run, "Kisumu", kes(10_000_000)));
        pool.fund(kes(1_000_000_00), "portal-" + run);

        UUID topLoan = activeLoan(top, "portal-b1-" + run, run + "-1");
        UUID subLoan = activeLoan(sub, "portal-b2-" + run, run + "-2");
        // The sub-agent's borrower repays part: commission flows to the sub-agent and up to the top agent.
        repayments.repay(subLoan, "portal-b2-" + run, RepaymentService.Channel.WALLET, kes(1_000_00), "portal-rep-" + run);
        // Make the top agent's loan overdue by 40 days (past PAR30).
        jdbc.sql("UPDATE lending_installment SET status = 'OVERDUE', due_date = current_date - 40 WHERE loan_id = :id AND seq = 1")
                .param("id", topLoan).update();

        // Top agent: two rows, itself first, each with its own book.
        var network = portal.network(top, 30);
        assertThat(network).extracting(r -> r.agent().id()).containsExactly(topAgent.id(), subAgent.id());
        AgentPerformance mine = network.get(0);
        AgentPerformance theirs = network.get(1);
        assertThat(mine.agent().you()).isTrue();
        assertThat(mine.activeLoans()).isEqualTo(1);
        assertThat(mine.overdueLoans()).isEqualTo(1);
        assertThat(mine.par30Principal().minor()).isPositive();
        assertThat(theirs.activeLoans()).isEqualTo(1);
        assertThat(theirs.overdueLoans()).isZero();
        assertThat(theirs.collectedInPeriod()).isEqualTo(kes(1_000_00));
        assertThat(theirs.yourCommissionInPeriod().minor()).as("upline commission from the sub-agent's loan").isPositive();
        assertThat(theirs.disbursedInPeriod()).isEqualTo(1);

        var overview = portal.overview(top, 30);
        assertThat(overview.subAgents()).isEqualTo(1);
        assertThat(overview.activeLoans()).isEqualTo(2);
        assertThat(overview.overdueLoans()).isEqualTo(1);
        assertThat(overview.collectedInPeriod()).isEqualTo(kes(1_000_00));
        assertThat(overview.daily()).hasSize(30);
        assertThat(overview.daily().getLast().collected()).isEqualTo(kes(1_000_00));
        assertThat(overview.commissionInPeriod()).isEqualTo(theirs.yourCommissionInPeriod());

        // Loan book: both loans for the top agent; the overdue filter finds only its own; paging walks both.
        assertThat(portal.book(top, BookFilter.ALL, null, null, 25).items()).extracting(BookLoan::id)
                .containsExactlyInAnyOrder(topLoan, subLoan);
        assertThat(portal.book(top, BookFilter.OVERDUE, null, null, 25).items()).singleElement().satisfies(l -> {
            assertThat(l.id()).isEqualTo(topLoan);
            assertThat(l.overdue()).isTrue();
            assertThat(l.daysPastDue()).isGreaterThanOrEqualTo(40);
        });
        var first = portal.book(top, BookFilter.ALL, null, null, 1);
        var second = portal.book(top, BookFilter.ALL, null, first.nextCursor(), 1);
        assertThat(first.items().getFirst().id()).isNotEqualTo(second.items().getFirst().id());
        assertThat(portal.book(top, BookFilter.ALL, subAgent.id(), null, 25).items()).extracting(BookLoan::id)
                .containsExactly(subLoan);

        // Sub-agent: only itself, only its own loan, and its upline is out of reach.
        assertThat(portal.network(sub, 30)).singleElement().satisfies(r -> assertThat(r.agent().you()).isTrue());
        assertThat(portal.book(sub, BookFilter.ALL, null, null, 25).items()).extracting(BookLoan::id)
                .containsExactly(subLoan);
        assertThatThrownBy(() -> portal.book(sub, BookFilter.ALL, topAgent.id(), null, 25))
                .isInstanceOf(DomainException.NotFound.class);
        assertThatThrownBy(() -> portal.overview("portal-nobody-" + run, 30))
                .isInstanceOf(AgentApi.NotAnAgentException.class);
    }

    private UUID activeLoan(String agentUser, String borrower, String key) throws InterruptedException {
        wallets.open(borrower, "KES");
        wallets.deposit(borrower, kes(20_000_00), "deposit:" + borrower);
        Consent.grant(eligibility, agentUser, borrower);
        UUID id = origination.originate(new LoanOrigination.Originate(agentUser, borrower, "SOKO-28", kes(3_000_00),
                "loan-" + key)).loanId();
        offers.respond(id, borrower, true);
        Instant deadline = Instant.now().plus(Duration.ofSeconds(20));
        while (Instant.now().isBefore(deadline) && loans.findById(id).orElseThrow().status() != Loan.Status.ACTIVE) {
            Thread.sleep(100);
        }
        assertThat(loans.findById(id).orElseThrow().status()).isEqualTo(Loan.Status.ACTIVE);
        return id;
    }

    private static Money kes(long minor) {
        return Money.of(minor, "KES");
    }
}
