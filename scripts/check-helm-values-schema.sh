#!/usr/bin/env bash
# Executable specification of deploy/helm/lumnik/values.schema.json (#2852): a switch the chart reads as on or off takes
# true or false and nothing else. Quoted, "false" is a text, which a template's `if` reads as true: gateway.enabled:
# "false" opened the gateway. A secrets.mode the chart does not know rendered a Secret as `generated` does.
#
# And of what the chart does with a value it takes (#2881): a whole number is written in full, whatever its size; a
# value an older release does not have falls back to values.yaml's; the page names the hosts Search's certificate needs.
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

# Helm reads a number of a values file as a float, which prints 1000000 as 1e+06.
VALUES="$(mktemp "${TMPDIR:-/tmp}/helm-values.XXXXXX")"
trap 'rm -f "$VALUES"' EXIT
# number <value path> <env var> <expected line's value, or "absent"> <value as written in the file>
number() {
  local path="$1" var="$2" want="$3" written="$4" got
  printf '%s: {%s: %s}\n' "${path%%.*}" "${path#*.}" "$written" > "$VALUES"
  got="$(render -f "$VALUES" | grep -A1 -E "^ *(- name: )?$var(:|\$)" | sed -nE "s/^ *($var|value): //p" || true)"
  [ -n "$got" ] || got=absent
  [ "$got" = "$want" ] && ok "$path: $written gives $want" || nope "$path: $written gives [$got], want [$want]"
}
for spec in llm.askSqlNumCtx:ASK_SQL_NUM_CTX llm.askSqlNumPredict:ASK_SQL_NUM_PREDICT \
            llm.askAnswerBudgetChars:LUMNIK_ASK_ANSWER_BUDGET_CHARS events.retentionDays:LUMNIK_EVENTS_RETENTION_DAYS \
            audit.retentionDays:LUMNIK_AUDIT_RETENTION_DAYS \
            webhooks.deliveryRetentionDays:LUMNIK_WEBHOOKS_DELIVERY_RETENTION_DAYS \
            runQueue.maxAge:LUMNIK_RUN_QUEUE_MAX_AGE runQueue.pollInterval:LUMNIK_RUN_QUEUE_POLL_INTERVAL \
            smtp.port:LUMNIK_SMTP_PORT hub.port:QUARKUS_HTTP_PORT hub.managementPort:QUARKUS_MANAGEMENT_PORT \
            keycloak.port:KC_HTTP_PORT; do
  number "${spec%%:*}" "${spec#*:}" '"12345678"' 12345678
done
# What is not a whole number is passed through as written.
number llm.askAnswerBudgetChars LUMNIK_ASK_ANSWER_BUDGET_CHARS '"6000"'    '"6000"'
number llm.askAnswerBudgetChars LUMNIK_ASK_ANSWER_BUDGET_CHARS '"1e+06"'   '"1e+06"'
number llm.askAnswerBudgetChars LUMNIK_ASK_ANSWER_BUDGET_CHARS '"many"'    many
number llm.askAnswerBudgetChars LUMNIK_ASK_ANSWER_BUDGET_CHARS '"0.5"'     0.5
number llm.askAnswerBudgetChars LUMNIK_ASK_ANSWER_BUDGET_CHARS absent      '""'
number llm.askAnswerBudgetChars LUMNIK_ASK_ANSWER_BUDGET_CHARS absent      null
number audit.retentionDays      LUMNIK_AUDIT_RETENTION_DAYS    '"0"'       0
number runQueue.maxAge          LUMNIK_RUN_QUEUE_MAX_AGE       '"2h"'      2h

# `helm upgrade --reuse-values` keeps the values of the chart that installed the release: one from before 1.25.0 has no
# hub.startupProbe. Null takes a default away, which renders the same.
own="$(render)"
[ "$(render --set hub.startupProbe=null)" = "$own" ] \
  && ok "a release without hub.startupProbe gets the default" || nope "a release without hub.startupProbe gets the default"
grep -qx ' *failureThreshold: 90' <<<"$(render --set hub.startupProbe.failureThreshold=90)" \
  && ok "hub.startupProbe.failureThreshold is passed through" || nope "hub.startupProbe.failureThreshold is passed through"
# --reset-then-reuse-values takes the new chart's defaults: the gesture the pages give.
! grep -rnE 'helm .*--reuse-values' docs && ok "no page tells to upgrade with --reuse-values" \
  || nope "no page tells to upgrade with --reuse-values"

# Every name the pods call the search cluster by, with the certificate checked, is in the page.
section="$(sed -n '/^### Search on a cluster/,/^## /p' docs/deploy-helm.md)"
hosts="$(render --set search.cluster.enabled=true --set search.cluster.tlsSecretName=s --set secrets.searchClusterPassword=x \
  --set secrets.searchClusterAdminPassword=x | grep -oE 'https://[^:/ ]+:9200' | sed -E 's#https://(.*):9200#\1#; s/^t-/<release>-/' | sort -u)"
[ -n "$hosts" ] || nope "the chart calls the search cluster over https"
for host in $hosts; do
  grep -qF "\`$host\`" <<<"$section" && ok "the page names $host for the certificate" || nope "the page names $host for the certificate"
done

exit "$fail"
