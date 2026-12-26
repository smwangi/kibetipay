# 018 — Outgoing P2P limits

Configure positive integer minor units with `app.transfer.daily-limit-minor` and
`app.transfer.monthly-limit-minor`. Each omitted property disables only that period.
Both default to disabled. Per-transfer limits and wallet checks still apply.

Count gross completed customer sends by sender and currency. Exclude system accounts.
Reversals do not restore capacity. Submissions and reviews reserve nothing. Replay a
matching key before validation and reject changed payloads. Allow equality. Report
`daily_transfer_limit_exceeded` before `monthly_transfer_limit_exceeded` if both apply.

At submission refuse obvious breaches. At automatic settlement or manual approval lock
the transfer, then serialize on sender and currency. Read committed usage after obtaining
the lock. The settlement decision instant defines the Africa/Nairobi day and calendar
month and timestamps the completion. Windows include the start and exclude the next start.
Excess attempts at settlement become REJECTED with no journal. Commit accepted postings
and completion together. A rollback consumes no capacity.

Verify independent and disabled settings, exact limits, concurrent approvals, replay,
insufficient funds, reversals, calendar boundaries and balance agreement in financial tests.
