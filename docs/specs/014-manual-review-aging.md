# 014 - Manual review queue aging

P1-6 | Transfer and lending | V23

Measure the unpaged queue, not the first API page. Every minute sample `IN_REVIEW`
transfers and loans and `PENDING` transfer reversals. Start the clock on entry to
review, not at origination: transfer `updated_at`, loan `review_started_at`, reversal
`requested_at`. Pre-V23 loans already under review have no reliable entry timestamp;
use migration time as a lower bound. Upgrade loan writers together. An older writer
that leaves a timestamp missing must not make the queue appear young.

In Prometheus, use `max by (queue) (kibetipay_review_pending)` for depth and
`max by (queue) (kibetipay_review_oldest_seconds)` for age across replicas sharing
one database. Queue values are `transfer`, `loan`, `reversal`. An empty queue reads
zero. Both gauges return NaN before the first successful refresh, immediately on
failure and two minutes after the last successful read began, even if the next
read or scheduler stalls. Do not sum replicas or add actor, customer or request labels.

`max` ignores NaN when another replica reports a number. Before declaring a queue
healthy, check both raw gauges for **every expected replica** of that database.
For each queue and gauge, compare the deployment's expected `(job, instance)` set
against targets with `up == 1` and a finite, nonnegative sample scraped within
two scrape intervals. Use `unless on (job, instance)` to find expected replicas
missing from that valid set. Treat any difference or missing inventory as unknown,
even if the maximum is zero. Do not derive the expected set from the gauges or
`up` alone: a target can disappear from discovery.

An increasing age calls for inspection of the relevant admin queue, never automatic
approval or expiry. Use `GET /api/admin/transfers/review-queue`,
`GET /api/admin/lending/review-queue` or `GET /api/admin/transfers/reversals`.
The loan list sorts by `applied_at` and omits `review_started_at`. The transfer
list returns only the first 50 by `created_at`, not `updated_at`. Neither reliably
identifies the oldest review; it may be absent from the transfer list. Reversals
return the first 50 by `requested_at`. To confirm the oldest item, compare review
entry times across all pending rows using authorized read-only database access.
Check that resolving it removes it on the next sample.
