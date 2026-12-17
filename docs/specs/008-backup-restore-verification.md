# 008 · Verify every local PostgreSQL backup

Priority: P0-5 · Scope: self-hosted Compose deployment and synthetic CI only

## Invariants

- Opt in to a daily local custom-format dump. Keep seven days of verified backups.
  Protect archives like the database. No secrets in scripts, logs or CI artifacts.
- Validate SHA-256 and restore **each** candidate into a new disposable PostgreSQL 17
  pgvector container with no network access, host mounts or reused database volume.
  Never accept a restore destination or modify the source database.
- Require the wallet schema, the operating currency's float account, balanced single-currency
  journals, matching entry currencies, and stored balances equal to signed entries including
  accounts with no entries (zero opening balances). Reconcile totals per currency.
- Publish only after success. Fail visibly and retain prior backups on dump, integrity,
  restore or reconciliation failure. Expire only this job's verified sets.

## Acceptance

Rehearse on a populated synthetic book in CI using the project's migrations. Prove corruption
and ledger drift are detected, unsuccessful runs don't prune, and unrelated files survive
retention. Document scheduling, alerting, isolated recovery, local-only limitations and
recovery objectives. No changes to the application schema or automatic recovery of a running site.
