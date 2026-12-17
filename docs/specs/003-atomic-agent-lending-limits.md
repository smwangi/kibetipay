# 003 · Enforce agent lending limits at disbursement

Status: approved · Owner: lending · Touches: agent, lending

## Why

Two borrowers can qualify against the same remaining agent capacity. The early check in
`LoanDecisionSaga.decide` is outside the disbursement transaction. Locking separate loans does
not prevent both from passing it, and an analyst may approve a loan days after that check.

## Invariant

Disbursement must not raise an originating agent's outstanding principal above its lending
limit. Count unpaid principal on that agent's `ACTIVE` and `DEFAULTED` loans, not interest,
fees, penalties or a sub-agent's book. Equality is allowed. Offers and reviews do not reserve
capacity. Only committed principal repayments free it.

## Design

- Keep eligibility and pre-risk checks as early refusals. Do not hold locks during scoring.
- For automatic and reviewed disbursements, lock the loan and check its state first. An already
  active loan is a replay. Then lock the originating agent through `AgentApi` in the same
  transaction. The agent module owns the row lock; lending owns the exposure query.
- Read exposure in a **separate statement after acquiring the agent lock**. At PostgreSQL
  `READ COMMITTED` this sees the previous disbursement's committed schedule even after waiting.
  Compare principal with remaining capacity, without adding two potentially large amounts.
- If capacity is insufficient, commit `DECLINED` with `agent_limit_exceeded`, the existing
  decline event and after-commit telemetry. Do not post a journal. Otherwise keep the lock
  through posting, activation and schedule creation. Lock order: loan, agent, journal reference,
  wallets in ID order.
- Repayments only reduce exposure. No reservation, counter, migration or cross-module table
  access is needed. Existing over-limit books are not rewritten. Deploy without concurrent
  old disbursement workers; rolling back the code removes this guarantee.

## Acceptance

1. Two accepted loans for different borrowers competing for one agent's last capacity result
   in one activation, one limit decline and one balanced posting. Verify both wallet balances.
2. An analyst cannot use capacity already consumed since review began. Replaying a successful
   disbursement neither consumes capacity twice nor changes the loan's outcome.
3. Rolling back a disbursement leaves no journal or exposure. Repaying principal makes the
   capacity available again, including at the exact limit.
4. Holding one agent's capacity lock does not block another agent's decision.
5. Concurrent retries of one loan produce one credit. When approval and decline race, exactly
   one analyst wins and only an approved loan has a disbursement journal.
6. Eight agents competing for one remaining payout cannot overdraw the pool. With a fully
   funded pool, 64 borrowers competing for eight loans under one agent receive exactly eight.
7. An uncommitted repayment must not free capacity for a concurrent approval. A fresh decision
   can use the principal after commit.
8. Run ledger reconciliation after each race. Run the financial tests against PostgreSQL and
   verify module boundaries. No provider call occurs on this path.
