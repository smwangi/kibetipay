#!/usr/bin/env bash
# No Compose or external DB: both source and restores have isolated disposable storage.
set -euo pipefail
umask 077
cd "$(dirname "$0")/../.."
mkdir -p target
root=target/backup-rehearsal-$(openssl rand -hex 8)
mkdir "$root"
source_name=kibetipay-rehearsal-$(openssl rand -hex 16)
cleanup() {
    local result=$?
    docker rm -fv "$source_name" >/dev/null || result=1
    for dir in "$root"/kibetipay-*; do
        if [[ -L $dir ]]; then
            rm "$dir"
        elif [[ -d $dir ]]; then
            rm -f "$dir/database.dump" "$dir/verified.sha256" "$dir/restore.ok" "$dir/updated"
            rmdir "$dir"
        fi
    done
    rm -f "$root/other.dump"
    rmdir "$root"
    exit "$result"
}
trap cleanup EXIT
trap 'exit 1' HUP TERM INT
source_id=$(docker run -d --rm --name "$source_name" --network none --memory 512m \
    -e POSTGRES_USER=kibetipay -e POSTGRES_DB=kibetipay -e POSTGRES_HOST_AUTH_METHOD=trust \
    pgvector/pgvector:pg17)
[[ $source_id =~ ^[0-9a-f]{64}$ ]]
for ((i=0; i<60; i++)); do
    if docker exec "$source_id" pg_isready -h 127.0.0.1 -U kibetipay -d kibetipay >/dev/null; then
        break
    fi
    sleep 1
done
(( i < 60 ))
sql() { docker exec -i "$source_id" psql -XqAt -U kibetipay -d kibetipay -v ON_ERROR_STOP=1 "$@"; }
printf '%s\n' src/main/resources/db/migration/V*.sql | sort -tV -k2,2n |
    while read -r file; do cat "$file"; echo; done | sql
sql <<'SQL'
CREATE EXTENSION vector;
BEGIN;
INSERT INTO wallet_platform_currency (currency) VALUES ('KES');
INSERT INTO wallet_account (id, owner_id, currency, type, status, balance_minor, created_at)
VALUES (gen_random_uuid(), 'drill', 'KES', 'USER', 'ACTIVE', 1234, now());
UPDATE wallet_account SET balance_minor = -1234 WHERE owner_id = 'system:float';
INSERT INTO wallet_journal VALUES (gen_random_uuid(), 'drill-deposit', 'DEPOSIT', now());
INSERT INTO wallet_ledger_entry
SELECT gen_random_uuid(), j.id, a.id, CASE WHEN a.balance_minor > 0 THEN 'CREDIT' ELSE 'DEBIT' END,
       1234, a.currency, a.balance_minor, now()
FROM wallet_account a CROSS JOIN wallet_journal j WHERE a.balance_minor <> 0;
COMMIT;
SQL

reject() {
    local reason=$1 output
    shift
    if output=$(deploy/backup.sh "$@" 2>&1); then
        echo "Unexpected success: $reason" >&2
        exit 1
    fi
    [[ $output == *"$reason"* ]] || { echo "$output" >&2; exit 1; }
    echo "Detected $reason"
}

deploy/backup.sh backup "$root" "$source_id"
sets=("$root"/kibetipay-*)
first=${sets[0]}
deploy/backup.sh verify "$first" | grep 'journals=1 entries=2'

# Age a known-good set and bind both records to the older name, without changing host time.
old=$root/kibetipay-20000101T000000Z-1111111111111111
mv "$first" "$old"
for record in verified.sha256 restore.ok; do
    sed "s/${first##*/}/${old##*/}/" "$old/$record" > "$old/updated"
    mv "$old/updated" "$old/$record"
done
unverified=$root/kibetipay-20000101T000000Z-2222222222222222
mkdir "$unverified"
echo invalid > "$unverified/database.dump"
cp "$old/verified.sha256" "$unverified/verified.sha256"
reject SHA-256 verify "$unverified"
(cd "$root" && shasum -a 256 "${unverified##*/}/database.dump") > "$unverified/verified.sha256"
reject pg_restore verify "$unverified"
echo unrelated > "$root/other.dump"
ln -s "${unverified##*/}" "$root/kibetipay-20000101T000000Z-3333333333333333"

mkdir "$root/.backup.lock"
reject 'backup running' backup "$root" "$source_id"
rmdir "$root/.backup.lock"
reject pg_dump backup "$root" "$(printf '%064d' 0)"
sql -c "UPDATE wallet_account SET balance_minor = 1 WHERE owner_id = 'system:lending-pool'"
reject 'Wallet currency or balance mismatch' backup "$root" "$source_id"
sql -c "UPDATE wallet_account SET balance_minor = 0 WHERE owner_id = 'system:lending-pool'"
sql -c 'ALTER TABLE wallet_account RENAME COLUMN version TO missing_version'
reject 'column "version" does not exist' backup "$root" "$source_id"
sql -c 'ALTER TABLE wallet_account RENAME COLUMN missing_version TO version'
[[ -f $old/database.dump && ! -d $root/.backup.lock ]]
sets=("$root"/kibetipay-*)
[[ ${#sets[@]} == 3 ]]
deploy/backup.sh backup "$root" "$source_id"
[[ ! -e $old && -f $unverified/database.dump && -f $root/other.dump ]]
(cd "$root" && shasum -a 256 -c "${unverified##*/}/verified.sha256")
[[ -L $root/kibetipay-20000101T000000Z-3333333333333333 ]]
sql -c "INSERT INTO wallet_journal VALUES (gen_random_uuid(), 'empty', 'TRANSFER', now())"
reject 'Invalid journal' backup "$root" "$source_id"
sets=("$root"/kibetipay-*)
[[ ${#sets[@]} == 3 && ! -d $root/.backup.lock ]]
echo "Rehearsal passed: populated restore, failures, cleanup and seven-day retention"
