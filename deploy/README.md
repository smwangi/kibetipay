# Self-hosted deployment (Docker Compose, this machine only)

Runs the production images (`Dockerfile`, `web/Dockerfile`) with the `prod` profile. It's reachable from this
machine only. Nothing is published on the network:

| Service | Where | Published |
|---|---|---|
| Web app | http://127.0.0.1:3080 | `127.0.0.1` only |
| API (8080), actuator (8081), Postgres | internal compose network | no |
| Grafana (with the observability overlay) | http://127.0.0.1:3081 | `127.0.0.1` only |

The API and web containers run as non-root with a read-only filesystem, all Linux capabilities
dropped and `no-new-privileges`. Every service has a memory limit. The JVM and the Collector size
themselves from it; without one they size from the whole machine, and on a 2 GB VM the kernel
OOM-killed the API.

Grafana requires a login. `otel-lgtm` enables anonymous Admin access by default, so the overlay
turns it off (`GF_AUTH_ANONYMOUS_ENABLED=false`) and sets the admin password from `deploy/.env`.

## First run

```bash
cp deploy/.env.example deploy/.env              # then fill in; generate each secret with: openssl rand -hex 32
cp deploy/users.env.example deploy/users.env    # then add accounts (bcrypt hashes, see the file)
docker compose -f deploy/compose.yaml up -d --build
# with traces, logs, metrics, dashboard and alerts:
docker compose -f deploy/compose.yaml -f deploy/compose.observability.yaml up -d --build
```

Both env files are gitignored. `users.env` holds bcrypt hashes only. To add a user or change a password,
edit it and run `docker compose -f deploy/compose.yaml up -d api` (plus the overlay file if you use it).

### Sandbox top-ups

New customers open a wallet in the web app on first use. Top-ups are **off by default**,
including on upgrade. For a synthetic demo only, set `KIBETIPAY_SANDBOX_DEPOSITS=true`
in `deploy/.env` and run `docker compose -f deploy/compose.yaml up -d api` (include your
overlay if used). Keep the `prod` profile. Every signed-in user can now credit their own
wallet with test funds without payment. Never use real funds or customer data.

Reload **Top up** to see **Simulate deposit**. The web app checks the API at runtime;
deposits appear on the wallet statement. Remove the setting or set it to `false` and
recreate the API as above to disable new deposits. Posted entries remain in the ledger.
Mobile money prompts are unavailable either way: the deployed simulator cannot complete
ordinary requests. This does not disable history or recovery for existing collections.

## Operating it

For ledger mismatches, stuck payments, failed loan jobs or missing backups, follow the
[incident runbooks](../docs/specs/017-incident-runbooks.md) before replaying work.

```bash
docker compose -f deploy/compose.yaml ps                 # health of each service
docker compose -f deploy/compose.yaml logs -f api        # ECS JSON logs, one event per line
docker compose -f deploy/compose.yaml down               # stop; data stays in the pgdata volume
```

