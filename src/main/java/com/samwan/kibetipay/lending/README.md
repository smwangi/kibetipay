# Lending

The lending module manages products, agent-originated loans, assessment, wallet disbursement, repayment schedules, collections, commissions and portfolio reporting. [LendingQueries](LendingQueries.java) and [LendingEvents](LendingEvents.java) are the public cross-module interfaces; domain logic and controllers are in `internal/`.

## Origination and decisions

Before an offer, the agent asks the customer for permission to see how much they can borrow: `POST /api/agents/me/eligibility-checks` with the borrower's username. The customer gets an in-app notification and answers with `POST /api/loans/eligibility-checks/{id}/allow` or `/deny` within 15 minutes (`GET /api/loans/eligibility-checks` lists open requests and current permissions). Asking again while a request is open, or while permission lasts, returns the same check instead of prompting the customer twice. Permission lasts 24 hours; `/deny` on an allowed check withdraws it. While it lasts, `GET /api/agents/me/eligibility-checks/{id}` shows the agent the maximum per product: the product range, the borrower's loan ladder (first loan capped, then twice the largest loan repaid) and the agent's unused lending limit. The agent never sees why a customer can't borrow (a default, or an open loan with another agent): only "not eligible right now". The customer's own view gives the reason. Rules that depend only on history live in `BorrowingLimits`, which the credit decision also uses, so the limit shown is the limit applied.

A customer can also start: `GET /api/loans/limits` shows what they can borrow per product, `GET /api/loans/agents` lists active agents, and `POST /api/loans/requests` asks one agent for a product and amount within the limit. One request may wait at a time (`request_pending`); it stays open for 24 hours and the customer can cancel it (`/api/loans/requests/{id}/cancel`). Asking counts as consent: the request records an allowed eligibility check for that agent until it expires, so the agent sees the limit and can offer. The agent lists requests at `GET /api/agents/me/loan-requests` (`?status=ALL` adds the last 30 days), sees the customer's name and phone and the most it can offer now, and either offers the requested amount or less (`POST .../{id}/offer`, through origination below, idempotency key `request:{id}`) or declines (`.../{id}/decline`, which ends the agent's access and notifies the customer). `LoanRequested` notifies the agent; `LoanRequestDeclined` the customer.

A customer may keep a preferred agent (V16 `lending_preferred_agent`): it is listed first by `GET /api/loans/agents` (`preferred: true`) and filled in first on the request form. It is a convenience, not a lock: any active agent can still be chosen. It is set with `"rememberAgent": true` on a request (same transaction) or `PUT /api/loans/preferred-agent`, read with `GET` (204 when none) and removed with `DELETE`. A suspended agent is no longer offered, preferred or not. Agents aren't told who prefers them.

An agent then calls `POST /api/agents/me/loans` with an `Idempotency-Key`, borrower, product and principal. Origination checks the agent, self-lending, product bounds and borrower wallet, then requires a valid permission and an amount within the limit (`eligibility_check_required`, `above_borrowing_limit`, `customer_not_eligible`, `agent_limit_reached`). A partial unique index also protects the one-open-loan rule, including offered and defaulted loans. The command records `OFFERED`, snapshots product terms and publishes `LoanOffered`, which creates an in-app notification.

The borrower reviews `GET /api/loans/{id}/offer`, including principal, interest, fees, penalty rate, total and instalment amounts with days relative to disbursement. Actual dates depend on the eventual disbursement date. Only the borrower may call `POST /api/loans/{id}/offer/accept` or `/decline`; repeated identical decisions return the original decision, while an opposite decision conflicts. Acceptance records the decision and timestamp and publishes `LoanApplied` in the same transaction. Decline closes the offer without disbursement. An outstanding offer reserves the borrower's open-loan slot; automatic offer expiry is not implemented.

After acceptance the asynchronous decision saga scores the borrower (rechecking the ladder, since history can change between offer and acceptance), checks agent exposure and calls the risk module. A loan can be declined, held `IN_REVIEW`, or disbursed. Administrators inspect `/api/admin/lending/review-queue` and approve or decline under `/api/admin/lending/loans/{id}`. Disbursement locks the loan and posts a journal from the lending pool to the borrower's wallet in the same transaction as activation and the disbursement event. The schedule and penalty use the snapshotted offer terms, even if the product changes later. Disbursement is an internal wallet credit, not an M-Pesa payout.

## Repayment and commissions

The schedule is generated on disbursement using the product's flat interest, fee, tenor and instalment count. A borrower repays with `POST /api/loans/{id}/repayments`; an agent or upline records a cash collection with `POST /api/agents/me/collections`, debiting that agent's float wallet. Both require an idempotency key. With the loan locked, payments allocate oldest instalment first, then penalty, fee, interest and principal. Overpayments are rejected; the application does not allocate or refund excess payments. Matching retries return a receipt; changing the loan, payer, channel, amount or currency for a reused reference is rejected.

