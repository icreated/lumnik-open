#!/usr/bin/env bash
# Restore a backup.sh snapshot into the RUNNING self-host stack.
#   usage: restore.sh [--sent-up-to <event>,<generation>] backups/<UTC-stamp>
#   --sent-up-to: the highest X-Lumnik-Event-Id and ${generation} your receivers hold, when a hub elsewhere gave them
# The snapshot is read to its end before anything stops, then restored into databases of its own beside the live ones,
# whose names change at the end, together: a step that fails leaves the live data as it was (#2731). The hub is stopped
# meanwhile (no writes mid-restore), and Keycloak too if the snapshot has its database.
# For a FRESH machine: run up.sh first (init scripts
# create roles/DB), then this script, and restore your saved .env BEFORE up.sh.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT"
COMPOSE=(docker compose -f docker-compose.selfhost.yml)

SENT=(0 0) sent_given=""
if [[ "${1:-}" == --sent-up-to ]]; then
  [[ "${2:-}" =~ ^([0-9]{1,18}),([0-9]{1,18})$ ]] \
    || { echo "!! --sent-up-to takes two numbers: <highest event>,<highest generation>" >&2; exit 1; }
  SENT=("$((10#${BASH_REMATCH[1]}))" "$((10#${BASH_REMATCH[2]}))")   # 10#: a leading zero is not octal
  sent_given=1
  shift 2
fi
DIR="${1:?usage: restore.sh [--sent-up-to <event>,<generation>] backups/<UTC-stamp>}"
[[ -s "$DIR/lumnik.dump" ]] || { echo "!! $DIR/lumnik.dump not found, or empty" >&2; exit 1; }
[[ ! -e "$DIR/keycloak.dump" || -s "$DIR/keycloak.dump" ]] || { echo "!! $DIR/keycloak.dump is empty: this snapshot cannot restore Keycloak" >&2; exit 1; }
# A snapshot taken before #1997 holds Keycloak's H2 store, which this stack no longer runs. Refused before anything
# changes.
if [[ -f "$DIR/keycloak-data.tgz" && ! -f "$DIR/keycloak.dump" ]]; then
  {
    echo "!! $DIR holds Keycloak's store from before it moved to PostgreSQL (keycloak-data.tgz)."
    echo "   Restore it with the scripts of the release that took it, then come back to this one and run"
    echo "   ./deploy/selfhost/up.sh: it moves the realm to PostgreSQL (docs/operations/backup-restore.md)."
  } >&2
  exit 1
fi

# shellcheck source=deploy/selfhost/pg.sh
source deploy/selfhost/pg.sh
pg_cid="$("${COMPOSE[@]}" ps -q postgres)"
[[ -n "$pg_cid" ]] || { echo "!! the stack's PostgreSQL does not run: start it with ./deploy/selfhost/up.sh" >&2; exit 1; }
pg_super="$("${COMPOSE[@]}" exec -T postgres sh -c 'printf %s "${POSTGRES_USER:-lumnik}"' </dev/null)"   # stdin is the operator's Enter

DBS=(lumnik)
[[ ! -f "$DIR/keycloak.dump" ]] || DBS+=(keycloak)

# admin_sql — SQL on stdin, one transaction, from the database no restore replaces.
admin_sql() { docker exec -i "$pg_cid" psql -X -q -At -1 -v ON_ERROR_STOP=1 -U "$pg_super" -d postgres; }

left="$(admin_sql <<< "SELECT string_agg(datname, ' ') FROM pg_database WHERE datname IN ('lumnik_before_restore', 'keycloak_before_restore')")"
if [[ -n "$left" ]]; then
  {
    echo "!! an earlier restore was cut off after it put its data in place. What the stack held before it is still in: $left"
    echo "   Nothing was changed. Keep it or drop it (docs/operations/backup-restore.md#troubleshooting), then re-run."
  } >&2
  exit 1
fi

