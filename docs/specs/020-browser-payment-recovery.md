# 020 — Recover uncertain browser transfers

Follow [021](021-lifecycle-policies.md) for a lost P2P acknowledgement. In a single tab
prepare a session-bound proof over the original key and canonical decimal request before
posting. Store only an opaque scope, key and proof in session storage. An acknowledgement
replaces the pending record with scope and transfer ID for read-only polling on reload.
Never store the payment details or credentials. Never automatically create a new payment.

For an uncertain outcome direct the customer to Activity. Allow deliberate replay with
the exact original request and key even if the original debit reduced available funds.
Refuse changed details or session, stale records and failed persistence before submission.
On expiry or login change keep only an anonymous warning. Explicit logout clears recovery.
A customer can clear uncertain recovery after confirming the outcome. Clearing or closing
the tab cannot cancel an accepted payment. With no key use Activity to establish the result.

Verify in Chromium with a lost response, reload, identical retry, original receipt and
balance reconciliation. Cover unavailable or corrupt storage, interrupted requests,
session changes and changed details in the Web job. Other payment types are out of scope.
