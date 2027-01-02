# Admin tasks — `lm` and the API behind it

Day-to-day administration of a running hub: webhooks, deliveries, runs, secrets, migrations,
modules, hooks, tenants. Every task below starts from an `lm` command or a TUI screen
(`lm ui`); raw HTTP appears only where no `lm` command exists.

No admin web console ships with lumnik.

## Who can call what

Roles are matched literally, with no hierarchy: `lm_superadmin` alone does not open an
`lm_admin` door, and the reverse.

| Task | Gesture | Roles needed |
|---|---|---|
| Wire webhooks | `lm integration` · `:integrations` | `lm_integrator` + `lm_admin`, no `scope:*` role (or `lm_admin` alone over `/api/tenants/{tid}/integrations`) |
| Read and replay deliveries | `lm outputs` · `:outputs` | `lm_integrator` + `lm_admin` (or `lm_superadmin`), no `scope:*` role |
| Runs and dead letters | `lm run`, `lm dlq` · `:runs`, `:dlq` | `lm_integrator` |
| Read secrets (metadata) | `lm secret list`, `describe` | `lm_integrator`, no `scope:*` role |
| Create, rotate, scope, delete secrets | `lm secret set`, `scope`, `rm` | `lm_integrator` + `lm_admin`, no `scope:*` role |
| Migrations, modules, event catalog | `lm migration`, `lm module`, `GET /api/platform/events` | `lm_integrator` |
| Declared workflows | `lm workflow` | `lm_integrator` |
| Live event stream | the TUI, or `GET /api/platform/events/stream` | `lm_integrator`, no `scope:*` role |
| Your tenant's hooks: list them, read one, toggle one | `lm hook list`, `lm hook get`, `POST /api/platform/hooks/{id}/toggle` | `lm_integrator` + `lm_admin`, no `scope:*` role |
| Tenants | `/api/tenants` | `lm_superadmin`, no `scope:*` role |
| Orgs, users, tenant roles | `/api/tenants/{tid}/…` | `lm_admin`, own tenant only, no `scope:*` role |

