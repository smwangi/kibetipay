# 011 · Exact web money input

Priority: P1-3 · Scope: send, top-up and lending forms, including agent offers and cash repayments

## Invariants

- Read plain decimal text. Build integer minor units from digits using the operating currency's
  precision. Reject unrepresentable input, missing currency and unsafe integers. Never round.
- Compare balances and limits in minor units of the same currency. Keep the top-up cap of
  150,000 major units and the API minimum of one major unit.
- Send `amount` and `principal` as plain major-unit decimal strings to the existing `BigDecimal`
  endpoints. Respect their nine integer and two fractional digit limits even where the currency
  supports more precision. Do not change the currency, idempotency or top-up mode contracts.

## Acceptance

KES 1.10 is accepted against a balance of 110 minor units; 1.11 is rejected. Exercise zero-,
two-, three- and four-digit currency precision, exact formatting, invalid input and inclusive
bounds with synthetic data. Type-check and lint the web client.
