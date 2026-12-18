# 021 - Account and transaction lifecycle policies

P1-13 | Sandbox policy, not an authorization to add new state changes

Use the owning module's record for decisions. A search hit, notification, cached
balance, timeout or missing browser response is not proof of settlement. Preserve
the originating identity, currency, idempotency record and financial history.

## Accounts

* **Customer identity:** provisioning and access are separate from wallet ownership.
  Do not reassign a username to another person. Deactivating access does not settle
  pending transfers, cancel a debt or release an account balance.
* **Wallet:** an `ACTIVE` wallet accepts eligible credits and funded debits. `FROZEN`
  blocks both, including compensating postings. No silent exception for an administrator.
  Preserve statement history. There is no supported public freeze, unfreeze, dormancy
  sweep or hard-close operation. Do not simulate one by editing a row.
* **Agent:** `SUSPENDED` is not a wallet status. Do not assign new business to a
  suspended agent. Escalate servicing of existing loans and outstanding cash separately;
  suspension is neither forgiveness nor authorization to transfer float.
* **Exit requests:** route to an administrator. Check open reviews, unknown collections,
  disputes, suspense, loan exposure, commissions and nonzero balances before considering
  closure. Resolve through the owning workflows, reconcile and retain the audit trail.
  If any obligation or ownership is uncertain, hold the request for review. A future
  close command needs its own authorization, concurrency guards and retention policy.
  No automatic expiry, forfeiture, identifier recycling or data purge is authorized.

## Transactions

| Record | Open states and decision authority | Finality |
| --- | --- | --- |
| P2P transfer | `PENDING_RISK` waits for the decision process. `IN_REVIEW` requires an explicit analyst decision; approval still checks wallet rules. | On the atomic settlement path, `COMPLETED` has a settlement journal and `FAILED` and `REJECTED` do not. Older `FAILED` or `REJECTED` transfers may have a posted journal; run the [existing-data check](002-transfer-review-atomic-settlement.md#existing-data) before relying on status. Do not reopen a terminal record. |
| Reversal | A separate `PENDING` request places no hold. A different admin approves or rejects. A refused posting leaves the request pending. | `REJECTED` closes only that request. `COMPLETED` links a new compensating journal and bars another reversal. Original status and entries never change. |
| Mobile collection | `SUBMITTING`, `PENDING` and `UNKNOWN` need matching evidence. A timeout, missing record or exhausted check budget is not a decline. | `REJECTED` or `FAILED` posts no credit. `COMPLETED` requires a matching receipt and one deposit. Investigate contradictory evidence; never overwrite a terminal result. |
| Offer and loan | The borrower accepts or declines `OFFERED`. `APPLIED` can go to `IN_REVIEW`, `DECLINED` or `ACTIVE`. A reviewer must still satisfy disbursement checks. | `DECLINED` never disburses. `DEFAULTED` still accepts repayments and blocks new borrowing. Only full repayment closes the debt as `REPAID`; missed dates cannot reopen it. |
| Repayment | The borrower pays from their wallet or an authorized collector records cash against their float. Apply the agreed allocation under the loan lock. | A replay preserves the posted allocation, but `outstanding` and `loanClosed` reflect the current loan and may differ from the original receipt after another payment or penalty. Never send a second collection to recover a receipt or infer an old receipt from today's balance. |

## Resolving uncertainty

1. If the send response was lost, retry `POST /api/transfers` with the original identity,
   `Idempotency-Key` and unchanged request to recover `transferId` and `txnRef`.
   Use either identifier to check `GET /api/transfers/{id}` or `GET /api/transfers/ref/{txnRef}`.
   If the key is also lost, reconcile against the caller's `GET /api/transfers` history
   instead of guessing a replacement key.
2. Route pending reviews to the owner. Age is an escalation signal, never approval,
   automatic denial or a deadline for deleting records. For a collection use
   [status inquiry](006-provider-timeout-recovery.md), not submission.
3. Distinguish a dispute from a correction. A dispute alone does not move funds.
   Use [full P2P reversal](007-payment-reversals.md) only for eligible completed sends.
   No partial refund, forced overdraft, payout or loan write-off is implied.
4. After an interruption, compare the original record, journal references and statement
   and run reconciliation. Preserve evidence and escalate unexplained differences.
