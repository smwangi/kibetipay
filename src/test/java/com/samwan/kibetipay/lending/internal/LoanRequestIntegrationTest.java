package com.samwan.kibetipay.lending.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.samwan.kibetipay.TestcontainersConfig;
import com.samwan.kibetipay.agent.AgentApi;
import com.samwan.kibetipay.agent.AgentApi.NewAgent;
import com.samwan.kibetipay.customer.CustomerDirectory;
import com.samwan.kibetipay.lending.internal.LoanRequests.Status;
import com.samwan.kibetipay.shared.error.DomainException;
import com.samwan.kibetipay.shared.money.Money;
import com.samwan.kibetipay.wallet.WalletApi;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.Testcontainers;

/** A customer asks a chosen agent for a loan within their limit; the agent offers or declines. */
@SpringBootTest(properties = {
        "app.ai.enabled=false",
        "app.insights.enabled=false",
        "app.assistant.ingest-on-startup=false",
        "spring.docker.compose.enabled=false"
})
@ActiveProfiles("test")
@Import(TestcontainersConfig.class)
@Testcontainers(disabledWithoutDocker = true)
class LoanRequestIntegrationTest {

    @MockitoBean EmbeddingModel embeddingModel;

    @Autowired AgentApi agents;
    @Autowired WalletApi wallets;
    @Autowired CustomerDirectory customers;
    @Autowired LoanRequests requests;
    @Autowired EligibilityChecks eligibility;
    @Autowired LoanOrigination origination;
    @Autowired LoanRepository loans;
    @Autowired JdbcClient jdbc;

    private String run;
    private String agentUser;
    private UUID agentId;
    private String otherAgentUser;
    private UUID otherAgentId;
    private String borrower;

