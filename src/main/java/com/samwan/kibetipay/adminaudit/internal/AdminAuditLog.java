package com.samwan.kibetipay.adminaudit.internal;

import com.samwan.kibetipay.shared.paging.Cursor;
import com.samwan.kibetipay.shared.paging.Page;
import com.samwan.kibetipay.shared.security.AdminRequestAudit;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
class AdminAuditLog implements AdminRequestAudit {
    private final JdbcClient jdbc;

    AdminAuditLog(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void append(String actor, String action, @Nullable UUID targetId, int httpStatus) {
        jdbc.sql("""
                INSERT INTO admin_request_audit (actor, action, target_id, http_status)
                VALUES (:actor, :action, :target, :status)
                """)
                .param("actor", actor).param("action", action)
                .param("target", targetId).param("status", httpStatus)
                .update();
    }

    record Entry(UUID id, Instant recordedAt, String actor, String action, @Nullable UUID targetId, int httpStatus) {}

    Page<Entry> history(@Nullable String cursor, int limit) {
        int size = Page.clampLimit(limit);
        var before = Cursor.decode(cursor);
        String condition = before == null ? "" : "WHERE (recorded_at, id) < (:at, :id)";
        var query = jdbc.sql("""
                SELECT id, recorded_at, actor, action, target_id, http_status
                FROM admin_request_audit
                %s
                ORDER BY recorded_at DESC, id DESC
                LIMIT :size
                """.formatted(condition)).param("size", size + 1);
        if (before != null) {
            query.param("at", Timestamp.from(before.at())).param("id", before.id());
        }
        return Page.fromOverfetch(query.query(Entry.class).list(), size, row -> new Cursor(row.recordedAt(), row.id()));
    }
}
