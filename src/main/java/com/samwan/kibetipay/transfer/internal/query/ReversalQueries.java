package com.samwan.kibetipay.transfer.internal.query;

import com.samwan.kibetipay.shared.error.DomainException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class ReversalQueries {
    public record Review(UUID id, UUID transferId, String txnRef, String initiatorId, String recipientId,
                         long amountMinor, String currency, UUID originalJournalId, String status,
                         String requestedBy, String reason, Instant requestedAt, String decidedBy,
                         String decisionReason, Instant decidedAt, UUID journalId) {}

    private static final String SELECT = """
            SELECT r.id, r.transfer_id, t.txn_ref, t.initiator_id, t.recipient_id, t.amount_minor, t.currency,
                   r.original_journal_id, r.status, r.requested_by, r.reason, r.requested_at,
                   r.decided_by, r.decision_reason, r.decided_at, r.journal_id
            FROM transfer_reversal r JOIN transfer t ON t.id = r.transfer_id
            """;
    private final JdbcClient jdbc;

    ReversalQueries(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Review get(UUID id) {
        return jdbc.sql(SELECT + " WHERE r.id = :id").param("id", id).query(Review.class).optional()
                .orElseThrow(() -> new DomainException.NotFound("reversal_not_found", "No reversal " + id));
    }

    public List<Review> pending() {
        return jdbc.sql(SELECT + " WHERE r.status = 'PENDING' ORDER BY r.requested_at, r.id LIMIT 50")
                .query(Review.class).list();
    }
}
