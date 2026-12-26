# Transfers

This module accepts wallet-to-wallet transfers, evaluates risk asynchronously and exposes caller-scoped transfer history. Its public integration points are [TransferQueries](TransferQueries.java) and [TransferEvents](TransferEvents.java); implementation code is in `internal/`.

## Flow

1. `POST /api/transfers` validates the recipient, amount, transfer limit and required `Idempotency-Key`. The command saves a `PENDING_RISK` transfer and publishes `TransferRequested` in the same transaction. The response is `202 Accepted` with a location to poll.
2. The asynchronous processor calls `RiskApi`. APPROVE settles the transfer: it posts the wallet journal (transfer-specific reference) and marks the transfer COMPLETED in one transaction, under a row lock on the transfer. REVIEW holds the transfer, and REJECT records the rejection. Every status change takes the same lock, so an analyst's approve and decline cannot both win; see [architecture §3](../../../../../../../docs/ARCHITECTURE.md#3-the-transfer-saga).
3. A successful settlement emits `TransferCompleted`, consumed by anomaly, insights and search. Held and rejected events feed search. Modulith's publication registry records listener delivery. Scheduled recovery retries failed deliveries with backoff; exhausted publications need admin review (spec 010).

Retries with the same key and request return the same transfer; changing request details under the same key is rejected. Wallet journal idempotency protects the monetary posting on replay. `app.transfer.max-amount-minor` defaults to 10,000,000 minor units.

## HTTP and operations

`GET /api/transfers` pages through the caller's transfers, sent and received, newest first: `limit` (max 100), optional inclusive `from`/`to` dates (Nairobi time) and `cursor` (the previous page's `nextCursor`, a keyset position). `GET /api/transfers/{id}` and `/ref/{txnRef}` return a transfer visible to that caller.

Customer responses use `CustomerTransferView`: no risk score and no raw failure reason, only a fixed plain-language `statusMessage`. Risk rule names and analyst notes would show a fraudster which thresholds to stay under, so they stay on the admin endpoints (and out of the assistant's tools, whose output the model may repeat). Administrators use `GET /api/admin/transfers/review-queue` and `POST /api/admin/transfers/{id}/approve` or `/decline` for held transfers. All `/api/admin/**` routes require the ADMIN role; other `/api/**` routes require authentication.

The `transfer` table stores lifecycle and idempotency information. Search is an eventually consistent projection, not the source of truth. Test state transitions with `TransferStateMachineTest`; `TransferFlowIntegrationTest` requires Docker for PostgreSQL.

## Full P2P reversals

V19 adds `transfer_reversal` for [two-admin corrections](../../../../../../../docs/specs/007-payment-reversals.md).
Configure two distinct `ADMIN` accounts; the default dev profile has only one. These routes are
admin-only. IDs in the decision and detail routes are **reversal IDs**, not original transfer IDs.

| Under `/api/admin/transfers` | Purpose |
| --- | --- |
| `POST /{transferId}/reversals` | Request a full reversal with `{"reason":"duplicate payment"}`. No funds are held. |
| `GET /reversals` | Oldest 50 pending requests with original reference, parties, amount in minor units, currency and reason. |
| `GET /reversals/{id}` | Review the audit record, including both journal IDs on completion, actors, reasons and timestamps. |
| `POST /reversals/{id}/decision` | A different admin submits `{"decision":"APPROVE","reason":"verified"}` or `REJECT` with a reason. |

Both POSTs require an `Idempotency-Key` of 8–64 letters, digits or hyphens and a nonblank reason
of at most 500 characters. Do not send amounts or actor IDs. Reuse the same key and payload after
a lost response. Keys are scoped to the acting admin and operation. A replay returns the original
command receipt with `replayed=true`; use GET for current state. Conflicting keys, duplicate active
requests, self-review and attempts to change a decision return 409. A rejected request is final,
but a new request with a new key can be reviewed independently.

Only a settled customer transfer can be reversed. Approval debits the recipient for the full
amount and credits the original sender. An insufficient balance or frozen wallet returns 422,
leaves the review pending and moves nothing. Investigate before explicitly retrying or rejecting;
there is no background debit. Check `transfer.reversal` logs and `kibetipay.transfer.reversals`
by status for committed changes. Never delete a journal, key or audit row to retry.

The original customer receipt remains unchanged. Wallet statements show a separate `REVERSAL`;
review notes are never included. Provider refunds and partial reversals are not supported.
