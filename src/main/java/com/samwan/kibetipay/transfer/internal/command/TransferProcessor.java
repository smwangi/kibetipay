package com.samwan.kibetipay.transfer.internal.command;

import com.samwan.kibetipay.risk.RiskApi;
import com.samwan.kibetipay.risk.RiskApi.RiskDecision;
import com.samwan.kibetipay.risk.RiskApi.RiskRequest;
import com.samwan.kibetipay.shared.error.DomainException;
import com.samwan.kibetipay.shared.observability.AfterCommit;
import com.samwan.kibetipay.transfer.TransferEvents.TransferCompleted;
import com.samwan.kibetipay.transfer.TransferEvents.TransferFailed;
import com.samwan.kibetipay.transfer.TransferEvents.TransferHeldForReview;
import com.samwan.kibetipay.transfer.TransferEvents.TransferRejected;
import com.samwan.kibetipay.transfer.TransferEvents.TransferRequested;
import com.samwan.kibetipay.transfer.TransferStatus;
import com.samwan.kibetipay.transfer.internal.command.TransferTelemetry.RejectionStage;
import com.samwan.kibetipay.wallet.WalletApi;
import com.samwan.kibetipay.wallet.WalletApi.Posting;
import io.micrometer.observation.annotation.Observed;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Orchestrates the transfer saga: risk ─▶ settlement (ledger posting + final state).
 *
 * <p>Risk runs outside any transaction (it may call a model). Every status decision then takes a
 * row lock on the transfer and checks the status it expects, so approve, decline and failure can
 * never overtake each other. Settlement posts to the ledger and marks the transfer COMPLETED in
 * that same transaction: the wallet module joins it, so the money moves if and only if the
 * transfer completes. Lock order is transfer row, sender/currency limit lock when enabled,
 * ledger reference lock, then wallet rows.
 *
 * <p>If the process crashes, nothing half-done is committed. On the automatic path scheduled
 * recovery resubmits the stale publication and the saga resumes: risk returns its stored
 * decision and settlement runs again. On the review path the analyst retries.
 */
@Component
class TransferProcessor {

    private static final Logger log = LoggerFactory.getLogger(TransferProcessor.class);

    private final TransferRepository transfers;
    private final RiskApi risk;
    private final WalletApi wallets;
    private final ApplicationEventPublisher events;
    private final TransactionTemplate tx;
    private final TransferTelemetry telemetry;
    private final TransferLimits limits;

    TransferProcessor(TransferRepository transfers, RiskApi risk, WalletApi wallets,
                      ApplicationEventPublisher events, TransactionTemplate tx, TransferTelemetry telemetry,
                      TransferLimits limits) {
        this.transfers = transfers;
        this.risk = risk;
        this.wallets = wallets;
        this.events = events;
        this.tx = tx;
        this.telemetry = telemetry;
        this.limits = limits;
    }

    /**
     * Runs after the initiating transaction commits, on a separate (virtual) thread. The trace
     * context is carried over ({@code spring.task.execution.propagate-context}), so this span is a
     * child of the POST that created the transfer.
     * Not {@code @ApplicationModuleListener} on purpose: that wraps the whole listener in one
     * transaction, and a failed ledger posting would then roll back the risk record too.
     */
    @Async
    @TransactionalEventListener
    @Observed(name = "transfer.process")
    void on(TransferRequested event) {
        try {
            process(event.transferId());
        } catch (RuntimeException e) {
            // Rethrown so the outbox publication stays incomplete and is retried.
            telemetry.processingError(event.transferId(), e);
            throw e;
        }
    }

    void process(UUID transferId) {
        var transfer = transfers.findById(transferId).orElseThrow();
        if (transfer.status() != TransferStatus.PENDING_RISK) {
            log.debug("Transfer {} already {}; nothing to do", transferId, transfer.status());
            return;
        }

        var balance = wallets.get(transfer.initiatorId(), transfer.amount().currencyCode()).balance();
        RiskDecision decision = risk.assess(new RiskRequest(transferId, transfer.initiatorId(),
                transfer.recipientId(), transfer.amount(), balance, transfer.createdAt()));

        switch (decision.outcome()) {
            case REJECT -> reject(transferId, decision.score(),
                    "risk_rejected: " + String.join(", ", decision.reasons()), RejectionStage.RISK,
                    TransferStatus.PENDING_RISK);
            case REVIEW -> holdForReview(transferId, decision.score());
            case APPROVE -> settle(transferId, decision.score(), TransferStatus.PENDING_RISK);
        }
    }

