#!/usr/bin/env bash
# #2731: deploy/selfhost/backup.sh keeps a snapshot it could read back or none, and restore.sh leaves the live data as it
# was unless every step went through. Runs the real scripts in a scratch copy of the tree, on a throwaway compose project
# of its own (a real PostgreSQL, never the stack of this machine). The hub and Keycloak are not started: `docker compose
# stop|start` of either is only logged. A shim on PATH makes one call fail, or cuts a dump short, when asked.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
WORK="$(mktemp -d)"
TREE="$WORK/tree"
export COMPOSE_PROJECT_NAME="lumnik-check-2731-$$"
REAL_DOCKER="$(command -v docker)"
export REAL_DOCKER WORK
trap 'cd "$TREE" && "$REAL_DOCKER" compose -f docker-compose.selfhost.yml down -v >/dev/null 2>&1; rm -rf "$WORK"' EXIT
trap 'exit 130' INT TERM HUP

mkdir -p "$TREE/deploy" "$TREE/infra/postgres" "$WORK/bin"
cp -R "$ROOT/deploy/selfhost" "$TREE/deploy/"
cp -R "$ROOT/infra/postgres/init" "$TREE/infra/postgres/"
cp "$ROOT/docker-compose.selfhost.yml" "$TREE/"
cd "$TREE"
# Every variable the compose file asks for, with a word: nothing here is a secret.
grep -oE '\$\{[A-Z_]+:\?' docker-compose.selfhost.yml | tr -d '${:?' | sort -u | sed 's/$/=throwaway/' > .env

cat > "$WORK/bin/docker" <<'SHIM'
#!/usr/bin/env bash
# FAIL_ON: a call whose words hold it fails. CUT_DUMP: pg_dump prints that many bytes, and says it went well.
case " $* " in
  *" compose "*" stop "*|*" compose "*" start "*) echo "$*" | sed 's/.*yml //' >> "$WORK/services"; exit 0 ;;
esac
if [[ -n "${FAIL_ON:-}" && " $* " == *"$FAIL_ON"* ]]; then echo "shim: refused" >&2; exit 1; fi
if [[ -n "${CUT_DUMP:-}" && " $* " == *"pg_dump "* ]]; then "$REAL_DOCKER" "$@" | head -c "$CUT_DUMP"; exit 0; fi
exec "$REAL_DOCKER" "$@"
SHIM
chmod +x "$WORK/bin/docker"
export PATH="$WORK/bin:$PATH"

COMPOSE=("$REAL_DOCKER" compose -f docker-compose.selfhost.yml)
"${COMPOSE[@]}" up -d --wait postgres >/dev/null 2>&1 || { "${COMPOSE[@]}" logs postgres | tail -20; exit 1; }
# Over TCP, as up.sh waits: the server that runs the init scripts answers on the socket only.
for _ in $(seq 1 60); do "${COMPOSE[@]}" exec -T postgres pg_isready -q -h 127.0.0.1 && break; sleep 1; done
sql() { "${COMPOSE[@]}" exec -T postgres psql -X -q -At -v ON_ERROR_STOP=1 -U lumnik -d "$1" -c "$2"; }

fail=0
bad() { echo "FAIL $1"; sed 's/^/     | /' "$WORK/out"; fail=1; }
expect() { if [[ "$2" == "$3" ]]; then echo "ok   $1"; else bad "$1: got '$2', want '$3'"; fi; }
said() { if grep -qF -- "$2" "$WORK/out"; then echo "ok   $1"; else bad "$1: not said: $2"; fi; }
# run [VAR=value ...] <script> [args]: its exit code in RC, what it says in $WORK/out
run() { : > "$WORK/services"; RC=0; env "$@" > "$WORK/out" 2>&1 <<< "" || RC=$?; }
snapshots() { ls -A backups | wc -l | tr -d ' '; }
databases() { sql postgres "SELECT string_agg(datname, ' ' ORDER BY datname) FROM pg_database WHERE NOT datistemplate AND datallowconn"; }
live() { echo "$(sql lumnik 'SELECT count(*) FROM core.orders') $(sql keycloak 'SELECT count(*) FROM realm')"; }
# What a failed restore must leave: the live rows, no database beside them, the services asked to start again.
untouched() {
  expect "$1: it fails" "$RC" "${2:-1}"
  expect "$1: the live data is as it was" "$(live)" "3000 1"
  expect "$1: no other database is left" "$(databases)" "keycloak lumnik postgres"
}

