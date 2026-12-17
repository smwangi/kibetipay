package com.samwan.kibetipay.transfer.internal.command;

import com.samwan.kibetipay.shared.error.DomainException;
import com.samwan.kibetipay.wallet.WalletApi;
import java.sql.SQLException;
import java.time.Clock;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ReversalHandler {
    public enum Decision { APPROVE, REJECT }

    public record Receipt(UUID id, UUID transferId, String status, UUID journalId, boolean replayed) {}

    private final TransferRepository transfers;
    private final ReversalRepository reversals;
    private final WalletApi wallets;
    private final Clock clock;
    private final TransferTelemetry telemetry;

    ReversalHandler(TransferRepository transfers, ReversalRepository reversals, WalletApi wallets, Clock clock,
                    TransferTelemetry telemetry) {
        this.transfers = transfers;
        this.reversals = reversals;
        this.wallets = wallets;
        this.clock = clock;
        this.telemetry = telemetry;
    }

    @Transactional
    public Receipt request(UUID transferId, String actor, String key, String reason) {
        var transfer = transfers.findForUpdate(transferId)
                .orElseThrow(() -> new DomainException.NotFound("transfer_not_found", "No transfer " + transferId));
        var prior = reversals.findByRequestedByAndRequestKey(actor, key);
        if (prior.isPresent()) {
            return prior.get().requestReceipt(transferId, reason, true);
        }
        if (reversals.existsByTransferIdAndStatusNot(transferId, TransferReversal.Status.REJECTED)) {
            throw new DomainException.Conflict("reversal_exists", "A reversal is pending or already completed");
        }
        var reversal = new TransferReversal(transfer, actor, key, reason, clock.instant());
        reversals.save(reversal);
        flush();
        var receipt = reversal.requestReceipt(transferId, reason, false);
        telemetry.reversal(receipt);
        return receipt;
    }

    @Transactional
    public Receipt decide(UUID id, String actor, String key, Decision decision, String reason) {
        var reversal = reversals.findForUpdate(id)
                .orElseThrow(() -> new DomainException.NotFound("reversal_not_found", "No reversal " + id));
        if (reversals.existsByDecidedByAndDecisionKeyAndIdNot(actor, key, id)) {
            throw TransferReversal.keyConflict();
        }
        var transfer = transfers.findById(reversal.transferId()).orElseThrow();
        var receipt = reversal.decide(transfer, actor, key, decision, reason, clock.instant(), wallets);
        if (!receipt.replayed()) {
            flush();
            telemetry.reversal(receipt);
        }
        return receipt;
    }

    private void flush() {
        try {
            reversals.flush();
        } catch (DataIntegrityViolationException collision) {
            // Different transfers can race for the same admin key, under different row locks.
            if (collision.getMostSpecificCause() instanceof SQLException sql
                    && "23505".equals(sql.getSQLState())) {
                throw TransferReversal.keyConflict();
            }
            throw collision;
        }
    }

}