    /**
     * Posts the money and completes the transfer in one transaction, under the transfer's row lock.
     * {@code expected} is PENDING_RISK on the automatic path and IN_REVIEW when an analyst approves.
     */
    void settle(UUID transferId, Integer score, TransferStatus expected) {
        record Settled(Transfer transfer, UUID journalId) {}
        Settled settled;
        try {
            settled = tx.execute(s -> {
                var t = lockExpecting(transferId, expected).orElse(null);
                if (t == null) {
                    return null;
                }
                var decision = limits.checkSettlement(t);
                if (decision.rejection().isPresent()) {
                    rejectLocked(t, score, decision.rejection().orElseThrow(), RejectionStage.LIMIT);
                    return null;
                }
                WalletApi.PostingReceipt receipt;
                try {
                    // Joins this transaction (default propagation): no separate commit for the ledger.
                    receipt = wallets.post(new Posting("transfer:" + transferId, t.initiatorId(),
                            t.recipientId(), t.amount(), Posting.Kind.TRANSFER));
                } catch (DomainException.RuleViolation | DomainException.NotFound businessFailure) {
                    throw new PostingRefused(businessFailure);   // rolls the whole transaction back
                }
                t.complete(receipt.journalId(), score, decision.at());
                events.publishEvent(new TransferCompleted(t.id(), t.initiatorId(), t.recipientId(),
                        t.amount().minor(), t.amount().currencyCode(), t.note(),
                        t.riskScore() == null ? 0 : t.riskScore(), decision.at()));
                return new Settled(t, receipt.journalId());
            });
        } catch (PostingRefused refused) {
            // Funds spent elsewhere since the request, wallet frozen, etc. A final outcome, not a retry.
            fail(transferId, refused.code, expected);
            return;
        }
        // Telemetry after commit, and only when this call made the state change.
        if (settled != null) {
            telemetry.completed(settled.transfer(), settled.journalId());
        }
    }

    void reject(UUID transferId, Integer score, String reason, RejectionStage stage, TransferStatus expected) {
        tx.executeWithoutResult(s -> lockExpecting(transferId, expected)
                .ifPresent(t -> rejectLocked(t, score, reason, stage)));
    }

    private void rejectLocked(Transfer t, Integer score, String reason, RejectionStage stage) {
        t.reject(score, reason);
        events.publishEvent(new TransferRejected(t.id(), t.initiatorId(), reason, Instant.now()));
        AfterCommit.run(() -> telemetry.rejected(t, score, stage));
    }

    private void holdForReview(UUID transferId, int score) {
        Transfer held = tx.execute(s -> lockExpecting(transferId, TransferStatus.PENDING_RISK).map(t -> {
            t.holdForReview(score);
            events.publishEvent(new TransferHeldForReview(t.id(), t.initiatorId(), score, Instant.now()));
            return t;
        }).orElse(null));
        if (held != null) {
            telemetry.heldForReview(held, score);
        }
    }

    private void fail(UUID transferId, String reason, TransferStatus expected) {
        Boolean changed = tx.execute(s -> lockExpecting(transferId, expected).map(t -> {
            t.fail(reason);
            events.publishEvent(new TransferFailed(t.id(), t.initiatorId(), reason, Instant.now()));
            return true;
        }).orElse(false));
        if (Boolean.TRUE.equals(changed)) {
            telemetry.failed(transferId, reason);
        }
    }

    /**
     * Locks the transfer row and checks its status. Must run inside a transaction. On the review
     * path a different status means someone else decided first: 409. On the automatic path it means
     * another delivery of the same event already decided: nothing to do.
     */
    private Optional<Transfer> lockExpecting(UUID transferId, TransferStatus expected) {
        var t = transfers.findForUpdate(transferId)
                .orElseThrow(() -> new DomainException.NotFound("transfer_not_found", "No transfer " + transferId));
        if (t.status() == expected) {
            return Optional.of(t);
        }
        if (expected == TransferStatus.IN_REVIEW) {
            throw new DomainException.Conflict("not_in_review", "Transfer is " + t.status());
        }
        log.debug("Transfer {} already {}; nothing to do", transferId, t.status());
        return Optional.empty();
    }

    /** The ledger refused the posting for a business reason; carries the code out of the rolled-back transaction. */
    private static final class PostingRefused extends RuntimeException {
        private final String code;

        PostingRefused(DomainException cause) {
            super(cause.getMessage(), cause, false, false);
            this.code = cause.code();
        }
    }
}
