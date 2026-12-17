# 016 · P2P transfer disputes

Priority: P1-8 · Owner: transfer · Backend API only · Migration: V25 (merge after V24)

## Policy

Either authenticated party may open **one case for the lifetime of a transfer**. The
transfer must be `COMPLETED`, have a settlement journal, and have two different
non-system parties. A dispute is a support record, not a financial instruction.
Opening, claiming and resolving do not change the original transfer, wallets or
ledger, reserve money, request a reversal, contact a provider or publish a payment
event. Any correction is a separate, independently authorized operation under
[spec 007](007-payment-reversals.md). Resolution does not promise a refund.

`OPEN → CLAIMED → RESOLVED` only. An admin claims an open case; only the claiming
admin can resolve it. There is no overwrite, reassignment, reopening or automatic
resolution. Each step records the authenticated actor, server time, reason and
idempotency key in one transaction. These three single-use steps form the audit
history. Opening locks the participant's original transfer; staff commands lock
the case. Database uniqueness protects both one-case-per-transfer and concurrent
key reuse across targets.

## Contract

- All POSTs require `Idempotency-Key` (8–64 ASCII letters, digits or hyphens)
  and a JSON object containing only `reason` (nonblank, max 500 characters).
  Use opaque keys, never personal data. A 200 receipt contains `id` (case ID),
  `transferId`, the status reached by that command, and `replayed`. If a response
  is lost, retry the same target and exact reason with the same key. Keys are scoped
  to the authenticated actor and operation. A replay returns the original status,
  even after later transitions; use GET for the current status. Changed commands
  using a consumed key conflict. Failed commands consume no key.
- `GET /api/transfers/{transferId}/dispute` returns only `id`, `transferId`,
  `status`, `openedAt` and `resolvedAt` for either party. No actors or free text.
  Nonparticipants and missing records return 404; ineligible transfers, duplicate
  cases, wrong owners and invalid transitions return 409. Invalid bodies or keys
  return 400. Authentication is required; `/api/admin/**` requires `ADMIN`.
- Staff queue: `GET /api/admin/transfers/disputes?status=OPEN&limit=20`.
  Filter by `OPEN` (default), `CLAIMED` or `RESOLVED`. Newest first, max 100;
  pass `nextCursor` as `cursor` with the same filter for the next page. Only the
  staff detail endpoint returns reasons. Keys are never returned. Treat reasons
  as confidential, untrusted text, including in database backups. Never paste
  them into logs, metrics, model prompts, public notes or payment references.

## Operations example

Use synthetic accounts in a local sandbox. Set `TRANSFER` to a completed P2P
transfer UUID, `PARTY` to the sender or recipient username, and `STAFF` to an admin
username. `curl -u` prompts for the corresponding demo password. Use fresh keys
for new work, and copy `id` from the open receipt or queue into `CASE`.

```sh
api=http://localhost:8080/api
curl -u "$PARTY" "$api/transfers/$TRANSFER/dispute" \
  -H 'Idempotency-Key: case-open-001' --json '{"reason":"Unexpected demo payment"}'

queue=$api/admin/transfers/disputes
curl -u "$STAFF" "$queue"
curl -u "$STAFF" "$queue/$CASE"
curl -u "$STAFF" "$queue/$CASE/claim" \
  -H 'Idempotency-Key: case-claim-001' --json '{"reason":"Assigned for receipt review"}'
curl -u "$STAFF" "$queue/$CASE/resolve" \
  -H 'Idempotency-Key: case-resolve-001' --json '{"reason":"Demo receipt verified"}'
curl -u "$PARTY" "$api/transfers/$TRANSFER/dispute"
```

On a conflict, inspect current status before acting; do not force a transition,
edit the database, or initiate a financial correction as a retry. Verify the
staff record contains all three actors, times and reasons and that both parties'
original statements and balances are unchanged.
