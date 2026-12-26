package com.samwan.kibetipay.wallet.internal;

import com.samwan.kibetipay.shared.error.DomainException;
import com.samwan.kibetipay.shared.id.Ids;
import com.samwan.kibetipay.shared.paging.Cursor;
import com.samwan.kibetipay.shared.paging.Page;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class ReconciliationCases {
    record Case(UUID id, String checkName, Instant openedAt, Instant lastCheckedAt, long mismatches,
                String owner, Instant claimedAt, Instant closedAt) {}

    record Event(long sequence, Instant occurredAt, String action, long mismatches, String actor, String reason) {}

    private static final String SELECT = """
            SELECT id, check_name, opened_at, last_checked_at, mismatches, owner, claimed_at, closed_at
            FROM wallet_reconciliation_case
            """;

    private final JdbcClient jdbc;
    private final Clock clock;

    ReconciliationCases(JdbcClient jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    Page<Case> list(boolean closed, Cursor before, int limit) {
        String filter = closed ? " WHERE closed_at IS NOT NULL" : " WHERE closed_at IS NULL";
        if (before != null) {
            filter += " AND (opened_at, id) < (:at, :id)";
        }
        var query = jdbc.sql(SELECT + filter + " ORDER BY opened_at DESC, id DESC LIMIT :limit")
                .param("limit", limit + 1);
        if (before != null) {
            query.param("at", Timestamp.from(before.at())).param("id", before.id());
        }
        return Page.fromOverfetch(query.query(Case.class).list(), limit, c -> new Cursor(c.openedAt(), c.id()));
    }

    Case get(UUID id) {
        return find(id, false);
    }

    private Case find(UUID id, boolean lock) {
        return jdbc.sql(SELECT + " WHERE id = :id" + (lock ? " FOR UPDATE" : ""))
                .param("id", id).query(Case.class).optional()
                .orElseThrow(() -> new DomainException.NotFound("case_not_found", "No reconciliation case " + id));
    }

    List<Event> history(UUID id, long before, int limit) {
        get(id);
        return jdbc.sql("""
                SELECT sequence, occurred_at, action, mismatches, actor, reason FROM wallet_reconciliation_event
                WHERE case_id = :id AND sequence < :before ORDER BY sequence DESC LIMIT :limit
                """).param("id", id).param("before", before).param("limit", limit).query(Event.class).list();
    }

    // Lock before reading the ledger so an older scan cannot reopen a case after a clean close.
    void lockRuns() {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended('wallet.ledger.reconciliation', 0))")
                .query((rs, n) -> Boolean.TRUE).single();
    }

    void record(LedgerReconciliation.Report report) {
        var at = Timestamp.from(report.checkedAt());
        report.mismatches().forEach((check, count) -> {
            var active = jdbc.sql("""
                    UPDATE wallet_reconciliation_case SET last_checked_at = :at, mismatches = :count
                    WHERE check_name = :check AND closed_at IS NULL RETURNING id
                    """).param("at", at).param("count", count).param("check", check).query(UUID.class).optional();
            if (active.isPresent()) {
                append(active.get(), at, "RECHECKED", count, null, null);
            } else if (count > 0) {
                UUID id = Ids.newId();
                jdbc.sql("""
                        INSERT INTO wallet_reconciliation_case (id, check_name, opened_at, last_checked_at, mismatches)
                        VALUES (:id, :check, :at, :at, :count)
                        """).param("id", id).param("check", check).param("at", at).param("count", count).update();
                append(id, at, "OPENED", count, null, null);
            }
        });
    }

    @Transactional
    Case claim(UUID id, String actor, String reason) {
        Case current = lockOpen(id);
        if (current.owner() != null) {
            throw new DomainException.Conflict("case_claimed", "This case already has an owner");
        }
        var at = Timestamp.from(clock.instant());
        jdbc.sql("UPDATE wallet_reconciliation_case SET owner = :actor, claimed_at = :at WHERE id = :id")
                .param("actor", actor).param("at", at).param("id", id).update();
        append(id, at, "CLAIMED", current.mismatches(), actor, reason);
        return get(id);
    }

    private Case lockOpen(UUID id) {
        Case current = find(id, true);
        if (current.closedAt() != null) {
            throw new DomainException.Conflict("case_closed", "This case is already closed");
        }
        return current;
    }

    Case requireOwner(UUID id, String actor) {
        Case current = lockOpen(id);
        if (!actor.equals(current.owner())) {
            throw new DomainException.Conflict("case_not_owner", "Only the case owner can close it");
        }
        return current;
    }

    Case finishRecheck(Case current, LedgerReconciliation.Report report, String reason) {
        long count = report.mismatches().get(current.checkName());
        if (count == 0) {
            jdbc.sql("UPDATE wallet_reconciliation_case SET closed_at = last_checked_at WHERE id = :id")
                    .param("id", current.id()).update();
        }
        append(current.id(), Timestamp.from(report.checkedAt()), count == 0 ? "CLOSED" : "CLOSE_REFUSED",
                count, current.owner(), reason);
        return get(current.id());
    }

    private void append(UUID id, Timestamp at, String action, long count, String actor, String reason) {
        jdbc.sql("""
                INSERT INTO wallet_reconciliation_event (case_id, occurred_at, action, mismatches, actor, reason)
                VALUES (:id, :at, :action, :count, :actor, :reason)
                """).param("id", id).param("at", at).param("action", action).param("count", count)
                .param("actor", actor).param("reason", reason).update();
    }
}
