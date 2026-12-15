# 001 · Currency on lending repayment and default events

Status: approved · Owner: lending · Touches: lending, notification, search

## Why

AGENTS.md: "Never use `double` or `float` for money. Use `BigDecimal` or integer minor units,
always with a currency." Two public lending events carry an amount in minor units with no
currency:

| Event (`lending/LendingEvents.java`) | Amount field | Line |
|---|---|---|
| `RepaymentReceived` | `amountMinor` | 35 |
| `LoanDefaulted` | `outstandingMinor` | 40 |

Consumers fill the gap by assuming the platform currency:

- `notification/internal/LendingNotifications.java:87` formats the repayment with the injected
  `app.ledger.default-currency`, not the loan's currency.
- `search/internal/LoanIndexer.java:91` and `:111` write amounts without a currency. The loan
  document gets its `currency` only from `LoanDisbursed`. If a repayment or default is indexed
  before the disbursement (events can arrive out of order), `LoanSearch` falls back to the
  configured default currency.

Today this happens to be right, because there is one currency per deployment. It stops being right
the day a loan's currency differs from the default. The other lending events with amounts
(`LoanRequested`, `LoanDisbursed`) already carry `currency`, so these two are the odd ones out.

## Goal

Every lending event that carries an amount also carries its ISO 4217 currency code. Consumers use
the event's currency, never the configured default.

## Non-goals

- Currency on `lending_product` limits and on `TransferProperties.maxAmountMinor`. These are also
  violations, but they need a schema or config change. They get their own spec.
- Switching events from `long` + `String` to `Money`. All events in the codebase use the
  `long ...Minor, String currency` pair, so keep that convention.
- Multi-currency lending. This spec makes events correct; it does not enable a second currency.

## Changes

### 1. Events (`lending/LendingEvents.java`)

Add `String currency` directly after the amount, matching `LoanDisbursed`:

```java
public record RepaymentReceived(UUID loanId, UUID repaymentId, String borrowerId, String channel,
                                long amountMinor, String currency, Instant at) {}

public record LoanDefaulted(UUID loanId, String borrowerId, UUID agentId, long outstandingMinor,
                            String currency, Instant at) {}
```

Both records reject a null or blank `currency` in a compact constructor, with one
`IllegalArgumentException` for both cases: it is one rule ("an amount needs a currency"), so it
gets one exception type. Don't validate against `CurrencyRegistry` in the event: events must
deserialize from the outbox even if configuration changed.

### 2. Producers (lending)

- `RepaymentService.java:127`: pass `cur`, the repayment's currency, which was already checked to
  match the loan at line 88.
- `LoanDailyJobs.java:103`: pass `loan.currency()`.

### 3. Consumers

- **notification**: `LendingNotifications.repayment` builds `Money.of(e.amountMinor(), e.currency())`.
  Keep the injected `currency` field: `LendingNotifications.java:108` still uses it to format offer
  amounts. That is another default-currency assumption, but it is out of scope here.
- **search**: `LoanIndexer`
  - `RepaymentReceived`: add `"currency"` to the script params. `REPAYMENT_SCRIPT` sets
    `ctx._source.currency` when it is null. If it is already set and differs, the script leaves it
    unchanged and the listener logs a warning with `loanId`, the event type and both codes (no
    personal data).
    The script runs inside OpenSearch, so Java can only see the stored currency if the update
    returns it: `DocumentWriter` asks the update to return the document's `currency` field and
    the update result, and `LoanIndexer` compares the currency with the event's. It only warns
    when the update changed the document, so a redelivered repayment (a no-op) is not reported
    again.
  - `LoanDisbursed` and `LoanDefaulted`: these come from the loan itself, so their currency wins
    and overwrites what a repayment indexed first. `LoanDefaulted` adds `"currency", e.currency()`
    to the upserted fields; `LoanDisbursed` already did. Before writing, `LoanIndexer` reads the
    stored currency and logs the same warning if the event replaces a different one. The read and
    write are not atomic, so a repayment indexed in between can go unreported. That only loses a
    warning, never data. Recording the replaced currency inside the script would need a new field,
    and the `loans-v1` mapping is `strict`, so that would mean a mapping change and a reindex.
  - The `loans-v1` mapping already has `currency` as a `keyword`, so no index version bump and no
    reindex is needed.

### 4. Docs

Update the lending module README if it lists the event fields.

## Compatibility: events already in the outbox

`event_publication` stores events as JSON. Any publication still incomplete when the new code
starts was serialized without `currency`, so it deserializes with `currency = null`. The new
constructor throws, the listener fails, and the publication stays incomplete.

Decision (see "Decisions"): no fallback. This is a learning system with no live data. Before
deploying, check that there are no incomplete publications of these two events:

```sql
SELECT event_type, count(*) FROM event_publication
WHERE completion_date IS NULL
  AND (event_type LIKE '%RepaymentReceived' OR event_type LIKE '%LoanDefaulted')
GROUP BY event_type;
```

If any exist, let them complete on the old version first.

## Acceptance criteria

1. Both events have a non-null `currency`. Constructing either one with a null or blank currency
   throws.
2. A repayment notification shows the event's currency. Test: publish `RepaymentReceived` with a
   currency different from `app.ledger.default-currency`, and the stored message text contains
   that code. The listener is called directly, because the ledger only accepts the platform
   currency. `Money.of` accepts any ISO 4217 code, so no registry change is needed.
3. Search, out of order: index `RepaymentReceived` before `LoanDisbursed`, and the loan document
   has `currency` set and `repaidMinor` correct. After a disbursement in the same currency,
   `currency` is unchanged.
   Mismatches, in either order: a repayment in another currency keeps the loan's currency and logs
   one warning even if redelivered; a disbursement in another currency replaces the stored currency
   and logs a warning. Matching currencies log nothing.
4. Search: `LoanDefaulted` sets `currency` and `outstandingMinor` on the loan document.
5. `RepaymentConcurrencyIntegrationTest`, `LoanNotificationsIntegrationTest`,
   `SearchIntegrationTest` and `ModularityTests` pass. Update `SearchIntegrationTest.java:123` for
   the new constructor.
6. `mvn -B -ntp verify` passes.
7. No consumer of these two events reads `app.ledger.default-currency` to interpret the amount of
   a single loan or repayment. Totals across loans are out of scope: see "Follow-up".

This change does not move money, so the money-moving test list in AGENTS.md does not apply.
Existing repayment tests must still pass unchanged.

## Decisions

1. **No fallback for old outbox rows.** Events published before this change are not handled by
   looking up the loan's currency. Run the pre-deploy check in "Compatibility" instead. This
   avoids keeping a legacy code path alive.
2. **Search logs a currency mismatch and does not fail.** A mismatch would point to a bug in
   lending, not in search. Failing would only retry the same event and leave it stuck in the
   outbox.
3. **The loan's own events decide its currency in search.** Repayments keep whatever currency is
   already on the document; disbursement and default events overwrite it. Either way a mismatch is
   logged.

## Follow-up (separate spec)

These still assume the platform currency and are left for a multi-currency spec:

- `LoanSearch` status facets (`LoanSearch.java:113`) add principal and repaid amounts across all
  loans and label the total with `app.ledger.default-currency`. Correct while there is one currency
  per deployment. A fix splits each total by currency, which changes the search response.
- Loan offer notifications (`LendingNotifications.java:108`) format the principal in the default
  currency.
- `lending_product` limits and `TransferProperties.maxAmountMinor` have no currency.
