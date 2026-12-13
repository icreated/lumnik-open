#!/usr/bin/env bash
# loadtest/lux-seed.sh — seeds a hub for Lux's budget (#2336): 200 csv-file endpoints, 50 one-row materialised metrics
# over them, 50 vitals. Not a gate: it seeds; ./loadtest/run.sh lux.js then measures GET /api/platform/lux.
#
# For an isolated hub, never a live one: it applies, through `lm` and its current context, 200 connectors, 50
# entities, 50 metrics and 50 vitals, all named lux-seed (LuxSeed for the entities), and runs each connector once. Each
# connector expects its file every day by 07:00 in Paris and reads one small file that this script writes into DROP:
# the tenant's folder of the hub's LUMNIK_CSV_LOCAL_ROOT, <root>/<tenant id>, on the machine the hub reads it from.
# Each metric's entity fuses 4 of the connectors, so the 50 vitals sit over the 200 endpoints.
#
#   DROP=/path/to/root/1 ./loadtest/lux-seed.sh
#   K6_TENANT=1 BASE_URL=http://127.0.0.1:18080 ./loadtest/run.sh lux.js     # a dev-bypass hub
#
# Environment:
#   DROP      required: the tenant's folder of the hub's local root
#   METRICS   metrics, entities and vitals, default 50
#   SOURCES   connectors per entity, default 4 (METRICS x SOURCES endpoints)
#   LM        the lm binary, default lm
set -euo pipefail

DROP="${DROP:?set DROP to the tenant folder of the hub local root: <LUMNIK_CSV_LOCAL_ROOT>/<tenant id>}"
METRICS="${METRICS:-50}"
SOURCES="${SOURCES:-4}"
LM="${LM:-lm}"

fail() { echo "❌ $*" >&2; exit 1; }

[ -d "$DROP" ] || fail "DROP ($DROP) is not a folder"
mkdir -p "$DROP/lux-seed"
TMP="$(mktemp -d -t lux-seed.XXXXXX)"
trap 'rm -rf "$TMP"' EXIT

# retry: a step that waits on the hub (a table a run is still writing, a metric being computed)
retry() {
  local tries=$1; shift
  for _ in $(seq 1 "$tries"); do
    "$@" >/dev/null 2>&1 && return 0
    sleep 2
  done
  "$@"
}

echo "… $((METRICS * SOURCES)) connectors"
for i in $(seq 1 "$METRICS"); do
  for j in $(seq 1 "$SOURCES"); do
    printf 'k,v\n1,%s\n' "$j" >"$DROP/lux-seed/$i-$j.csv"
    "$LM" apply -f - >/dev/null <<YAML
apiVersion: connectors.lumnik.io/v1
kind: Connector
metadata:
  name: lux-seed-$i-$j
  connector_type: csv-file
  scopes: [seed]
spec:
  transport:
    kind: local
    path: lux-seed/$i-$j.csv
  parser:
    has_header: true
  after_process: none
  expects:
    every: day
    by: "07:00"
    zone: Europe/Paris
  mapping:
    cell:
      - parse-number: { column: v, decimal-separator: "." }
YAML
    "$LM" connector run "lux-seed-$i-$j" >/dev/null
  done
done

echo "… $METRICS entities, metrics and vitals"
for i in $(seq 1 "$METRICS"); do
  sources=""
  for j in $(seq 1 "$SOURCES"); do
    sources+="  - table: t_lux_seed_${i}_${j}
    map: { k: k, v: v$j }
"
  done
  cat >"$TMP/entity.yaml" <<YAML
kind: Entity
name: LuxSeed$i
match: [k]
scopes: [seed]
sources:
$sources
YAML
  # the entity waits for its tables: their runs may still be writing them
  retry 30 "$LM" entity apply -f "$TMP/entity.yaml"
  "$LM" metric apply -f - >/dev/null <<YAML
apiVersion: apps.lumnik.io/v1
kind: Metric
metadata:
  name: lux_seed_$i
spec:
  scope: seed
  title: Lux seed $i
  materialize: true
  source:
    entity: LuxSeed$i
  measures:
    n: { count: rows }
YAML
  "$LM" vital apply -f - >/dev/null <<YAML
apiVersion: apps.lumnik.io/v1
kind: Vital
metadata:
  name: lux-seed-$i
spec:
  metric: lux_seed_$i
  measure: n
  above:
    watch: 100
    critical: 200
YAML
done

echo "… waiting for the $METRICS metrics to be computed"
for i in $(seq 1 "$METRICS"); do
  retry 150 "$LM" metric get "lux_seed_$i" >/dev/null || fail "lux_seed_$i is not computed"
done
echo "✓ seeded: $((METRICS * SOURCES)) endpoints, $METRICS metrics, $METRICS vitals"
