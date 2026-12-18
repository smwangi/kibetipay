package com.samwan.kibetipay.transfer.internal.command;

import com.samwan.kibetipay.shared.error.DomainException;
import com.samwan.kibetipay.shared.id.Ids;
import com.samwan.kibetipay.transfer.internal.DisputeStatus;
import com.samwan.kibetipay.transfer.internal.command.DisputeHandler.Receipt;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import org.hibernate.annotations.DynamicUpdate;

@Entity
@DynamicUpdate
@Table(name = "transfer_dispute")
class TransferDispute {
    @Id
    private UUID id;
    @Column(updatable = false)
    private UUID transferId;
    @Enumerated(EnumType.STRING)
    private DisputeStatus status;
    @Column(updatable = false)
    private String openedBy;
    @Column(updatable = false)
    private String openKey;
    @Column(updatable = false, length = 500)
    private String openReason;
    @Column(updatable = false)
    private Instant openedAt;
    private String claimedBy;
    private String claimKey;
    @Column(length = 500)
    private String claimReason;
    private Instant claimedAt;
    private String resolvedBy;
    private String resolveKey;
    @Column(length = 500)
    private String resolutionReason;
    private Instant resolvedAt;

    protected TransferDispute() {}

    TransferDispute(UUID transferId, String actor, String key, String reason, Instant now) {
        this.id = Ids.newId();
        this.transferId = transferId;
        this.status = DisputeStatus.OPEN;
        this.openedBy = actor;
        this.openKey = key;
        this.openReason = reason;
        this.openedAt = now;
    }

    Receipt opened(UUID transferId, String reason, boolean replayed) {
        if (!this.transferId.equals(transferId) || !openReason.equals(reason)) {
            throw keyConflict();
        }
        return new Receipt(id, transferId, DisputeStatus.OPEN, replayed);
    }

    Receipt claim(String actor, String key, String reason, Instant now) {
        if (actor.equals(claimedBy) && key.equals(claimKey)) {
            if (!reason.equals(claimReason)) {
                throw keyConflict();
            }
            return new Receipt(id, transferId, DisputeStatus.CLAIMED, true);
        }
        if (status != DisputeStatus.OPEN) {
            throw new DomainException.Conflict("dispute_not_open", "Only open disputes can be claimed");
        }
        claimedBy = actor;
        claimKey = key;
        claimReason = reason;
        claimedAt = now;
        status = DisputeStatus.CLAIMED;
        return new Receipt(id, transferId, status, false);
    }

    Receipt resolve(String actor, String key, String reason, Instant now) {
        if (actor.equals(resolvedBy) && key.equals(resolveKey)) {
            if (!reason.equals(resolutionReason)) {
                throw keyConflict();
            }
            return new Receipt(id, transferId, DisputeStatus.RESOLVED, true);
        }
        if (status != DisputeStatus.CLAIMED) {
            throw new DomainException.Conflict("dispute_not_claimed", "Only claimed disputes can be resolved");
        }
        if (!actor.equals(claimedBy)) {
            throw new DomainException.Conflict("dispute_not_owned", "Only the current assignee can resolve a dispute");
        }
        resolvedBy = actor;
        resolveKey = key;
        resolutionReason = reason;
        resolvedAt = now;
        status = DisputeStatus.RESOLVED;
        return new Receipt(id, transferId, status, false);
    }

    static DomainException.Conflict keyConflict() {
        return new DomainException.Conflict("idempotency_key_reused",
                "Key already used for a different dispute command");
    }
}
