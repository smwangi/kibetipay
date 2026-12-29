# 026 · Rehearse API rollback on the upgraded database

Scope: a quality gate for the self-hosted sandbox, not an automated deployment or restore.

## Release contract

Run [Deployment rollback](../../.github/workflows/rollback.yml) on every PR to `master`
and on demand. Compare the PR's immutable base commit with the tested merge commit.
For a release rehearsal, dispatch on the candidate ref with the full SHA of the
previously deployed release. Never substitute a moving branch for the previous SHA.

Build each commit's API Dockerfile once. Start the previous image, the candidate
and **the original previous image** in sequence, stopping each writer before the
next starts. Require production readiness each time. Keep one private, disposable
PostgreSQL 17 pgvector database throughout; use no deployment environment files,
host ports, shared volumes, real users, provider calls or external AI.

## Acceptance

- The previous API opens two synthetic KES wallets and deposits 100.00. The candidate
  applies its migrations normally, sees the deposit and settles a 12.34 transfer.
- The previous API must read the candidate's completed receipt and return its original
  ID and reference on identical retry. Balances stay 87.66 and 12.34, with exactly
  two journals and four unchanged entries. A new 12.34 transfer must also settle.
- Require clean admin reconciliation and independent ledger checks throughout.
  Preserve candidate Flyway history. Never disable validation, repair history,
  undo migrations, reset the database or skip an incompatible release.
- Fail on unavailable releases, readiness or settlement timeouts, unexpected state,
  or failed cleanup. A failure blocks deployment pending investigation; see the
  [operator procedure](../../deploy/README.md#api-release-and-rollback).
