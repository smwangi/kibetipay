package com.samwan.kibetipay.shared.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.samwan.kibetipay.TestcontainersConfig;
import com.samwan.kibetipay.support.Race;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(properties = {
        "app.ai.enabled=false", "app.insights.enabled=false", "app.assistant.ingest-on-startup=false",
        "spring.docker.compose.enabled=false", "app.outbox.recovery-cron=-", "app.outbox.retention-cron=-",
        "spring.modulith.events.staleness.check-interval=1s"
})
@ActiveProfiles("test")
@Import({TestcontainersConfig.class, OutboxRecoveryIntegrationTest.Listener.class})
@AutoConfigureMockMvc
class OutboxRecoveryIntegrationTest {

    private static final String FAILED = "/api/admin/outbox/failed";
    private static final String REPLAY = FAILED + "/{id}/replay";

    @MockitoBean EmbeddingModel embeddingModel;
    @Autowired ApplicationEventPublisher publisher;
    @Autowired TransactionTemplate transactions;
    @Autowired JdbcClient jdbc;
    @Autowired OutboxRecovery recovery;
    @Autowired OutboxMetrics metrics;
    @Autowired MeterRegistry meters;
    @Autowired MockMvc mvc;

    record Sample(String secret) {}

    @TestConfiguration(proxyBeanMethods = false)
    static class Listener {
        static final AtomicInteger calls = new AtomicInteger();
        static final AtomicInteger otherCalls = new AtomicInteger();

        @ApplicationModuleListener(id = "outbox-test")
        void on(Sample sample) {
            if (calls.incrementAndGet() == 1 && sample.secret().equals("fail-once")) {
                throw new IllegalStateException("Injected failure");
            }
        }

        @ApplicationModuleListener(id = "outbox-other")
        void other(Sample sample) {
            otherCalls.incrementAndGet();
        }
    }

    @AfterEach
    void cleanUp() {
        jdbc.sql("DELETE FROM event_publication WHERE listener_id IN ('outbox-test', 'outbox-other')").update();
        Listener.calls.set(0);
        Listener.otherCalls.set(0);
    }

    @Test
    void retriesFailedTransactionalListenerWithoutRestartAndSkipsCompleted() throws Exception {
        transactions.executeWithoutResult(tx -> publisher.publishEvent(new Sample("fail-once")));
        await().untilAsserted(() -> assertThat(failedCount()).isOne());
        await().untilAsserted(() -> assertThat(Listener.otherCalls).hasValue(1));
        UUID id = jdbc.sql("SELECT id FROM event_publication WHERE listener_id = 'outbox-test'")
                .query(UUID.class).single();
        recovery.recover();
        assertThat(attempts(id)).isOne();
        jdbc.sql("""
                UPDATE event_publication SET publication_date = now() - interval '2 minutes',
                       last_resubmission_date = now() - interval '2 minutes' WHERE id = ?
                """).param(id).update();
        Race.run(4, 4, i -> () -> {
            recovery.recover();
            return true;
        }).forEach(result -> assertThat(result).isEqualTo(true));
        assertCompleted(id, 2);
        recovery.recover();
        assertThat(Listener.calls).hasValue(2);
        assertThat(Listener.otherCalls).hasValue(1);
        mvc.perform(post(REPLAY, id).with(user("ops").roles("ADMIN"))).andExpect(status().isNotFound());
    }

    @Test
    void exhaustedAndDelayedPagesDoNotStarveLaterWorkOrDefeatTheDispatchLimit() {
        for (int i = 0; i < 100; i++) {
            seed("FAILED", 5, 90);
        }
        for (int i = 0; i < 50; i++) {
            seed("FAILED", 4, 30);
        }
        jdbc.sql("""
                UPDATE event_publication SET last_resubmission_date = now()
                WHERE listener_id = 'outbox-test' AND completion_attempts = 4
                """).update();
        for (int i = 0; i < 51; i++) {
            seed("FAILED", 1, 10);
        }

        recovery.recover();
        await().untilAsserted(() -> assertThat(jdbc.sql("""
                SELECT count(*) FROM event_publication WHERE listener_id = 'outbox-test' AND status = 'COMPLETED'
                """).query(Integer.class).single()).isEqualTo(50));
        assertThat(failedCount()).isEqualTo(151);
        recovery.recover();
        await().untilAsserted(() -> assertThat(Listener.calls).hasValue(51));
        assertThat(failedCount()).isEqualTo(150);
    }

    @Test
    void unreadablePayloadConsumesOneAttemptWithoutBlockingLaterWork() {
        var broken = seed("FAILED", 1, 30);
        jdbc.sql("UPDATE event_publication SET serialized_event = '{' WHERE id = ?").param(broken).update();
        var valid = seed("FAILED", 1, 10);

        recovery.recover();

        assertThat(attempts(broken)).isEqualTo(2);
        assertThat(failedCount()).isOne();
        assertCompleted(valid, 2);
        recovery.recover();
        assertThat(attempts(broken)).isEqualTo(2);
        assertThat(Listener.calls).hasValue(1);
    }

