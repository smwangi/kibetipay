package com.samwan.kibetipay.mobilemoney.internal;

import com.samwan.kibetipay.shared.error.DomainException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class CollectionRecovery {
    private static final Logger log = LoggerFactory.getLogger(CollectionRecovery.class);
    static final Duration STUCK_AFTER = Duration.ofMinutes(30);
    private static final int MAX_CHECKS = 3;
    private static final Duration INTERVAL = Duration.ofMinutes(5);

    private final JdbcClient jdbc;
    private final Clock clock;
    private final CollectionService collections;

    CollectionRecovery(JdbcClient jdbc, Clock clock, CollectionService collections) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.collections = collections;
    }

    @Scheduled(cron = "${app.mobile-money.recovery-cron:0 */5 * * * *}")
    void recover() {
        Instant now = clock.instant();
        for (int i = 0; i < 50; i++) {
            var next = reserve(now);
            if (next.isEmpty()) {
                return;
            }
            UUID id = next.get();
            try {
                collections.check(id);
            } catch (DomainException | DataAccessException failure) {
                log.atWarn().addKeyValue("event", "collection.check.failed")
                        .addKeyValue("collectionId", id)
                        .addKeyValue("reason", failure instanceof DomainException domain
                                ? domain.code() : failure.getClass().getSimpleName())
                        .log("Collection status check failed; no resubmission");
            }
        }
    }

    /** One autocommitted statement per attempt. No row lock spans the status call. */
    private Optional<UUID> reserve(Instant now) {
        return jdbc.sql("""
                WITH candidate AS (
                    SELECT id FROM mobilemoney_collection
                    WHERE (status = 'UNKNOWN' OR (status IN ('SUBMITTING', 'PENDING') AND updated_at < :stale))
                      AND automatic_checks < :limit
                      AND (last_automatic_check_at IS NULL OR last_automatic_check_at <= :before)
                    ORDER BY last_automatic_check_at NULLS FIRST, created_at, id
                    LIMIT 1 FOR UPDATE SKIP LOCKED
                )
                UPDATE mobilemoney_collection c
                SET automatic_checks = automatic_checks + 1, last_automatic_check_at = :now
                FROM candidate WHERE c.id = candidate.id RETURNING c.id
                """).param("stale", Timestamp.from(now.minus(STUCK_AFTER)))
                .param("limit", MAX_CHECKS).param("before", Timestamp.from(now.minus(INTERVAL)))
                .param("now", Timestamp.from(now)).query(UUID.class).optional();
    }

    record Unresolved(UUID id, String provider, String status, Instant createdAt, int automaticChecks,
                      Instant lastAutomaticCheckAt, boolean exhausted) {}

    List<Unresolved> unresolved(UUID after) {
        return jdbc.sql("""
                SELECT id, provider, status, created_at, automatic_checks, last_automatic_check_at,
                       automatic_checks >= :limit AS exhausted
                FROM mobilemoney_collection
                WHERE status IN ('SUBMITTING', 'UNKNOWN', 'PENDING')
                  AND (cast(:after AS uuid) IS NULL OR id > :after)
                ORDER BY id LIMIT 50
                """).param("limit", MAX_CHECKS).param("after", after).query(Unresolved.class).list();
    }
}
