# 009 - Immutable repayment receipts

P1-1 | Lending | V20

Record the outstanding minor units and payoff flag immediately after applying an allocation,
inside the locked repayment transaction. Both wallet and agent-cash receipts use that snapshot.
Later collections, penalties and payoff must not change any replayed field except `replayed`.
Validate authorization and the original request before disclosing a receipt.

Before V20 the loan schedule did not retain each intermediate balance. Only a sole repayment
on a repaid loan proves payoff without guessing payment order or historical penalties. Preserve
other references; report `409 historical_receipt_unavailable` on a matching replay, never
substitute today's balance or debit again. Keep the existing conflict for changed inputs.

Verify a partial payment replay after payoff, concurrent retries, and an unavailable legacy
receipt against PostgreSQL. Check balances, journal count and commissions.