V20 [freezes each receipt](../../../../../../../docs/specs/009-repayment-receipts.md) at payment time.
Use loan detail for the current balance. A `409 historical_receipt_unavailable` means a payment
was recorded before snapshots, not that it failed. Check the statement; do not submit a new key.
Drain in-flight repayments and stop all old writers before running V20. Once V20 completes,
start only upgraded writers. Older writers can post repayments without capturing a snapshot.

Commissions are computed on collected interest and fees, split up agent lineage, and credited to agent wallets. `GET /api/agents/me/commissions` lists up to 200 credits with loan and repayment IDs. It is not an external payout statement. Defaults: `app.lending.commission-rate-bps=2000`, split `[60,40]`; other thresholds are in `application.yml`.

## Queries and daily processing

Borrowers use `GET /api/loans/products`, `/api/loans`, and `/api/loans/{id}`. These return `CustomerLoanSummary` / `CustomerLoanDetail`: no credit score, and for a declined loan a fixed plain-language `decisionMessage` (`LendingQueries.declineMessage`) instead of the raw `decision_reasons`. Reasons about the borrower's own history and borrowing limit are explained; fraud signals and analyst notes never are. The assistant's loan tool uses the same view. Agents use `/api/agents/me/portfolio`, and the agent portal (web `/agent`) uses three read endpoints in `AgentPortalController`, all scoped to the caller's subtree (itself and every sub-agent below it):

| Endpoint | Returns |
| --- | --- |
| `GET /api/agents/me/overview?days=30` | Network totals (active, overdue, defaulted and pending loans, outstanding principal, PAR30), disbursed and collected in the period, the caller's commission for the period and all time, and a daily series of collections and commission. |
| `GET /api/agents/me/network/performance?days=30` | One row per agent in the network, caller first: that agent's own book, period activity, and the commission the caller earned from that agent's repayments. |
| `GET /api/agents/me/loans?filter=OVERDUE&agentId=…&cursor=…` | The network's loan book, newest application first, keyset paged. Filters: ALL, OFFERED, PENDING, ACTIVE, OVERDUE, DEFAULTED, REPAID, DECLINED. An `agentId` outside the network is not found. |

Agents see loan status and amounts, never credit scores or decision reasons. Agent names come through `AgentApi`, so lending still doesn't read the agent module's tables. A caller who isn't an agent gets `not_an_agent`.

`/api/agents/me/portfolio` remains as the single network roll-up. Administrators use `/api/admin/lending/portfolio` and can fund the pool with `/api/admin/lending/pool/fund`.

PAR30 reports outstanding principal associated with instalments overdue more than 30 days.

### End-of-day recovery

Each business date becomes due at 00:30 Africa/Nairobi. Every five minutes `LoanDailyJobs` catches up
oldest first. Only unpaid instalments strictly past due qualify. Daily penalties use unpaid principal
at processing time and the offered rate, truncated to minor units and capped at instalment principal.
The final daily penalty precedes default; defaulted loans accrue no more penalties. Paid loans stay closed.

- `POST /api/admin/lending/jobs/eod?date=YYYY-MM-DD` catches up through the date (default today).
  Only `dev` allows future dates. Counts describe the requested date, including earlier committed
  steps on resume. `penalised` counts actual increases. A closed date returns `ran=false`.
- `GET /api/admin/lending/jobs/eod` returns the latest 50 runs. Pass `?before=YYYY-MM-DD` for older
  dates. V17 preserves existing claims as `LEGACY_REVIEW`, not verified completions. Investigate
  them against historical records; do not delete claims or infer missing charges from zero counts.
- Each `RUNNING` or `FAILED` date resumes after its last committed loan. The checkpoint, loan and
  default event are atomic. Resolve the cause in `loan.eod.failed` logs and retry the same date or
  wait for the next check. `COMPLETED` retains the previous failure count, time and exception type.
  The Grafana rule watches `kibetipay.lending.eod.runs` and `kibetipay.lending.eod.last.catchup`.

The `lending_*` tables are created in V3; V4 expands the open-loan index to cover DEFAULTED, and V6 adds offered loans, consent records and snapshots, V13 adds eligibility checks, V15 loan requests and V16 preferred agents. V6 preserves existing loan statuses and backfills snapshots from the current product; historical consent and original historical terms cannot be inferred. Previously applied or in-review loans retain their existing processing path. Receivables are tracked in lending tables rather than a complete chart of accounts. Waivers, provider reconciliation and full loan reversal workflows are not implemented. Calculator and consent tests cover core behavior; the wider integration tests need Docker.
