# Tenants, users & scopes

> Identity lives in Keycloak, not in lumnik. Creating a user, granting a role, and assigning a scope
> are console gestures; the hub follows the token. `lm` has no command for users, roles or
> tenants.

!!! tip "First time in Keycloak?"
    [Users, roles and scopes — start here](start-here.md) shows each screen, with one user from start to finish.

## How lumnik identifies a user

lumnik trusts four claims from the access token:

| Claim | Purpose |
|---|---|
| `aud` | identifies the intended API — must contain `lumnik-backend` |
| `tenant_id` | which tenant the user belongs to |
| `groups` | the realm roles: `lm_*` open surfaces, `scope:*` limit data access |
| `user_id` | optional — binds the token to an existing hub row |

The bundled realm `lumnik` already maps the `tenant_id` and `user_id` user attributes onto those
claims. You set attributes and roles; nothing else.

- **With a `user_id`**: the account is bound to that existing hub row. The bundled
  `integrator` (`user_id=1`) has its row seeded at install.
- **Without a `user_id`**: depends on the edition, see [Add a user](#add-a-user).

For an external IdP, see [Bring your own IdP](byo-idp.md) and [SCIM](scim.md).

## The console

- `http://localhost:8180`, realm **lumnik**, admin credentials from your `.env`.
- Brute-force detection is **on**: temporary lockout at Keycloak's defaults. Tune it under
  *Realm settings → Security defenses*.
- **Local only.** The compose pins Keycloak to `127.0.0.1`, and the
  [TLS proxy](../deploy.md#one-https-origin-the-tls-proxy) proxies login, tokens and the
  account page, never the admin console. On a remote host, use an SSH tunnel:
  [reach the hub from another machine](../deploy.md#reach-the-hub-from-another-machine).

!!! note "Helm (cloud edition)"
    With `auth.mode=oidc`, the chart's Keycloak keeps its realm in the release's PostgreSQL, as
    the self-host stack does: what you set in the console stays across restarts.

## How to…

### Add a user

1. **Users → Add user**: username, email, first and last name, and **Tenant id** = the tenant's
   numeric id. **Create**.
2. **Credentials** tab: set a password, or let your IdP federation handle it. A new install's
   realm asks for 12 characters at least, different from the username and the email. An older
   install keeps its own rule until you change it ([upgrade note](../operations/upgrade.md#the-bundled-keycloak-realm-is-stricter)).
3. **Role mapping** tab → **Assign role** → **Realm roles** → `lm_user`, plus any `scope:*` role.

**Tenant id** and **Hub user id** are admin-only fields: the user never sees them on their account
page, and cannot change them.

!!! warning "Never set *Unmanaged attributes* to Enabled"
    *Realm settings → General → Unmanaged attributes* stays **Disabled**, or **Admin can edit**.
    Set to **Enabled**, it lets every user add attributes from their account page, and an
    attribute named `tenant_id` would move them to another tenant. Need an extra attribute? Declare it under
    *Realm settings → User profile*, editable by the admin only.

!!! note "Edition"
    - **lumnik Pro**: nothing else to do. The first login creates the hub row (JIT provisioning).
    - **lumnik Open** (no JIT): without a `user_id` attribute the token is refused —
      `401 {"error":"no external identity resolution in this edition (user_id claim required)"}`.
      Complete the mapping yourself:
        1. Create the hub row: `POST /api/tenants/{tid}/users`, as an `lm_admin` of that tenant.
        2. Note the `id` it returns.
        3. Enter it in the account's **Hub user id** field.

`POST /api/tenants/{tid}/users` creates a **hub row, not a login**: nobody can authenticate as
it until a Keycloak account points at it.

### Grant (or revoke) a business scope

Scope roles are created on demand. The shipped realm has none: zero `scope:*` roles means
unscoped, tenant-wide.

1. **Realm roles → Create role**: name it `scope:ventes`. `ventes` is a scope
   your connectors and entities declare under `scopes:`.
2. **Users →** the user → **Role mapping → Assign role → Realm roles** → `scope:ventes`.

To revoke, remove that role from the same **Role mapping** tab.

From their next token the user is **bound**, within 5 minutes on the bundled realm (a token lives
5 minutes):

- chat, search, views and entity reads answer only inside granted scopes; anything else is
  `403 {"error":"scope not granted"}`;
- the decision inbox lists only decisions in the granted scopes; an id from another scope is a `404`;
- an integrator administers only the connectors whose scopes they hold all of.
  [What they see](role-management.md#troubleshooting)

!!! warning "Removing the last scope role widens access"
    A user with no `scope:*` roles has tenant-wide access. Revoking their last scope role
    restores access to every scope in the tenant.

```mermaid
flowchart LR
  u0["no scope:* role"] -->|"tenant-wide"| all
  ua["scope:ventes"] --> V
  ua -.->|"403 scope not granted"| S
  subgraph all["one tenant's data"]
    V[("scope: ventes")]
    S[("scope: stock")]
  end
```

### Make someone admin, integrator, superadmin

Same **Role mapping** gesture. Roles are separate, not ranked: an integrator is not
automatically an admin. What each one opens: [Roles & permissions](role-management.md).

### Onboard a new tenant

**1. Create the tenant**, as `lm_superadmin` (the bundled `hubadmin` account). Sign in with the
`HUBADMIN_PASSWORD` of `.env`, in a context of its own:

```bash
lm config set-context admin --server http://localhost:8080 \
  --oidc-issuer http://localhost:8180/realms/lumnik
lm login --context admin        # sign in as hubadmin in the browser
TOKEN=$(lm token --context admin)
```

- Behind the TLS proxy, use `https://your-hub.example.com` and
  `https://your-hub.example.com/realms/lumnik`.
- If the browser is already signed in as someone else, open the link in a private window.

```bash
curl -s -X POST http://localhost:8080/api/tenants \
  -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -d '{"code": "ACME", "name": "Acme Corp"}'    # both required; note the returned id
```

Your first tenant besides `default` makes the hub multi-tenant: from then on, only `lm_superadmin`
applies and removes entities, views, apps, metrics, vitals and units, and runs `lm rag reindex`. Give it to the integrator who serves a tenant, beside their
roles ([Roles & permissions](role-management.md#on-a-hub-with-several-tenants)).

**2. Create its first administrator**: a Keycloak account as in [Add a user](#add-a-user), with
`tenant_id` = the id returned above and the roles `lm_user` + `lm_admin`.

| Edition | Then |
|---|---|
| lumnik Pro | Leave `user_id` unset. The first login creates the hub row in the new tenant. |
| lumnik Open | The account needs a hub row in the new tenant, and `POST /api/tenants/{tid}/users` answers `403` (empty body) to any token whose `tenant_id` is not `{tid}`, `hubadmin` included. A token holding any `scope:*` role gets `403 {"error":"scope not granted"}` first, whatever `{tid}`. |

On lumnik Open, that call passes only for a token holding `lm_superadmin` and `lm_admin` plus
an `acting_as_tenant: <tid>` claim ([impersonation](../admin-console-guide.md#act-on-behalf-of-a-tenant-impersonation)).
The bundled realm maps no such claim.

RLS fences every read and write of the new tenant's users to it from their first request.

### Pause a tenant, and bring it back

A customer stops for a while: pause their tenant. **Nothing is deleted**, and everything starts again when you
bring it back.

Do it as `lm_superadmin`, the bundled `hubadmin` account. The tenant here is `1000`:

```bash
curl -s -X DELETE http://localhost:8080/api/tenants/1000 -H "Authorization: Bearer $TOKEN"
```

Its users are out at once, those already signed in too. What one of them reads:

```
$ lm --context acme connector list
Error: access refused (403): tenant is deactivated
```

A paused tenant is not in `GET /api/tenants`. Ask for all of them to see it:

```
$ curl -s "http://localhost:8080/api/tenants?all=true" -H "Authorization: Bearer $TOKEN" \
    | jq -r '.[] | "\(.id)  \(.code)  active: \(.active)"'
1000  ACME  active: false
1  default  active: true
11  hubadmin  active: true
```

Bring it back:

```
$ curl -s -X POST http://localhost:8080/api/tenants/1000/reactivate -H "Authorization: Bearer $TOKEN" \
    | jq '{id, code, active}'
{
  "id": 1000,
  "code": "ACME",
  "active": true
}
```

**While it is paused:**

- Its SCIM calls are refused too. An open [event stream](../admin-console-guide.md#watch-ingestion-runs-dead-letters-live-events) ends within 5 minutes.
- A person who logs in for the first time gets no account.
- Its connectors do not run. A run under way stops, and `lm run get` says `Cancelled`:
  `the tenant was deactivated: the next run goes on from here`. The rows already in the hub stay.
- Its processes and its workflows decide nothing.
- Its exports, its webhooks and its mails do not leave, those already waiting included. One that is leaving
  at that moment is finished.
- Its metrics are not computed.
- Its data, its configuration, its search indexes and what waits are kept, however long the pause lasts.

**When it comes back:**

- What waited leaves, once, in order. Nothing expired during the pause.
- Its connectors and its exports start again at their next scheduled hour. The hours missed are not made up.
- Its processes decide on what waited, in order. The pause does not count as a delay, neither for a document a workflow
  follows nor for an expected file.
- Its search answers as before, and catches up within a minute or two.

The tenant that operates the hub cannot be paused: `409`,
`tenant 11 operates this hub: it cannot be deactivated`. Both calls leave a line in the audit trail.

### Offboard someone

Archive the hub row, then disable the Keycloak account. The users API's
`DELETE /api/tenants/{tid}/users/{id}` (as `lm_admin`) archives; the next request is refused:
`403 {"error":"user is deactivated"}`. Why both, and how fast each acts:
[The clock](offboarding.md#the-clock).

Archived by mistake? `POST /api/tenants/{tid}/users/{id}/reactivate` (as `lm_admin`) brings the user back:
the same account, the same login.

## See also

- [Roles & permissions](role-management.md) · [Bring your own IdP](byo-idp.md)
- [SCIM](scim.md) · [Offboarding](offboarding.md) · [Scopes](../rag/scopes.md)
