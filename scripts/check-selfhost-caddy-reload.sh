#!/usr/bin/env bash
# Executable specification of deploy/selfhost/tls.sh (#2266): after `up -d`, up.sh reloads the TLS façade's Caddyfile
# without a cut (#1997) when `up -d` left Caddy running as it was, and warns that it kept its previous file only when
# that Caddy refused it. A Caddy `up -d` started read the current file at start: it is not reloaded, and only a Caddy
# that is not running is reported, as a façade that is down.
#
# Hermetic: `docker` is a stub on PATH. Caddy's start time is STUB_BEFORE before `up -d` and STUB_AFTER after it
# (empty = no container); STUB_RUNNING says whether it runs; `caddy reload` answers STUB_RELOAD (ok, or an error text).
# Run from the repo root.

set -euo pipefail
cd "$(dirname "$0")/.."
REPO="$PWD"

TMP="$(mktemp -d "${TMPDIR:-/tmp}/selfhost-caddy-reload.XXXXXX")"
trap 'rm -rf "$TMP"' EXIT
mkdir -p "$TMP/bin"
cat > "$TMP/bin/docker" <<'STUB'
#!/bin/sh
echo "$*" >> "$STUB_LOG"
phase="$(cat "$STUB_PHASE")"
case "$*" in
  *"ps -q caddy")
    if [ "$phase" = before ]; then [ -n "${STUB_BEFORE:-}" ] && echo c-before
    else [ -n "${STUB_AFTER:-}" ] && echo c-after; fi; exit 0 ;;
  "inspect -f {{.State.StartedAt}} c-before") echo "$STUB_BEFORE" ;;
  "inspect -f {{.State.StartedAt}} c-after")  echo "$STUB_AFTER" ;;
  "inspect -f {{.State.Running}} c-after")    echo "${STUB_RUNNING:-true}" ;;
  *"caddy reload"*)
    [ "${STUB_RELOAD:-ok}" = ok ] && exit 0
    echo "$STUB_RELOAD" >&2; exit 1 ;;
  *) echo "unexpected docker call: $*" >&2; exit 97 ;;
esac
STUB
chmod +x "$TMP/bin/docker"

fail=0
# check <name> <overlay files> <expected fragment ("" = no output)> <absent fragment ("" = none)> [VAR=value ...]
check() {
  local name="$1" files="$2" want="$3" absent="$4"; shift 4
  local out
  : > "$TMP/log"; echo before > "$TMP/phase"
  out="$(env PATH="$TMP/bin:$PATH" STUB_LOG="$TMP/log" STUB_PHASE="$TMP/phase" FILES="$files" "$@" bash -c '
    set -euo pipefail
    source "'"$REPO"'/deploy/selfhost/tls.sh"
    COMPOSE=(docker compose -f docker-compose.selfhost.yml $FILES)
    before="$(tls_facade_started)"
    echo after > "$STUB_PHASE"   # up -d
    reload_tls_facade "$before"
  ' 2>&1)" || { echo "FAIL $name: the functions failed"; echo "$out" | sed 's/^/    /'; fail=1; return; }
  if { [ -z "$want" ] && [ -n "$out" ]; } || { [ -n "$want" ] && ! echo "$out" | grep -qF -- "$want"; } \
     || { [ -n "$absent" ] && echo "$out" | grep -qF -- "$absent"; }; then
    echo "FAIL $name"; echo "    got:    $out" | head -6; echo "    want:   $want"; echo "    absent: $absent"; fail=1
  else
    echo "ok   $name"
  fi
}
reloads() { grep -c "caddy reload" "$TMP/log" || true; }
T1=2026-12-02T23:13:51.1Z
T2=2026-12-02T23:14:07.9Z
TLS="-f docker-compose.tls.yml"

check "no TLS overlay: nothing asked of Caddy"      "" "" ""
[ ! -s "$TMP/log" ] || { echo "FAIL no TLS overlay: docker was called"; fail=1; }

check "a Caddy up -d left running is reloaded"      "$TLS" "TLS façade: Caddyfile reloaded" "!!" STUB_BEFORE=$T1 STUB_AFTER=$T1
check "a Caddy up -d left running that refuses the file keeps its previous one, and the file is named" \
                                                    "$TLS" "fix deploy/tls/Caddyfile" "reloaded" \
  STUB_BEFORE=$T1 STUB_AFTER=$T1 STUB_RELOAD="Error: adapting config using caddyfile: unexpected EOF"
check "the refusal's reason is shown"               "$TLS" "unexpected EOF" "" \
  STUB_BEFORE=$T1 STUB_AFTER=$T1 STUB_RELOAD="Error: adapting config using caddyfile: unexpected EOF"

check "a Caddy up -d recreated read the file at start: no reload, no warning (#2266)" \
                                                    "$TLS" "TLS façade: started on deploy/tls/Caddyfile" "!!" \
  STUB_BEFORE=$T1 STUB_AFTER=$T2
[ "$(reloads)" = 0 ] || { echo "FAIL #2266: a reload was sent to a recreated Caddy"; fail=1; }
check "a Caddy up -d created: no reload, no warning" "$TLS" "TLS façade: started on deploy/tls/Caddyfile" "!!" \
  STUB_AFTER=$T2
check "a Caddy up -d started that does not run: the façade is down, and said so" \
                                                    "$TLS" "the TLS façade is not running" "kept its previous" \
  STUB_BEFORE=$T1 STUB_AFTER=$T2 STUB_RUNNING=false
check "no Caddy after up -d: the façade is down, and said so" \
                                                    "$TLS" "the TLS façade is not running" "kept its previous" \
  STUB_BEFORE=$T1

exit "$fail"
