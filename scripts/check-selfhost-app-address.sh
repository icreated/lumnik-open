#!/usr/bin/env bash
# Executable specification of deploy/selfhost/realm.sh's open_app_address (#2848): behind the TLS façade, up.sh lets
# the PWA's client (lumnik-spa) sign in from the façade's address. The realm ships with localhost only, and Keycloak
# answered "Invalid parameter: redirect_uri" to everybody. An address the client already has is not written again.
#
# Hermetic: `curl` is a stub on PATH. A GET of clients?clientId=lumnik-spa answers $STUB_SPA (or fails with
# STUB_GET_FAIL); a PUT to /clients/<id> records its body in $TMP/put.json (or fails with STUB_PUT_FAIL). The admin
# token must come as a header file (-H @<fd>), never on argv. Run from the repo root.

set -euo pipefail
cd "$(dirname "$0")/.."
REPO="$PWD"

TMP="$(mktemp -d "${TMPDIR:-/tmp}/selfhost-app-address.XXXXXX")"
trap 'rm -rf "$TMP"' EXIT
mkdir -p "$TMP/bin"
cat > "$TMP/bin/curl" <<'STUB'
#!/bin/sh
case "$*" in *Bearer*) echo "the token is on curl's argv: $*" >&2; exit 98 ;; esac
auth=""; prev=""
for a in "$@"; do
  case "$prev:$a" in -H:@*) auth="$(cat "${a#@}")" ;; esac
  prev="$a"
done
[ "$auth" = "Authorization: Bearer tok" ] || { echo "no bearer header from a file: '$auth'" >&2; exit 99; }
case "$*" in
  *"-X PUT"*"/admin/realms/lumnik/clients/s1") [ -n "${STUB_PUT_FAIL:-}" ] && exit 22; cat > "$STUB_DIR/put.json" ;;
  *"-X PUT"*) echo "a PUT to another resource: $*" >&2; exit 96 ;;
  *"clientId=lumnik-spa"*) [ -n "${STUB_GET_FAIL:-}" ] && exit 22; printf '%s' "$STUB_SPA" ;;
  *) echo "unexpected curl call: $*" >&2; exit 97 ;;
esac
STUB
chmod +x "$TMP/bin/curl"

SHIPPED='[{"id":"s1","clientId":"lumnik-spa","publicClient":true,"redirectUris":["http://localhost:4200/*","http://localhost:8080/app/*"]}]'
KNOWN='[{"id":"s1","clientId":"lumnik-spa","redirectUris":["https://erp.example.com/app/*"]}]'
WIDER='[{"id":"s1","clientId":"lumnik-spa","redirectUris":["https://erp.example.com/*"]}]'
NONE='[{"id":"s1","clientId":"lumnik-spa","publicClient":true}]'

fail=0
# check <name> <expected output fragment> <the redirect URIs of the PUT body as a python list, or "no PUT"> [VAR=value ...]
check() {
  local name="$1" want="$2" put="$3"; shift 3
  local out rc=0 verdict=ok noted="${NOTED-https://erp.example.com/app/*}"
  rm -f "$TMP/put.json"
  out="$(env PATH="$TMP/bin:$PATH" STUB_DIR="$TMP" HOST=erp.example.com "$@" bash -c '
    set -euo pipefail
    source "'"$REPO"'/deploy/selfhost/bearer.sh"
    source "'"$REPO"'/deploy/selfhost/realm.sh"
    open_app_address tok http://kc.test "$HOST"
  ' 2>&1)" || rc=$?
  [ "$rc" = 0 ] || verdict="rc=$rc"
  echo "$out" | grep -F -- "$want" >/dev/null || verdict="output: $out"
  if [ "$put" = "no PUT" ]; then
    [ ! -e "$TMP/put.json" ] || verdict="unexpected PUT: $(cat "$TMP/put.json")"
  elif [ ! -e "$TMP/put.json" ]; then
    verdict="no PUT"
  elif ! python3 -c "import json,sys; c=json.load(open(sys.argv[1])); sys.exit(0 if c['redirectUris'] == $put and c.get('publicClient') is True and (c.get('attributes') or {}).get('lumnik.app.address') == '$noted' else 1)" "$TMP/put.json"; then
    verdict="PUT body: $(cat "$TMP/put.json")"
  fi
  if [ "$verdict" = ok ]; then echo "ok   $name"; else echo "FAIL $name: $verdict"; fail=1; fi
}

check "the shipped client: the address added, the rest kept" "lumnik-spa: now signs in from https://erp.example.com/app/" \
  "['http://localhost:4200/*','http://localhost:8080/app/*','https://erp.example.com/app/*']" STUB_SPA="$SHIPPED"
