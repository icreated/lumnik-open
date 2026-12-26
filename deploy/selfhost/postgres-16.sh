# Sourced by up.sh (#2237). The stack ran PostgreSQL 16 in the volume <project>_selfhost_pg until it moved to 18, in
# <project>_selfhost_pg18. A 16 data directory does not open under 18, so on such an install this moves the data before
# the hub starts: dumps of the 16 cluster, then a restore into the new one, then each table's row count compared.
# The old volume stays: it is the way back. Its dumps stay in backups/<stamp>-postgres-16, readable by restore.sh.
#
# The new volume says where the move stands: moving-from-postgres-16 once the restore starts, moved-from-postgres-16
# once every count matched, with the 16 cluster's last checkpoint. A move that stopped halfway is done again from the
# start (the restore drops and recreates each database). Anything else stops up.sh before it starts or drops anything:
# a 16 volume that changed after the move (the previous release ran on it again), an 18 volume the move did not make
# (the stack started without up.sh), a volume that could not be read. Needs COMPOSE, ROOT,
# compose_project (volumes.sh) and pg.sh.

PG16_IMAGE=pgvector/pgvector:0.8.6-pg16
PG16_MARK=moved-from-postgres-16
PG16_STARTED=moving-from-postgres-16
PG16_CHECKPOINT=""
PG16_OLD="$(compose_project)_selfhost_pg"
PG16_NEW="$(compose_project)_selfhost_pg18"
PG16_DIR=""
# The self-host compose file's hardening, for the containers this opens on the volumes.
PG16_HARDENED=(--network none --security-opt no-new-privileges:true --cap-drop ALL)

# pg16_state — what up.sh does with the volumes: none (no 16 volume), move, or moved; any other state stops it here.
# One container reads both volumes as the postgres user, with no capability: the 16 cluster's last checkpoint
# (pg_controldata) and the 18 volume's marks. Only an answer it gave counts: a container that did not run stops up.sh.
pg16_state() {
  local rc=0
  docker volume inspect "$PG16_OLD" >/dev/null 2>&1 || { echo none; return; }
  docker volume inspect "$PG16_NEW" >/dev/null 2>&1 || { echo move; return; }
  docker run --rm "${PG16_HARDENED[@]}" --user postgres -v "$PG16_OLD:/old:ro" -v "$PG16_NEW:/new:ro" \
    --entrypoint /bin/sh "$PG16_IMAGE" -c '
      cp="$(pg_controldata /old | sed -n "s/^Latest checkpoint location: *//p")"; [ -n "$cp" ] || exit 1
      if [ -f "/new/$1" ]; then [ "$(sed -n "s/^checkpoint //p" "/new/$1")" = "$cp" ] && exit 10; exit 11; fi
      [ -f "/new/$2" ] && exit 12; exit 13' _ "$PG16_MARK" "$PG16_STARTED" || rc=$?
  case "$rc" in
    10) echo moved ;;
    12) echo move ;;
    11) {
          echo "!! $PG16_OLD changed after its data moved to $PG16_NEW: the previous release ran on it again."
          echo "   Nothing was started. Keep one of them, then re-run this script:"
          echo "     the 16 data: docker volume rm $PG16_NEW   (moved again; what was written on 18 is lost)"
          echo "     the 18 data: docker volume rm $PG16_OLD"
        } >&2; exit 1 ;;
    13) {
          echo "!! $PG16_NEW was not made by this script's move from $PG16_OLD (the stack started without up.sh?)."
          echo "   Nothing was started. If $PG16_NEW holds nothing you need: docker volume rm $PG16_NEW, then re-run;"
          echo "   to keep it instead: docker volume rm $PG16_OLD"
        } >&2; exit 1 ;;
    *) echo "!! could not read $PG16_OLD and $PG16_NEW (exit $rc): nothing was started; re-run once Docker answers" >&2
       exit 1 ;;
  esac
}

# pg16_counts <container> <superuser> <database> — "schema.table|rows" for every table, sorted.
pg16_counts() {
  docker exec -i "$1" psql -X -q -At -U "$2" -d "$3" <<'SQL' | sort
SELECT format('SELECT %L || ''|'' || count(*) FROM %I.%I', n.nspname || '.' || c.relname, n.nspname, c.relname)
FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
WHERE c.relkind = 'r' AND n.nspname NOT IN ('pg_catalog', 'information_schema') AND n.nspname !~ '^pg_toast'
\gexec
SQL
}