    @BeforeEach
    void setUp() {
        run = UUID.randomUUID().toString().substring(0, 8);
        agentUser = "req-agent-" + run;
        otherAgentUser = "req-other-" + run;
        borrower = "req-borrower-" + run;
        agentId = agents.registerTopAgent(new NewAgent(agentUser, "Req Agencies " + run, "Nairobi", kes(50_000_000))).id();
        otherAgentId = agents.registerTopAgent(new NewAgent(otherAgentUser, "Other " + run, "Mombasa", kes(50_000_000))).id();
        wallets.open(borrower, "KES");
        wallets.deposit(borrower, kes(20_000_00), "deposit:" + borrower);
        customers.save(borrower, "Rehema Achieng", "07" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000)));
    }

    @Test
    void customerAsksWithinTheirLimitAndTheAgentTurnsItIntoAnOffer() throws InterruptedException {
        var limits = eligibility.customerLimits(borrower);
        assertThat(limits.eligible()).isTrue();
        assertThat(limits.products()).anySatisfy(p -> {
            assertThat(p.code()).isEqualTo("SOKO-28");
            assertThat(p.max().minor()).isEqualTo(5_000_00);
        });
        assertThat(requests.agentsFor(borrower)).extracting(LoanRequests.AgentOption::id).contains(agentId, otherAgentId);

        assertThatThrownBy(() -> requests.request(borrower, agentId, "SOKO-28", kes(35_000_00)))
                .isInstanceOfSatisfying(DomainException.RuleViolation.class, e -> {
                    assertThat(e.code()).isEqualTo("above_borrowing_limit");
                    assertThat(e.getMessage()).isEqualTo("You can borrow KES 500.00 to KES 5,000.00 on Soko 4-week loan.");
                });

        var asked = requests.request(borrower, agentId, "SOKO-28", kes(5_000_00));
        assertThat(asked.status()).isEqualTo(Status.PENDING);
        assertThat(asked.agentName()).isEqualTo("Req Agencies " + run);
        assertThatThrownBy(() -> requests.request(borrower, otherAgentId, "SOKO-28", kes(1_000_00)))
                .isInstanceOfSatisfying(DomainException.Conflict.class, e -> assertThat(e.code()).isEqualTo("request_pending"));
        assertThat(awaitNotification("requested:" + asked.id())).isEqualTo(
                "Rehema Achieng asked you for a Soko 4-week loan of KES 5,000.00. Open Loan requests to make an offer or decline.");
        assertThat(eligibility.forCustomer(borrower)).as("asking counts as permission, and shows as such")
                .singleElement().satisfies(r -> assertThat(r.agentName()).isEqualTo("Req Agencies " + run));

        var seen = requests.forAgent(agentUser, true);
        assertThat(seen).singleElement().satisfies(r -> {
            assertThat(r.borrowerName()).isEqualTo("Rehema Achieng");
            assertThat(r.maxOffer().minor()).isEqualTo(5_000_00);
        });
        assertThat(requests.forAgent(otherAgentUser, true)).isEmpty();
        assertThatThrownBy(() -> requests.offer(otherAgentUser, asked.id(), null)).isInstanceOf(DomainException.NotFound.class);
        assertThatThrownBy(() -> requests.offer(agentUser, asked.id(), kes(6_000_00)))
                .isInstanceOfSatisfying(DomainException.RuleViolation.class, e -> assertThat(e.code()).isEqualTo("above_requested_amount"));

        var offered = requests.offer(agentUser, asked.id(), null);
        assertThat(offered.status()).isEqualTo(Status.OFFERED);
        var loan = loans.findById(offered.loanId()).orElseThrow();
        assertThat(loan.status()).isEqualTo(Loan.Status.OFFERED);
        assertThat(loan.principal().minor()).isEqualTo(5_000_00);
        assertThat(requests.forCustomer(borrower)).first().satisfies(r -> {
            assertThat(r.status()).isEqualTo(Status.OFFERED);
            assertThat(r.loanId()).isEqualTo(offered.loanId());
        });
        assertThatThrownBy(() -> requests.offer(agentUser, asked.id(), null))
                .isInstanceOfSatisfying(DomainException.Conflict.class, e -> assertThat(e.code()).isEqualTo("request_closed"));
    }

    @Test
    void declinedCancelledAndExpiredRequestsEndTheAgentsAccess() throws InterruptedException {
        var declined = requests.request(borrower, agentId, "SOKO-28", kes(2_000_00));
        assertThat(requests.decline(agentUser, declined.id()).status()).isEqualTo(Status.DECLINED);
        assertThat(awaitNotification("request-declined:" + declined.id())).isEqualTo(
                "Req Agencies " + run + " can't take your request for a Soko 4-week loan. You can ask another agent.");
        assertThatThrownBy(() -> origination.originate(new LoanOrigination.Originate(agentUser, borrower, "SOKO-28",
                kes(2_000_00), "after-decline-" + run)))
                .isInstanceOfSatisfying(DomainException.RuleViolation.class, e -> assertThat(e.code()).isEqualTo("eligibility_check_required"));

        var cancelled = requests.request(borrower, otherAgentId, "SOKO-28", kes(2_000_00));
        assertThat(requests.cancel(borrower, cancelled.id()).status()).isEqualTo(Status.CANCELLED);
        assertThat(requests.forAgent(otherAgentUser, true)).isEmpty();
        assertThatThrownBy(() -> requests.cancel("someone-else-" + run, cancelled.id())).isInstanceOf(DomainException.NotFound.class);

        var late = requests.request(borrower, agentId, "SOKO-28", kes(2_000_00));
        jdbc.sql("UPDATE lending_loan_request SET expires_at = now() - interval '1 minute' WHERE id = :id")
                .param("id", late.id()).update();
        assertThatThrownBy(() -> requests.offer(agentUser, late.id(), null))
                .isInstanceOfSatisfying(DomainException.Conflict.class, e -> assertThat(e.code()).isEqualTo("request_expired"));
        assertThat(requests.request(borrower, agentId, "SOKO-28", kes(2_000_00)).status())
                .as("an expired request doesn't block a new one").isEqualTo(Status.PENDING);
        assertThat(requests.forAgent(agentUser, false)).as("the agent's last 30 days")
                .extracting(LoanRequests.AgentRequest::status)
                .containsExactly(Status.PENDING, Status.EXPIRED, Status.DECLINED);

        assertThatThrownBy(() -> requests.request(agentUser, agentId, "SOKO-28", kes(1_000_00)))
                .isInstanceOfSatisfying(DomainException.RuleViolation.class, e -> assertThat(e.code()).isEqualTo("self_lending"));
    }

    @Test
    void preferredAgentIsListedFirstAndCanBeChangedOrRemoved() {
        assertThat(requests.preferredAgent(borrower)).isEmpty();
        assertThat(requests.agentsFor(borrower)).noneMatch(LoanRequests.AgentOption::preferred);

        // Remembered while asking for a loan, in the same step.
        var asked = requests.request(borrower, otherAgentId, "SOKO-28", kes(1_000_00), true);
        assertThat(requests.preferredAgent(borrower)).hasValueSatisfying(a -> assertThat(a.id()).isEqualTo(otherAgentId));
        assertThat(requests.agentsFor(borrower).getFirst()).satisfies(a -> {
            assertThat(a.id()).isEqualTo(otherAgentId);
            assertThat(a.preferred()).isTrue();
        });
        assertThat(requests.agentsFor(borrower)).filteredOn(LoanRequests.AgentOption::preferred).hasSize(1);
        requests.cancel(borrower, asked.id());

        // Not remembered unless asked; set directly; a lock it is not.
        requests.request(borrower, agentId, "SOKO-28", kes(1_000_00), false);
        assertThat(requests.preferredAgent(borrower).orElseThrow().id()).isEqualTo(otherAgentId);
        assertThat(requests.setPreferredAgent(borrower, agentId).preferred()).isTrue();
        assertThat(requests.preferredAgent(borrower).orElseThrow().id()).isEqualTo(agentId);

        // A suspended agent stops being offered, as preferred or otherwise.
        jdbc.sql("UPDATE agent SET status = 'SUSPENDED' WHERE id = :id").param("id", agentId).update();
        assertThat(requests.preferredAgent(borrower)).isEmpty();
        assertThatThrownBy(() -> requests.setPreferredAgent(borrower, agentId))
                .isInstanceOfSatisfying(DomainException.RuleViolation.class, e -> assertThat(e.code()).isEqualTo("agent_unavailable"));
        jdbc.sql("UPDATE agent SET status = 'ACTIVE' WHERE id = :id").param("id", agentId).update();

        requests.clearPreferredAgent(borrower);
        assertThat(requests.preferredAgent(borrower)).isEmpty();
        assertThatThrownBy(() -> requests.setPreferredAgent(agentUser, agentId))
                .isInstanceOfSatisfying(DomainException.RuleViolation.class, e -> assertThat(e.code()).isEqualTo("self_lending"));
    }

    private String awaitNotification(String key) throws InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(20));
        Optional<String> message = Optional.empty();
        while (Instant.now().isBefore(deadline) && message.isEmpty()) {
            message = jdbc.sql("SELECT message FROM notification_message WHERE event_key = :k")
                    .param("k", key).query(String.class).optional();
            if (message.isEmpty()) {
                Thread.sleep(100);
            }
        }
        return message.orElseThrow();
    }

    private static Money kes(long minor) {
        return Money.of(minor, "KES");
    }
}
