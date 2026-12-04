package com.samwan.kibetipay.lending.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.samwan.kibetipay.TestcontainersConfig;
import com.samwan.kibetipay.agent.AgentApi;
import com.samwan.kibetipay.agent.AgentApi.NewAgent;
import com.samwan.kibetipay.shared.money.Money;
import com.samwan.kibetipay.wallet.WalletApi;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.Testcontainers;

/** A loan from offer to fully repaid: every inbox message names the product and amount, never the loan id. */
@SpringBootTest(properties = {
        "app.ai.enabled=false",
        "app.insights.enabled=false",
        "app.assistant.ingest-on-startup=false",
        "spring.docker.compose.enabled=false"
})
@ActiveProfiles("test")
@Import(TestcontainersConfig.class)
@Testcontainers(disabledWithoutDocker = true)
class LoanNotificationsIntegrationTest {

    @MockitoBean EmbeddingModel embeddingModel;

    @Autowired AgentApi agents;
    @Autowired WalletApi wallets;
    @Autowired PoolFundingService pool;
    @Autowired LoanOrigination origination;
    @Autowired EligibilityChecks eligibility;
    @Autowired LoanOfferService offers;
    @Autowired LoanRepository loans;
    @Autowired RepaymentService repayments;
    @Autowired JdbcClient jdbc;

    @Test
    void loanLifecycleMessagesUseProductAndAmount() throws InterruptedException {
        String run = UUID.randomUUID().toString().substring(0, 8);
        String upline = "note-top-" + run;
        String agent = "note-agent-" + run;
        String borrower = "note-borrower-" + run;
        agents.registerTopAgent(new NewAgent(upline, "Top " + run, "Nairobi", kes(50_000_000)));
        agents.registerSubAgent(upline, new NewAgent(agent, "Agent " + run, "Kisumu", kes(10_000_000)));
        wallets.open(borrower, "KES");
        wallets.deposit(borrower, kes(20_000_00), "deposit:" + borrower);
        pool.fund(kes(1_000_000_00), "note-" + run);

        Consent.grant(eligibility, agent, borrower);

        UUID loanId = origination.originate(new LoanOrigination.Originate(agent, borrower, "SOKO-28", kes(3_000_00),
                "loan-" + run)).loanId();
        offers.respond(loanId, borrower, true);
        awaitLoan(loanId, Loan.Status.ACTIVE);
        long outstanding = jdbc.sql("""
                        SELECT coalesce(sum(principal_due + interest_due + fee_due + penalty_due
                               - principal_paid - interest_paid - fee_paid - penalty_paid), 0)
                        FROM lending_installment WHERE loan_id = :id
                        """).param("id", loanId).query(Long.class).single();
        repayments.repay(loanId, borrower, RepaymentService.Channel.WALLET, kes(outstanding), "rep-" + run);

        Map<String, String> byKind = awaitMessages(borrower,
                List.of("LOAN_OFFERED", "LOAN_DISBURSED", "REPAYMENT_RECEIVED", "LOAN_REPAID"));
        assertThat(byKind.get("LOAN_OFFERED")).contains("Soko 4-week loan of KES 3,000.00");
        assertThat(byKind.get("LOAN_DISBURSED")).isEqualTo("Your Soko 4-week loan of KES 3,000.00 has been paid into your wallet.");
        assertThat(byKind.get("REPAYMENT_RECEIVED")).startsWith("We received your repayment of KES ")
                .endsWith(" for your Soko 4-week loan.");
        assertThat(byKind.get("LOAN_REPAID")).isEqualTo("Your Soko 4-week loan is fully repaid. Thank you!");
        assertThat(byKind.values()).noneMatch(m -> m.contains(loanId.toString()));
    }

    private Map<String, String> awaitMessages(String borrower, List<String> kinds) throws InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(20));
        Map<String, String> byKind = Map.of();
        while (Instant.now().isBefore(deadline)) {
            byKind = jdbc.sql("SELECT kind, message FROM notification_message WHERE recipient_id = :r")
                    .param("r", borrower)
                    .query((rs, i) -> Map.entry(rs.getString("kind"), rs.getString("message"))).list().stream()
                    .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue, (a, b) -> a));
            if (byKind.keySet().containsAll(kinds)) {
                return byKind;
            }
            Thread.sleep(200);
        }
        assertThat(byKind).as("notifications for " + borrower).containsKeys(kinds.toArray(String[]::new));
        return byKind;
    }

    private void awaitLoan(UUID id, Loan.Status expected) throws InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(20));
        while (Instant.now().isBefore(deadline)) {
            if (loans.findById(id).map(Loan::status).orElse(null) == expected) {
                return;
            }
            Thread.sleep(100);
        }
        assertThat(loans.findById(id).map(Loan::status).orElse(null)).isEqualTo(expected);
    }

    private static Money kes(long minor) {
        return Money.of(minor, "KES");
    }
}
