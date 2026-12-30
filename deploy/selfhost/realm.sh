# shellcheck shell=bash
# The lumnik realm on an install whose realm predates #1997 (a realm import is one-shot): its user profile, its access
# token lifespan, its public clients' password grant; and the address the app is opened at (#2848).
# Sourced by up.sh, after deploy/selfhost/bearer.sh: it calls `bearer`.

# declare_admin_only_attributes <admin access token> <keycloak base URL>
#   Declares tenant_id and user_id on the lumnik realm's user profile, seen and edited by the admin only, and turns an
#   ENABLED unmanaged-attribute policy into ADMIN_EDIT. Under ENABLED, a user rewrote their own tenant_id from the
#   account page, and their next token carried it. Users keep their values. Writes only when something changes; warns,
#   never aborts a healthy stack.
declare_admin_only_attributes() {
  local tok="$1" kc="$2" profile healed
  profile="$(curl -fsS --connect-timeout 3 --max-time 10 -H @<(bearer "$tok") \
      "$kc/admin/realms/lumnik/users/profile" 2>/dev/null)" || {
    echo "  !! could not read the lumnik realm's user profile — tenant_id may still be editable by its user (docs/operations/upgrade.md#the-bundled-keycloak-realm-is-stricter)"
    return 0
  }
  healed="$(printf '%s' "$profile" | python3 -c '
import json, sys
p = json.load(sys.stdin)
admin_only = {"view": ["admin"], "edit": ["admin"]}
attributes = p.setdefault("attributes", [])
by_name = {a.get("name"): a for a in attributes}
changed = False
for name, label in (("tenant_id", "Tenant id"), ("user_id", "Hub user id")):
    a = by_name.get(name)
    if a is None:
        # permissions only: a validation added on a running install could refuse an older value it holds
        attributes.append({"name": name, "displayName": label, "permissions": admin_only, "multivalued": False})
        changed = True
    elif a.get("permissions") != admin_only:
        a["permissions"] = admin_only
        changed = True
if p.get("unmanagedAttributePolicy") == "ENABLED":
    p["unmanagedAttributePolicy"] = "ADMIN_EDIT"
    changed = True
print(json.dumps(p) if changed else "")
' 2>/dev/null)" || {
    echo "  !! Keycloak answered something that is not a user profile — tenant_id may still be editable by its user (docs/operations/upgrade.md#the-bundled-keycloak-realm-is-stricter)"
    return 0
  }
  if [[ -z "$healed" ]]; then
    echo "  tenant_id and user_id: admin-only"
    return 0
  fi
  printf '%s' "$healed" | curl -fsS --connect-timeout 3 --max-time 10 -X PUT -H @<(bearer "$tok") \
      -H "Content-Type: application/json" -d @- "$kc/admin/realms/lumnik/users/profile" >/dev/null 2>&1 \
    && echo "  tenant_id and user_id: now admin-only (the user profile declares them)" \
    || echo "  !! could not declare tenant_id and user_id admin-only — do it in the console (docs/operations/upgrade.md#the-bundled-keycloak-realm-is-stricter)"
}

# shorten_access_tokens <admin access token> <keycloak base URL>
#   An access token lives 5 minutes at most (#1997): a role, a scope or an account disabled in Keycloak stops within
#   5 minutes, even when the hub checks tokens locally. A realm imported before keeps its one-hour tokens (an import is
#   one-shot): this brings them to 5 minutes. A shorter lifespan is kept as chosen. Warns, never aborts a healthy stack.
shorten_access_tokens() {
  local tok="$1" kc="$2" life
  life="$(curl -fsS --connect-timeout 3 --max-time 10 -H @<(bearer "$tok") "$kc/admin/realms/lumnik" 2>/dev/null \
    | python3 -c 'import json,sys; print(int(json.load(sys.stdin).get("accessTokenLifespan") or 0))' 2>/dev/null)" || {
    echo "  !! could not read the lumnik realm — its access tokens may still live an hour (docs/operations/upgrade.md#an-access-token-lives-5-minutes)"
    return 0
  }
  if (( life > 0 && life <= 300 )); then
    echo "  access tokens: ${life} s"
    return 0
  fi
  printf '{"realm":"lumnik","accessTokenLifespan":300}' | curl -fsS --connect-timeout 3 --max-time 10 -X PUT \
      -H @<(bearer "$tok") -H "Content-Type: application/json" -d @- "$kc/admin/realms/lumnik" >/dev/null 2>&1 \
    && echo "  access tokens: now 5 minutes (were ${life} s)" \
    || echo "  !! could not bring access tokens to 5 minutes — set Realm settings → Tokens → Access Token Lifespan in the console (docs/operations/upgrade.md#an-access-token-lives-5-minutes)"
}

# realm_client <admin access token> <keycloak base URL> <client id> — what Keycloak answers for that client of the realm.
realm_client() {
  curl -fsS --connect-timeout 3 --max-time 10 -H @<(bearer "$1") "$2/admin/realms/lumnik/clients?clientId=$3" 2>/dev/null
}

