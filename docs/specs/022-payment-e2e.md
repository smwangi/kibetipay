# 022 - Browser payment regression gate

Every pull request to master exercises the production Next.js and Spring images
against fresh pgvector PostgreSQL 17. Use Chromium, synthetic accounts and a new
private Compose network. Do not accept an existing database or target site, publish
ports, use a real provider, or reuse a developer session. Enable simulated deposits
only in this disposable project. Never retry a failed test against mutated data.

1. Two customers sign in separately and open empty wallets.
2. The sender deposits KES 100.00 using the sandbox form. A payment above the
   available balance must be refused without a submission.
3. Send KES 12.34. Wait for actual completion, not merely HTTP acceptance.
4. Confirm the same receipt reference on both sides. After a reload the sender's
   statement must have one debit and a balance of KES 87.66; the recipient's must
   have one credit and a balance of KES 12.34. Reconcile the ledger independently.
5. Sign out and verify protected navigation no longer succeeds.

From the repository root with Docker Compose v2 and OpenSSL:

```bash
docker build -t kibetipay-api:ci .
docker build -t kibetipay-web:ci web
.github/scripts/browser-checks.sh
```

In parallel checkouts, use unique image tags and set `BROWSER_API_IMAGE` and
`BROWSER_WEB_IMAGE` to those local tags for the script. The CI image job reuses
its builds. The script removes its own containers, network and volumes on exit.
Keep the Playwright package and its browser image on the same version.