sql lumnik "CREATE TABLE core.orders AS SELECT g AS id, md5(g::text) AS label FROM generate_series(1, 2000) g"
# The numbers the receivers keep (#2845), at 10 and 5 in the snapshot.
sql lumnik "CREATE TABLE core.event_outbox (id bigserial); CREATE TABLE core.metric_generation (id bigserial)"
numbers() { sql lumnik "SELECT string_agg(last_value::text, ' ' ORDER BY sequencename) FROM pg_sequences WHERE schemaname = 'core' AND sequencename IN ('event_outbox_id_seq', 'metric_generation_id_seq')"; }
# The bound the hub reads at its start, after its migrations and before it gives a number.
bound() { sql postgres "SELECT coalesce((SELECT array_to_string(setconfig, ' ') FROM pg_db_role_setting s JOIN pg_database d ON d.oid = s.setdatabase WHERE datname = 'lumnik' AND setrole = 0), 'none')"; }
given() { sql lumnik "SELECT setval('core.event_outbox_id_seq', $1), setval('core.metric_generation_id_seq', $2)" >/dev/null; }
given 10 5
sql keycloak "CREATE TABLE realm AS SELECT 'lumnik' AS name"
sql keycloak "ALTER TABLE realm OWNER TO keycloak"

# ── backup ──────────────────────────────────────────────────────────────────────────────────────────────────────────
run bash deploy/selfhost/backup.sh
expect "a backup goes through" "$RC" 0
GOOD="$(ls -d backups/2*/)"; GOOD="${GOOD%/}"
expect "it holds both databases" "$(ls "$GOOD" | tr '\n' ' ')" "keycloak.dump lumnik.dump "
expect "nothing is left beside it" "$(snapshots)" 1
sleep 1   # a snapshot is named by the second

run CUT_DUMP=9000 bash deploy/selfhost/backup.sh --keep 1
expect "a dump cut short is no snapshot" "$RC $(snapshots)" "1 1"
said "a dump cut short is said" "the dump of lumnik cannot be read back"
run CUT_DUMP=0 bash deploy/selfhost/backup.sh --keep 1
expect "an empty dump is no snapshot" "$RC $(snapshots)" "1 1"
run "FAIL_ON=pg_dump" bash deploy/selfhost/backup.sh --keep 1
expect "a pg_dump that fails leaves no snapshot" "$RC $(snapshots)" "1 1"
expect "the good snapshot is still there" "$(test -s "$GOOD/lumnik.dump" && echo yes)" yes

mkdir -p backups/20990101T000000Z   # what a failed run of an older backup.sh left
run bash deploy/selfhost/backup.sh --keep 2
expect "a directory without a dump does not push a snapshot out" "$RC $(test -s "$GOOD/lumnik.dump" && echo yes)" "0 yes"
rmdir backups/20990101T000000Z

# ── restore ─────────────────────────────────────────────────────────────────────────────────────────────────────────
sql lumnik "INSERT INTO core.orders SELECT g, 'after the snapshot' FROM generate_series(2001, 3000) g"

mkdir -p "$WORK/cut" "$WORK/cutkc"
head -c "$(($(wc -c < "$GOOD/lumnik.dump") / 2))" "$GOOD/lumnik.dump" > "$WORK/cut/lumnik.dump"
cp "$GOOD/lumnik.dump" "$WORK/cutkc/"
head -c "$(($(wc -c < "$GOOD/keycloak.dump") - 40))" "$GOOD/keycloak.dump" > "$WORK/cutkc/keycloak.dump"
run bash deploy/selfhost/restore.sh "$WORK/cut"
untouched "the hub's dump cut in half"
expect "the hub's dump cut in half: nothing was stopped" "$(cat "$WORK/services")" ""
said "the hub's dump cut in half: said" "damaged or cut short: nothing was changed"
run bash deploy/selfhost/restore.sh "$WORK/cutkc"
untouched "Keycloak's dump cut short"
expect "Keycloak's dump cut short: nothing was stopped" "$(cat "$WORK/services")" ""

run "FAIL_ON=-L /tmp/restore-lumnik_restoring.list" bash deploy/selfhost/restore.sh "$GOOD"
untouched "the restore of the hub's data fails"
said "the restore of the hub's data fails: said" "the stack keeps the data it had"
expect "the restore of the hub's data fails: the services start again" "$(tail -1 "$WORK/services")" "start keycloak hub"
run "FAIL_ON=-L /tmp/restore-keycloak_restoring.list" bash deploy/selfhost/restore.sh "$GOOD"
untouched "the restore of Keycloak's data fails"
run "FAIL_ON=03-keycloak.sh" bash deploy/selfhost/restore.sh "$GOOD"
untouched "a step fails once the restored data is in place"
expect "a step fails once the restored data is in place: the services start again" "$(tail -1 "$WORK/services")" "start keycloak hub"

