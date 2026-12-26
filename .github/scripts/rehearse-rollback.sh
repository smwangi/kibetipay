#!/usr/bin/env bash
# Only committed release sources and disposable containers; never load deployment settings.
set -euo pipefail
cd "$(dirname "$0")/../.."

fail() { echo "Rollback gate failed: $*" >&2; exit 1; }
previous=${1:-}
candidate=$(git rev-parse HEAD)
[[ $previous =~ ^[0-9a-f]{40}$ && $(git cat-file -t "$previous") == commit ]] ||
    fail "provide the full SHA of an available previous commit"
[[ $previous != "$candidate" ]] || fail "previous and candidate releases must differ"

run=kibetipay-rollback-$(openssl rand -hex 12)
phase=build
api='' db='' client='' network='' old_image='' new_image='' build_dir=''
cleanup() {
    local rc=$? id
    if (( rc != 0 )); then
        echo "FAILED at $phase: rollback safety not established; block release." >&2
        if [[ -n $api ]]; then docker logs --tail 40 "$api" >&2 || true; fi
    fi
    for id in "$api" "$client" "$db"; do
        if [[ -n $id ]]; then docker rm -fv "$id" >/dev/null || rc=1; fi
    done
    if [[ -n $network ]]; then docker network rm "$network" >/dev/null || rc=1; fi
    for id in "$new_image" "$old_image"; do
        if [[ -n $id ]]; then docker image rm --no-prune "$id" >/dev/null || rc=1; fi
    done
    if [[ -n $build_dir ]]; then
        rm -f "$build_dir/image-id" && rmdir "$build_dir" || rc=1
    fi
    exit "$rc"
}
trap cleanup EXIT
trap 'exit 1' HUP TERM INT
build_dir=$(mktemp -d)

build() {
    git archive "$1" Dockerfile .dockerignore pom.xml src |
        docker build --progress=plain --iidfile "$build_dir/image-id" \
            --label "org.opencontainers.image.revision=$1" --label "rollback.run=$run" - >&2 || return
    cat "$build_dir/image-id"
    rm "$build_dir/image-id"
}
echo "Building previous $previous and candidate $candidate ($run)"
old_image=$(build "$previous")
new_image=$(build "$candidate")
[[ -n $old_image && -n $new_image && $old_image != "$new_image" ]] || fail "expected distinct images"
echo "Previous: $old_image; candidate: $new_image"

phase=database
db_password=$(openssl rand -hex 24)
user_password=$(openssl rand -hex 24)
admin_password=$(openssl rand -hex 24)
network=$(docker network create --internal "$run")
db=$(docker run -d --network "$network" --network-alias db --memory 512m \
    --tmpfs /var/lib/postgresql/data:size=256m -e POSTGRES_USER=kibetipay -e POSTGRES_PASSWORD="$db_password" \
    pgvector/pgvector:pg17)
client=$(docker run -d --network "$network" --entrypoint sleep curlimages/curl:8.16.0 1800)
deadline=$((SECONDS + 60))
until docker exec "$db" pg_isready -h 127.0.0.1 -U kibetipay -t 2 >/dev/null; do
    (( SECONDS < deadline )) || fail "database not ready"
    sleep 1
done

