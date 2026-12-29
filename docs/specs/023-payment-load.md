# 023 - Payment load on pull requests

`PaymentLoadIntegrationTest` runs in the existing **Financial integrity** job on every
pull request to `master` (`mvn -B -ntp test -Dgroups=financial`). To repeat just this
profile with Java 25, Maven 3.9+ and Docker:

```sh
mvn -B -ntp test -Dgroups=financial -Dtest=PaymentLoadIntegrationTest
```

## Fixed synthetic profile

The Spring `test` profile starts the real API on `127.0.0.1` with a random port and a
fresh Testcontainers PostgreSQL 17 database with pgvector and Flyway. No target URL,
proxy, redirect, real user, external provider or pre-existing database is needed.
Compose, AI, insights, assistant ingestion and search are disabled. The HTTP client
uses synthetic Basic auth accounts. Setup uses the wallet API, outside the timed run.

Four workers share a start gate and send 150 `POST /api/transfers` requests without
think time. Each of 25 senders starts with KES 100.00 and submits four distinct
KES 10.00 transfers to one shared, initially empty wallet plus one KES 101.00
overdraft attempt. Finally, each sender repeats its fourth payment with the same
key and body. This contends on both sides of the ledger without changing the real
risk rules or crossing the five-transfer velocity threshold.

## Pass criteria

- Exactly 125 HTTP 202 responses: 100 unique transfers and 25 replays matching the
  original IDs. Exactly 25 expected HTTP 422 `insufficient_funds` errors. No other
  errors, timeouts or missing results.
- Poll PostgreSQL for up to 30 seconds after submission for pending work to drain.
  All 100 keys and IDs must match completed rows, with no extra transfer, failure,
  rejection or manual review. HTTP acceptance alone is not settlement.
- Exactly one transfer journal per completed ID. Each sender ends at KES 60.00
  and the recipient at KES 1,000.00. A fresh admin reconciliation must report zero
  unbalanced journals, balance drift, entry currency errors and trial balance errors.
- The POST phase must finish within 60 seconds (at least 2.5 responses/s),
  p95 within 5 seconds and p99 within 8 seconds. Connect timeout: 3 seconds;
  request timeout: 10 seconds; JUnit test method timeout: 120 seconds.

## Reading the results

Look for `Payment load:` in the Maven log. HTTP throughput divides all responses
by wall time for the worker batch. Nearest-rank p95/p99 time each synchronous HTTP
send through receipt of the body, including retries and expected refusals, not
queue time or asynchronous settlement. Observed settlement throughput divides
distinct completions by time from batch start through the database check, including
polling and response verification. Neither measurement includes application startup.

These are generous regression limits for a short, cold, single-process CI run,
**not an SLA**, a capacity estimate or a measurement of the processing histogram
in [019](019-service-objectives.md). Host contention, first requests and polling
affect results; this does not simulate WAN, provider or sustained production traffic.