echo "==> reading the snapshot to its end"
for db in "${DBS[@]}"; do
  docker exec -i "$pg_cid" pg_restore -f /dev/null < "$DIR/$db.dump" \
    || { echo "!! $DIR/$db.dump is damaged or cut short: nothing was changed. Take another snapshot." >&2; exit 1; }
done

free_kb="$(docker exec "$pg_cid" df -Pk /var/lib/postgresql | awk 'NR==2 {print $4}')"
live_kb="$(admin_sql <<< "SELECT sum(pg_database_size(datname))::bigint / 1024 FROM pg_database WHERE datname IN ('lumnik', 'keycloak')")"
echo "    the live databases take $((live_kb / 1024)) MB; $((free_kb / 1024)) MB are free for the restored copy beside them"
[[ "$free_kb" -gt "$live_kb" ]] || echo "!! that may not be enough: free some space first if the snapshot is as large"

echo "!! This OVERWRITES the hub database (and Keycloak's, if present in the snapshot)"
echo "   with $DIR. Press Enter to continue, Ctrl-C to abort."
read -r

# take_place <from suffix> <aside suffix> — for every database, the live one steps aside to <db><aside> and <db><from>
# takes its name, all in one transaction: whatever cuts it, the names are all the old ones or all the new. PostgreSQL
# renames a database nobody is connected to, and lets nobody in once it started: the sessions are ended just before. A
# client that came back in between makes it fail with nothing changed, so it is tried again.
take_place() {
  local db
  for _ in 1 2 3; do
    for db in "${DBS[@]}"; do
      echo "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = '$db';"
      echo "ALTER DATABASE \"$db\" RENAME TO \"$db$2\";"
      echo "ALTER DATABASE \"$db$1\" RENAME TO \"$db\";"
    done | admin_sql >/dev/null && return
  done
  return 1
}

drop_dbs() {
  local db
  for db in "${DBS[@]}"; do docker exec "$pg_cid" dropdb -U "$pg_super" --if-exists --force "$db$1" || return; done
}

# The numbers of events and of metric results leave the hub (X-Lumnik-Event-Id, ${generation}), and the snapshot does not
# know those given after it (#2845). The database being replaced does, and --sent-up-to says what a hub elsewhere gave: the
# restored numbers go on past the highest.
NUMBERS=(event_outbox_id_seq metric_generation_id_seq)

# read_the_numbers_sent — from the live database, the hub stopped: its last numbers, and the bound of an earlier restore the
# hub has not applied yet. Unread and not given, they stop the restore: that
# database is dropped at the end, and nothing else here knows them.
read_the_numbers_sent() {
  local i live
  for i in 0 1; do
    if live="$(docker exec "$pg_cid" psql -X -q -At -v ON_ERROR_STOP=1 -U "$pg_super" -d lumnik \
        -c "SELECT greatest(0, (SELECT max(last_value) FROM pg_sequences WHERE schemaname = 'core' AND sequencename = '${NUMBERS[i]}'),
              (SELECT split_part(split_part(v, '=', 2), ',', $((i + 1)))::bigint FROM pg_db_role_setting s
                 JOIN pg_database d ON d.oid = s.setdatabase, unnest(s.setconfig) v
               WHERE d.datname = current_database() AND s.setrole = 0 AND v LIKE 'lumnik.sent@_up@_to=%' ESCAPE '@'))")"; then
      [[ "$live" -le "${SENT[i]}" ]] || SENT[i]="$live"
    elif [[ -z "$sent_given" ]]; then
      echo "!! the live database does not say the last numbers it gave: run it again with --sent-up-to <event>,<generation>," >&2
      echo "   the highest your receivers hold, 0,0 if none (docs/operations/backup-restore.md#restore)" >&2
      return 1
    fi
  done
}

