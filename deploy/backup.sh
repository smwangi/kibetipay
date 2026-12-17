#!/usr/bin/env bash
# Local, single-host Compose backup. Only the pg_dump source is selectable.
set -euo pipefail
umask 077
export LC_ALL=C
here=$(cd "$(dirname "$0")" && pwd)
pattern='^kibetipay-([0-9]{8}T[0-9]{6}Z)-[0-9a-f]{16}$'
lock='' candidate='' target=''

fail() { echo "Backup failed: $*" >&2; exit 1; }

cleanup() {
    local result=$?
    if [[ -n $target ]]; then
        docker rm -fv "$target" >/dev/null || result=1
    fi
    if [[ -d $candidate && ! -L $candidate ]]; then
        rm -f "$candidate/database.dump" "$candidate/verified.sha256" "$candidate/restore.ok" || result=1
        rmdir "$candidate" || result=1
    fi
    if [[ -n $lock ]]; then
        rmdir "$lock" || result=1
    fi
    exit "$result"
}
trap cleanup EXIT
trap 'exit 1' HUP INT TERM

manifest() {
    local hash
    hash=$(shasum -a 256 < "$1/database.dump") || return 1
    printf '%s  %s/database.dump\n' "${hash%% *}" "${1##*/}"
}

valid_set() {
    local dir=$1 file
    [[ -d $dir && -O $dir && ! -L $dir && ${dir##*/} =~ $pattern ]] || return 1
    for file in "$dir/database.dump" "$dir/verified.sha256"; do
        [[ -f $file && -O $file && ! -L $file && -s $file ]] || return 1
    done
    manifest "$dir" | cmp -s - "$dir/verified.sha256"
}

verify() {
    local dir=$1 nonce
    valid_set "$dir" || fail "invalid backup set or SHA-256 mismatch"
    # pg17 creates its own anonymous volume. No shared mounts, ports, credentials or network.
    nonce=$(openssl rand -hex 16)
    target="kibetipay-verifier-$nonce"
    docker run -d --rm --name "$target" --network none --memory 512m \
        -e POSTGRES_USER=kibetipay -e POSTGRES_DB=kibetipay -e POSTGRES_HOST_AUTH_METHOD=trust \
        pgvector/pgvector:pg17 >/dev/null
    # Only the final server listens on TCP, not the entrypoint's bootstrap server.
    for ((i=0; i<60; i++)); do
        if docker exec "$target" pg_isready -h 127.0.0.1 -U kibetipay -d kibetipay >/dev/null; then
            break
        fi
        sleep 1
    done
    (( i < 60 )) || fail "verification database not ready"
    docker exec -i "$target" pg_restore -U kibetipay -d kibetipay --no-owner --no-privileges \
        --exit-on-error --single-transaction < "$dir/database.dump" 2>/dev/null || fail "pg_restore"
    docker exec -i "$target" psql -XqAt -U kibetipay -d kibetipay -v ON_ERROR_STOP=1 \
        < "$here/verify-backup.sql" || fail "restored ledger checks"
    docker rm -fv "$target" >/dev/null
    target=''
}

flush() {
    python3 - "$@" <<'PY'
import os
import sys

for path in sys.argv[1:]:
    fd = os.open(path, os.O_RDONLY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)
PY
}

prune() {
    local root=$1 cutoff dir files record
    cutoff=$(date -u -v-7d +%Y%m%dT%H%M%SZ 2>/dev/null || date -u -d '7 days ago' +%Y%m%dT%H%M%SZ)
    shopt -s nullglob dotglob
    for dir in "$root"/kibetipay-*; do
        [[ ${dir##*/} =~ $pattern && ${BASH_REMATCH[1]} < $cutoff ]] || continue
        [[ -d $dir && ! -L $dir ]] || continue
        files=("$dir"/*)
        (( ${#files[@]} == 3 )) || continue
        record=$dir/restore.ok
        [[ -f $record && -O $record && ! -L $record ]] || continue
        valid_set "$dir" || continue
        cmp -s "$record" "$dir/verified.sha256" || continue
        rm "$dir/database.dump" "$dir/verified.sha256" "$record"
        rmdir "$dir"
    done
}

if [[ $# == 2 && $1 == verify ]]; then
    verify "${2%/}"
    echo "Verified $2"
    exit 0
fi
[[ ( $# == 2 || $# == 3 ) && $1 == backup ]] ||
    fail "usage: $0 backup PRIVATE_DIRECTORY [SOURCE_CONTAINER_ID] | verify BACKUP_SET"
root=${2%/}
[[ -n $root && $root != -* ]] || fail "use an explicit backup directory"
mkdir -p "$root"
[[ -d $root && -O $root && ! -L $root ]] || fail "directory must be owned and not a symlink"
mode=$(stat -c %a "$root" 2>/dev/null || stat -f %Lp "$root")
[[ $mode == 700 ]] || fail "directory must have mode 0700"
# Let mkdir finish and record ownership before acting on cancellation.
cancelled=0
trap 'cancelled=1' HUP INT TERM
(trap '' HUP INT TERM; exec mkdir "$root/.backup.lock") || fail "backup running or stale lock"
lock=$root/.backup.lock
trap 'exit 1' HUP INT TERM
(( cancelled == 0 )) || exit 1
if [[ $# == 3 ]]; then
    source_id=$3
else
    source_id=$(docker compose -f "$here/compose.yaml" ps --no-trunc -q postgres)
fi
[[ $source_id =~ ^[0-9a-f]{64}$ ]] || fail "expected exactly one running source container"
name=kibetipay-$(date -u +%Y%m%dT%H%M%SZ)-$(openssl rand -hex 8)
candidate=$lock/$name
mkdir "$candidate"
docker exec "$source_id" pg_dump -w -U kibetipay -Fc --lock-wait-timeout=30s kibetipay \
    > "$candidate/database.dump" 2>/dev/null || fail "pg_dump"
manifest "$candidate" > "$candidate/verified.sha256"
verify "$candidate"
cp "$candidate/verified.sha256" "$candidate/restore.ok"
flush "$candidate/database.dump" "$candidate/verified.sha256" "$candidate/restore.ok" "$candidate"
[[ ! -e $root/$name && ! -L $root/$name ]] || fail "backup already exists"
mv "$candidate" "$root/$name"
candidate=''
flush "$root" "$lock"
prune "$root"
echo "Verified and published $root/$name"
