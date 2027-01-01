# Sourced by up.sh and down.sh (#1579). A volume freezes the passwords of the .env that created it — Postgres' superuser,
# Keycloak's admin. A fresh .env over surviving volumes brings the hub up and leaves the realm accounts locked,
# behind a hint about .env when the cause is the volumes. Refuse before writing anything; never remove them.
# Spec: scripts/check-selfhost-fresh-env.sh.

# The project Compose works on, as Compose says it: COMPOSE_PROJECT_NAME of the shell or of .env, else the folder's name
# (#2881). The volumes' names start with it: a name guessed here would reach another stack's. Run from the repo root.
compose_project() {
  local name
  name="$(docker compose -f docker-compose.selfhost.yml config --no-interpolate | sed -n 's/^name: *//p' | tr -d "\"'")" || name=""
  if [[ -z "$name" ]]; then
    echo "!! docker compose does not say this project's name — run: docker compose -f docker-compose.selfhost.yml config --no-interpolate" >&2
    return 1
  fi
  printf '%s' "$name"
}

refuse_fresh_env_over_volumes() {
  local project all found
  project="$(compose_project)"
  # Fail closed: a volume list we could not read is not an empty one, and the .env written next would stay.
  if ! all="$(docker volume ls -q --filter "label=com.docker.compose.project=$project")"; then
    echo "!! could not list Docker volumes — is Docker running? Nothing was written; re-run once it is." >&2
    exit 1
  fi
  found="$(echo "$all" | grep -E '_selfhost_(pg|pg18|kc)$' || true)"
  [[ -z "$found" ]] && return 0
  {
    echo "!! no .env, but this stack's volumes survive from an earlier install:"
    echo "$found" | sed 's/^/     /'
    echo "   They keep the passwords of the .env that created them; fresh secrets would lock Keycloak and the realm accounts."
    echo "   Either put back the .env that created them (your backup), then re-run this script,"
    echo "   or remove them — this DELETES the hub's data and Keycloak's:"
    echo "     docker compose -p $project -f docker-compose.selfhost.yml down -v"
    # Keycloak's H2 volume from before #1997 is no longer in the compose file: down -v leaves it.
    if echo "$found" | grep -q '_selfhost_kc$'; then echo "     docker volume rm ${project}_selfhost_kc"; fi
    # PostgreSQL 16's volume from before #2237 neither.
    if echo "$found" | grep -q '_selfhost_pg$'; then echo "     docker volume rm ${project}_selfhost_pg"; fi
  } >&2
  exit 1
}