# put_realm_client <admin access token> <keycloak base URL> <"its id, then its representation"> — writes it back.
put_realm_client() {
  printf '%s' "${3#* }" | curl -fsS --connect-timeout 3 --max-time 10 -X PUT -H @<(bearer "$1") \
      -H "Content-Type: application/json" -d @- "$2/admin/realms/lumnik/clients/${3%% *}" >/dev/null 2>&1
}

# close_password_grants <admin access token> <keycloak base URL>
#   The public clients take no password (#1997): the PWA signs in through its login page, lm through its device flow
#   (`lm token` for a script). A realm imported before keeps the password grant open on them (an import is one-shot):
#   this closes it, and keeps the rest of each client as it is. Warns, never aborts a healthy stack.
close_password_grants() {
  local tok="$1" kc="$2" client plan
  for client in lumnik-spa lm-cli; do
    # one line: "closed" (nothing to do), "absent", or the client's id, then its representation with the grant closed
    plan="$(realm_client "$tok" "$kc" "$client" | python3 -c '
import json, sys
cs = json.load(sys.stdin)
if not cs:
    print("absent")
elif cs[0].get("directAccessGrantsEnabled") is False:
    print("closed")
else:
    cs[0]["directAccessGrantsEnabled"] = False
    print(cs[0]["id"], json.dumps(cs[0]))
' 2>/dev/null)" || {
      echo "  !! could not read the $client client — its password grant may still be open (docs/operations/upgrade.md#the-public-clients-take-no-password)"
      continue
    }
    case "$plan" in
      closed) echo "  $client: no password grant" ;;
      absent) echo "  !! $client: not found in the lumnik realm" ;;
      *)
        put_realm_client "$tok" "$kc" "$plan" \
          && echo "  $client: password grant now closed" \
          || echo "  !! could not close the password grant of $client — untick Direct access grants in the console (docs/operations/upgrade.md#the-public-clients-take-no-password)"
        ;;
    esac
  done
}

# open_app_address <admin access token> <keycloak base URL> <the façade's host, or nothing without one>
#   The app signs in from the TLS façade's address (#2848): the shipped realm knows localhost only, so behind the façade
#   Keycloak answered "Invalid parameter: redirect_uri" to everybody. Adds https://<host>/app/* to the lumnik-spa
#   client's redirect URIs and notes it on the client (attribute lumnik.app.address). When the façade moves or goes, the
#   address noted goes too: left there, it would send sign-ins to whoever holds the old name, or the old LAN address,
#   next. Every other URI is the operator's, and is kept. Warns, never aborts a healthy stack.
open_app_address() {
  local tok="$1" kc="$2" address="${3:+https://$3/app/}" out gone plan
  # two lines: the address taken back, or nothing; then "known" (nothing to write), "absent", or the client's id and its
  # representation, changed
  out="$(realm_client "$tok" "$kc" lumnik-spa | ADDRESS="$address" python3 -c '
import json, os, sys
cs = json.load(sys.stdin)
address = os.environ["ADDRESS"]
if not cs:
    print("\nabsent")
    sys.exit()
c = cs[0]
uris = c.get("redirectUris") or []
noted = (c.get("attributes") or {}).get("lumnik.app.address") or ""
gone = noted if noted and noted != address + "*" else ""
kept = [u for u in uris if u != gone]
note = "" if gone else noted
if address and not any(u == address or (u.endswith("*") and address.startswith(u[:-1])) for u in kept):
    kept.append(address + "*")
    note = address + "*"
print(gone[:-1])
if kept == uris and note == noted:
    print("known")
else:
    c["redirectUris"] = kept
    c.setdefault("attributes", {})["lumnik.app.address"] = note   # empty: Keycloak drops it
    print(c["id"], json.dumps(c))
' 2>/dev/null)" || {
    echo "  !! could not read the lumnik-spa client — the app may not sign in from ${address:-its address} (docs/deploy.md#one-https-origin-the-tls-proxy)"
    return 0
  }
  gone="${out%%$'\n'*}" plan="${out#*$'\n'}"
  case "$plan" in
    known) [[ -z "$address" ]] || echo "  lumnik-spa: signs in from $address" ;;
    absent) echo "  !! lumnik-spa: not found in the lumnik realm" ;;
    *)
      if put_realm_client "$tok" "$kc" "$plan"; then
        [[ -z "$address" ]] || echo "  lumnik-spa: now signs in from $address"
        [[ -z "$gone" ]] || echo "  lumnik-spa: no longer from $gone"
      else
        [[ -z "$address" ]] || echo "  !! could not add $address* to the lumnik-spa client — add it to its Valid redirect URIs in the console, or nobody signs in to the app there"
        [[ -z "$gone" ]] || echo "  !! could not take $gone* off the lumnik-spa client — remove it from its Valid redirect URIs in the console: that address is no longer yours"
      fi
      ;;
  esac
}
