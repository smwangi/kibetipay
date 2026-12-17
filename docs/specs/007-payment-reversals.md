# 007 · Two-admin reversal of a settled P2P transfer

Priority: P0-4 · Owner: transfer · Uses: WalletApi

## Policy

Correct a completed customer-to-customer transfer in full, in its original currency.
Partial refunds, chargebacks, deposits, loans, system accounts and provider payouts are
out of scope. Never change the original receipt, journal, entries or transfer status.
A replacement transfer, if needed, goes through normal authorization and risk checks.

One authenticated admin requests a reversal with a reason. A different admin reviews
the original reference, parties, amount and reason and approves or rejects with a reason.
Requests reserve no funds. A rejection is final for that request. A fresh request after
rejection needs a new key. Never allow two active requests or two credits for one transfer.

## Invariants

- Derive the parties, amount and original journal ID from the completed transfer, never
  from admin input. Do not accept a partial amount. Keep audit reasons admin-only.
- Scope idempotency keys to actor and operation (request or decision). Identical retries
  return the original receipt, including after a later decision. Reject changed inputs.
- Serialize requests on the original transfer and decisions on the reversal. On approval,
  post `reversal:<transfer UUID>` through the wallet API, debiting the original recipient
  and crediting the sender. Commit the decision, actors, timestamps and journal link with
  the posting. Keep normal wallet locks, freeze and insufficient-funds checks.
- A refused or interrupted posting rolls back the decision and ledger together. The request
  stays pending for explicit review. Never retry a debit automatically or permit overdraft.
  A rejected request posts nothing. Completed and rejected decisions cannot be overwritten.

## Acceptance

Test the admin boundary, independent reviewers, invalid originals, immutable receipts,
duplicate and conflicting keys, competing requests and decisions, concurrent spending,
insufficient funds, and a failure after posting. Check both statements and reconcile after
each case. After backup verification is available, restore a reversed transfer and replay
the decision: both journals and one durable decision must survive without a new posting.
