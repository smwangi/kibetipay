# 019 - Sandbox service objectives and error budgets

P1-11 | Operational targets, not measured uptime or a customer SLA

Evaluate one deployment at a time. Use one telemetry path per instance; do not add
OTLP and scraped copies of the same counters. The service owner reviews results weekly
and after each release. Keep the evaluation time, release, numerator, denominator,
missing intervals and action owner. The [dashboard](../../observability/grafana/dashboards/kibetipay-operations.json)
and [alerts](../../observability/grafana/provisioning/alerts.yaml) show shorter windows.
These objectives do not install a probe or change alert delivery.

## Integrity is not an error budget

Any unbalanced journal, balance drift, currency mismatch, nonzero trial balance or
duplicate movement is an incident, even if every availability target passes. Run
`POST /api/admin/ledger/reconciliation` and inspect all four checks. A clean current
gauge cannot disprove a prior incident. Check the run history as well:

```promql
sum(increase(kibetipay_reconciliation_runs_total{scope="ledger",result="mismatch"}[24h]))
```

Absence of a mismatch series alone is not proof that the check ran.

## Measurable targets

**Ledger freshness:** at least 99.9% of UTC minute boundaries over the last 24 hours
have a successful reconciliation execution no more than 15 minutes old. This permits
one bad minute out of 1,440. A completed check that finds a discrepancy still counts
as execution, but triggers the independent integrity rule above. Evaluate at one-minute
steps over exactly 1,440 boundaries. Count missing, future and non-finite samples as bad.

```promql
time() - max(kibetipay_reconciliation_last_run_seconds{scope="ledger"})
```

**Transfer processing latency:** at least 95% of recorded processing executions in a
rolling 24 hours should finish within two seconds. Use the processing histogram, not
the wall clock from acceptance to settlement, which includes human review. Report
the estimated p95 and number of observations together:

```promql
histogram_quantile(0.95, sum by (le) (increase(transfer_process_seconds_bucket[24h])))
```

```promql
sum(increase(transfer_process_seconds_count[24h]))
```

Quantiles interpolate bucket boundaries. Treat fewer than 100 observations as insufficient
traffic for a pass; use synthetic load in isolation. Retries count as executions. Separately
inspect the existing settlement panel and pending queues: fast processing can still leave
a customer waiting. Do not count a risk rejection as downtime.

**Recovery:** target a recoverable snapshot no older than 24 hours and recovery within
60 minutes for a small book. Time from incident declaration through readiness, reconciliation
and verified cutover. Measure from the snapshot time, not the archive publication time.
Follow the [isolated restore drill](../../deploy/README.md#recovery-drill-and-cutover).
Host loss is outside local-only backup coverage.

**Availability target, not yet measured:** 99.9% of one-minute probes over 30 days
should reach the web entry point and API readiness within five seconds. Count missing
probes as failed; 43 failed minutes exhaust the whole-minute allowance out of 43,200.
Report this as unmeasured until an independent runner can observe both surfaces from
the intended network. Container health checks and absence of HTTP errors cannot prove uptime.

## Response

If the series is incomplete, investigate the app, collector and retention before reporting
a result. Never convert missing traffic to 100% success. On a breach, pause discretionary
releases, identify the affected interval and assign a recovery owner. Restore the failing
path and verify a fresh sample or timed rehearsal before resuming. Document any exception
and its expiry; never waive a financial invariant.