A scope-bound integrator sees only the runs and dead letters of connectors whose scopes it holds
([Scopes](rag/scopes.md#binding-users-to-scopes-opt-in)). It is refused every door marked "no
`scope:*` role": those act on the whole tenant
([the list](security/role-management.md#what-a-scope-bound-caller-cannot-do)).

No `lm` command prints your roles. Ask the hub (needs `lm_user`):

```
$ curl -s http://localhost:8080/api/bff/v1/me -H "Authorization: Bearer $TOKEN" | jq '{tenant: .tenant.id, roles}'
{
  "tenant": 1,
  "roles": [
    "lm_integrator",
    "lm_admin",
    "lm_user"
  ]
}
```

`tenant` is the `{tid}` the `/api/tenants/{tid}/…` paths want. Getting a token for `curl`:
[Test the API](recipes/test-the-api.md#mint-a-token).

## Send events out to another system

Register, test and remove a webhook target with `lm integration`: [Outputs — wire a webhook](outputs.md#wire-a-webhook).
In `lm ui`, `:integrations`: `n` registers, `T` tests, `Del` removes, `d` shows recent deliveries.

### Settings `lm` does not expose

`lm integration add` always registers an enabled target in `HMAC` mode. For another mode, or to
change a registration, use the HTTP door `/api/platform/integrations`:

| Field | Values | Default |
|---|---|---|
| `name` | unique within the tenant | required |
| `targetUrl` | the receiver's URL | required |
| `eventTypes` | exact types or `.*` prefixes, one at least. The answer's `warnings` name a type no event of the hub has | required |
| `authMode` | `HMAC` (`X-Lumnik-Signature: sha256=…`), `BEARER` (`Authorization: Bearer <secret>`), `NONE` | `HMAC` |
| `secret` | the HMAC key or the bearer token; never returned (`hasSecret: true`) | none |
| `platform` | `generic`, `make`, `zapier`, `n8n` — a label only (`lm integration add --platform`) | `generic` |
| `enabled` | `true` / `false` | `true` |

Rotate a target's secret (a `PUT` applies only the fields present; a blank `secret` is ignored):

```
$ curl -s -X PUT http://localhost:8080/api/platform/integrations/1001 \
    -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
    -d '{"secret":"the-new-shared-secret"}' | jq
{
  "id": 1001,
  "name": "ops-hook",
  "targetUrl": "http://localhost:18955/hook",
  "platform": "generic",
  "authMode": "HMAC",
  "eventTypes": [
    "connector.run.*"
  ],
  "enabled": true,
  "hasSecret": true
}
```

Change the receiver's copy in the same window: the next delivery is signed with the new secret.

## Watch deliveries and replay a failure

```
$ lm outputs list
ID    INTEGRATION  EVENT                    STATUS       WHEN              ERROR
1006  ops-hook     connector.run.completed  no response  2026-10-19 01:46  connection failed
1005  ops-hook     connector.run.started    no response  2026-10-19 01:46  connection failed
1001  (deleted)    connector.run.completed  no response  2026-10-19 01:44  endpoint gone, unsubscribed, or entity_filter no longer matches — retries stopped
1000  (deleted)    connector.run.started    no response  2026-10-19 01:44  endpoint gone, unsubscribed, or entity_filter no longer matches — retries stopped
1003  ops-hook     connector.run.completed  ok           2026-10-19 01:45
1002  ops-hook     connector.run.started    ok           2026-10-19 01:45
1004  ops-hook     connector.run.completed  ok           2026-10-19 01:44
```

Failures come first. A failed delivery is retried automatically, 3 attempts in all, about 30 s
apart. After the third, replay it once the receiver is back:

```
$ lm outputs replay 1006
replayed: delivery 1006 — a new attempt is on record

$ lm outputs list
ID    INTEGRATION  EVENT                    STATUS       WHEN              ERROR
1006  ops-hook     connector.run.completed  no response  2026-10-19 01:46  connection failed
…
1007  ops-hook     connector.run.completed  ok           2026-10-19 01:46
```

The replay is a new row (`1007`); the original row stays as it was, still listed as failed.
In `lm ui`, `:outputs` shows the same list; `^R` replays the selected delivery.

| `ERROR` column | Meaning | Gesture |
|---|---|---|
| `connection failed` | the receiver did not answer | bring it back, then `lm outputs replay ID` |
| `endpoint gone, unsubscribed, or entity_filter no longer matches — retries stopped` | the target was removed, disabled, or no longer subscribes to that event | re-enable or re-subscribe, then replay; a removed target accepts no replay (`404`) |

## Find the event types you can subscribe to

No `lm` command lists the catalog; the running hub serves it:

```
$ curl -s http://localhost:8080/api/platform/events -H "Authorization: Bearer $TOKEN" | jq -r '.[].type'
org.created
org.updated
org.moved
org.archived
connector.run.started
connector.run.completed
connector.run.partial
connector.run.cancelled
connector.run.failed
metric.published
workflow.entered
platform.secret.created
platform.secret.updated
platform.secret.scoped
platform.secret.deleted
platform.secret.read
data.row.changed
annotation.decision.acked
notification.mail.given-up
```

Each entry also carries its module, a description and the payload fields. `decision.*` types
are not in this list: each `kind:Process` and `kind:Workflow` names its own, and a `decision.*`
subscription matches them when they fire. `workflow.entered` is followed by the Workflow's name and the entry's:
subscribe to `workflow.entered.*`. What each type means:
[the event registry](outputs.md#the-event-registry).

## Watch ingestion: runs, dead letters, live events

Runs and dead letters, step by step: [Diagnosing a failed run](recipes/diagnose-a-run.md).

In `lm ui`, `:runs`, `:dlq`, `:sources` and `:endpoints` update by themselves while runs happen.
They follow the live event stream, which your own tooling can read too:

| | |
|---|---|
| Door | `GET /api/platform/events/stream?topic=connector.run.*` (`Accept: text/event-stream`) |
| `topic` | repeatable; `*` is a wildcard over the event type; none = every event |
| Each element | `{"topic": "<type>", "payload": "<JSON as a string>", "capturedAt": "<ISO-8601>"}` |
| Size | one element is one line, under 1 MiB. A payload over 500 000 bytes is left out: `payload` is `"{}"`, and `payloadOmitted` gives its size in bytes |
| Order | an event shows once every older database transaction has ended: none is missed, and one left open delays them all ([Outputs](outputs.md#events-arrive-late-or-not-at-all)) |
| Its end | the stream ends with the caller's token, and after 5 minutes at the latest: open another. `lm ui` does it by itself |
| Carrying on | each event has an `id`, and some come alone, with no event. Send the last one back in the `Last-Event-ID` header: no event of the time between is missed. Without it, the stream starts from now |
| Scope-bound caller | refused (`scope not granted`); in `lm ui` the views then refresh only when opened |

## Keep a connector credential: the secret store

Connector manifests name a secret (`*_env` fields); `lm secret` stores its value, encrypted.
No command returns a value.

```
$ lm secret set ERP_DB_PASSWORD --description "ERP read account"
Value for ERP_DB_PASSWORD:
Created secret "ERP_DB_PASSWORD"

$ lm secret list
NAME                           ROTATED_AT                     SCOPES               DESCRIPTION
ERP_DB_PASSWORD                -                              -                    ERP read account

$ lm secret rm ERP_DB_PASSWORD
Type 'delete' to confirm removal of "ERP_DB_PASSWORD": delete
Deleted secret "ERP_DB_PASSWORD"
```

- The value is typed at the prompt and not shown. From a script: `lm secret set NAME -` reads stdin.
- `set` on an existing name rotates the value (`Updated secret "…"`, `ROTATED_AT` filled).
  Without `--description`, the description stays; `--description ""` clears it.
- A `set`, `scope` or `rm` reaches a connector the next time it reads the secret, whichever hub
  replica runs it. Most connectors read their secrets at each batch; Kafka, an S3 or SFTP transport
  and an export, when they connect. An OAuth2 or session login keeps the token or session it holds
  until it renews it.
- `lm secret describe NAME` shows metadata only; `lm secret rm --force` skips the prompt.
- Every connector reads its `*_env` names here, and only here:
  [REST](connectors/rest.md), [CSV](connectors/csv.md), [JDBC](connectors/jdbc.md).

### Which connectors may read a secret: its scopes

A connector reads a secret only when the connector carries **every scope of the secret**
(`metadata.scopes`). An export reads it only when the secret's one scope is the export's `spec.scope`.

- A new secret has no scope. It serves only connectors without scopes.
- A connector without scopes reads every secret of its tenant.
- `lm secret scope NAME SCOPES` sets the scopes (comma-separated). It replaces the list. The value stays.
- `lm secret scope NAME ""` removes them all.
- `lm secret rm NAME` does not look for the connectors that name the secret: they fail at their next run.
- A secret scoped `ventes,achats` serves only connectors carrying both. Only a caller holding both may write one.
- One password for a `ventes` connector and an `achats` connector: store it twice, one secret per scope.

Here the `orders` connector has `scopes: [ventes]`, and `ERP_PASSWORD` has none yet:

```
$ lm run get 495da43c-2dbe-402d-b222-367adfb99f6e
ID        CONNECTOR  ENDPOINT  STATUS  IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
495da43c  orders     orders    Failed  0   0    0        0             2026-12-28 21:34  2026-12-28 21:34
✖ run failed: secret ERP_PASSWORD does not serve scope ventes: lm secret scope ERP_PASSWORD SCOPES replaces the scopes it serves

$ lm secret scope ERP_PASSWORD ventes
scopes: ventes

$ lm secret list
NAME                           ROTATED_AT                     SCOPES               DESCRIPTION
ERP_PASSWORD                   -                              ventes

$ lm connector run orders
run scheduled: 1f56281f-5419-47aa-b3b8-a2ebd1e1101d
$ lm run list --connector orders
ID        CONNECTOR  ENDPOINT  STATUS     IN    OUT   SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
1f56281f  orders     orders    Completed  2400  2400  0        0             2026-12-28 21:34  2026-12-28 21:34  2026-12-28 21:34
495da43c  orders     orders    Failed     0     0     0        0             2026-12-28 21:34  2026-12-28 21:34
```

The refused run sent nothing: the secret is checked before any request leaves the hub.
`lm source rest test` and `lm source rest probe` follow the same rule, and so do exports.

Why: a scope-bound integrator may write connectors in its own scopes. Without this rule it could
name the tenant's `ERP_PASSWORD` in one, point `base_url` at its own server, and receive the
password ([role management](security/role-management.md#what-a-scope-bound-caller-cannot-do)).

## Check migration drift

```
$ lm migration status
SCHEMA    VERSION  PENDING  LAST APPLIED
core      75       0        2026-10-19 01:36
identity  18       0        2026-10-19 01:36
rag       6        0        2026-10-19 01:36
```

Migrations apply when the hub starts; there is nothing to run by hand. `PENDING 0` on every schema
means the database matches this hub build. After an upgrade: [Upgrade](operations/upgrade.md).

## See the installed modules

```
$ lm module list
NAME      VERSION  SCHEMA              STATUS    REASON
core      0.1.0    Platform            ACTIVE
identity  0.1.0    Identity & Tenancy  ACTIVE
llm       0.1.0    Model provider      INACTIVE  disabled:lumnik.ai.enabled
rag       0.1.0    Platform RAG        INACTIVE  disabled:lumnik.ai.enabled
```

This hub is a Pro build with the AI switched off ([Switching the AI off](rag/models.md#switching-the-ai-off)).
An Open build lists no `llm` or `rag` line.

## Turn a hook on or off, and read declared workflows

| Gesture | What it does |
|---|---|
| `lm hook list` · `lm hook get NAME` | the hooks this hub loaded |
| `lm workflow list` · `lm workflow get NAME` | the tenant's declared `kind:Workflow` manifests ([Workflows](apps/workflows.md)) |
| `POST /api/platform/hooks/{hookId}/toggle` with `{"enabled": false}` | turns one hook on or off for your own tenant (a `tenantId=` naming another one is `403`). The hub you called applies it at once, another replica within 60 s |

## Manage tenants, orgs and users

No `lm` command manages identity; use the HTTP doors. Deletes archive, never erase. The gestures
in context (onboarding, offboarding): [Identity administration](security/identity-admin.md).

The doors, under `/api/tenants` and `/api/tenants/{tid}/…`: tenants (`lm_superadmin`), orgs,
users and tenant roles (`lm_admin`, your own tenant). A caller holding any `scope:*` role is
refused all of them. Their full contract is in your hub's
`/q/openapi` ([Test the API](recipes/test-the-api.md)).

Org changes emit `org.created`, `org.updated`, `org.moved`, `org.archived`. lumnik stores no
passwords: users sign in through Keycloak or your IdP. On Pro, a user's hub record is created at
first login.

## Act on behalf of a tenant (impersonation)

- Impersonation is a JWT claim minted by your IdP: `acting_as_tenant: <tid>`, on a token that
  carries `lm_superadmin`. There is no hub endpoint that mints it.
- It switches the tenant, never the roles: the roles in the token are the ones checked.
- A token carrying the claim without `lm_superadmin` is refused:
  `403 {"error": "lm_superadmin required to impersonate a tenant"}`.

## Harden the deployment

| Concern | What the hub does | What you do |
|---|---|---|
| Secrets | encrypted at rest, never returned by any door | protect the `.env` that holds the keys; key rotation is not supported ([RLS & credentials](security/rls.md)) |
| Impersonation | honoured only for `lm_superadmin` | grant `lm_superadmin` to as few accounts as possible; an impersonated write is audited in the target tenant under the superadmin's user id, with nothing marking it as impersonation; the impersonation itself shows only in log lines |
| Dev bypass | grants every role to every caller | never set `lumnik.security.dev-bypass=true` outside development |
| Platform doors | `/api/platform/*` requires `lm_integrator` | restrict `/api/platform/*` and `/q/*` at your proxy if the hub faces the internet |

## Troubleshooting

| Symptom | Cause | Gesture |
|---|---|---|
| `401` with `WWW-Authenticate: Bearer` on `/api/platform/*` | the token expired or was not sent | `lm login` again |
| `API error 403: missing role lm_integrator` | the token lacks `lm_integrator` | read your `roles` (above), then have it granted |
| `API error 403 (forbidden): no details from the server — your account may lack the required role` (raw HTTP: `403`, empty body) | a role the door needs is missing — often `lm_admin` | read your `roles`, then have it granted |
| `access refused (403): scope not granted` on `lm integration`, `lm outputs`, `lm secret`, `lm hook list`/`get` (raw HTTP on the event stream, the event dead letters or `/api/tenants/…`: `403 {"error":"scope not granted"}`) | your account holds a `scope:*` role; these doors are tenant-wide | use an account with no `scope:*` role |
| `403` (empty body) on `/api/tenants/{tid}/…` while you hold `lm_admin` | `{tid}` is not your token's tenant | use `tenant` from `/api/bff/v1/me` |
| `400 {"error": "Unknown event type: …"}` on `lm integration test --event …` | the type is not in the catalog — `decision.*` never is | test with a catalog type; verify `decision.*` with a real decision |
| `API error 400: HMAC mode needs a secret …` on `lm integration add` | no `--secret-stdin` | pass the secret on stdin — see [Send events out](#send-events-out-to-another-system) |
| A failed delivery is no longer retried | it used its 3 attempts | `lm outputs replay ID` |
| `lm outputs replay ID` answers `404` for an id in your list | the target was removed with `lm integration rm` | register the target again; new events reach it |

## If none of that is it

- Your hub serves its live API contract at `/q/openapi`, on its management port:
  [Test the API](recipes/test-the-api.md).
- Security reports: `contact@lumnik.fr` (acknowledged within 72 hours). It is not a support
  channel.