sql postgres "CREATE DATABASE lumnik_before_restore"
run bash deploy/selfhost/restore.sh "$GOOD"
expect "a restore killed half-way before: refused" "$RC $(live)" "1 3000 1"
said "a restore killed half-way before: said" "lumnik_before_restore"
sql postgres "DROP DATABASE lumnik_before_restore"

run bash deploy/selfhost/restore.sh --sent-up-to 12 "$GOOD"
untouched "a --sent-up-to with one number"
said "a --sent-up-to with one number: said" "--sent-up-to takes two numbers"
expect "a --sent-up-to with one number: nothing was stopped" "$(cat "$WORK/services")" ""

# What the replaced database gave since the snapshot left the hub: the numbers go on past it, before the hub starts.
given 5000 900
run "FAIL_ON=SET lumnik.sent_up_to" bash deploy/selfhost/restore.sh "$GOOD"
untouched "the bound cannot be written"
expect "the bound cannot be written: they are the live ones" "$(numbers)" "5000 900"

# A session that stays connected, as a reporting tool's: it is ended, the restore goes through.
"${COMPOSE[@]}" exec -T postgres psql -X -q -U lumnik -d lumnik -c 'SELECT pg_sleep(120)' >/dev/null 2>&1 &
run bash deploy/selfhost/restore.sh "$GOOD"
expect "a restore goes through" "$RC" 0
expect "the live names take connections" "$(sql postgres "SELECT bool_and(datallowconn) FROM pg_database WHERE datname IN ('lumnik', 'keycloak')")" t
expect "the data is the snapshot's" "$(live)" "2000 1"
expect "no other database is left after a restore" "$(databases)" "keycloak lumnik postgres"
expect "the hub starts last" "$(tail -1 "$WORK/services")" "start hub"
expect "the replaced database's last numbers are the bound" "$(bound)" "lumnik.sent_up_to=5000,900"
said "the replaced database's last numbers are the bound: said" "go on past 5000, those of metric results past 900"
given 5000 900   # as the hub does at its start
expect "Keycloak's database opens to its role only" \
  "$(sql postgres "SELECT has_database_privilege('lumnik_app', 'keycloak', 'CONNECT'), pg_get_userbyid(datdba) FROM pg_database WHERE datname = 'keycloak'")" "f|keycloak"
expect "the read-only role cannot call set_config" \
  "$(sql lumnik "SELECT has_function_privilege('lumnik_readonly', 'set_config(text,text,boolean)', 'EXECUTE')")" f
expect "the migration role may create in the database" \
  "$(sql lumnik "SELECT has_database_privilege('lumnik_admin', 'lumnik', 'CREATE')")" t

rm "$GOOD/keycloak.dump"
sql keycloak "INSERT INTO realm VALUES ('kept')"
run bash deploy/selfhost/restore.sh "$GOOD"
expect "a snapshot without Keycloak leaves its database alone" "$RC $(live)" "0 2000 2"

run bash deploy/selfhost/restore.sh --sent-up-to 07000,08 "$GOOD"
# The restore just above left its bound, and no hub started since to apply it.
expect "the receivers' numbers count too, and a bound not applied yet: the highest of all" "$RC $(bound)" "0 lumnik.sent_up_to=7000,900"
given 7000 900
run "FAIL_ON=max(last_value)" bash deploy/selfhost/restore.sh "$GOOD"
expect "a replaced database that does not say its numbers: nothing is restored" "$RC $(numbers)" "1 7000 900"
said "a replaced database that does not say its numbers: said" "run it again with --sent-up-to"
expect "a replaced database that does not say its numbers: the services start again" "$(tail -1 "$WORK/services")" "start keycloak hub"
run "FAIL_ON=max(last_value)" bash deploy/selfhost/restore.sh --sent-up-to 8000,950 "$GOOD"
expect "the receivers' numbers are enough then" "$RC $(bound)" "0 lumnik.sent_up_to=8000,950"
given 8000 950

# A snapshot from before the hub kept metric results: no sequence to move, the bound waits for the one the hub makes.
sql lumnik "ALTER TABLE core.metric_generation RENAME TO kept; ALTER SEQUENCE core.metric_generation_id_seq RENAME TO kept_id_seq"
sleep 1
run bash deploy/selfhost/backup.sh
OLD="$(ls -d backups/2*/ | tail -1)"; OLD="${OLD%/}"
sql lumnik "ALTER TABLE core.kept RENAME TO metric_generation; ALTER SEQUENCE core.kept_id_seq RENAME TO metric_generation_id_seq"
run bash deploy/selfhost/restore.sh "$OLD"
expect "a snapshot older than metric results keeps the bound" "$RC $(bound)" "0 lumnik.sent_up_to=8000,950"
expect "a snapshot older than metric results asks nothing by hand" "$(grep -c setval "$WORK/out")" 0

exit "$fail"
