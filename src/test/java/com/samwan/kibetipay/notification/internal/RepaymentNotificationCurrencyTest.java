package com.samwan.kibetipay.notification.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.samwan.kibetipay.TestcontainersConfig;
import com.samwan.kibetipay.lending.LendingEvents.RepaymentReceived;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Spec 001: the repayment message uses the event's currency, not the platform default. The listener
 * is called directly because the ledger only accepts the platform currency, so a real repayment
 * cannot produce a different one.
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
class RepaymentNotificationCurrencyTest {

    @MockitoBean EmbeddingModel embeddingModel;

    @Autowired LendingNotifications notifications;
    @Autowired JdbcClient jdbc;
    @Value("${app.ledger.default-currency}") String platformCurrency;

    @Test
    void repaymentMessageUsesTheEventsCurrency() throws InterruptedException {
        String other = "KES".equals(platformCurrency) ? "USD" : "KES";
        UUID repaymentId = UUID.randomUUID();

        // @ApplicationModuleListener is @Async, so the call returns before the row is written.
        notifications.repayment(new RepaymentReceived(UUID.randomUUID(), repaymentId, "currency-" + repaymentId,
                "WALLET", 850_00, other, Instant.now()));

        String message = awaitMessage("repayment:" + repaymentId, Duration.ofSeconds(10));
        assertThat(message).contains(other + " 850.00").doesNotContain(platformCurrency);
    }

    private String awaitMessage(String eventKey, Duration timeout) throws InterruptedException {
        Instant deadline = Instant.now().plus(timeout);
        while (Instant.now().isBefore(deadline)) {
            Optional<String> message = jdbc.sql("SELECT message FROM notification_message WHERE event_key = :key")
                    .param("key", eventKey).query(String.class).optional();
            if (message.isPresent()) {
                return message.get();
            }
            Thread.sleep(50);
        }
        throw new AssertionError("No notification for " + eventKey + " within " + timeout);
    }
}
