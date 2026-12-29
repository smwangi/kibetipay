package com.samwan.kibetipay.transfer;

import java.time.Instant;
import java.util.UUID;

/**
 * Published integration events. They are the transfer module's public contract: other
 * modules (anomaly, insights) react to them without the transfer module knowing they exist.
 *
 * <p>Events carry primitives and ids only, never entities, so they can later be externalized
 * to Kafka/Service Bus unchanged (Spring Modulith {@code @Externalized}).
 */
public final class TransferEvents {

    private TransferEvents() {
    }

    /** Internal kick-off of the async pipeline (risk, then ledger posting). */
    public record TransferRequested(UUID transferId) {}

    public record TransferCompleted(UUID transferId, String initiatorId, String recipientId,
                                    long amountMinor, String currency, String note,
                                    int riskScore, Instant completedAt) {}

    public record TransferRejected(UUID transferId, String initiatorId, String reason, Instant at) {
        public static final String DAILY_LIMIT = "daily_transfer_limit_exceeded";
        public static final String MONTHLY_LIMIT = "monthly_transfer_limit_exceeded";
    }

    public record TransferHeldForReview(UUID transferId, String initiatorId, int riskScore, Instant at) {}

    /**
     * The ledger refused the posting (for example, insufficient funds or a frozen wallet), so no
     * money moved. Distinct from {@link TransferRejected}, which is a policy decision. {@code reason}
     * is an internal ledger code: never show it to a customer.
     */
    public record TransferFailed(UUID transferId, String initiatorId, String reason, Instant at) {}
}
