package com.samwan.kibetipay.shared.outbox;

import com.samwan.kibetipay.shared.error.DomainException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.modulith.events.CompletedEventPublications;
import org.springframework.modulith.events.EventPublication;
import org.springframework.modulith.events.FailedEventPublications;
import org.springframework.modulith.events.ResubmissionOptions;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Component
class OutboxRecovery {

    static final int MAX_ATTEMPTS = 5;
    private static final int BATCH_SIZE = 50;
    private static final Duration RETENTION = Duration.ofDays(30);

    private final CompletedEventPublications completed;
    private final FailedEventPublications failures;
    private final JdbcClient jdbc;
    private final Clock clock;
    private final TransactionTemplate outsideLockTransaction;

    OutboxRecovery(CompletedEventPublications completed, FailedEventPublications failures, JdbcClient jdbc,
                   Clock clock, PlatformTransactionManager transactions) {
        this.completed = completed;
        this.failures = failures;
        this.jdbc = jdbc;
        this.clock = clock;
        this.outsideLockTransaction = new TransactionTemplate(transactions);
        outsideLockTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
    }

    @Scheduled(cron = "${app.outbox.recovery-cron:0 * * * * *}")
    @Transactional
    public void recover() {
        if (!tryLock()) {
            return;
        }
        outsideLockTransaction.executeWithoutResult(tx -> {
            Instant now = clock.instant();
            resubmit(publication -> due(publication, now), BATCH_SIZE);
        });
    }

    @Transactional
    public void replay(UUID id) {
        if (!tryLock()) {
            throw new DomainException.Conflict("outbox_busy", "Outbox recovery is already running");
        }
        outsideLockTransaction.executeWithoutResult(tx -> {
            if (!resubmit(publication -> id.equals(publication.getIdentifier()), 1)) {
                throw new DomainException.NotFound("failed_publication_not_found", "No replayable failed publication");
            }
        });
    }

    @Scheduled(cron = "${app.outbox.retention-cron:0 0 3 * * *}", zone = "UTC")
    void pruneCompleted() {
        completed.deletePublicationsOlderThan(RETENTION);
    }

    // Serialize selection across replicas, not delivery. The registry must commit each claim
    // independently before its asynchronous listener can complete or fail it.
    private boolean tryLock() {
        return jdbc.sql("SELECT pg_try_advisory_xact_lock(hashtext('kibetipay.outbox.recovery'))")
                .query(Boolean.class).single();
    }

    private static boolean due(EventPublication publication, Instant now) {
        int attempts = publication.getCompletionAttempts();
        if (attempts < 1 || attempts >= MAX_ATTEMPTS) {
            return false;
        }
        Duration delay = Duration.ofMinutes(1L << (attempts - 1));
        return !publication.getLastPublicationDate().plus(delay).isAfter(now);
    }

    private boolean resubmit(Predicate<EventPublication> eligible, int limit) {
        // Modulith applies its JDBC limit *before* the predicate. Cap dispatches after filtering
        // so an older page of exhausted failures cannot hide a due or explicitly requested UUID.
        var selected = new AtomicInteger();
        failures.resubmit(ResubmissionOptions.defaults()
                .withBatchSize(Integer.MAX_VALUE)
                .withFilter(publication -> publication.getStatus() == EventPublication.Status.FAILED
                        && !publication.isCompleted()
                        && eligible.test(publication)
                        && selected.getAndIncrement() < limit));
        return selected.get() > 0;
    }
}
