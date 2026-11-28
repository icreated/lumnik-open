#!/usr/bin/env bash
# loadtest/metric-bench.sh — how long a metric view takes to read, live (#2150) or materialised (#2156). Not a gate:
# it prints numbers.
#
# Starts a throwaway PostgreSQL in memory (tmpfs) under its own name, with the roles and grants of a real install
# (infra/postgres/init/01-roles.sh and 02-extensions.sql), boots the hub's test application against it, and runs
# lumnik-hub's MetricViewBench: every read as lumnik_readonly under RLS, as an Ask reads. The container is removed by
# name on exit, whatever happens. Its materialised arm (#2156) also times the build of a `materialize: true` metric
# over the fused entity, then reads its published view the same way. Its mutations arm (#2168), after the tiers, times
# the digest a build stores, over one table with MUTATIONS ledger rows.
#
#   ./loadtest/metric-bench.sh                         # 100 000, 1 000 000 and 3 000 000 rows
#   TIERS=100000 ./loadtest/metric-bench.sh            # one tier
#
# Environment (all optional):
#   TIERS       comma-separated row counts, default 100000,1000000,3000000
#   MUTATIONS   the mutations arm's ledger rows on one table, default 500000
#   TMPFS_SIZE  the database's memory, default 6g (3 M rows in two sources take about 1.5 GB)
#   JAVA_HOME   must be Java 21 (see CLAUDE.md)
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
. scripts/lib/java21.sh

NAME=metric-bench-pg
TIERS="${TIERS:-100000,1000000,3000000}"
MUTATIONS="${MUTATIONS:-500000}"
TMPFS_SIZE="${TMPFS_SIZE:-6g}"

fail() { echo "❌ $*" >&2; exit 1; }

if docker ps -a --format '{{.Names}}' | grep -qx "$NAME"; then
  fail "a container named $NAME already exists — remove it first: docker rm -fv $NAME"
fi
trap 'docker rm -fv "$NAME" >/dev/null 2>&1 || true' EXIT

# the container's own superuser is lumnik_app, as the %test DevServices container's is; the init files then create
# lumnik_admin and lumnik_readonly, and take set_config and the other functions from the readonly role
docker run -d --name "$NAME" \
  --tmpfs "/var/lib/postgresql/data:rw,size=$TMPFS_SIZE" \
  -e POSTGRES_DB=lumnik -e POSTGRES_USER=lumnik_app -e POSTGRES_PASSWORD=lumnik_app_dev_password \
  -v "$ROOT/infra/postgres/init/01-roles.sh:/docker-entrypoint-initdb.d/01-roles.sh:ro" \
  -v "$ROOT/infra/postgres/init/02-extensions.sql:/docker-entrypoint-initdb.d/02-extensions.sql:ro" \
  -p 127.0.0.1::5432 pgvector/pgvector:0.8.6-pg16 >/dev/null

# the entrypoint runs a temporary server for initdb, then the real one: wait for the second ready line
for _ in $(seq 1 120); do
  [ "$(docker logs "$NAME" 2>&1 | grep -c 'database system is ready to accept connections')" -ge 2 ] && break
  sleep 1
done
[ "$(docker logs "$NAME" 2>&1 | grep -c 'database system is ready to accept connections')" -ge 2 ] \
  || fail "$NAME did not become ready"
PORT="$(docker port "$NAME" 5432/tcp | head -1 | sed 's/.*://')"
echo "✓ $NAME on 127.0.0.1:$PORT (tmpfs $TMPFS_SIZE)"

LOG="$(mktemp -t metric-bench.XXXXXX)"
echo "… running (log: $LOG)"
if ! mvn -B -ntp test -pl lumnik-hub -am -Dtest=MetricViewBench -Dsurefire.failIfNoSpecifiedTests=false \
    -Djacoco.skip=true -Dquarkus.http.test-port=0 -Dquarkus.devservices.enabled=false \
    -Dquarkus.datasource.jdbc.url="jdbc:postgresql://127.0.0.1:$PORT/lumnik" -Dbench.tiers="$TIERS" \
    -Dbench.mutations="$MUTATIONS" >"$LOG" 2>&1; then
  tail -60 "$LOG" >&2
  fail "the bench failed — full log: $LOG"
fi
awk '/BENCH2150 RESULTS/ { on = 1; next } on && /^\|/ { print } on && !/^\|/ { on = 0 }' "$LOG"
