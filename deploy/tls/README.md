# TLS façade — one https origin for the self-host stack

Caddy in front of everything: the hub (API + the `/app/` PWA) at `/`, Keycloak
path-proxied under `/realms/lumnik` and `/realms/lumnik/*`, + `/resources/*` (no other realm, `master`
included). One origin means no mixed content,
no CORS, and **one token issuer for every device**.

> **Exposure:** unlike the base compose (loopback-only), this overlay binds 443/80 on
> **all interfaces** by default, so phones on the LAN can reach it. Restrict it with
> `LUMNIK_TLS_BIND` (e.g. `LUMNIK_TLS_BIND=127.0.0.1` behind your own reverse proxy, or a
> specific LAN address).

```bash
LUMNIK_TLS_HOST=erp.example.com \
  docker compose -f docker-compose.selfhost.yml -f docker-compose.tls.yml up -d
deploy/selfhost/up.sh              # again: Keycloak learns the address the app signs in from
# → https://erp.example.com        (hub + PWA)
# → https://erp.example.com/realms/lumnik   (Keycloak)
```

Layer it LAST when combining overlays — its `QUARKUS_OIDC_TOKEN_ISSUER` must win.

## Certificates, automatically

| `LUMNIK_TLS_HOST` | Certificate |
|---|---|
| a public domain | Let's Encrypt, obtained and renewed by Caddy (ports 80+443 reachable) |
| a LAN IP / localhost | Caddy's internal CA — for local testing |

## Trusting the internal CA (LAN testing)

Browsers warn on the internal CA until you trust its root. Extract it from the
running container and install it on the device (iOS: AirDrop the file, then
*Settings → General → VPN & Device Management*, and enable full trust under
*Certificate Trust Settings*):

```bash
docker compose -f docker-compose.selfhost.yml -f docker-compose.tls.yml \
  cp caddy:/data/caddy/pki/authorities/local/root.crt ./lumnik-local-ca.crt
```

With the root trusted, the PWA gets its full powers on the phone: the real install
prompt, `crypto.subtle`, service workers. (Without it you can still browse past the
warning, but the browser will not install the PWA.)

## What the overlay changes

- **Keycloak** honors `X-Forwarded-*` (`KC_PROXY_HEADERS`) and announces the façade
  origin in every URL it mints (`KC_HOSTNAME`); the hub keeps its internal
  back-channel (`keycloak:8180`, `KC_HOSTNAME_BACKCHANNEL_DYNAMIC`).
- **The hub** validates tokens against the façade issuer and honors forwarded headers.
- **`lm`** logs in against the façade issuer too:
  `lm config set-context <name> --server https://erp.example.com --oidc-issuer https://erp.example.com/realms/lumnik`.
  A context still on `http://localhost:8180/realms/lumnik` is refused at `lm login`: Keycloak
  names the façade as its issuer, not localhost.
- Nothing else moves: the plain-http workflow (`http://localhost:8080`) keeps working
  for a same-machine operator without this overlay.

## Things to know

- **HSTS is off until you set `LUMNIK_TLS_HSTS=true`.** Then the façade answers
  `Strict-Transport-Security: max-age=31536000`: a browser that has seen the https origin never
  falls back to http, for a year. Set it on a public domain with a Let's Encrypt certificate only.
  On a LAN name with the internal CA, losing the `caddy_data` volume would lock out every device
  that saw it, with no way past the warning. Keycloak's own HSTS header is dropped either way.
- **Bare-IP clients send no SNI** (RFC 6066 forbids it), and without a `default_sni`
  global option Caddy matches no certificate and aborts every handshake with TLS
  alert 80. The shipped Caddyfile sets it.
- **Re-running `up.sh` keeps the façade.** It reads the files the running hub was started
  with and applies them again, with the same `LUMNIK_TLS_HOST` and `LUMNIK_TLS_BIND`. A bare
  `docker compose up -d` on the base file alone still drops it: the hub then refuses every
  token minted through the https origin.
- **Changing the public origin changes the token issuer — and refuses the
  users already created at their first login.** They are keyed `(idp_issuer, idp_subject)`; after a move to https the
  hub refuses that human until their row names the new issuer. Migrating an install to TLS means
  migrating identities too: update `idp_issuer` on existing rows (docs/security/byo-idp.md, *Keep the same public
  address*). Pick the origin once, early.
