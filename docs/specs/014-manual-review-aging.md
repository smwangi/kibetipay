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
zero. Missing samples, NaN or a failed refresh mean unknown, never a clean bill of
health. Do not sum replicas or add actor, customer or request labels.

An increasing age calls for inspection of the relevant admin queue, never automatic
approval or expiry. Use `GET /api/admin/transfers/review-queue`,
`GET /api/admin/lending/review-queue` or `GET /api/admin/transfers/reversals`.
Check that resolving the oldest review removes it on the next sample.
