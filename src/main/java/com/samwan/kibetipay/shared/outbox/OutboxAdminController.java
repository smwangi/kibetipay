package com.samwan.kibetipay.shared.outbox;

import com.samwan.kibetipay.shared.paging.Cursor;
import com.samwan.kibetipay.shared.paging.Page;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** The /api/admin/** filter requires ADMIN. Never serialize an EventPublication or its payload. */
@RestController
@RequestMapping("/api/admin/outbox")
class OutboxAdminController {

    private final JdbcClient jdbc;
    private final OutboxRecovery recovery;

    OutboxAdminController(JdbcClient jdbc, OutboxRecovery recovery) {
        this.jdbc = jdbc;
        this.recovery = recovery;
    }

    record Failure(UUID id, String eventType, String listenerId, Instant publicationDate,
                   Instant lastAttemptAt, int attempts, boolean exhausted) {}

    @GetMapping("/failed")
    Page<Failure> failed(@RequestParam(required = false) String cursor, @RequestParam(defaultValue = "50") int limit) {
        var before = Cursor.decode(cursor);
        int size = Page.clampLimit(limit);
        var rows = jdbc.sql("""
                SELECT id, event_type, listener_id, publication_date,
                       coalesce(last_resubmission_date, publication_date) AS last_attempt_at,
                       completion_attempts AS attempts, completion_attempts >= :max AS exhausted
                FROM event_publication
                WHERE status = 'FAILED' AND completion_date IS NULL
                  AND (cast(:id AS uuid) IS NULL OR (publication_date, id) < (:at, :id))
                ORDER BY publication_date DESC, id DESC LIMIT :limit
                """).param("max", OutboxRecovery.MAX_ATTEMPTS)
                .param("id", before == null ? null : before.id())
                .param("at", before == null ? null : Timestamp.from(before.at()))
                .param("limit", size + 1).query(Failure.class).list();
        return Page.fromOverfetch(rows, size, row -> new Cursor(row.publicationDate(), row.id()));
    }

    @PostMapping("/failed/{id}/replay")
    @ResponseStatus(HttpStatus.ACCEPTED)
    void replay(@PathVariable UUID id) {
        recovery.replay(id);
    }
}
