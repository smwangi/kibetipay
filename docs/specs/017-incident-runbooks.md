# 017 - Payment incident runbooks

P1-9 | Sandbox operations | Applies to the [self-hosted deployment](../../deploy/README.md)

## Take control

The first responder owns the incident until another named operator acknowledges handoff.
Record UTC start, last known good time, deployed commit and migration, triggering signal,
scope, affected internal IDs, actions with times, and next check. Keep evidence private:
no credentials, raw request bodies, keys, phone numbers or entire log exports in tickets.
Use synthetic data only. The [Grafana rules](../../observability/grafana/provisioning/alerts.yaml)
do not guarantee delivery; confirm someone is watching.

* **Integrity at risk** (mismatch, duplicate movement, uncertain restore): immediately
  involve the ledger owner. Suspend new writes and automatic recovery before investigating.
  On the single-host deployment stop `web` and `api` in the affected Compose project,
  leaving PostgreSQL and its volume intact. Do not restart just to call an admin endpoint:
  startup may redeliver work. Inspect retained evidence or a separate offline restore first.
* **Degraded** (stuck work, missing telemetry, slow responses): assign the affected module
  owner. Reassess within 15 minutes; escalate immediately if integrity becomes uncertain.
  Separate missing telemetry from missing business activity. Check API readiness, PostgreSQL
  health, disk, connection pool and recent deployments before changing anything.

## Triage and recovery

Use administrator routes only from the internal network, not the public web proxy. Resolve
the cause first. A timeout is not permission to repeat a payment with a new key.

| Trigger | Investigation and permitted recovery | Evidence to close |
| --- | --- | --- |
| Ledger mismatch | Preserve `ledger.reconciliation.mismatch` samples by check and subject. Compare both journal legs, signed entry sum, account currency and trial balance. Never edit a balance or entry. A [two-admin reversal](007-payment-reversals.md) corrects a valid but mistaken transfer, **not** ledger corruption. Escalate corruption for a reviewed repair or isolated restore. | After safe resumption, `POST /api/admin/ledger/reconciliation` has all four counts zero and no samples. Confirm the next scheduled pass is also clean. |
| No reconciliation for 15 minutes | Check `ledger.reconciliation.error`, scheduler health and database availability. With writers safe, run the same admin check. A missing sample is not zero. | Fresh timestamp, zero mismatches and a subsequent scheduled run. |
| Unknown transfer or rising failure ratio | Correlate `transfer.processing.error`, `transfer.failed` and `transfer.completed` by transfer ID. Distinguish a terminal refusal from pending delivery and `GET /api/admin/transfers/review-queue`. Check locks and failed listeners. Do not bypass risk review, fabricate an event or resend with a new key. | For a completed transfer verify one original journal; for a failed or rejected transfer verify no settlement. Confirm reconciliation and that the backlog is draining. |
| Unknown or stale collection | Page through `GET /api/admin/mobile-money/collections/unresolved`. Check the original UUID with `POST /api/admin/mobile-money/collections/{id}/check` when evidence exists. On 409 or 503 preserve the case. Never resend the prompt, fabricate a receipt or credit manually. | Matching terminal evidence and at most one credit. Unresolved items still need an owner, including after the [automatic budget](006-provider-timeout-recovery.md) is exhausted. |
| Provider mismatch | Inspect `GET /api/admin/mobile-money/reconciliation` and open suspense together. Match direction, amount, currency and receipt. [Suspense](../../src/main/java/com/samwan/kibetipay/mobilemoney/README.md#suspense) posts funds; it is not an alert acknowledgement. | Explain each exception against evidence and reconcile suspense to unallocated items. |
| Stalled loan job | Review `GET /api/admin/lending/jobs/eod` and `loan.eod.failed`. Preserve checkpoints; after fixing the cause let the scheduled pass resume, or use the [same due date](004-resumable-loan-processing.md). Do not replay legacy claims. | Due dates completed in order; any legacy review has a named owner. |
| Commission failure | Correlate `commission.posting.failed` with the repayment and establish whether the transaction committed. Check original receipt, journal and commission allocation. Correct the cause; retry only the identical request with its original key. Never separately credit an agent. | One collected repayment, matching revenue split and a clean ledger, or confirmed rollback without any posting. |
| Failed or missing backup | After 25 hours without a verified publication, inspect scheduler, capacity, lock and verifier failure. Protect previous archives and review the [recovery procedure](../../deploy/README.md#recovery-drill-and-cutover). Never restore over a running site. | Verify a new set in isolation. Record latest recoverable time, actual loss window and elapsed recovery time. |

## Handoff and rehearsal

Before reopening traffic, confirm one writer group, check readiness, establish outstanding
work and reconcile. Watch at least one normal five-minute cycle. Record closure time,
evidence, residual risk, owner and due date for prevention work. Never remove schema or
idempotency records to roll back a release.

Rehearse with `.github/scripts/rehearse-backup.sh` from the repository root. It creates
isolated databases and deliberately exercises corrupt archives and ledger drift. The
responder must distinguish the failures, explain why the previous good backup survives
and record recovery time. Do not inject faults into the deployment.
