# 024 - Accessible customer payment journey

Run with [the browser gate](022-payment-e2e.md) on every PR to master. Reuse
its synthetic transaction and isolated sessions, not a mock or a saved login.

- Run axe on sign-in, wallet, simulated deposit and confirmation, send validation,
  payment receipt and both statements. Fail for any reported WCAG A/AA violation
  through 2.2. Report rule, target and failure, without saving the page or credentials.
- Check tab order and keyboard activation for sign-in, wallet opening, funding,
  payment and statement selection. The resolved recipient must be described.
  Rejecting an over-balance payment must focus the invalid amount, associate the
  error with it, and allow correction and submission from the keyboard.
- Exercise the sender on a light desktop and the recipient in a narrow, dark
  viewport. A horizontally overflowing statement must be reachable and scrollable
  with a keyboard so the customer can read their balance.

These are regression checks, not certification. Before release, manually verify
screen-reader announcements (including pending, errors and completion), visible
focus, zoom/reflow and touch operation on supported devices.
