package com.samwan.kibetipay.transfer.internal.command;

import com.samwan.kibetipay.shared.error.DomainException;
import com.samwan.kibetipay.transfer.internal.DisputeStatus;
import java.sql.SQLException;
import java.time.Clock;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional
public class DisputeHandler {
    public record Receipt(UUID id, UUID transferId, DisputeStatus status, boolean replayed) {}

    private final DisputeRepository disputes;
    private final Clock clock;

    DisputeHandler(DisputeRepository disputes, Clock clock) {
        this.disputes = disputes;
        this.clock = clock;
    }

    public Receipt open(UUID transferId, String actor, String key, String reason) {
        boolean eligible = disputes.lockEligibility(transferId, actor)
                .orElseThrow(() -> new DomainException.NotFound("transfer_not_found", "Transfer not found"));
        if (!eligible) {
            throw new DomainException.Conflict("not_disputable", "Only completed P2P transfers can be disputed");
        }
        var prior = disputes.findByOpenedByAndOpenKey(actor, key);
        if (prior.isPresent()) {
            return prior.get().opened(transferId, reason, true);
        }
        if (disputes.existsByTransferId(transferId)) {
            throw new DomainException.Conflict("dispute_exists", "This transfer already has a dispute");
        }
        var dispute = disputes.save(new TransferDispute(transferId, actor, key, reason, clock.instant()));
        return flush(dispute.opened(transferId, reason, false));
    }

    public Receipt claim(UUID id, String actor, String key, String reason) {
        var dispute = lock(id);
        if (disputes.existsByClaimedByAndClaimKeyAndIdNot(actor, key, id)) {
            throw TransferDispute.keyConflict();
        }
        return flush(dispute.claim(actor, key, reason, clock.instant()));
    }

    public Receipt resolve(UUID id, String actor, String key, String reason) {
        var dispute = lock(id);
        if (disputes.existsByResolvedByAndResolveKeyAndIdNot(actor, key, id)) {
            throw TransferDispute.keyConflict();
        }
        return flush(dispute.resolve(actor, key, reason, clock.instant()));
    }

    private TransferDispute lock(UUID id) {
        return disputes.findForUpdate(id)
                .orElseThrow(() -> new DomainException.NotFound("dispute_not_found", "Dispute not found"));
    }

    private Receipt flush(Receipt receipt) {
        try {
            disputes.flush();
            return receipt;
        } catch (DataIntegrityViolationException collision) {
            // Different rows can still race for one actor's key.
            if (collision.getMostSpecificCause() instanceof SQLException sql && "23505".equals(sql.getSQLState())) {
                throw TransferDispute.keyConflict();
            }
            throw collision;
        }
    }
}
