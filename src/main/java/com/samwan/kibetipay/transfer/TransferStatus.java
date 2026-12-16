package com.samwan.kibetipay.transfer;

/**
 * Lifecycle of a transfer. Stored by name ({@code transfer.status}) and returned by name in the
 * API, so renaming a constant is a breaking change for both. Adding one is checked by the
 * compiler wherever a switch over it has no {@code default}.
 */
public enum TransferStatus {
    PENDING_RISK,
    IN_REVIEW,
    COMPLETED,
    REJECTED,
    FAILED
}
