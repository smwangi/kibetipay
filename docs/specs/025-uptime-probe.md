# 025 - Opt-in host uptime probe

Measure the [019 availability objective](019-service-objectives.md) from the single
sandbox host, independently of both applications, their health checks and telemetry.
This is not an Internet availability check, a sign-in attempt or a payment test.

## One sample

Run [the probe](../../deploy/uptime.py) from the repository root on the deployment
host. Use Python 3.9+, curl 8.4+ and a local Docker CLI/context with permission to
run containers. Pre-pull the disposable client once; the probe never pulls images.

```sh
docker pull curlimages/curl:8.20.0
python3 deploy/uptime.py
```

Set `WEB_PORT` (default `3080`) and `COMPOSE_PROJECT_NAME` (default `kibetipay-deploy`)
in the runner environment to match the deployment, including after a cutover. The
probe does not read deployment secrets or `.env`. It makes two concurrent GETs:

- Host curl checks `http://127.0.0.1:3080/login` for the KibetiPay sign-in HTML
  title and wallet sign-in heading. It does not execute JavaScript or send credentials.
- A one-shot curl container on `<project>_default` checks
  `http://api:8081/actuator/health/readiness` for JSON with top-level `status: UP`.
  No app container is entered, no port is published and no service stays running.

Both must return HTTP 200 with the expected content within **one five-second
deadline**, including client startup. No proxies, redirects or retries. Each run
prints one JSON line with UTC start time, per-surface outcomes, total milliseconds
and `ok`; failure exits nonzero. Response bodies and credentials are never logged.

## Opt in and alert

Nothing installs or activates a schedule. After a successful manual check, create
a private log directory outside the checkout and configure a monitored host runner
to run every UTC minute. Example crontab to adapt (set the same Docker context,
PATH and deployment settings as the manual run):

```cron
PATH=/usr/local/bin:/usr/bin:/bin
MAILTO=operator@example.invalid
* * * * * umask 077; cd /absolute/path/to/kibetipay && python3 deploy/uptime.py >> "$HOME/.local/state/kibetipay/uptime.jsonl" || { echo "KibetiPay uptime check failed" >&2; exit 1; }
```

Configure and test actual cron mail delivery or a runner that pages on nonzero
exit. Keep this log separate from the applications, rotate it and retain at least
30 days per deployment. Independently alert the operator if the latest sample is
more than two minutes old, even if no job reported failure. Check the scheduler,
clock, log permissions/free space and Docker daemon/context first for missing
samples. For `client-exit-*` check the curl exit code, local image and network;
for HTTP, timeout or content failures inspect the affected service's logs, port
mapping or readiness dependencies. Confirm recovery with a fresh successful run.

**Host loss stops both the job and local alerts.** Only an independent off-host
observer of the heartbeat can detect that silence reliably. None is provisioned.
Host or disk loss can also destroy local evidence.

For a rolling 30 days, divide successful scheduled UTC minutes by **43,200**.
Count missing, malformed, late and failed checks as bad, never fill gaps with
manual probes or retries. At 99.9%, 43 bad minutes use the allowance; 44 breach it.
Record missing intervals and follow 019 for review and response. Without an
independent sample history the objective remains unmeasured.

## Isolated verification

Pre-pull the client as above and run `python3 .github/scripts/test-uptime.py`.
The [PR and manual workflow](../../.github/workflows/uptime.yml) runs the same
tests using disposable Node HTTP fixtures on unique Docker networks with only
a random loopback web port. It neither probes nor starts the deployment.
