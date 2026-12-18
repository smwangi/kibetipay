# 010 · Recover failed outbox deliveries without restarting

## Scope

P1-2. A committed event can have multiple listeners. Recover **one publication** (one event
for one listener), never republish the domain event to all subscribers or repeat the business
request. Delivery remains at least once: listeners must still guard their own effects.
No broker, second queue, new schema, real money or customer data.

## Recovery policy

Spring Modulith 2.2's JDBC `event_publication` table in update mode is the source of truth.
The registry owns all transitions, delivery attempts, timestamps and completion. The application
reads metadata for operations only. Unconditional restart replay is off so that restarts never
reset the budget or skip a delay.

- Modulith's staleness monitor checks every minute and marks `PUBLISHED`, `PROCESSING`
  and `RESUBMITTED` work stale after 15 minutes since the latest submission. This recovers a
  crash even if a listener never returned. A listener running longer can overlap a retry.
- Every minute (`app.outbox.recovery-cron`), resubmit up to 50 eligible `FAILED` publications
  oldest first. The original submission is attempt 1. Wait at least 1, 2, 4 and 8 minutes
  respectively from the last submission before
  attempts 2–5. A fifth failure remains `FAILED`, visible but excluded from automatic retry.
  Never abandon or delete it. A PostgreSQL transaction advisory lock excludes overlapping
  recovery and manual selection across instances; each registry claim commits independently.
- Page through retryable metadata by `(publication_date, id)` and load payloads only for
  selected IDs. An unreadable publication consumes one attempt and returns to `FAILED`
  without blocking later work. No client receives serialized events, listener arguments or errors.
- Daily at 03:00 UTC (`app.outbox.retention-cron`), delete **completed only** via the registry,
  measured from completion, not publication, after 30 days. Never prune failed, abandoned or
  in-flight rows. Set either cron to `-` to disable that job.

## Operator workflow

`kibetipay.outbox.oldest.outstanding.age` (Prometheus `kibetipay_outbox_oldest_outstanding_age_seconds`)
is sampled every 30 seconds from the earliest original publication with no completion date.
Includes exhausted work; zero when empty. Scrapes do not query the database.

1. With `ROLE_ADMIN`, `GET /api/admin/outbox/failed?limit=50` returns newest-first `items`
   and `nextCursor`; pass it as `cursor` for the next page. Limit is clamped to 1–100.
   Each item has `id`, `eventType`, `listenerId`, `publicationDate`, `lastAttemptAt`, `attempts`
   and `exhausted`. Anonymous requests get 401 and other users 403.
2. Diagnose and correct the listener or dependency first. `POST /api/admin/outbox/failed/{id}/replay`
   (no body) accepts one failed publication, even during backoff or after exhaustion. It consumes
   a further attempt without resetting the counter. `202` means accepted, not successful.
   `404` means no such replayable failure, `409` means busy; refresh before retrying.
3. Inspect the failed list again after delivery; a new failure remains reviewable. A missing,
   completed or in-flight publication is never explicitly replayed.

## Verification

`OutboxRecoveryIntegrationTest` uses disposable PostgreSQL 17, a synthetic transactional event,
the real JDBC registry and secured HTTP requests. Verify one-shot failure and recovery in the
same context, concurrent sweeps, stale vs fresh work, backoff and exhaustion, restricted review,
target-only replay, oldest age and completed-only pruning. Real `TransferRequested` deliveries
exercise a failed first attempt and a stale retry overlapping the original delivery. Both must
complete on attempt 2 with one journal and wallet balances matching the ledger. Run alongside
`ModularityTests`.
