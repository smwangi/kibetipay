# 002 · Settle a reviewed transfer atomically

Status: approved · Owner: transfer · Touches: transfer (and how it calls wallet), docs/ARCHITECTURE.md

## Why

A transfer can end up `REJECTED` or `FAILED` although its money moved. The ledger posting and the
transfer's status change run in separate transactions, and nothing locks the transfer between
the status check and the posting.

The path today (`transfer/internal/command`):

1. `TransferReviewHandler.approve` (line 19) and `.decline` (line 24) call `requireInReview`. It
   reads the transfer without a lock and checks that it is `IN_REVIEW`.
2. `approve` calls `TransferProcessor.settle` (line 99). That checks `isTerminal()` without a
   lock, posts `transfer:{id}` to the ledger in the wallet's own transaction, which commits, and
   then marks the transfer `COMPLETED` in a second transaction (line 113). If the transfer is
   terminal by then, it returns `null` without saying anything (line 115).
3. `decline` calls `TransferProcessor.reject` (line 130), which marks the transfer `REJECTED` in
   its own transaction.

Two ways this goes wrong:

- **Approve and decline race.** Two analysts act at once. Both checks see `IN_REVIEW`. Decline
  commits `REJECTED`. Approve then posts the ledger and finds the transfer terminal. Result: money
  moved from sender to recipient on a transfer that says `REJECTED`. `@Version` on `Transfer` does
  not help, because `settle` re-reads the row before updating it.
- **Crash between posting and status update.** The admin path does not go through the outbox, so
  nothing retries it. The transfer stays `IN_REVIEW` with its money moved. A later decline then
  marks it `REJECTED`.

The ledger itself stays balanced in both cases. What breaks is the link between the transfer
record and the money: the customer sees "rejected" while their balance went down.

The automatic path (`process`, `PENDING_RISK` to `APPROVE` to `settle`) has the same gap between
posting and status, but the outbox redelivers the event after a crash, and a replayed posting
completes the transfer. It is not raced by an analyst, because analysts only act on `IN_REVIEW`.

## Goal

A transfer's ledger posting and its move to `COMPLETED` commit in one database transaction, under
a lock on the transfer row. Every status decision on a transfer (approve, decline, fail, hold for
review) takes the same lock. So a transfer can never be `REJECTED` or `FAILED` with a posted journal, and never
`COMPLETED` without one.

## Non-goals

- Changing risk scoring, review thresholds or the analyst API.
- Detecting or repairing transfers that are already inconsistent, in code. A manual check is
  given under "Existing data".
- The same pattern in lending (`LoanDecisionSaga.disburse` already locks the loan row and posts
  inside one transaction).
- A new transfer status such as `SETTLING`. See "Alternatives considered".

## Design

### 1. Lock the transfer row

Add to `TransferRepository`:

```java
@Lock(LockModeType.PESSIMISTIC_WRITE)
@Query("select t from Transfer t where t.id = :id")
Optional<Transfer> findForUpdate(@Param("id") UUID id);
```

### 2. Settle in one transaction

`TransferProcessor.settle(UUID transferId, Integer score, Transfer.Status expected)` runs in one
`TransactionTemplate` call:

1. `findForUpdate(transferId)`. If there is no such transfer, throw
   `DomainException.NotFound("transfer_not_found", ...)`.
2. If its status is not `expected`:
   - review path (`expected = IN_REVIEW`): throw `DomainException.Conflict("not_in_review", ...)`.
     This includes a transfer that is already `COMPLETED`, so a second approve gets 409, as today.
   - automatic path (`expected = PENDING_RISK`): another delivery already decided. Log at debug,
     like `process` does, and return.
3. `wallets.post(new Posting("transfer:" + id, ...))`. `LedgerService.post` is
   `@Transactional` with the default propagation, so it joins this transaction instead of
   committing on its own.
4. `t.complete(journalId, score)` and publish `TransferCompleted`, as today.

Telemetry stays after commit, as today.

**Business failures.** If the posting throws `DomainException.RuleViolation` or `NotFound`
(insufficient funds, frozen wallet, missing wallet), the shared transaction is already marked
rollback-only. Let the exception leave the `TransactionTemplate` so the transaction rolls back,
then catch it outside and call `fail(transferId, code)`, which takes the lock again in a new
transaction. `fail` must only move a transfer that is still in a non-terminal state, as today.
On the review path the approve call still returns normally (204), as today: the analyst sees the
outcome in the transfer's status, and changing the response would change the analyst API.

**Other exceptions** (deadlock, connection loss) propagate, and nothing is committed. On the
automatic path the outbox retries. On the review path the analyst gets an error and can retry
approve.

### 3. Decline, fail and hold for review take the same lock

