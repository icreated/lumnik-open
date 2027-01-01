#!/usr/bin/env bash
# Stop the self-host lumnik stack, the overlays' services included (TLS proxy, search cluster, a file of your own). Pass
# --volumes to ALSO delete the postgres data volume, which holds Keycloak's database too, and the search index (a full
# reset — you lose all ingested data and Keycloak state). The TLS proxy's certificates stay.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT"
# Without a .env, compose can't interpolate the required (:?) vars — but that also means the stack was
# never started from here, so there is nothing to stop.
if [[ ! -f .env ]]; then
  echo "==> nothing to stop — no .env (start the stack first: ./deploy/selfhost/up.sh)"
  exit 0
fi
# A full reset also removes volumes by name, below: the project's name is read first, so that without it nothing is touched.
project=""
for arg in "$@"; do
  case "$arg" in
    -v|--volumes)
      # shellcheck source=deploy/selfhost/volumes.sh
      source deploy/selfhost/volumes.sh
      project="$(compose_project)" ;;
  esac
done
# --remove-orphans takes the overlays' services, which the base file does not name (#2881). mailpit is in the base file,
# behind its profile: compose leaves it running unless the profile is named.
docker compose --profile mailpit -f docker-compose.selfhost.yml down --remove-orphans "$@"
# Keycloak's H2 volume from before #1997 and PostgreSQL 16's from before #2237 are no longer in the compose file: a full
# reset removes them by name, or the next up.sh would move their data back. So it does the search cluster's, which only its
# overlay names: the index holds a copy of the data.
if [[ -n "$project" ]]; then
  for vol in selfhost_kc selfhost_pg opensearch-data opensearch-tls; do
    docker volume rm "${project}_$vol" >/dev/null 2>&1 && echo "    removed ${project}_$vol" || true
  done
fi
