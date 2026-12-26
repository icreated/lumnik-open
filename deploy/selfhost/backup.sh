#!/usr/bin/env bash
# Back up the self-host stack into backups/<UTC-stamp>/:
#   lumnik.dump        — hot pg_dump -Fc of the hub database (no downtime)
#   keycloak.dump      — hot pg_dump -Fc of Keycloak's database: realms, users, password
#                        hashes, signing keys (#1997: Keycloak keeps them in the stack's
#                        PostgreSQL; no downtime either)
# A snapshot appears in backups/ whole or not at all: it is taken in backups/.partial-<stamp>, read back to its end,
# then renamed (#2731).
# NOT covered here: .env (the master key!) — back it up separately and off-machine.
set -euo pipefail
umask 077  # #1998: a backup is every tenant's data and Keycloak's password hashes and signing keys

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT"
COMPOSE=(docker compose -f docker-compose.selfhost.yml)

KEEP=7
SKIP_KC=0
while [[ $# -gt 0 ]]; do
  case "$1" in
    --keep) KEEP="${2:?--keep needs a number}"
            # Positive integer only: a stray string would blow up the retention math,
            # and 0 would prune the snapshot this very run just created.
            [[ "$KEEP" =~ ^[1-9][0-9]*$ ]] || { echo "!! --keep must be a positive integer >= 1 (got: $KEEP)" >&2; exit 2; }
            shift 2 ;;
    --no-keycloak) SKIP_KC=1; shift ;;
    -h|--help) echo "Usage: $(basename "$0") [--keep N] [--no-keycloak]"; exit 0 ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
done

STAMP="$(date -u +%Y%m%dT%H%M%SZ)"
DIR="backups/$STAMP"
PARTIAL="backups/.partial-$STAMP"
mkdir -p "$PARTIAL"
chmod -R go= backups   # snapshots taken before #1998 were written under the caller's umask
trap 'rm -rf "$PARTIAL"' EXIT
trap 'exit 130' INT TERM HUP
# What a killed run left: no trap ran for it. A day old, so never the one another run is writing.
find backups -mindepth 1 -maxdepth 1 -name '.partial-*' -mtime +0 -exec rm -rf {} +

failed() {
  echo "!! $1: no snapshot was kept, the earlier ones are untouched" >&2
  exit 1
}

# dump_db <database>: a hot pg_dump -Fc into the snapshot, then read back to its end: a dump cut short still lists its
# contents (pg_restore -l), and only reading its data finds it.
dump_db() {
  local dump="$PARTIAL/$1.dump"
  echo "==> pg_dump (hot) -> $DIR/$1.dump"
  "${COMPOSE[@]}" exec -T postgres sh -c 'pg_dump -U "${POSTGRES_USER:-lumnik}" -Fc "$1"' _ "$1" > "$dump" \
    || failed "pg_dump of $1 failed"
  [[ -s "$dump" ]] || failed "pg_dump of $1 produced an empty file"
  "${COMPOSE[@]}" exec -T postgres pg_restore -f /dev/null < "$dump" || failed "the dump of $1 cannot be read back"
}
dump_db lumnik
[[ "$SKIP_KC" -eq 1 ]] || dump_db keycloak
mv "$PARTIAL" "$DIR"

# Retention: keep the newest $KEEP snapshots. A directory without the hub's dump is none, and counts for nothing.
SNAPSHOTS=()
for d in backups/*/; do [[ -s "${d}lumnik.dump" ]] && SNAPSHOTS+=("$d"); done
if [[ "${#SNAPSHOTS[@]}" -gt "$KEEP" ]]; then
  rm -rf "${SNAPSHOTS[@]:0:$((${#SNAPSHOTS[@]} - KEEP))}"   # a glob is sorted, and the names are dates
  echo "==> retention: pruned to the newest $KEEP backups"
fi

echo "==> done: $DIR"
echo "    reminder: back up .env separately — losing LUMNIK_SECRET_MASTER_KEY makes stored secrets unrecoverable."