`reject`, `fail` and `holdForReview` use `findForUpdate` instead of `findById`. `reject` and
`holdForReview` take an expected status like `settle`: the review path's decline requires
`IN_REVIEW` under the lock and throws `Conflict("not_in_review")` otherwise; on the automatic path
a status other than `PENDING_RISK` is logged at debug and the call returns.

`TransferReviewHandler.requireInReview` goes away: the check moves under the lock in `settle` and
`reject`. The API responses stay the same: 204 on success, 409 `not_in_review` if the transfer is
no longer in review, 404 if it does not exist.

### 4. Lock order

Every path takes locks in this order: transfer row, then the ledger's reference advisory lock,
then wallet rows (already ordered by id inside `LedgerService`). Nothing locks a transfer row
after a wallet row, so this adds no deadlock cycle. A decline that arrives while an approve is
posting waits for the approve to commit, then sees `COMPLETED` and gets 409.

### 5. What does not change

- No external call runs inside the new transaction. `risk.assess` (which may call the model for
  an explanation) still runs in `process`, before `settle`.
- The outbox, `TransferRequested` handling and the customer-facing API are unchanged.
- No schema change and no migration.

## Alternatives considered

- **A `SETTLING` status, committed before posting.** Approve claims the transfer, posts in a
  separate transaction, then completes it. Decline refuses anything not `IN_REVIEW`. It keeps the
  ledger in its own transaction, but adds a status customers could see, and needs recovery for
  transfers stuck in `SETTLING` after a crash. More moving parts for the same guarantee.
- **Decline checks the ledger for `transfer:{id}` first.** Needs a new `WalletApi` query, and still
  leaves a window between the check and the posting unless both take a lock. Doesn't fix the crash
  case on its own.

## Existing data

Run this manually against a database to find transfers that are already inconsistent. It reads
both modules' tables, so it is an operator query, not application code:

```sql
SELECT t.id, t.status, j.id AS journal_id
FROM transfer t
JOIN wallet_journal j ON j.reference = 'transfer:' || t.id
WHERE t.status IN ('REJECTED', 'FAILED', 'IN_REVIEW', 'PENDING_RISK');
```

Any rows found need a manual decision (reversal journal or status correction). This spec does
not fix them.

## Acceptance criteria

1. Approve and decline run concurrently on the same `IN_REVIEW` transfer, many times. Every run
   ends either `COMPLETED` with one `transfer:{id}` journal, or `REJECTED` with none. The loser gets
   409 `not_in_review`. Never `REJECTED` with a journal.
2. A failure after the posting but before commit leaves the transfer `IN_REVIEW` with no journal,
   and approve can then be retried successfully. Test it with a test-only synchronous listener on
   `TransferCompleted` that throws once. It runs inside the transaction and rolls it back.
3. Approve with insufficient funds: the transfer ends `FAILED` with no journal and no balance
   change.
4. Approve twice in a row: the first returns 204, the second 409 `not_in_review`, and money moves
   once.
5. Two concurrent approves: exactly one posting, the transfer is `COMPLETED`, and the other
   approve gets 409 `not_in_review`.
6. After the concurrent tests the ledger invariants hold, checked with SQL in the test (as
   `RepaymentConcurrencyIntegrationTest` does), because `LedgerReconciliation` is internal to the
   wallet module: every wallet's balance equals the sum of its entries, all entries sum to zero,
   and a transfer is `COMPLETED` if and only if a `transfer:{id}` journal exists.
7. The automatic path is unchanged: `TransferFlowIntegrationTest` and
   `TransferConcurrencyIntegrationTest` pass.
8. `docs/ARCHITECTURE.md` §3 says the posting and the `COMPLETED` update now commit in one
   transaction, and its crash-recovery paragraph matches.
9. `mvn -B -ntp verify` passes. The new concurrency tests are tagged `financial`.

Test set-up: `app.risk.approve-below=0` sends every transfer to review, the way
`TelemetryOutageIntegrationTest` overrides risk properties. Reuse `support/Race` for the
concurrent runs.

Against the AGENTS.md test list for money-moving features: success and insufficient funds (1, 3),
duplicate request (4), concurrency (1, 5), ledger and balance agreeing (6). "Provider timeout,
then retry" does not apply: no provider is called on this path.

## Decisions

1. **The transfer and wallet modules share one transaction for settlement.** `transfer` holds its
   row lock while the wallet module posts. It is the same database and the same pattern lending
   uses for disbursement. The `SETTLING` status was rejected: it adds a status customers can see
   and needs recovery for transfers stuck in it after a crash.
2. **On the automatic path, a transfer that is no longer `PENDING_RISK` is logged at debug**, the
   same way `process` logs an already-decided transfer, and settlement returns without error.