**Backups.** [Enable verified daily backups](#verified-local-backups) and run one before each
upgrade. Rolling back code doesn't roll back Flyway migrations.

**Upgrades.** Follow the [release and rollback procedure](#api-release-and-rollback).
The API runs pending Flyway migrations on start, and the web app waits for API readiness.

**One-time V25 upgrade check.** The transfer disputes release shipped V25 before the
reconciliation cases migration V24. Fresh installations and databases still below V24
upgrade normally. If V25 is installed, check the history before upgrading:

```sql
SELECT installed_rank, version, description, success
FROM flyway_schema_history ORDER BY installed_rank;
```

If V24 already succeeded, use the normal upgrade. Only for a database with successful
V1 through V20, V23 and V25, no V24, and no other migrations or failed entries:

1. Before stopping traffic, verify the pinned Flyway image runs on the host with
   `docker run --rm --platform linux/amd64 redgate/flyway:12.11.0 -v`.
   ARM hosts need AMD64 emulation for this image.
   From the release root, run `docker compose -f deploy/compose.yaml stop web api`.
   Stop any other writers, keep PostgreSQL running, and take a [verified backup](#verified-local-backups).
   Rehearse on an isolated copy first. Use the V26 release's unmodified migration directory.
2. Run Flyway in a temporary container on the deployment's Compose network, without publishing
   PostgreSQL. Use the actual project network if you overrode the project name. Prepare
   `$HOME/flyway.conf` outside the checkout (mode `0600`) with
   `flyway.url=jdbc:postgresql://postgres:5432/kibetipay`, `flyway.schemas=public`,
   `flyway.user=kibetipay` and the deployment's `flyway.password`, one setting per line.

   ```bash
   network=kibetipay-deploy_default
   flyway26() {
     docker run --rm --platform linux/amd64 --network "$network" --user "$(id -u):$(id -g)" \
       --mount "type=bind,src=$PWD/src/main/resources/db/migration,dst=/release,readonly" \
       --mount "type=bind,src=$HOME/flyway.conf,dst=/config/flyway.conf,readonly" \
       redgate/flyway:12.11.0 -configFiles=/config/flyway.conf -locations=filesystem:/release -target=26 "$@"
   }
   flyway26 info
   ```

   Confirm `info` shows only V24 as `Ignored` below V25 and V26 as `Pending`. Stop on any other
   gap, checksum mismatch or unexplained existing table.

   ```bash
   flyway26 -outOfOrder=true migrate && flyway26 validate
   ```

3. Verify one successful entry each for V25, V24 and V26 in that installation order.
   Keep `web` stopped. Start only the API with normal strict validation and wait for
   readiness. Then run a one-off curl client on the same network with no published
   ports. Substitute your admin username and enter the password at the prompt.

   ```bash
   docker compose -f deploy/compose.yaml up -d --build --no-deps --wait api &&
     docker run --rm -it --network "$network" curlimages/curl:8.18.0 \
       --fail-with-body --user admin -X POST http://api:8080/api/admin/ledger/reconciliation
   ```

   Only after a successful response with all four mismatch counts zero and no samples,
   reopen traffic with `docker compose -f deploy/compose.yaml up -d --build --no-deps web`.
   Never persist `outOfOrder`, suppress validation, rename an applied migration or edit
   history. On failure stop `web` and `api`, keep other writers stopped and preserve
   the database and backup for investigation.

**Loan processing (V17).** Stop all old API workers before migrating. Review `LEGACY_REVIEW`
dates via `GET /api/admin/lending/jobs/eod`; old claims do not prove that penalties were applied.
Never delete a claim or checkpoint. For a failed run, correct the cause and let the next five-minute
check resume it. To pause the scheduler, set `APP_LENDING_EODCRON: "-"` under the API service's
`environment` in a Compose override and recreate the API container.
Roll forward with a [checkpoint-aware worker](../docs/specs/004-resumable-loan-processing.md),
not the old claim-only job.

**Collection recovery (V18).** Stop old API workers before upgrading so every settlement and
suspense writer uses the same receipt lock. No provider evidence is backfilled. For unknown or stale
alerts, inspect `GET /api/admin/mobile-money/collections/unresolved` and `collection.check.failed` logs.
After three automatic checks, [check manually](../src/main/java/com/samwan/kibetipay/mobilemoney/README.md#collection-recovery)
when evidence is available. Never resend the prompt. To pause automatic checks during investigation,
set `app.mobile-money.recovery-cron=-` on every API instance. Preserve the check budget and receipt
history; roll forward rather than reverting to a writer without receipt locking.

**Integrity.** The ledger reconciliation runs every 5 minutes. With the observability overlay its result
is on the "KibetiPay · Operations" dashboard, and the alert rules are provisioned. Without the overlay,
an admin can trigger a run from inside the network:

```bash
docker compose -f deploy/compose.yaml exec web node -e "fetch('http://api:8080/api/admin/ledger/reconciliation',{method:'POST',headers:{Authorization:'Basic '+Buffer.from(process.argv[1]).toString('base64')}}).then(r=>r.text()).then(console.log)" 'admin:<password>'
```

## API release and rollback

Require the **Deployment rollback** check on PRs to `master`. It tests the base SHA
against the PR merge commit. Before release, run it again via **Actions → Deployment
rollback → Run workflow** on the intended candidate ref with the full commit SHA of
the **actually deployed** version. Check both SHAs in the log. Local equivalent
from the candidate checkout (Bash, Git, Docker, OpenSSL and jq):

```bash
.github/scripts/rehearse-rollback.sh "$(git rev-parse '<previous-release>^{commit}')"
```

The [drill](../docs/specs/026-deployment-rollback.md) builds committed sources, not
local edits. It uses synthetic data and tests one API rollback and payment path,
not web compatibility, every module, external providers, mixed-version writers,
production-scale migrations or recovery from data loss. Rebuilt images may differ
from deployed binaries. Keep the original images. A failed drill blocks release:
inspect the failing stage, fix compatibility and rerun. Prefer additive changes;
defer destructive changes until no supported rollback depends on the old schema.

1. Record release SHAs, running image IDs (`docker compose -f deploy/compose.yaml images`),
   configuration, currency, project and overlays. Preserve the **full** running image IDs
   (`docker inspect -f '{{.Image}}' "$(docker compose -f deploy/compose.yaml ps -q api)"`,
   likewise for `web`) under unique release tags before rebuilding. Keep the matching
   Compose files and private environment securely. Pause traffic and stop web, then all
   API workers. Leave Postgres running, take a [verified backup](#verified-local-backups)
   and review the module-specific upgrade restrictions above.
2. Build the candidate from the recorded commit. Using the same project and overlays,
   start just the API (`docker compose -f deploy/compose.yaml up -d --no-deps --wait api`).
   Check migration logs, readiness, known payment references and balances, and run
   [admin reconciliation](#operating-it) before admitting traffic. The example uses
   `exec web`; while web is stopped use `run --rm --no-deps web node ...` instead.
   Start web only after those checks pass.
3. To revert, keep traffic stopped and stop **all** candidate workers. Check that the
   tested pair, installed migrations and data are compatible, including pending jobs
   and outbox events. With matching configuration and the **same** project/database,
   override `services.api.image` and `services.web.image` with the retained release
   tags in a final Compose override. Verify IDs, then `up -d --no-deps --no-build
   --pull never --wait api` with that file included. Repeat step 2's checks, then
   start the matching web image with the same flags. Never blindly resend payments.
4. If migrations are partial, compatibility is uncertain or checks fail, keep writers
   offline, preserve evidence and roll forward with a compatible fix. Never disable
   Flyway validation, undo migrations, use `down -v` or restore over the live book.
   A [separate recovery project](#recovery-drill-and-cutover) is a last resort for
   data loss, not an application rollback: later payments may be missing.

## Verified local backups

Opt-in, for this single-host sandbox only. From the repository root, use Bash, Docker Compose v2,
OpenSSL, `shasum` and Python 3 for file and directory `fsync`. Allow disk for the archives
**and** another database, plus 512 MB of memory for the verifier. Use an encrypted local
disk, outside the checkout and `pgdata`.
The dump contains all PostgreSQL data (including event publications), **not** database roles,
deployment secrets, images or OpenSearch. Keep configuration and release versions separately.
SHA-256 detects damage; it doesn't authenticate an archive. Restore only trusted sets.
The [CI rehearsal](../.github/workflows/backup.yml) uses only synthetic data on PRs, pushes
to master, weekly and on demand. It does not back up the deployment.

```bash
.github/scripts/rehearse-backup.sh   # optional CI drill; synthetic containers only, no deploy/.env
store="$HOME/.local/share/kibetipay/backups"
deploy/backup.sh backup "$store"    # running deployment; creates a private 0700 directory
deploy/backup.sh verify "$store/<set-name>"  # recheck any published set; no pruning
```

`backup` finds the running Compose `postgres` and runs only `pg_dump` there. For an isolated
integration drill, use `deploy/backup.sh backup "$drill_store" "$synthetic_container_id"`
with a **separate** directory and the full ID of the disposable source (database/user
`kibetipay`). No command accepts a restore target. Each verification checks the manifest,
streams the custom dump to a fresh, network-disabled pgvector PG17 container and runs
[read-only reconciliation](verify-backup.sql). The container and its anonymous volume are
removed before publication. The job flushes the set to disk, renames it and flushes both parent
directories before expiring owned sets older than seven days by UTC snapshot time. Retention
requires a valid checksum and a matching `restore.ok` record of successful verification.
Do not rename sets or add files. Copy any hold to another protected location.

**Schedule.** After a successful manual run, adapt these lines in the deployment user's
crontab for daily 02:00 local time. Nothing installs or enables this automatically. Use the
same local Docker context/socket and executable paths as the manual run (add your Docker
bin directory to `PATH` if necessary). Remove the job to pause; verification still works.

```cron
PATH=/usr/local/bin:/usr/bin:/bin
MAILTO=operator@example.invalid
0 2 * * * cd /absolute/path/to/kibetipay && deploy/backup.sh backup "$HOME/.local/share/kibetipay/backups"
```

Configure working cron mail or a monitored job runner. Alert on any nonzero exit and
independently on no `Verified and published` heartbeat within 25 hours (including a sleeping
host or stopped cron). Investigate Docker, space, permissions, and the failed stage. Dump,
checksum, restore and ledger failures leave earlier sets untouched. Preserve suspect sets;
investigate ledger discrepancies before retrying, never edit ledger history. After an abrupt
host failure, first confirm no job is active; quarantine any `.backup.lock` outside the store
and inspect orphan containers before removing only a confirmed failed verifier. Rerun manually.

### Recovery drill and cutover

Target RPO: 24 hours with successful daily runs. Target RTO: 60 minutes for a small local book;
time a full drill on representative synthetic data, including application readiness and checks.
These are objectives, not guarantees. Missed jobs increase loss; host/disk loss can destroy **all**
local copies. No point-in-time or off-host recovery.

1. Pause backups, stop all writers and preserve the old volume. Stop the old project's web
   service (`docker compose -p <old-project> -f deploy/compose.yaml stop web`) to release
   `WEB_PORT` before starting the restored web service. Select the last known-good set,
   note its UTC snapshot and the potentially lost writes since then. Use the matching release,
   Compose configuration and operating currency. Never replay uncertain payments blindly.
2. Restore to a **new** Compose project only; never use `--clean`, reuse a project/volume or
   run `down -v` on the deployment. Run this block from the repository root with `archive`
   set to the full directory of the chosen set. Save the printed project name.

```bash
(
  set -eu
  deploy/backup.sh verify "${archive:?select a trusted backup set}"
  project="kibetipay-recovery-$(openssl rand -hex 12)"
  echo "Recovery project: $project"
  recovery() { docker compose -p "$project" -f deploy/compose.yaml "$@"; }
  recovery up -d --wait postgres
  # The temporary bootstrap server can pass the socket health check but does not listen on TCP.
  for ((i=0; i<60; i++)); do
    if recovery exec -T postgres pg_isready -h 127.0.0.1 -U kibetipay -d kibetipay >/dev/null; then
      break
    fi
    sleep 1
  done
  (( i < 60 )) || { echo "Recovery database not ready" >&2; exit 1; }
  recovery exec -T postgres pg_restore -U kibetipay -d kibetipay --no-owner --no-privileges \
      --exit-on-error --single-transaction < "$archive/database.dump"
  recovery exec -T postgres psql -XqAt -U kibetipay -d kibetipay -v ON_ERROR_STOP=1 < deploy/verify-backup.sql
)
```

3. On any failure keep the recovery project offline and try an earlier set in a **different**
   new project. On success compare journal counts and expected transfers against known records.
   Keep old writers stopped. Start the matching API in the recovery project only after reviewing
   pending jobs and outbox redelivery. Check readiness and admin reconciliation before starting
   the web service. Use `docker compose -p <saved-project> -f deploy/compose.yaml` consistently
   and set `COMPOSE_PROJECT_NAME` in the backup job to the new project before resuming it.
   Verify a new backup and record actual recovery time and data loss.

## Memory

Limits: Postgres 512 MB, API 768 MB, web 256 MB; with the overlay add the Collector (256 MB) and
`otel-lgtm` (1.5 GB, uses about 1 GB). The base stack runs on a 2 GB Colima VM. The overlay does not:
give the VM at least 4 GB with `colima stop && colima start --memory 4`.

## Verified

On this machine (2 GB Colima VM), base stack:
- **Health:** all services healthy.
- **Sign-in:** works for the bcrypt users, and a wrong password gets 401.
- **Money:** a wallet opened, a deposit landed, and a transfer completed (the recipient got exactly the amount).
- **Proxy:** the web proxy refuses `/admin` paths.
- **Reconciliation:** clean.
- **Exposure:** only `127.0.0.1:3080` is published. The API, actuator and Postgres aren't reachable from the host,
  and the web app isn't reachable from the network.

Overlay:
- **Grafana:** loads the KibetiPay dashboard, answers 401 without a login, and isn't reachable from the network.
- **Not run here yet:** the full overlay (API exporting through the Collector) needs the larger VM. The same
  Collector config was verified end to end in step 6 (`observability/collector/README.md`).

## Not covered

- **Public access.** Exposing this beyond the machine needs TLS, a real identity provider instead of the
  configured users, and rate limiting in front of the API.
- **Real mobile money.** No real provider is integrated. Deployed top-ups are simulated deposits only.
