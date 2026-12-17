# KibetiPay

Wallet and P2P transfer platform with AI features, built to learn system design.
Not a live payment system: never connect it to real money or real customer data.

## Stack
- Java: 25 (Temurin in CI)
- Spring Boot: 4.2.0, Spring Modulith 2.2.0, Spring AI 2.1.0 (Google Gemini)
- Build tool: Maven 3.9+. No Maven wrapper in the repo.
- Database and migrations: PostgreSQL 17 with pgvector, Flyway migrations in `src/main/resources/db/migration` (do not use Supabase). OpenSearch is an optional read model, never the source of truth.
- Messaging: no broker. In-process Spring Modulith events with the JDBC event publication registry as a transactional outbox.

## Commands
Integration tests use Testcontainers and need Docker running.
- Build: `mvn -B -ntp verify`
- All tests: `mvn test`
- Money-invariant tests only: `mvn test -Dgroups=financial`
- One test class: `mvn test -Dtest=LedgerConcurrencyIntegrationTest`
- Run locally: `mvn spring-boot:run` (the `dev` profile is the default, and Docker Compose starts Postgres, OpenSearch and Grafana)

## Parallel work with Git worktrees
Use a separate Git worktree, branch and PR for each independent task running in parallel.
Keep a single task in its current checkout. Sequence work that depends on an unmerged change
or would require competing edits to the same code.

1. Check `git status -sb` and `git worktree list`. Preserve local edits and reuse an existing
   task worktree rather than switching branches in another session's checkout.
2. Fetch once with `git fetch origin`. Start independent branches from the same updated
   `origin/master` commit. For example, from the main checkout:
   `git worktree add --no-track -b feat/payment-reversals ../kibetipay-payment-reversals origin/master`.
3. Give each session its own worktree path and scope. Coordinate spec numbers, Flyway versions
   and shared files before editing. Run edits, tests and Git commands in the assigned worktree.
   Worktrees do not isolate ports or databases: use Testcontainers or separate Compose project
   names, host ports and volumes. Never restore a backup over another task's database.
4. Verify each branch independently. After one PR merges, update overlapping branches from
   `origin/master` and rerun affected tests. Verify combined behavior when the features interact.
5. After merge, confirm the worktree is clean and no session is using it. From another checkout,
   use `git worktree remove <path>` without `--force`. Never discard uncommitted work.

## Java formatting and readability
Apply these defaults to Java source and tests. Follow the project's configured formatter where it differs.
- Use 4 spaces per indentation level, UTF-8, LF line endings and no trailing whitespace.
- Aim for 120 columns. Wrap long argument lists and method chains consistently.
- Use explicit, sorted imports. No wildcard imports.
- Put opening braces on the same line and always use braces for control flow.
- Write one statement per line. Separate logical steps with blank lines.
- Avoid nested ternaries. Prefer explicit branches for business decisions.
- Prefer Spotless with Palantir Java Format for new formatter setups. Verify JDK compatibility first.
  When configured in Maven, use `mvn spotless:apply` locally and `mvn spotless:check` in CI.
- Keep unrelated formatting out of feature changes. Put bulk formatting in a separate, behavior-neutral commit.

## Architecture
- Modular monolith. Don't split out services unless I ask.
- Modules (`com.samwan.kibetipay.*`): wallet, transfer, risk, anomaly, insights, assistant, agent, mobilemoney, lending, notification, search, customer. `shared` is the open kernel (Money, errors, security, paging).
- `ModularityTests` enforces module boundaries and fails the build on violations.
- A module uses another only through its public interface or events.
- A module never reads or writes another module's tables.
- The payment-provider simulator runs inside the main app, not as a separate service. `SimulatedMobileMoneyGateway` implements the `MobileMoneyGateway` port and is registered as a `@Fallback` bean in `MobileMoneyConfig`, so it is used whenever no real provider adapter is configured (none exists yet). In the `dev` profile, `POST /api/admin/mobile-money/simulator/collections/{id}/result` plays the provider's callback, to test success, failure and replays.
- DDD/CQRS: pragmatic, per module, not framework-wide. Follow the style of the module you're in:
  - Rich JPA aggregates with state guards only where invariants need them: `wallet` (WalletAccount, Journal, LedgerEntry), `transfer` (Transfer), `lending` (Loan, Installment), `risk` (RiskAssessment). Writes go through the aggregate; it enforces state transitions and no-overdraft.
  - Light CQRS: the write side uses JPA aggregates and pessimistic locks; the read side uses plain SQL (`JdbcClient`) returning records. `transfer` splits this into `internal/command` and `internal/query` packages; `wallet` and `lending` do it inside the module without separate packages.
  - Other modules (agent, mobilemoney, anomaly, insights, notification, customer) use `JdbcClient` directly, with no entities. Don't introduce aggregates there unless a task needs invariants that SQL constraints can't hold.
  - Read models built from events (`insights`, `anomaly`, `search`) belong to the module that builds them.
  - One database, no event sourcing, no separate read database.

## Money rules
These are not negotiable. If a task conflicts with one, stop and ask.
- Never use `double` or `float` for money. Use `BigDecimal` or integer minor units, always with a currency.
- Every money-moving write needs an idempotency key. Same key and same request returns the original result. Same key with a different request is an error.
- A transfer's debit and credit commit in one database transaction.
- Ledger entries are append-only. Correct mistakes with a reversing entry.
- A wallet balance must always equal the sum of its ledger entries.
- Guard balances against concurrent updates, and lock wallets in a consistent order.
- Don't call external providers inside a database transaction.
- A provider timeout means "unknown", not "failed". Check status before retrying.

## AI features
- AI output is advice. It never moves money or changes a balance directly.
- If a model call fails or times out, fall back to defined rules. Never approve silently.
- Don't send personal data to a model unless the spec allows it.

## Tests
Every money-moving feature needs tests for:
- Success and insufficient funds
- Duplicate request with the same idempotency key
- Concurrent transfers from the same wallet
- Provider timeout, then retry
- Ledger and balance still agreeing afterwards

## Done means
- It matches the spec in `docs/specs/`.
- All tests pass.
- Schema changes have a migration.
