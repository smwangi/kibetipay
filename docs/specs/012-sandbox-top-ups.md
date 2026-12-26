# 012 · Opt-in simulated wallet deposits

Priority: P1-4 · Scope: customer top-ups in the self-hosted sandbox

## Policy

Only synthetic wallets and test funds are supported. The authenticated
`GET /api/wallets/me/top-up-capabilities` response describes the same rules enforced
on customer POSTs. No real payment provider, admin callback, or database change is needed.

| Backend environment | `simulatedDepositEnabled` | `mobileMoneyEnabled` |
| --- | --- | --- |
| `dev` or `test`, without `prod` | true | true |
| Deployment (default) | false | false |
| Deployment with `KIBETIPAY_SANDBOX_DEPOSITS=true` | true | false |

`prod` takes precedence over local profiles. Enabling simulated deposits does not
enable development users, simulator callbacks, or mobile prompts. The deployed simulator
cannot complete ordinary prompts. History and recovery remain available for existing requests.

## Acceptance

- Anonymous requests get 401. Authenticated requests to disabled methods get 403
  without creating a collection or posting a journal. Admin authorization is unchanged.
- Enabled deposits use the caller's wallet, existing limits, currency, idempotency
  and balanced ledger. Identical retries credit once; different amounts conflict.
- The web app uses backend capabilities, not its build mode. Show only supported forms,
  label simulated deposits as test funds before submission and on success, and offer
  no write when disabled or capabilities cannot be loaded. Keep both local methods.
- Document [deployment opt-in and rollback](../../deploy/README.md#sandbox-top-ups).