start() {
    phase=$1
    echo "$phase: starting $2"
    api=$(docker run -d --network "$network" --network-alias api --memory 768m \
        -e DB_URL=jdbc:postgresql://db:5432/kibetipay -e DB_USERNAME=kibetipay -e DB_PASSWORD="$db_password" \
        -e GEMINI_API_KEY=unused -e APP_AI_ENABLED=false -e APP_INSIGHTS_ENABLED=false \
        -e KIBETIPAY_SANDBOX_DEPOSITS=true \
        -e APP_SECURITY_USERS_0_USERNAME=sender -e APP_SECURITY_USERS_0_PASSWORD="{noop}$user_password" \
        -e APP_SECURITY_USERS_1_USERNAME=recipient -e APP_SECURITY_USERS_1_PASSWORD="{noop}$user_password" \
        -e APP_SECURITY_USERS_2_USERNAME=auditor -e APP_SECURITY_USERS_2_PASSWORD="{noop}$admin_password" \
        -e APP_SECURITY_USERS_2_ROLES_0=ADMIN "$2")
    local deadline=$((SECONDS + 240))
    until docker exec "$client" curl -fs -m 3 http://api:8081/actuator/health/readiness |
            jq -e '.status == "UP"' >/dev/null; do
        [[ $(docker inspect -f '{{.State.Running}}' "$api") == true ]] || fail "$phase API exited"
        (( SECONDS < deadline )) || fail "$phase API not ready"
        sleep 2
    done
    echo "$phase: ready"
}
stop() {
    docker stop -t 30 "$api" >/dev/null
    docker rm -v "$api" >/dev/null
    api=
}
sql() {
    docker exec -i -e PGOPTIONS='-c statement_timeout=10000 -c default_transaction_read_only=on' \
        "$db" psql -XqAt -U kibetipay -v ON_ERROR_STOP=1 "$@"
}
request() {
    local user=$1 path=$2 password=$user_password
    if [[ $user == auditor ]]; then password=$admin_password; fi
    shift 2
    docker exec "$client" curl -fsS -m 15 -u "$user:$password" "http://api:8080/api/$path" "$@"
}
balance() {
    request "$1" wallets/me | jq -e --argjson minor "$2" \
        '.balance.currency == "KES" and .balance.minor == $minor' >/dev/null || fail "$1 balance"
}
transfer() {
    request sender transfers -H "Idempotency-Key: $1" --json '{"recipient":"recipient","amount":"12.34"}'
}
completed() {
    local result deadline=$((SECONDS + 45))
    while :; do
        result=$(request sender "transfers/$1")
        if ! jq -e '.status == "PENDING_RISK"' <<<"$result" >/dev/null; then break; fi
        (( SECONDS < deadline )) || fail "settlement timed out"
        sleep 1
    done
    jq -e --arg id "$1" --arg ref "$2" '.id == $id and .txnRef == $ref and .status == "COMPLETED"
        and .initiatorId == "sender" and .recipientId == "recipient" and .currency == "KES"
        and .amount == "12.34"' <<<"$result" >/dev/null || fail "completed receipt $1"
}
reconcile() {
    request auditor admin/ledger/reconciliation -X POST | jq -e '
        .mismatches == {unbalanced_journal:0, balance_drift:0, entry_currency:0, trial_balance:0}
        and .samples == []' >/dev/null || fail "admin reconciliation"
    local counts
    counts=$(sql < deploy/verify-backup.sql)
    [[ $counts == "journals=$1 entries=$2 "* ]] || fail "unexpected book: $counts"
    echo "$phase: clean reconciliation; $counts"
}
flyway_history() {
    sql -c 'SELECT installed_rank, version, script, checksum, success FROM flyway_schema_history ORDER BY installed_rank'
}
check_migrations() {
    local expected applied
    expected=$(git ls-tree --name-only "$1:src/main/resources/db/migration" | grep '^V.*\.sql$' | LC_ALL=C sort)
    applied=$(sql -c "SELECT script FROM flyway_schema_history WHERE success AND script LIKE 'V%.sql'" | LC_ALL=C sort)
    [[ $applied == "$expected" ]] || fail "$phase Flyway migrations differ from $1"
    echo "$phase: all versioned SQL applied; latest $(sql -c 'SELECT script FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1')"
}

start previous "$old_image"
check_migrations "$previous"
request sender wallets -X POST >/dev/null
request recipient wallets -X POST >/dev/null
request sender wallets/me/deposits -H 'Idempotency-Key: rollback-deposit' --json '{"amount":"100.00"}' >/dev/null
balance sender 10000
reconcile 1 2
stop

start candidate "$new_image"
check_migrations "$candidate"
balance sender 10000
receipt=$(transfer candidate-payment)
id=$(jq -er 'select(.replayed == false) | .transferId' <<<"$receipt")
ref=$(jq -er '.txnRef' <<<"$receipt")
completed "$id" "$ref"
balance sender 8766
balance recipient 1234
reconcile 2 4
stop
migrations=$(flyway_history)
[[ -n $migrations ]] || fail "missing Flyway history"
entries=$(sql -c 'SELECT * FROM wallet_ledger_entry ORDER BY id')

start rollback "$old_image"
completed "$id" "$ref"
transfer candidate-payment | jq -e --arg id "$id" --arg ref "$ref" \
    '.replayed == true and .transferId == $id and .txnRef == $ref' >/dev/null || fail "unsafe retry"
balance sender 8766
balance recipient 1234
reconcile 2 4
[[ $(sql -c 'SELECT * FROM wallet_ledger_entry ORDER BY id') == "$entries" ]] || fail "ledger changed on retry"

# A read-compatible schema may still reject inserts from the previous writer.
fresh=$(transfer rollback-payment)
fresh_id=$(jq -er 'select(.replayed == false) | .transferId' <<<"$fresh")
fresh_ref=$(jq -er '.txnRef' <<<"$fresh")
completed "$fresh_id" "$fresh_ref"
balance sender 7532
balance recipient 2468
reconcile 3 6
stop
[[ $(flyway_history) == "$migrations" ]] || fail "rollback changed Flyway history"
echo "Rollback passed: same payment, safe retry, working writer and unchanged migrations."
