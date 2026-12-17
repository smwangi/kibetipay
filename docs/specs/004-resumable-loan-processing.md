# 004 · Resumable loan end-of-day processing

Owner: lending · Replaces the claim-only `loan-eod` job

## Problem

The old job committed its date claim before accruing penalties and committed each default
separately. A crash could permanently skip a date. Deleting a claim and retrying could charge
customers twice. A claim alone cannot tell us which effects committed.

## Rules

- Use Africa/Nairobi dates. Today's scheduled run becomes due at 00:30. Check every five
  minutes for missed or interrupted dates, oldest first. Stop at the first failure.
- On the first run, include missed days starting after the earliest unpaid due date or from
  existing job history. Preserve old claims as `LEGACY_REVIEW`: never automatically replay
  them or represent them as verified completions.
- A day affects only unpaid instalments strictly past due on that date. Use remaining
  principal **at processing time**, not reconstructed historical balances. Never reopen a
  paid loan. Use the offered daily rate, truncate to minor units and cap total penalty at
  original instalment principal. Only active loans accrue. Apply that day's penalty before
  defaulting when days past due strictly exceed the configured threshold.
- Keep the existing POST response for the requested date. A replay returns `ran=false`.
  Future targets are simulations allowed only in `dev`. Fast-forward changes the simulated
  book, not the clock. Only explicit requests may advance beyond today.

## Recovery

`lending_job_run` owns a checkpoint per date. Lock that row, select the next eligible loan
in ascending UUID order and lock it like a repayment. Recheck eligibility under lock.
Persist the loan, any default event in the transactional outbox, counts and cursor together.
The next transaction can only advance past committed work. Different workers can cooperate;
only the one completing the date reports `ran=true`. There is no lease to expire after a crash.

Failure rolls back the current step. Separately increment the failure count, record the time
and exception type, then propagate the error. Mark unfinished dates `FAILED`. If another worker
has already completed the date, preserve `COMPLETED` and its original completion timestamp.
A lost process leaves `RUNNING`; both `RUNNING` and `FAILED` are resumable. Keep failure history
on completion. This job makes no provider calls, ledger postings or balance adjustments.

## Verification and rollout

Test PostgreSQL contention, failure during default publication, retry after partial progress,
missed days, paid loans, caps, cutoff dates, operator review and profile restrictions.
Reconcile the ledger after the tests. Monitor failed runs and the scheduler's last successful
catch-up. Review the admin history for old claims before treating historical reports as final.

Stop all old workers before migrating. Do not roll back to a claim-only worker with unfinished
dates or delete job rows to retry. Pause processing and roll forward with a compatible worker.