# keep_the_numbers_sent — the bound, written on the restored database: the hub applies it at its start, after its migrations
# and before it gives a number (ClusterMoveRepair), so a sequence the snapshot is too old to have is moved too.
keep_the_numbers_sent() {
  docker exec "$pg_cid" psql -X -q -v ON_ERROR_STOP=1 -U "$pg_super" -d postgres \
    -c "ALTER DATABASE lumnik SET lumnik.sent_up_to = '${SENT[0]},${SENT[1]}'" || return 1
  echo "    the numbers of events go on past ${SENT[0]}, those of metric results past ${SENT[1]}"
}

# However the script ends: the stack comes back (set -e would otherwise leave the hub, and possibly Keycloak, down until
# someone notices), on the data it had unless every step went through. Armed BEFORE the first stop so there is no
# unguarded window. `start` on an already-running service is a harmless no-op. Which data has the live names is asked of
# PostgreSQL: a Ctrl-C can land right after the renaming.
finish() {
  local rc=$? held
  trap - EXIT
  trap '' INT TERM HUP
  set +e
  held="$(admin_sql <<< "SELECT count(*) FROM pg_database WHERE datname = 'lumnik_before_restore'")"
  if [[ "$held" == 1 ]]; then
    "${COMPOSE[@]}" stop keycloak hub >/dev/null 2>&1
    take_place _before_restore _restoring && held=0
  fi
  if [[ "$held" == 0 ]]; then
    drop_dbs _restoring >/dev/null 2>&1
    echo "!! the restore did not go through (above): the stack keeps the data it had" >&2
  else
    echo "!! the restore did not go through (above), and PostgreSQL could not put the earlier data back. If they exist," >&2
    echo "   ${DBS[*]/%/_before_restore} hold it (docs/operations/backup-restore.md#troubleshooting)" >&2
  fi
  "${COMPOSE[@]}" start keycloak hub >/dev/null 2>&1
  exit "$((rc == 0 ? 1 : rc))"
}
trap finish EXIT
trap 'exit 130' INT TERM HUP

echo "==> stopping the hub"
"${COMPOSE[@]}" stop hub
read_the_numbers_sent

for db in "${DBS[@]}"; do
  echo "==> restoring the $db database beside the live one"
  owner=""; [[ "$db" == keycloak ]] && owner=keycloak
  restore_dump "$pg_cid" "$pg_super" "${db}_restoring" "$DIR/$db.dump" "$owner"
done

echo "==> putting the restored data in place"
[[ "${#DBS[@]}" -eq 1 ]] || "${COMPOSE[@]}" stop keycloak
take_place _restoring _before_restore
# The rights on pg_catalog the dump leaves out, and the database's own, which createdb does not give (#2237).
docker exec -i "$pg_cid" psql -q -v ON_ERROR_STOP=1 -U "$pg_super" -d lumnik < infra/postgres/init/02-extensions.sql
if [[ "${#DBS[@]}" -gt 1 ]]; then
  # A new database opens to every role: 03-keycloak.sh closes it again.
  "${COMPOSE[@]}" exec -T postgres sh -c 'POSTGRES_USER="${POSTGRES_USER:-lumnik}" bash /docker-entrypoint-initdb.d/03-keycloak.sh'
fi
keep_the_numbers_sent
trap '"${COMPOSE[@]}" start keycloak hub >/dev/null 2>&1 || true' EXIT   # restored: only the services are left to start
drop_dbs _before_restore || echo "!! could not drop ${DBS[*]/%/_before_restore}: drop them by hand, they only take space" >&2

echo "==> starting the hub"
[[ "${#DBS[@]}" -eq 1 ]] || "${COMPOSE[@]}" start keycloak
"${COMPOSE[@]}" start hub
trap - EXIT

echo "==> done."
echo "    scar reminder: if the public origin/issuer changed since this backup was taken,"
echo "    JIT identities in the hub DB reference the OLD issuer — restore to the same"
echo "    origin, or migrate identity.app_user.idp_issuer."
