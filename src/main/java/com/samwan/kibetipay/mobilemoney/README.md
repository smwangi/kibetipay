# Mobile money and reconciliation

[MobileMoneyGateway](MobileMoneyGateway.java) defines asynchronous collection and payout requests and read-only collection status queries. The fallback `SimulatedMobileMoneyGateway` produces deterministic simulated provider request IDs; no actual payment is sent. `ACCEPTED` is a request acknowledgement, not proof of settlement. There is no real Daraja adapter or authenticated provider callback.

## Wallet collection lifecycle

Customer initiation requires `mobileMoneyEnabled` from `GET /api/wallets/me/top-up-capabilities`
(`dev` or `test` without `prod`). Otherwise the POST returns 403. The deployed sandbox supports
only [opt-in simulated deposits](../../../../../../../deploy/README.md#sandbox-top-ups).
The restriction does not affect collection history, status checks or settlement.

`POST /api/mobile-money/collections` accepts `{"msisdn":"254712345678","amount":100.00}` and an `Idempotency-Key` of 8–64 letters, digits or hyphens. The number is 8–15 international digits without the leading plus; individual provider adapters must impose any narrower country or network rules. The simulator does not establish that a payment provider is available in a country. The authenticated user must have a wallet. The endpoint returns a collection ID, provider request ID when known, and status; `GET /api/mobile-money/collections/{id}` is scoped to the owner, and `GET /api/mobile-money/collections` pages through the owner's top-ups (same `limit`/`cursor`/`from`/`to` parameters as the statement) with the phone number masked. A final provider result publishes `MobileMoneyEvents.TopUpSettled` in the same transaction; the notification module turns it into an inbox message, which matters for failures because they leave no ledger entry. Reusing a key with different amount, currency or phone number produces a conflict.

The service commits `SUBMITTING` before calling the gateway. An accepted request becomes `PENDING`, a rejected request becomes `REJECTED`, and an exception or malformed response becomes `UNKNOWN`. A crash during submission may leave `SUBMITTING`. Recovery checks status without sending another prompt.

A matching successful provider result must include the request ID, amount, currency and receipt. Processing locks the collection, checks the result and credits the wallet in the same database transaction as marking the collection `COMPLETED`; an identical result replay does not credit twice. A failed result is marked `FAILED`. Conflicting terminal results are rejected. The receipt is unique per provider. The service entry point is internal: any future real adapter must authenticate the callback and translate provider outcomes before invoking it. No public provider callback is included.

For local development only, `POST /api/admin/mobile-money/simulator/collections/{id}/result` simulates a result. It requires the `dev` profile, the simulator gateway and an authenticated administrator. Its body is `{"providerRequestId":"...","amountMinor":10000,"currency":"KES","success":true,"receipt":"test-receipt"}`. Never treat this endpoint or the simulator as proof that funds were received.

## Collection recovery

The collection UUID is the original provider idempotency key, distinct from the customer's key.
V18 adds a durable check budget to the V7 collection table and stores simulator evidence separately
without phone numbers. No evidence is manufactured for previous requests. The scheduler checks
`UNKNOWN` on the next pass and `SUBMITTING` or `PENDING` after 30 minutes without a status change.
It runs every five minutes, reserving at most 50 checks per pass with `FOR UPDATE SKIP LOCKED`.
Each reservation commits before the query. Even across restarts or competing workers, each collection
gets at most three automatic attempts, at least five minutes apart. A crash can consume a reservation.

| Admin operation | Behavior |
| --- | --- |
| `GET /api/admin/mobile-money/collections/unresolved` | Up to 50 nonterminal collections ordered by UUID. Use `?after=<last-id>` for the next page. Includes automatic check count, last reservation time and `exhausted`. |
| `POST /api/admin/mobile-money/collections/{id}/check` | No body. Query the original provider even after exhaustion. Does not reset or consume the automatic budget. Returns the collection result; terminal results replay locally. |

Matching provider evidence can recover a missing request ID. `PENDING` is not a credit. Rejection
ends submission; confirmed failure settles without a deposit. Success requires a matching amount,
currency, request identity and receipt. The receipt cannot already be booked to another collection
or suspense. A late reply cannot overwrite a terminal result. A missing provider record or outage
leaves the collection unresolved (503); mismatches are refused (409) and a missing receipt is invalid
(422). Investigate exhausted items, then check again. Never issue a new prompt to resolve uncertainty.

Dev and test only (never with `prod`): use these exact simulator numbers to exercise recovery.

| Number | Submission | Provider status |
| --- | --- | --- |
| `254700000001` | Lost acknowledgement | Success with receipt |
| `254700000002` | Lost acknowledgement | Failed |
| `254700000003` | Lost acknowledgement | Pending; recover the request ID before simulating a callback |
| `254700000004` | Accepted, missing callback | Success with receipt |

Numbers ending in `0000` still simulate rejection. Ordinary accepted requests remain pending
until a simulated callback. Status inquiry is independent of manual statement comparison below.
No automatic payout or suspense handling is implied.

## Manual evidence comparison

The admin-only reconciliation endpoints store separate expected-payment and provider-transaction records. They are manually entered evidence, not verified provider statements:

| Method and path | Request / result |
| --- | --- |
| `POST /api/admin/mobile-money/expected-payments` | `provider`, `reference`, `direction`, `amountMinor`, `currency`; returns `id`. |
| `POST /api/admin/mobile-money/provider-transactions` | `provider`, `providerReference`, optional `expectedReference`, `direction`, `amountMinor`, `currency`, ISO-8601 `occurredAt`; returns `id`. |
| `GET /api/admin/mobile-money/reconciliation` | Up to 500 joined evidence rows, newest first, with `suspenseItemId` and `suspenseStatus` when the provider transaction has been booked into suspense. |

Directions are `COLLECTION` and `PAYOUT`; amounts are positive integer minor units, and currency is a three-letter uppercase code. Examples are in the root README. Provider plus expected reference and provider plus provider reference are each unique; duplicate imports return a conflict. The tables record the authenticated creator/importer and timestamps.

The report matches by exact provider and expected reference. It reports `MISSING_PROVIDER`, `UNMATCHED_PROVIDER`, `MULTIPLE_PROVIDER_TRANSACTIONS`, `DIRECTION_MISMATCH`, `CURRENCY_MISMATCH`, `AMOUNT_MISMATCH`, or `MATCHED`. Direction takes precedence over currency, then amount, when several values differ. A match means only that the two entered records agree: it does not validate their origin, completeness or relationship to a ledger journal. The 500-row limit means the report is not a complete reconciliation of a large book.

`mobilemoney_expected_payment` and `mobilemoney_provider_transaction` are introduced by V5. Importing and comparing evidence never moves money; the only ledger postings come from the suspense workflow below, and only when an administrator requests them. There is no automatic provider import or correction UI, and the comparison is not yet linked automatically to the collection lifecycle. `ReconciliationTest` tests comparison rules; PostgreSQL integration verification remains necessary.

## Suspense

Suspense holds money that has reached the platform's provider account but cannot yet be attributed to a customer, for example a statement line with a wrong or missing account reference. It keeps the ledger complete without guessing the owner. Money is held in the `system:suspense` wallet (`WalletApi.SystemAccounts.SUSPENSE`), which `PlatformCurrencyInitializer` creates for the operating currency and which cannot go negative. Each item is tracked in `mobilemoney_suspense_item` (V10).

| Method and path | Request / result | Journal |
| --- | --- | --- |
| `POST /api/admin/mobile-money/provider-transactions/{id}/suspense` | `{"reason":"..."}`; opens an item for an imported provider transaction. | `SUSPENSE_OPEN`: Dr `system:float`, Cr `system:suspense` |
| `POST /api/admin/mobile-money/suspense/{id}/allocation` | `{"ownerId":"...","note":"..."}`; credits the identified customer's wallet. | `SUSPENSE_ALLOCATION`: Dr `system:suspense`, Cr customer wallet |
| `GET /api/admin/mobile-money/suspense[?status=OPEN\|ALLOCATED]` | Up to 500 items, oldest first, with provider reference and audit fields. | None |

Rules enforced by [SuspenseService](internal/SuspenseService.java):

- Only `COLLECTION` provider transactions can enter suspense. A transaction whose expected reference matches an expected payment is rejected; resolve it through that payment. A transaction whose provider reference is the receipt of a `COMPLETED` collection is rejected because the customer was already credited.
- One item per provider transaction. Opening again returns the existing item with `replayed: true`. Journal references are `mobilemoney:suspense:open:{providerTransactionId}` and `mobilemoney:suspense:allocate:{itemId}`, so retries never post twice.
- Allocation targets must be existing customer wallets; `system:` accounts are rejected. Allocating again to the same owner is a replay; a different owner is a conflict. The opener, allocator, reason and note are recorded for audit.

The `system:suspense` balance should equal the sum of `OPEN` items and trend towards zero; review the oldest open items regularly. Not yet implemented: refunding unidentified money to the payer (this needs payouts), write-off or unclaimed-funds handling, suspense for amount differences on matched payments, payout reservations, and ageing alerts. Provider evidence is still entered manually, so opening an item relies on the administrator's verification of the statement line. `SuspenseServiceIntegrationTest` covers postings, replays and rejections against PostgreSQL.
