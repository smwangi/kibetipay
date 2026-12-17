package com.samwan.kibetipay.transfer.internal.command;

import com.samwan.kibetipay.shared.error.DomainException;
import com.samwan.kibetipay.shared.id.Ids;
import com.samwan.kibetipay.transfer.internal.command.ReversalHandler.Decision;
import com.samwan.kibetipay.transfer.internal.command.ReversalHandler.Receipt;
import com.samwan.kibetipay.wallet.WalletApi;
import com.samwan.kibetipay.wallet.WalletApi.Posting;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "transfer_reversal")
class TransferReversal {
    enum Status { PENDING, COMPLETED, REJECTED }

    @Id
    private UUID id;
    @Column(updatable = false)
    private UUID transferId;
    @Column(updatable = false)
    private UUID originalJournalId;
    @Column(updatable = false)
    private String requestedBy;
    @Column(updatable = false)
    private String requestKey;
    @Column(updatable = false, length = 500)
    private String reason;
    @Column(updatable = false)
    private Instant requestedAt;
    @Enumerated(EnumType.STRING)
    private Status status;
    private String decidedBy;
    private String decisionKey;
    @Column(length = 500)
    private String decisionReason;
    private Instant decidedAt;
    private UUID journalId;

    protected TransferReversal() {}

    TransferReversal(Transfer transfer, String actor, String key, String reason, Instant now) {
        this.id = Ids.newId();
        this.transferId = transfer.id();
        this.originalJournalId = transfer.reversibleJournal();
        this.requestedBy = actor;
        this.requestKey = key;
        this.reason = reason;
        this.requestedAt = now;
        this.status = Status.PENDING;
    }

    Receipt requestReceipt(UUID target, String reason, boolean replayed) {
        if (!transferId.equals(target) || !this.reason.equals(reason)) {
            throw keyConflict();
        }
        // A retried request is a receipt for submission, not a read of the latest decision.
        return new Receipt(id, transferId, Status.PENDING.name(), null, replayed);
    }

    Receipt decide(Transfer transfer, String actor, String key, Decision decision, String reason,
                   Instant now, WalletApi wallets) {
        if (requestedBy.equalsIgnoreCase(actor)) {
            throw new DomainException.Conflict("self_review", "A different admin must decide this reversal");
        }
        var target = decision == Decision.APPROVE ? Status.COMPLETED : Status.REJECTED;
        if (status != Status.PENDING) {
            if (!decidedBy.equals(actor) || !decisionKey.equals(key)) {
                throw new DomainException.Conflict("reversal_decided", "This request has already been decided");
            }
            if (target != status || !decisionReason.equals(reason)) {
                throw keyConflict();
            }
            return new Receipt(id, transferId, status.name(), journalId, true);
        }
        if (decision == Decision.APPROVE) {
            if (!transferId.equals(transfer.id()) || !originalJournalId.equals(transfer.reversibleJournal())) {
                throw new DomainException.Conflict("settlement_changed", "Original settlement does not match");
            }
            journalId = wallets.post(new Posting("reversal:" + transferId, transfer.recipientId(),
                    transfer.initiatorId(), transfer.amount(), Posting.Kind.REVERSAL)).journalId();
        }
        status = target;
        decidedBy = actor;
        decisionKey = key;
        decisionReason = reason;
        decidedAt = now;
        return new Receipt(id, transferId, status.name(), journalId, false);
    }

    UUID transferId() {
        return transferId;
    }

    static DomainException.Conflict keyConflict() {
        return new DomainException.Conflict("idempotency_key_reused",
                "Key already used for a different reversal command");
    }
}