# dump_postgres_16 — stops the stack, opens the 16 volume in a container of its own, and writes the roles, the dumps
# and the row counts to backups/<stamp>-postgres-16, owner-only. Records the 16 cluster's superuser in .env, so the 18
# cluster is created under the same name and the dumps' owners exist there.
dump_postgres_16() {
  [[ "$(pg16_state)" == move ]] || return 0
  local super
  PG16_DIR="backups/$(date -u +%Y%m%dT%H%M%SZ)-postgres-16"
  echo "==> moving the data from PostgreSQL 16 ($PG16_OLD) to 18 ($PG16_NEW); the 16 volume is kept"
  "${COMPOSE[@]}" stop >/dev/null 2>&1 || true
  # Two servers on one data directory corrupt it: refuse while any container still runs on the volume.
  if [[ -n "$(docker ps -q --filter "volume=$PG16_OLD")" ]]; then
    echo "!! a container still runs on $PG16_OLD: stop it (docker ps --filter volume=$PG16_OLD), then re-run" >&2
    exit 1
  fi
  # The 16 server runs in a subshell whose exit stops it, however the dump ends: left on the volume, it would keep every
  # next run from starting. Its own set -e, with the caller's suspended around it: a subshell tested by || or if runs
  # without errexit, so its status is read after.
  local errexit=0 rc=0
  [[ $- == *e* ]] && errexit=1
  set +e
  (
    set -e
    umask 077
    cid=""
    trap '[[ -z "$cid" ]] || docker stop "$cid" >/dev/null 2>&1' EXIT
    trap 'exit 130' INT TERM HUP
    mkdir -p "$PG16_DIR"
    # The entrypoint gives the data directory to the postgres user, then drops to it: the compose file's capabilities.
    cid="$(docker run -d --rm "${PG16_HARDENED[@]}" --cap-add CHOWN --cap-add DAC_OVERRIDE --cap-add FOWNER \
      --cap-add SETUID --cap-add SETGID -v "$PG16_OLD:/var/lib/postgresql/data" "$PG16_IMAGE")"
    for _ in $(seq 1 60); do docker exec "$cid" pg_isready -q 2>/dev/null && break; sleep 1; done
    super="$(find_pg_super "$cid" "$(grep '^POSTGRES_USER=' .env | cut -d= -f2-)")"
    printf '%s' "$super" > "$PG16_DIR/superuser"
    # A database's dump names roles and does not hold them: the cluster's, with their passwords, are dumped apart —
    # the init scripts make the hub's and Keycloak's again, not the ones an operator added (a BI reader).
    docker exec "$cid" pg_dumpall -U "$super" --roles-only > "$PG16_DIR/roles.sql"
    for db in lumnik keycloak; do
      docker exec "$cid" psql -X -U "$super" -d "$db" -tAc 'SELECT 1' >/dev/null 2>&1 || continue
      echo "    pg_dump $db -> $PG16_DIR/$db.dump"
      docker exec "$cid" pg_dump -U "$super" -Fc "$db" > "$PG16_DIR/$db.dump"
      pg16_counts "$cid" "$super" "$db" > "$PG16_DIR/$db.rows-16"
    done
  )
  rc=$?
  ((errexit)) && set -e
  if ((rc != 0)) || [[ ! -s "$PG16_DIR/lumnik.dump" ]]; then
    rm -rf "$PG16_DIR"   # a dump cut short is no snapshot, and would count as one in backup.sh --keep (#2731)
    echo "!! could not dump the PostgreSQL 16 database (above): nothing was moved; the 16 volume is untouched, re-run" \
      "this script" >&2
    exit 1
  fi
  super="$(cat "$PG16_DIR/superuser")"
  PG16_CHECKPOINT="$(docker run --rm "${PG16_HARDENED[@]}" --user postgres -v "$PG16_OLD:/old:ro" --entrypoint /bin/sh \
    "$PG16_IMAGE" -c 'pg_controldata /old | sed -n "s/^Latest checkpoint location: *//p"')"
  [[ -n "$PG16_CHECKPOINT" ]] || { echo "!! could not read $PG16_OLD's last checkpoint: nothing was moved" >&2; exit 1; }
  record_pg_super "$super"
}

# restore_postgres_16 <container> <superuser> — restores the dumps into the 18 cluster, compares the row counts, and
# marks the new volume only when every table holds the rows it held on 16. Runs before the hub starts; up.sh replays
# 02-extensions.sql right after.
restore_postgres_16() {
  [[ -n "$PG16_DIR" ]] || return 0
  local cid="$1" super="$2" db owner
  docker exec "$cid" sh -c 'echo "$1" > "/var/lib/postgresql/$2"' _ "$PG16_OLD $PG16_DIR" "$PG16_STARTED"
  # The roles first. Those the init scripts made already exist and say so; any other error is shown.
  docker exec -i "$cid" psql -X -q -U "$super" -d postgres < "$PG16_DIR/roles.sql" 2>&1 >/dev/null \
    | grep -v 'already exists' >&2 || true
  for db in lumnik keycloak; do
    [[ -f "$PG16_DIR/$db.dump" ]] || continue
    owner=""; [[ "$db" == keycloak ]] && owner=keycloak
    echo "    pg_restore $db"
    restore_dump "$cid" "$super" "$db" "$PG16_DIR/$db.dump" "$owner" \
      || { echo "!! pg_restore of $db failed: the hub was not started; the 16 volume is untouched, re-run this script" >&2; exit 1; }
    (umask 077 && pg16_counts "$cid" "$super" "$db" > "$PG16_DIR/$db.rows-18")
    if ! diff "$PG16_DIR/$db.rows-16" "$PG16_DIR/$db.rows-18" >&2; then
      echo "!! $db does not hold the rows it held on PostgreSQL 16 (above: < 16, > 18): the hub was not started;" \
        "the 16 volume is untouched" >&2
      exit 1
    fi
    echo "    $db: $(wc -l < "$PG16_DIR/$db.rows-18" | tr -d ' ') tables, the same rows as on 16"
  done
  docker exec "$cid" sh -c 'printf "%s\ncheckpoint %s\n" "$1" "$2" > "/var/lib/postgresql/$3"' _ \
    "$PG16_OLD $PG16_DIR" "$PG16_CHECKPOINT" "$PG16_MARK"
  echo "    moved. Once the stack runs as it should: docker volume rm $PG16_OLD"
}
