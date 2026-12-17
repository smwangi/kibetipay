# 006 · Recover uncertain wallet collections without resubmitting

Priority: P0-3 · Owner: mobilemoney · Scope: backend and offline simulator only

## Invariants

- A submission timeout is not a failure. Keep `UNKNOWN` or an interrupted `SUBMITTING`
  unresolved until the provider supplies evidence. Never infer settlement from a local
  request, an acknowledgement, elapsed time, a missing record or an imported statement.
- Query the original provider by the collection UUID sent as its idempotency key, even
  when the acknowledgement was lost. Never repeat a collection request. Neither provider
  operation runs in a database transaction. Client retries return the original collection.
- Verify provider, key, request ID when known, amount, currency and outcome. A verified
  pending result can restore a missing request ID. Only confirmed success with a receipt
  can credit the wallet. Confirmed rejection or failure must not credit it.
- Recheck under the collection lock. Callbacks and queries share settlement, the journal
  reference and the transactional event. Never regress a terminal state or book a receipt
  twice, including receipts already in suspense.

## Operations

Every five minutes check `UNKNOWN` and `SUBMITTING`/`PENDING` older than 30 minutes.
Reserve up to 50 checks per pass in PostgreSQL, at most three per collection, at least
five minutes apart. A crash after reservation consumes the attempt, not the payment.
Do not reset the age of an unresolved collection on each check.

Admins can list unresolved collections and check one by ID even after exhaustion.
They cannot supply a result or override the provider. Expose no phone numbers or client
keys in the queue. Preserve existing customer APIs. No payouts, web changes or real provider.

## Acceptance

Exercise lost acknowledgements, interrupted submissions, missing or mismatched evidence,
provider outages, late callbacks, concurrent workers, exhaustion, admin authorization and
manual recovery. Verify exactly one journal and event on success, no credit on failure
or uncertainty, and reconcile the ledger. Restarting the simulator must not invent evidence.
