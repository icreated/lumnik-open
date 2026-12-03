# Sourced by up.sh, restore.sh and postgres-16.sh: the stack's PostgreSQL, as each of them reaches it by container.

# find_pg_super <container> [claimed] — the bootstrap superuser of the volume behind <container>. The VOLUME outranks
# the claim: the name is frozen into PGDATA at first init, and .env can be silent (older installs) or wrong (a
# regenerated .env stamps 'lumnik' over a pre-rename volume). 'adempiere' is the only other name ever bootstrapped.
find_pg_super() {
  local name
  for name in "${2:-}" lumnik; do
    [[ -n "$name" ]] && docker exec "$1" psql -X -U "$name" -d lumnik -tAc 'SELECT 1' >/dev/null 2>&1 \
      && { printf '%s' "$name"; return; }
  done
  printf adempiere
}

# record_pg_super <name> — writes POSTGRES_USER into .env, so compose interpolation and every later run agree with the
# volume. .env holds the secrets: owner-only, the temporary file included.
record_pg_super() {
  (
    umask 077
    if grep -q '^POSTGRES_USER=' .env; then
      awk -v v="$1" 'BEGIN{FS=OFS="="} $1=="POSTGRES_USER" {print "POSTGRES_USER="v; next} {print}' .env > .env.tmp
      mv .env.tmp .env
    else
      printf 'POSTGRES_USER=%s\n' "$1" >> .env
    fi
    chmod 600 .env
  )
}

# restore_dump <container> <superuser> <database> <dump file> [owner] — drops and recreates <database>, then restores
# the dump into it without its rights on pg_catalog's functions: those are the server's of the day the dump was taken
# (17 changed pg_logical_emit_message's arguments, so 16's do not apply to 18), and 02-extensions.sql gives them for
# the server that runs (#2237). Drop + create also truly removes what was created after the dump, and avoids the
# partitioned-table limit of an in-place --clean; --force ends the sessions still connected. The dump streams on
# stdin: only its table of contents is kept, in the container's /tmp.
restore_dump() {
  local cid="$1" super="$2" db="$3" dump="$4" owner="${5:-}"
  docker exec "$cid" dropdb -U "$super" --if-exists --force "$db" || return
  docker exec "$cid" createdb -U "$super" ${owner:+-O "$owner"} "$db" || return
  docker exec -i "$cid" pg_restore -l < "$dump" | grep -v " ACL pg_catalog " \
    | docker exec -i "$cid" sh -c 'cat > "/tmp/restore-$1.list"' _ "$db" || return
  docker exec -i "$cid" pg_restore -U "$super" -d "$db" -L "/tmp/restore-$db.list" < "$dump"
}
