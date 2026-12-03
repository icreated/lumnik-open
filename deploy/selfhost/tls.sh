# Sourced by up.sh: the TLS façade's Caddyfile after `up -d` (#1997, #2266). Caddy reads deploy/tls/Caddyfile when it
# starts. A Caddy `up -d` left running as it was is reloaded, without a cut: it runs, so its admin API answers, and a
# failed reload is Caddy refusing the file, which leaves it on the one it had. A Caddy `up -d` started read the current
# file then, and needs no reload: one that is not running is a façade that is down. Needs COMPOSE.

# tls_facade_started — when the Caddy container started, empty when there is none. up.sh asks it before `up -d`.
tls_facade_started() {
  [[ " ${COMPOSE[*]} " == *"docker-compose.tls.yml "* ]] || return 0
  local cid
  cid="$("${COMPOSE[@]}" ps -q caddy 2>/dev/null)" || return 0
  [[ -z "$cid" ]] || docker inspect -f '{{.State.StartedAt}}' "$cid"
}

# reload_tls_facade <start time before up -d>
reload_tls_facade() {
  [[ " ${COMPOSE[*]} " == *"docker-compose.tls.yml "* ]] || return 0
  local cid out
  cid="$("${COMPOSE[@]}" ps -q caddy 2>/dev/null)" || true
  if [[ -z "$cid" || "$(docker inspect -f '{{.State.Running}}' "$cid")" != true ]]; then
    echo "  !! the TLS façade is not running: ${COMPOSE[*]} logs caddy" >&2
    return 0
  fi
  if [[ "$(docker inspect -f '{{.State.StartedAt}}' "$cid")" != "$1" ]]; then
    echo "    TLS façade: started on deploy/tls/Caddyfile"
    return 0
  fi
  if out="$("${COMPOSE[@]}" exec -T caddy caddy reload --config /etc/caddy/Caddyfile 2>&1)"; then
    echo "    TLS façade: Caddyfile reloaded"
  else
    # Caddy keeps serving the file it had: say why, and never restart it on a file it refused.
    echo "$out" | tail -n 3 >&2
    echo "  !! the TLS façade kept its previous Caddyfile: fix deploy/tls/Caddyfile, then re-run this script" >&2
  fi
}
