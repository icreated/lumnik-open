#!/usr/bin/env bash
# Executable specification of deploy/helm/lumnik/values.schema.json (#2852): a switch the chart reads as on or off takes
# true or false and nothing else. Quoted, "false" is a text, which a template's `if` reads as true: gateway.enabled:
# "false" opened the gateway. A secrets.mode the chart does not know rendered a Secret as `generated` does.
#
# Needs the helm binary (preinstalled on GitHub's runners). The secrets below are throwaway placeholders the chart
# insists on. Run from the repo root.

set -euo pipefail
cd "$(dirname "$0")/.."

REQUIRED=(--set secrets.postgresSuperuserPassword=x --set secrets.masterKey=x --set secrets.cryptoKey=x
          --set secrets.entityResolutionHmacSecret=x --set secrets.appDbPassword=x
          --set secrets.adminDbPassword=x --set secrets.readonlyDbPassword=x --set secrets.keycloakAdminPassword=x --set secrets.keycloakDbPassword=x)
render() { helm template t deploy/helm/lumnik "${REQUIRED[@]}" "$@" 2>&1; }

fail=0
ok()   { echo "ok   $1"; }
nope() { echo "FAIL $1"; fail=1; }

render >/dev/null && ok "the chart's own values pass" || nope "the chart's own values pass"

for key in gateway.enabled search.cluster.enabled auth.verifyWithIdp; do
  if out="$(render --set-string "$key=false")"; then
    nope "$key: \"false\" is refused"
  else
    last="${key##*.}"
    grep -F "$last" <<<"$out" >/dev/null && ok "$key: \"false\" is refused, by its name" \
      || nope "$key: \"false\" is refused, by its name: $out"
  fi
done

! grep -F 'kind: Gateway' <<<"$(render --set gateway.enabled=false)" >/dev/null \
  && ok "gateway.enabled=false opens nothing" || nope "gateway.enabled=false opens nothing"
grep -F 'kind: Gateway' <<<"$(render --set gateway.enabled=true --set gateway.host=h --set gateway.tlsSecretName=s)" >/dev/null \
  && ok "gateway.enabled=true opens the gateway" || nope "gateway.enabled=true opens the gateway"
render --set secrets.mode=seald >/dev/null \
  && nope "a secrets.mode the chart does not know is refused" || ok "a secrets.mode the chart does not know is refused"
render --set secrets.mode=sealed >/dev/null && ok "sealed passes" || nope "sealed passes"

exit "$fail"
