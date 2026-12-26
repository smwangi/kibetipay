#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."
project="kp-browser-$(openssl rand -hex 12)"
CHECK_DB_PASSWORD=$(openssl rand -hex 24)
CHECK_SESSION_SECRET=$(openssl rand -hex 32)
CHECK_USER_PASSWORD=$(openssl rand -hex 16)
CHECK_ADMIN_PASSWORD=$(openssl rand -hex 16)
export CHECK_DB_PASSWORD CHECK_SESSION_SECRET CHECK_USER_PASSWORD CHECK_ADMIN_PASSWORD

compose() { docker compose -p "$project" -f quality/browser/compose.yaml "$@"; }
cleanup() {
    local rc=$?
    if (( rc != 0 )); then
        # Keep diagnostics bounded and omit credentials, cookies and authentication headers.
        compose logs --no-color --tail 60 postgres api web 2>&1 |
            awk 'BEGIN {
                for (key in ENVIRON) {
                    if (key ~ /^CHECK_/ && length(ENVIRON[key])) sensitive[ENVIRON[key]] = 1
                }
            }
            {
                if (tolower($0) ~ /password|token|secret|authorization|cookie/) next
                for (value in sensitive) if (index($0, value)) next
                print substr($0, 1, 500)
            }' >&2 || true
    fi
    compose down --volumes --remove-orphans --rmi local || { if (( rc == 0 )); then rc=1; fi; }
    exit "$rc"
}
trap cleanup EXIT
trap 'exit 1' HUP INT TERM
compose build browser
compose up -d --wait --wait-timeout 240 web
compose run --rm --no-deps browser