    @Test
    void recoversOnlyStaleWorkAndRespectsBackoffFromLastAttemptAndBudget() {
        var stalePublished = seed("PUBLISHED", 1, 16);
        var staleProcessing = seed("PROCESSING", 1, 16);
        var staleClaim = seed("RESUBMITTED", 2, 16);
        var active = seed("PROCESSING", 2, 1);
        var delayed = seed("FAILED", 4, 30);
        jdbc.sql("UPDATE event_publication SET last_resubmission_date = now() - interval '7 minutes' WHERE id = ?")
                .param(delayed).update();
        var exhausted = seed("FAILED", 5, 60);
        var due = seed("FAILED", 4, 9);

        await().untilAsserted(() -> assertThat(failedCount()).isEqualTo(6));
        recovery.recover();
        assertCompleted(stalePublished, 2);
        assertCompleted(staleProcessing, 2);
        assertCompleted(staleClaim, 3);
        assertCompleted(due, 5);
        assertThat(attempts(active)).isEqualTo(2);
        assertThat(attempts(delayed)).isEqualTo(4);
        assertThat(attempts(exhausted)).isEqualTo(5);
        assertThat(failedCount()).isEqualTo(2);
    }

    @Test
    void adminReviewsOnlyMetadataAndCanReplayJustOneExhaustedPublication() throws Exception {
        var other = seed("FAILED", 5, 60);
        var target = seed("FAILED", 5, 30);
        var active = seed("PROCESSING", 1, 1);
        mvc.perform(get(FAILED)).andExpect(status().isUnauthorized());
        mvc.perform(get(FAILED).with(user("customer"))).andExpect(status().isForbidden());
        mvc.perform(post(REPLAY, target).with(user("customer"))).andExpect(status().isForbidden());
        mvc.perform(post(REPLAY, active).with(user("ops").roles("ADMIN"))).andExpect(status().isNotFound());
        var response = mvc.perform(get(FAILED).param("limit", "1").with(user("ops").roles("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].id").value(target.toString()))
                .andExpect(jsonPath("$.items[0].attempts").value(5))
                .andExpect(jsonPath("$.items[0].exhausted").value(true))
                .andExpect(jsonPath("$.nextCursor").isNotEmpty())
                .andReturn().getResponse();
        assertThat(response.getContentAsString()).doesNotContain("secret", "synthetic-payload");
        mvc.perform(post(REPLAY, target).with(user("ops").roles("ADMIN")))
                .andExpect(status().isAccepted());
        assertCompleted(target, 6);
        assertThat(attempts(other)).isEqualTo(5);
        assertThat(Listener.calls).hasValue(1);
        assertThat(failedCount()).isOne();
    }

    @Test
    void retainsAllUnresolvedRowsAndMeasuresOriginalAgeNotLastRetry() {
        var old = seed("COMPLETED", 1, 60_000);
        var recent = seed("COMPLETED", 1, 2);
        jdbc.sql("UPDATE event_publication SET publication_date = now() - interval '40 days' WHERE id = ?")
                .param(recent).update();
        var abandoned = seed("ABANDONED", 6, 60_000);
        metrics.refresh();
        assertThat(age()).isZero();
        var failed = seed("FAILED", 5, 60);
        jdbc.sql("UPDATE event_publication SET last_resubmission_date = now() WHERE id = ?").param(failed).update();
        var active = seed("PROCESSING", 2, 1);
        recovery.pruneCompleted();
        metrics.refresh();
        assertThat(age()).isBetween(3600.0, 3630.0);
        assertThat(jdbc.sql("SELECT id FROM event_publication WHERE listener_id = 'outbox-test'")
                .query(UUID.class).list()).containsExactlyInAnyOrder(recent, abandoned, failed, active)
                .doesNotContain(old);
    }

    private double age() {
        return meters.get("kibetipay.outbox.oldest.outstanding.age").gauge().value();
    }

    private UUID seed(String status, int attempts, int minutesAgo) {
        var id = UUID.randomUUID();
        var at = Timestamp.from(Instant.now().minus(Duration.ofMinutes(minutesAgo)));
        jdbc.sql("""
                INSERT INTO event_publication (id, listener_id, event_type, serialized_event, publication_date,
                    completion_date, status, completion_attempts, last_resubmission_date)
                VALUES (:id, 'outbox-test', :type,
                    json_build_object('secret', 'synthetic-payload-' || cast(:id AS text))::text, :at,
                    :completed, :status, :attempts, :at)
                """).param("id", id).param("type", Sample.class.getName()).param("at", at)
                .param("completed", status.equals("COMPLETED") || status.equals("ABANDONED") ? at : null)
                .param("status", status).param("attempts", attempts).update();
        return id;
    }

    private int failedCount() {
        return jdbc.sql("""
                SELECT count(*) FROM event_publication WHERE listener_id = 'outbox-test' AND status = 'FAILED'
                """)
                .query(Integer.class).single();
    }

    private int attempts(UUID id) {
        return jdbc.sql("SELECT completion_attempts FROM event_publication WHERE id = ?")
                .param(id).query(Integer.class).single();
    }

    private void assertCompleted(UUID id, int attempts) {
        await().untilAsserted(() -> assertThat(jdbc.sql("SELECT status FROM event_publication WHERE id = ?")
                .param(id).query(String.class).single()).isEqualTo("COMPLETED"));
        assertThat(attempts(id)).isEqualTo(attempts);
    }
}
