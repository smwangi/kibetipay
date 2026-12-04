package com.samwan.kibetipay.lending.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.samwan.kibetipay.TestcontainersConfig;
import com.samwan.kibetipay.agent.AgentApi;
import com.samwan.kibetipay.agent.AgentApi.NewAgent;
import com.samwan.kibetipay.lending.internal.EligibilityChecks.ProductLimit;
import com.samwan.kibetipay.lending.internal.EligibilityChecks.Status;
import com.samwan.kibetipay.shared.error.DomainException;
import com.samwan.kibetipay.shared.money.Money;
import com.samwan.kibetipay.wallet.WalletApi;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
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

/**
 * An agent sees a customer's borrowing limit, and can offer a loan, only after the customer allows
 * it; and can offer only up to that limit. The agent never learns why a customer can't borrow.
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
class EligibilityConsentIntegrationTest {

    @MockitoBean EmbeddingModel embeddingModel;

    @Autowired AgentApi agents;
    @Autowired WalletApi wallets;
    @Autowired EligibilityChecks checks;
    @Autowired LoanOrigination origination;
    @Autowired JdbcClient jdbc;

    private String run;
    private String agent;
    private String borrower;

    @BeforeEach
    void setUp() {
        run = UUID.randomUUID().toString().substring(0, 8);
        agent = "elig-agent-" + run;
        borrower = "elig-borrower-" + run;
        agents.registerTopAgent(new NewAgent(agent, "Elig Agencies " + run, "Nairobi", kes(50_000_000)));
        wallets.open(borrower, "KES");
        wallets.deposit(borrower, kes(20_000_00), "deposit:" + borrower);
    }

    @Test
    void customerAllowsThenAgentCanOfferOnlyUpToTheLimit() throws InterruptedException {
        assertRule(() -> offer(35_000_00, "no-consent"), "eligibility_check_required");

        var asked = checks.request(agent, borrower);
        assertThat(asked.status()).isEqualTo(Status.PENDING);
        assertThat(asked.eligibility()).isNull();
        assertThat(checks.request(agent, borrower).id()).as("asking twice sends one prompt").isEqualTo(asked.id());
        assertThat(awaitNotification(asked.id())).isEqualTo(
                "Elig Agencies " + run + " wants to see how much you can borrow. Go to Loans to allow or deny the request.");
        assertThatThrownBy(() -> checks.allow("someone-else-" + run, asked.id()))
                .isInstanceOf(DomainException.NotFound.class);

        var allowed = checks.allow(borrower, asked.id());
        assertThat(allowed.status()).isEqualTo(Status.APPROVED);
        assertThat(allowed.eligibility().eligible()).isTrue();
        assertThat(max(allowed.eligibility().products(), "SOKO-28")).isEqualTo(5_000_00);
        assertThat(checks.allow(borrower, asked.id()).status()).as("replay").isEqualTo(Status.APPROVED);

        var seen = checks.forAgent(agent, asked.id());
        assertThat(seen.eligibility().eligible()).isTrue();
        assertThat(max(seen.eligibility().products(), "SOKO-28")).isEqualTo(5_000_00);

        // The case that used to be declined only after the customer accepted.
        assertThatThrownBy(() -> offer(35_000_00, "too-much"))
                .isInstanceOfSatisfying(DomainException.RuleViolation.class, e -> {
                    assertThat(e.code()).isEqualTo("above_borrowing_limit");
                    assertThat(e.getMessage()).isEqualTo("This customer can borrow up to KES 5,000.00 on Soko 4-week loan.");
                });
        assertThat(offer(5_000_00, "within").loanId()).isNotNull();

        // Now the customer has an open offer: the agent is told only "not eligible", the customer why.
        var after = checks.forAgent(agent, asked.id()).eligibility();
        assertThat(after.eligible()).isFalse();
        assertThat(after.reason()).isEqualTo("customer_not_eligible");
        assertThat(after.message()).isEqualTo("This customer can't take a new loan right now.");
        assertThat(checks.forCustomer(borrower)).singleElement()
                .satisfies(r -> assertThat(r.eligibility().message()).contains("open loan or offer"));
    }

    @Test
    void deniedExpiredAndWithdrawnRequestsShowNoLimit() {
        var denied = checks.request(agent, borrower);
        assertThat(checks.deny(borrower, denied.id()).status()).isEqualTo(Status.DENIED);
        assertThat(checks.forAgent(agent, denied.id()).eligibility()).isNull();
        assertRule(() -> offer(1_000_00, "after-deny"), "eligibility_check_required");
        assertThatThrownBy(() -> checks.allow(borrower, denied.id()))
                .isInstanceOfSatisfying(DomainException.Conflict.class, e -> assertThat(e.code()).isEqualTo("check_already_answered"));

        var late = checks.request(agent, borrower);
        assertThat(late.id()).isNotEqualTo(denied.id());
        jdbc.sql("UPDATE lending_eligibility_check SET respond_by = now() - interval '1 minute' WHERE id = :id")
                .param("id", late.id()).update();
        assertThat(checks.forAgent(agent, late.id()).status()).isEqualTo(Status.EXPIRED);
        assertThatThrownBy(() -> checks.allow(borrower, late.id()))
                .isInstanceOfSatisfying(DomainException.Conflict.class, e -> assertThat(e.code()).isEqualTo("check_expired"));
        assertThat(checks.forCustomer(borrower)).isEmpty();

        var retry = checks.request(agent, borrower);
        assertThat(retry.id()).isNotEqualTo(late.id());
        checks.allow(borrower, retry.id());
        checks.deny(borrower, retry.id());   // withdraw
        assertThat(checks.forAgent(agent, retry.id()).status()).isEqualTo(Status.EXPIRED);
        assertThat(checks.forAgent(agent, retry.id()).eligibility()).isNull();
        assertRule(() -> offer(1_000_00, "after-withdraw"), "eligibility_check_required");
    }

    @Test
    void agentWithNoLendingLimitLeftIsToldSoAndOnlyCheckerSeesTheCheck() {
        String small = "elig-small-" + run;
        agents.registerSubAgent(agent, new NewAgent(small, "Small " + run, "Kisumu", kes(400_00)));   // below every product minimum
        var check = checks.request(small, borrower);
        checks.allow(borrower, check.id());

        var eligibility = checks.forAgent(small, check.id()).eligibility();
        assertThat(eligibility.eligible()).isFalse();
        assertThat(eligibility.reason()).isEqualTo("agent_limit_reached");
        assertThat(checks.forCustomer(borrower)).singleElement()
                .satisfies(r -> assertThat(r.eligibility().eligible()).as("the agent's limit isn't the customer's").isTrue());
        assertThatThrownBy(() -> checks.forAgent(agent, check.id())).isInstanceOf(DomainException.NotFound.class);
        assertThatThrownBy(() -> checks.request(borrower, borrower)).isInstanceOf(AgentApi.NotAnAgentException.class);
        assertThatThrownBy(() -> checks.request(agent, "no-wallet-" + run)).isInstanceOf(WalletApi.WalletNotFoundException.class);
    }

    private LoanOrigination.Accepted offer(long minor, String key) {
        return origination.originate(new LoanOrigination.Originate(agent, borrower, "SOKO-28", kes(minor), key + "-" + run));
    }

    private static void assertRule(Runnable action, String code) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(DomainException.RuleViolation.class,
                e -> assertThat(e.code()).isEqualTo(code));
    }

    private static long max(java.util.List<ProductLimit> limits, String code) {
        return limits.stream().filter(p -> p.code().equals(code)).findFirst().orElseThrow().max().minor();
    }

    private String awaitNotification(UUID checkId) throws InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(20));
        Optional<String> message = Optional.empty();
        while (Instant.now().isBefore(deadline) && message.isEmpty()) {
            message = jdbc.sql("SELECT message FROM notification_message WHERE event_key = :k")
                    .param("k", "eligibility:" + checkId).query(String.class).optional();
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
