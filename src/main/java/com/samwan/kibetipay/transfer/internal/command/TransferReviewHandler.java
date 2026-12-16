package com.samwan.kibetipay.transfer.internal.command;

import com.samwan.kibetipay.transfer.TransferStatus;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Human-in-the-loop: an analyst approves or declines a transfer that risk sent to review. The
 * IN_REVIEW check runs under the transfer's row lock inside the processor, so a concurrent
 * approve and decline cannot both win: the loser gets 409 {@code not_in_review}.
 */
@Service
public class TransferReviewHandler {

    private final TransferProcessor processor;

    TransferReviewHandler(TransferProcessor processor) {
        this.processor = processor;
    }

    public void approve(UUID transferId) {
        processor.settle(transferId, null, TransferStatus.IN_REVIEW);
    }

    public void decline(UUID transferId, String reason) {
        processor.reject(transferId, null, "declined_by_analyst: " + reason, TransferTelemetry.RejectionStage.REVIEW,
                TransferStatus.IN_REVIEW);
    }
}
