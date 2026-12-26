package com.samwan.kibetipay.transfer.internal.query;

import com.samwan.kibetipay.shared.error.DomainException;
import com.samwan.kibetipay.shared.paging.Cursor;
import com.samwan.kibetipay.shared.paging.Page;
import com.samwan.kibetipay.transfer.internal.DisputeStatus;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class DisputeQueries {
    public record Summary(UUID id, UUID transferId, String status, Instant openedAt, Instant resolvedAt) {}

    public record QueueItem(UUID id, UUID transferId, String status, Instant openedAt, String claimedBy) {}

    public record Audit(UUID id, UUID transferId, String txnRef, String status,
                        String openedBy, Instant openedAt, String openReason,
                        String claimedBy, Instant claimedAt, String claimReason,
                        String resolvedBy, Instant resolvedAt, String resolutionReason) {
        @Override
        public String toString() {
            return "Audit[id=" + id + ", status=" + status + "]";
        }
    }

    private final JdbcClient jdbc;

    DisputeQueries(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Summary forParty(UUID transferId, String actor) {
        return jdbc.sql("""
                SELECT d.id, d.transfer_id, d.status, d.opened_at, d.resolved_at
                FROM transfer_dispute d JOIN transfer t ON t.id = d.transfer_id
                WHERE d.transfer_id = :transferId AND (t.initiator_id = :actor OR t.recipient_id = :actor)
                """).param("transferId", transferId).param("actor", actor)
                .query(Summary.class).optional().orElseThrow(DisputeQueries::notFound);
    }

    public Audit audit(UUID id) {
        return jdbc.sql("""
                SELECT d.id, d.transfer_id, t.txn_ref, d.status,
                       d.opened_by, d.opened_at, d.open_reason,
                       d.claimed_by, d.claimed_at, d.claim_reason,
                       d.resolved_by, d.resolved_at, d.resolution_reason
                FROM transfer_dispute d JOIN transfer t ON t.id = d.transfer_id
                WHERE d.id = :id
                """).param("id", id).query(Audit.class).optional().orElseThrow(DisputeQueries::notFound);
    }

    public Page<QueueItem> queue(DisputeStatus status, Cursor before, int limit) {
        int size = Page.clampLimit(limit);
        var sql = """
                SELECT id, transfer_id, status, opened_at, claimed_by FROM transfer_dispute
                WHERE status = :status
                """;
        if (before != null) {
            sql += " AND (opened_at, id) < (:at, :id)";
        }
        var query = jdbc.sql(sql + " ORDER BY opened_at DESC, id DESC LIMIT :limit")
                .param("status", status.name()).param("limit", size + 1);
        if (before != null) {
            query = query.param("at", Timestamp.from(before.at())).param("id", before.id());
        }
        return Page.fromOverfetch(query.query(QueueItem.class).list(), size,
                row -> new Cursor(row.openedAt(), row.id()));
    }

    private static DomainException.NotFound notFound() {
        return new DomainException.NotFound("dispute_not_found", "Dispute not found");
    }
}