# up.sh notes the address it added, and only ever takes that one back: an address left behind stays a door for whoever
# holds the old domain, or the old LAN address, next.
MOVED='[{"id":"s1","clientId":"lumnik-spa","publicClient":true,"attributes":{"pkce.code.challenge.method":"S256","lumnik.app.address":"https://old.example.com/app/*"},"redirectUris":["http://localhost:8080/app/*","https://old.example.com/app/*","https://by-hand.example.com/app/*"]}]'
check "a new address replaces the one it had added, and nothing else" "lumnik-spa: now signs in from https://erp.example.com/app/" \
  "['http://localhost:8080/app/*','https://by-hand.example.com/app/*','https://erp.example.com/app/*']" STUB_SPA="$MOVED"
check "it is said"                          "no longer from https://old.example.com/app/" \
  "['http://localhost:8080/app/*','https://by-hand.example.com/app/*','https://erp.example.com/app/*']" STUB_SPA="$MOVED"
NOTED="" check "the new address set by hand: the old one goes, and the new one stays the operator's" "no longer from https://old.example.com/app/" \
  "['https://erp.example.com/*']" STUB_SPA='[{"id":"s1","publicClient":true,"attributes":{"lumnik.app.address":"https://old.example.com/app/*"},"redirectUris":["https://old.example.com/app/*","https://erp.example.com/*"]}]'
NOTED="" check "the façade gone: its address goes too" "no longer from https://old.example.com/app/" \
  "['http://localhost:8080/app/*','https://by-hand.example.com/app/*']" STUB_SPA="$MOVED" HOST=
check "no façade, nothing ever added: nothing written, nothing said" "" "no PUT" STUB_SPA="$SHIPPED" HOST=
check "a client with no address: added"  "lumnik-spa: now signs in" "['https://erp.example.com/app/*']" STUB_SPA="$NONE"
check "already there: nothing written"   "lumnik-spa: signs in from https://erp.example.com/app/" "no PUT" STUB_SPA="$KNOWN"
check "a wider address the operator set: nothing written" "lumnik-spa: signs in from" "no PUT" STUB_SPA="$WIDER"
check "the client absent: said, not aborted" "!! lumnik-spa: not found" "no PUT" STUB_SPA='[]'
check "unreadable: warned, not aborted"  "!! could not read the lumnik-spa client" "no PUT" STUB_GET_FAIL=1
check "the write fails: warned"          "!! could not add https://erp.example.com/app/*" "no PUT" STUB_PUT_FAIL=1 STUB_SPA="$SHIPPED"

# The address up.sh gives it: the running hub's, whose issuer the TLS overlay set; none without the façade.
expect() { if [ "$2" = "$3" ]; then echo "ok   $1"; else echo "FAIL $1: '$2', want '$3'"; fail=1; fi; }
cat > "$TMP/bin/docker" <<'STUB'
#!/bin/sh
case "$*" in
  *"ps -q hub") echo hub1 ;;
  "inspect "*" hub1") [ "$STUB_ORIGIN" = none ] && exit 1; printf 'A=b\nQUARKUS_OIDC_TOKEN_ISSUER=%s/realms/lumnik\nC=d\n' "$STUB_ORIGIN" ;;
  *) echo "unexpected docker call: $*" >&2; exit 97 ;;
esac
STUB
chmod +x "$TMP/bin/docker"
host_with() { PATH="$TMP/bin:$PATH" STUB_ORIGIN="$2" bash -c 'set -euo pipefail; COMPOSE=(docker compose '"$1"'); source "'"$REPO"'/deploy/selfhost/tls.sh"; tls_facade_host'; }
facade="-f docker-compose.selfhost.yml -f docker-compose.tls.yml"
expect "the address the hub runs with"   "$(host_with "$facade" https://erp.example.com)" erp.example.com
expect "an address with no name"         "$(host_with "$facade" https://192.168.1.20)" 192.168.1.20
# an address that cannot be read is not a façade that is gone: up.sh would take the live address off
expect "a hub that cannot be read: a failure, never no address" "$(host_with "$facade" none >/dev/null 2>&1 && echo answered || echo failed)" failed
expect "a hub with no https issuer: a failure too" "$(host_with "$facade" http://localhost:8180 >/dev/null 2>&1 && echo answered || echo failed)" failed
expect "no façade: no address"           "$(host_with "-f docker-compose.selfhost.yml" https://erp.example.com)" ""
grep -F 'if tls_host="$(tls_facade_host)"; then' deploy/selfhost/up.sh >/dev/null \
  && ok_up="$(grep -A3 -F 'if tls_host="$(tls_facade_host)"; then' deploy/selfhost/up.sh)" \
  && grep -F 'open_app_address http://localhost:8180 "$tls_host"' <<<"$ok_up" >/dev/null \
  && echo "ok   up.sh runs it" || { echo "FAIL up.sh does not run it"; fail=1; }

exit "$fail"
