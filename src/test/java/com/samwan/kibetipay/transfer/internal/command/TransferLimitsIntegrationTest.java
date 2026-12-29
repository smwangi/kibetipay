package com.samwan.kibetipay.transfer.internal.command;

import static com.samwan.kibetipay.shared.time.TimeConfig.BUSINESS_ZONE;
import static com.samwan.kibetipay.transfer.TransferEvents.TransferRejected.DAILY_LIMIT;
import static com.samwan.kibetipay.transfer.TransferEvents.TransferRejected.MONTHLY_LIMIT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.samwan.kibetipay.TestcontainersConfig;
import com.samwan.kibetipay.shared.error.DomainException;
import com.samwan.kibetipay.shared.money.Money;
import com.samwan.kibetipay.support.Race;
import com.samwan.kibetipay.transfer.internal.command.TransferCommandHandler.InitiateTransfer;
import com.samwan.kibetipay.wallet.WalletApi;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@Tag("financial")
@SpringBootTest(properties = {
        "app.ai.enabled=false", "app.insights.enabled=false", "app.assistant.ingest-on-startup=false",
        "spring.docker.compose.enabled=false", "app.risk.approve-below=0", "app.risk.velocity-max-transfers=1000",
        "app.transfer.daily-limit-minor=10000", "app.transfer.monthly-limit-minor=15000"
})
@ActiveProfiles("test")
@Import(TestcontainersConfig.class)
class TransferLimitsIntegrationTest {
    private static final Instant BEFORE_MIDNIGHT = Instant.parse("2026-01-30T20:59:59.999999999Z");

    @TestConfiguration
    static class TestTime {
        @Bean
        @Primary
        Clock settlementClock() {
            return Clock.fixed(BEFORE_MIDNIGHT, BUSINESS_ZONE);
        }
    }

    @MockitoBean EmbeddingModel embeddingModel;
    @Autowired TransferCommandHandler commands;
    @Autowired TransferReviewHandler review;
    @Autowired ReversalHandler reversals;
    @Autowired WalletApi wallets;
    @Autowired JdbcClient jdbc;

    private final String sender = "s-" + UUID.randomUUID();
    private final String recipient = "r-" + UUID.randomUUID();

    @BeforeEach
    void fund() {
        wallets.open(sender, "KES");
        wallets.open(recipient, "KES");
        wallets.deposit(sender, Money.of(500_00, "KES"), "deposit:" + sender);
    }

    @AfterEach
    void reconcile() {
        for (String owner : List.of(sender, recipient)) {
            long sum = jdbc.sql("""
                    SELECT coalesce(sum(CASE e.direction WHEN 'CREDIT' THEN e.amount_minor ELSE -e.amount_minor END), 0)
                    FROM wallet_ledger_entry e JOIN wallet_account w ON w.id = e.wallet_id
                    WHERE w.owner_id = ? AND w.currency = 'KES'
                    """).param(owner).query(Long.class).single();
            assertThat(wallets.get(owner, "KES").balance()).isEqualTo(Money.of(sum, "KES"));
        }
        assertThat(wallets.get(sender, "KES").balance().minor() + wallets.get(recipient, "KES").balance().minor())
                .isEqualTo(500_00);
    }

    private InitiateTransfer payment(long minor) {
        return new InitiateTransfer(sender, recipient, Money.of(minor, "KES"), "test", UUID.randomUUID().toString());
    }

    private UUID pending(InitiateTransfer request) {
        UUID id = commands.initiate(request).transferId();
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(jdbc.sql("SELECT status FROM transfer WHERE id = ?")
                        .param(id).query(String.class).single()).isEqualTo("IN_REVIEW"));
        return id;
    }

    @Test
    void concurrentApprovalsCannotOverspendCapacity() throws Exception {
        var ids = List.of(pending(payment(70_00)), pending(payment(70_00)));
        var outcomes = Race.run(2, 2, i -> () -> {
            review.approve(ids.get(i));
            return ids.get(i);
        });
        assertThat(Race.failures(outcomes)).isEmpty();
        assertThat(jdbc.sql("SELECT status FROM transfer WHERE initiator_id = ?")
                .param(sender).query(String.class).list()).containsExactlyInAnyOrder("COMPLETED", "REJECTED");
        assertThat(jdbc.sql("""
                SELECT failure_reason FROM transfer WHERE initiator_id = ? AND status = 'REJECTED' AND journal_id IS NULL
                """).param(sender).query(String.class).single()).isEqualTo(DAILY_LIMIT);
        assertThat(wallets.get(recipient, "KES").balance().minor()).isEqualTo(70_00);
    }

    @Test
    void replayAndReversalPreserveGrossUsage() throws Exception {
        var original = payment(100_00);
        var id = pending(original);
        review.approve(id);
        assertThat(commands.initiate(original).transferId()).isEqualTo(id);
        assertThat(commands.initiate(original).replayed()).isTrue();
        var reversal = reversals.request(id, "maker", UUID.randomUUID().toString(), "wrong recipient");
        reversals.decide(reversal.id(), "checker", UUID.randomUUID().toString(),
                ReversalHandler.Decision.APPROVE, "verified return");
        assertThat(wallets.get(sender, "KES").balance().minor()).isEqualTo(500_00);
        assertThatThrownBy(() -> commands.initiate(payment(100)))
                .isInstanceOfSatisfying(DomainException.RuleViolation.class, e -> assertThat(e.code()).isEqualTo(DAILY_LIMIT));
        assertThatThrownBy(() -> commands.initiate(payment(501_00)))
                .isInstanceOfSatisfying(DomainException.class, e -> assertThat(e.code()).isEqualTo("insufficient_funds"));
    }

    @Test
    void independentCapsUseNairobiCalendarAndCurrency() {
        review.approve(pending(payment(100_00)));
        var nextDay = BEFORE_MIDNIGHT.plusNanos(1);
        var nextMonth = nextDay.plus(Duration.ofDays(1));
        var extra = Money.of(1_00, "KES");
        assertThat(limits(100_00L, null, BEFORE_MIDNIGHT).checkRequest(sender, recipient, extra)).contains(DAILY_LIMIT);
        assertThat(limits(100_00L, null, nextDay).checkRequest(sender, recipient, extra)).isEmpty();
        var monthly = limits(null, 150_00L, nextDay);
        assertThat(monthly.checkRequest(sender, recipient, Money.of(50_00, "KES"))).isEmpty();
        assertThat(monthly.checkRequest(sender, recipient, Money.of(50_01, "KES"))).contains(MONTHLY_LIMIT);
        assertThat(monthly.checkRequest(sender, recipient, Money.of(50_01, "USD"))).isEmpty();
        assertThat(monthly.checkRequest(sender, "system:float", Money.of(50_01, "KES"))).isEmpty();
        assertThat(limits(null, 100_00L, nextMonth).checkRequest(sender, recipient, extra)).isEmpty();
        assertThat(limits(null, null, BEFORE_MIDNIGHT).checkRequest(sender, recipient, extra)).isEmpty();
    }

    private TransferLimits limits(Long daily, Long monthly, Instant at) {
        return new TransferLimits(jdbc, new TransferProperties(10000000, daily, monthly), Clock.fixed(at, BUSINESS_ZONE));
    }
}
