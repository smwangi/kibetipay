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
cleanup() { compose down --volumes --remove-orphans --rmi local; }
trap cleanup EXIT
trap 'exit 1' HUP INT TERM
compose build browser
compose up -d --wait --wait-timeout 240 web
compose run --rm --no-deps browser
