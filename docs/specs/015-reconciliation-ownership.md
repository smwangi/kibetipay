# 015 · Ownership of ledger reconciliation findings

Priority: P1-7 · Owner: wallet · Migration: V24

For deployments that applied V25 before V24, follow the
[one-time upgrade check](../../deploy/README.md#operating-it) before starting new writers.

## Policy

Treat each failing ledger check (`unbalanced_journal`, `balance_drift`, `entry_currency`,
`trial_balance`) as one incident, not one per sampled subject or scan. Scheduled and manual
runs open a case on a positive count and refresh existing open cases, including zero counts.
Preserve the original ID, opening time and owner across observations. A clean scan alone
does not close a case. A failure after closure opens a new, unclaimed case.

An authenticated admin claims a case for themselves. Only that owner can close it, after
the server reruns reconciliation and observes zero mismatches for **that check**. Other
checks keep their own lifecycle. There is no override, assignment to another user, automatic
repair, or change to any balance, journal or ledger entry. Investigate the cause separately.

## HTTP contract

All routes below are admin-only under `/api/admin/ledger/reconciliation`.

| Method and suffix | Result |
| --- | --- |
| `POST` (no suffix) | Existing report: `checkedAt`, `mismatches`, `samples`. |
| `GET /cases` | Open cases, newest first. Use `closed=true` for closed cases and `cursor` for the next page. |
| `GET /cases/{id}` | Opening and latest check times, latest count, check name, owner, claim and closure times. |
| `GET /cases/{id}/history` | Newest events first. Pass the last `sequence` as exclusive `before` for older events. |
| `POST /cases/{id}/claim` | Claim an unowned open case; return the case. |
| `POST /cases/{id}/close` | Verify and close; return the case, or `409 check_still_failing` with the case still owned. |

Both lists default to 50 records (`limit` 1–100). Both commands require only
`{"reason":"..."}` (nonblank, at most 500 characters; no personal data). Invalid bodies
return 400, missing cases 404, conflicting claims, non-owner closure or closed cases 409.
Reasons and actors are stored in case history, not in ledger data or metric labels.

## Consistency and acceptance

- Serialize runs across instances with a transaction advisory lock taken before scanning.
  A partial unique index also enforces one open case per check. Use row locks for claims
  and owner verification. Do not lock ledger rows or block postings.
- Write the case and its events together. Retain counts, times, claim and closure reasons,
  including a refused closure after a dirty recheck. A failed scan or failed write rolls
  back; it cannot produce a verified closure. Keep the existing bounded samples in the
  report only, not the case history.
- Test against PostgreSQL: concurrent scans, claims and closures; admin authorization and
  input validation; a stale clean report followed by a new mismatch; independent checks;
  recurrence without erasing old history; unchanged ledger contents and report shape.
