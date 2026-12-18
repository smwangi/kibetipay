package com.samwan.kibetipay.shared.outbox;

import com.samwan.kibetipay.shared.error.DomainException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.modulith.events.CompletedEventPublications;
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
    private final SelectedPublications failures;
    private final JdbcClient jdbc;
    private final Clock clock;
    private final TransactionTemplate outsideLockTransaction;

    OutboxRecovery(CompletedEventPublications completed, SelectedPublications failures, JdbcClient jdbc,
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
            var ids = dueIds(clock.instant());
            if (!ids.isEmpty()) {
                failures.resubmit(ids);
            }
        });
    }

    @Transactional
    public void replay(UUID id) {
        if (!tryLock()) {
            throw new DomainException.Conflict("outbox_busy", "Outbox recovery is already running");
        }
        outsideLockTransaction.executeWithoutResult(tx -> {
            if (!failures.resubmit(List.of(id))) {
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

    private List<UUID> dueIds(Instant now) {
        record Candidate(UUID id, Instant publicationDate, Instant lastAttempt, int attempts) {}
        var ids = new ArrayList<UUID>(BATCH_SIZE);
        Candidate after = null;
        while (ids.size() < BATCH_SIZE) {
            var page = jdbc.sql("""
                    SELECT id, publication_date, coalesce(last_resubmission_date, publication_date) AS last_attempt,
                           completion_attempts AS attempts
                    FROM event_publication
                    WHERE status = 'FAILED' AND completion_date IS NULL
                      AND completion_attempts >= 1 AND completion_attempts < :max
                      AND (cast(:id AS uuid) IS NULL OR (publication_date, id) > (:at, :id))
                    ORDER BY publication_date, id LIMIT :limit
                    """).param("max", MAX_ATTEMPTS).param("limit", BATCH_SIZE)
                    .param("at", after == null ? null : Timestamp.from(after.publicationDate()))
                    .param("id", after == null ? null : after.id()).query(Candidate.class).list();
            for (var row : page) {
                Duration delay = Duration.ofMinutes(1L << (row.attempts() - 1));
                if (!row.lastAttempt().plus(delay).isAfter(now)) {
                    ids.add(row.id());
                    if (ids.size() == BATCH_SIZE) {
                        return ids;
                    }
                }
            }
            if (page.size() < BATCH_SIZE) {
                break;
            }
            after = page.getLast();
        }
        return ids;
    }
}
