# Security

> Self-hosted, read-only towards your sources, tenant isolation enforced by PostgreSQL itself.
> This page is for the person who signs off: what holds, how to check it in five minutes, and
> what is not built yet.

<div class="lm-meta" markdown>
<div class="lm-meta-item" markdown>
<strong>Self-hosted</strong>

The hub, the database, the model runtime: all on your infrastructure. There is no lumnik cloud.
</div>
<div class="lm-meta-item" markdown>
<strong>Read-only mirror</strong>

Ingestion only reads your ERP, as long as the API requests you declare
[only read](../architecture.md#read-only-first). The source stays the system of record.
</div>
<div class="lm-meta-item" markdown>
<strong>Isolated by RLS</strong>

The database keeps each tenant's ingested rows apart. A query from the chat cannot go around it.
</div>
<div class="lm-meta-item lm-meta-item--accent" markdown>
<strong>Read-only role under LLM SQL</strong>

Generated queries run as `lumnik_readonly`: `SELECT` only, one statement, `LIMIT 500`.
</div>
</div>

!!! tip "You set lumnik up, and want to know who sees what?"
    Begin with [Users, roles and scopes — start here](start-here.md).

## Before you expose the hub

!!! danger "An endpoint that answers without a login"
    - **Health, metrics and the OpenAPI spec** answer without a token, on the hub's management
      port, 9000. Nothing routes it: keep it so. Do not publish 9000, and do not give it a Service
      or a route ([observability](../operations/observability.md)).
    - **A Helm install set to `auth.mode=dev-bypass`** (cloud edition): the hub checks no token,
      every caller is superadmin and picks any tenant. The chart defaults to `oidc` and renders
      dev-bypass only with `auth.iUnderstandNoAuth=true` as well. Never expose such a hub. The
      self-host stack (`up.sh`) always requires a login.
    - **A hub you start yourself** (`docker run` of the image) refuses to start on a default this
      repository publishes. Only development mode (`mvn quarkus:dev`) and the automated test
      harness accept them: never start a real hub with a test profile. That covers dev-bypass without
      `LUMNIK_SECURITY_I_UNDERSTAND_NO_AUTH=true`, the development `LUMNIK_CRYPTO_SECRET_KEY`, and a
      database password left at its development value. `up.sh` and the Helm chart set all of them.

**Response headers.** Every answer of the hub carries `X-Content-Type-Options: nosniff` and
`Referrer-Policy: same-origin`, and three more:

- `Permissions-Policy: camera=(), microphone=(), geolocation=(), payment=(), usb=()`: no page of
  the hub can ask for the camera, the microphone, the location, a payment or a USB device.
- `Cross-Origin-Opener-Policy: same-origin`: a site that opens the PWA in a window keeps no hold on it.
- `Cross-Origin-Resource-Policy: same-origin`: no other site can load an answer of the hub as an
  image or a script.

The PWA (`/app/`) also has a Content-Security-Policy: it runs only
the hub's own scripts and cannot be framed by another site. It connects to the hub, and to
Keycloak on port 8180 of the same host. HSTS is the [TLS proxy](../deploy.md#one-https-origin-the-tls-proxy)'s,
on request.

## The trust boundaries

```mermaid
flowchart LR
  idp["your IdP<br/>OIDC token"] -.-> edge["TLS edge<br/>Caddy proxy · your proxy · k8s Gateway"]
  edge -->|"HTTP"| jwt
  subgraph hub["hub · plain HTTP behind the edge"]
    direction TB
    jwt["token checked<br/>aud · tenant_id · roles · scopes"]
    app["lumnik_app<br/>RLS"]
    ro["lumnik_readonly<br/>RLS · SELECT only"]
    adm["lumnik_admin<br/>BYPASSRLS"]
    jwt -->|"API · views · ingestion"| app
    jwt -->|"LLM-generated SQL"| ro
  end
  app --> pg[("PostgreSQL<br/>each tenant's rows<br/>kept apart")]
  ro --> pg
  adm -->|"migrations · DDL · purge"| pg
  hub -.- llm["Ollama<br/>local by default"]
```

| Boundary | What holds | Details |
|---|---|---|
| The token | `aud` = `lumnik-backend`; `tenant_id` picks the tenant; `groups` carries `lm_*` roles and `scope:<tag>` grants; optional `user_id`. A malformed claim is refused. | [Bring your own IdP](byo-idp.md) |
| The database roles | `lumnik_admin` owns every table and alone bypasses RLS. `lumnik_app` owns nothing. | [RLS & database roles](rls.md) |
| TLS | Stops at the edge. Hub↔PostgreSQL, hub↔Ollama and proxy↔hub are plain on your internal network. | [Where TLS stops](rls.md#data-in-transit-where-tls-stops) |
| Scopes | A `scope:<tag>` role narrows chat, search, views, entity reads and the decision inbox to one data scope: `403 {"error":"scope not granted"}`. | [Scopes](../rag/scopes.md#binding-users-to-scopes-opt-in) |

PostgreSQL enforces the tenant. Inside a tenant, the business-scope boundary on generated SQL is the
leak guard (tables outside the scope's card are refused), not a database policy.

## Verify it yourself, in five minutes

Run these on the self-host stack, from the clone directory.

**No tenant set means zero rows.** Open a session as the request-path role:

```
$ docker compose -f docker-compose.selfhost.yml exec postgres psql -U lumnik -d lumnik
lumnik=# SET ROLE lumnik_app;
lumnik=> SELECT count(*) FROM connector.t_orders;
 count
-------
     0
lumnik=> BEGIN;
lumnik=*> SET LOCAL app.current_tenant = '1';
lumnik=*> SELECT count(*) FROM connector.t_orders;
 count
-------
    10
lumnik=*> COMMIT;
lumnik=> BEGIN;
lumnik=*> SET LOCAL app.current_tenant = '2';
lumnik=*> SELECT count(*) FROM connector.t_orders;
 count
-------
     0
lumnik=*> COMMIT;
```

**The role under LLM-generated SQL cannot write**, and reads only the tenant set:

```
lumnik=> SET ROLE lumnik_readonly;
lumnik=> INSERT INTO connector.t_orders DEFAULT VALUES;
ERROR:  permission denied for table t_orders
lumnik=> BEGIN;
lumnik=*> SET LOCAL app.current_tenant = '2';
lumnik=*> SELECT count(*) FROM connector.t_orders;
 count
-------
     0
```

**A stored secret is ciphertext** (pgcrypto, AES-256):

```
$ lm secret list
NAME                           ROTATED_AT                     SCOPES               DESCRIPTION
ACME_API_KEY                   -                              -
ACME_BASIC_PW                  -                              -
SFTP_ERP_PASSWORD              -                              -
```

```
lumnik=# SELECT name, left(encode(value_encrypted, 'hex'), 32) || '…' AS value_encrypted
         FROM platform.secret ORDER BY name LIMIT 2;
     name      |          value_encrypted
---------------+-----------------------------------
 ACME_API_KEY  | c30d04090302ab5278c2332e2a006cd2…
 ACME_BASIC_PW | c30d040903020d2a00713ded0a517fd2…
```

**No token, no answer:**

```
$ curl -si http://localhost:8080/api/platform/health | head -1
HTTP/1.1 401 Unauthorized
```

**A user token does not open the provisioning surface.** SCIM has its own bearer tokens:

```
$ curl -s http://localhost:8080/scim/v2/Users -H "Authorization: Bearer $TOKEN"
{"schemas":["urn:ietf:params:scim:api:messages:2.0:Error"],"detail":"invalid SCIM token","status":"401"}
```

## Which build is this? {#which-edition-the-full-answer}

```
$ lm module list
NAME      VERSION  SCHEMA              STATUS    REASON
core      0.1.0    Platform            ACTIVE
identity  0.1.0    Identity & Tenancy  ACTIVE
llm       0.1.0    Model provider      INACTIVE  disabled:lumnik.ai.enabled
rag       0.1.0    Platform RAG        INACTIVE  disabled:lumnik.ai.enabled
```

| You see | It means |
|---|---|
| `core`, `identity` only | lumnik Open |
| `llm` and `rag` as well | lumnik Pro |
| `search_pg` or `search_opensearch` | a build with a [Search provider](../search/search-indexes.md#choosing-a-provider) |
| `INACTIVE`, `disabled:lumnik.ai.enabled` | Pro with the AI switched off: installed, not absent. [Switching the AI off](../rag/models.md#switching-the-ai-off) |

Which edition you run decides the rows marked *edition* below. [Editions](../editions.md#feature-by-feature)

## What an auditor asks

| Question | Answer, in short | Page |
|---|---|---|
| What stops tenant A reading tenant B? | The database keeps your data apart, with Row-Level Security: ingested rows, runs, rows set aside. The hub keeps the rest apart itself: the decisions of the inbox, and your entities, views, apps, metrics, vitals and units. | [RLS](rls.md) |
| Can we plug in our own IdP? | Any OIDC issuer. Tested with Keycloak only. *Edition:* first login needs JIT provisioning, absent from lumnik Open. | [BYO IdP](byo-idp.md) |
| Is password guessing throttled? | The shipped realm has brute-force detection on. With your own IdP it is your IdP's policy. | [Users & scopes](identity-admin.md) |
| Does a departure cut access, and how fast? | Archive the hub row: the next request is refused. Disable in the IdP alone: a live token keeps working until it expires (5 minutes on the bundled realm). | [Offboarding](offboarding.md#the-clock) |
| Are stored credentials encrypted? | pgcrypto AES-256 under two keys held in `.env`. No key rotation tooling. | [Secrets at rest](rls.md#secrets-at-rest-the-master-key) |
| Is our ingested data encrypted at rest? | **No.** Mirror tables and the RAG corpus are plaintext columns. Disk and backup encryption are your layer. | [Data at rest](rls.md#data-at-rest-what-is-encrypted-and-what-is-not) |
| Is traffic encrypted end to end? | TLS at the edge only. Plain HTTP behind it, on your internal network. | [Data in transit](rls.md#data-in-transit-where-tls-stops) |
| Can we honour access and erasure requests? | Access is manual. Erasure of ingested data is a rebuild: delete the entity and the connector, apply them again, run again. Closed periods and resolved identities stay. | [GDPR](gdpr.md#the-rights-in-practice) |
| Who did what, when? | Configuration applies and deletes, user writes, entity reads, direct searches and data leaving the hub. Not questions, SQL or webhook settings. *Edition:* SCIM is absent from lumnik Open. | [The audit trail](#the-audit-trail) |
| Can one tenant exhaust our capacity? | Chat, search and view generation are limited per user and per minute, under a ceiling per tenant. Each hub counts on its own: with two hubs, the real limit is up to twice the setting. | [Rate limits](../operations/rate-limits.md) |
| Can we recover from data loss? | Scripted hot PostgreSQL dump at the cron interval you choose. No point-in-time recovery. | [Backup & restore](../operations/backup-restore.md) |
| How long are ingested rows kept? | Until the connector is deleted. | [GDPR](gdpr.md#where-personal-data-can-live) |
| Does the hub log personal data? | It can. A login logs no name, and a chat that succeeds logs counts only. But a question that fails can leave a value in the log, a customer's name for instance, and `DEBUG` logs more. Protect the hub's log like your data. | [Reading the logs](../recipes/logs.md) |
| Can the model write, or read another tenant? | No. Generated SQL runs as `lumnik_readonly` under RLS: one `SELECT`, `LIMIT 500`. No conversation history is stored. Nothing leaves your network unless you configure a cloud provider: it then receives the questions and [the rows they return](gdpr.md#the-posture-in-three-sentences). | [Ask honesty](../transparency/ask-honesty.md) |
| How do we report a vulnerability? | Email `contact@lumnik.fr`, subject `[lumnik security]`, never a public issue. Acknowledgment within 72 hours, fix or mitigation within 14 days. Supported: the latest `v1.x`. | `SECURITY.md`, at the root of every edition |

## The audit trail

Rows land in `core.audit_event` within about two seconds of the gesture. Each row carries the
tenant and the acting user. A JIT first login and a SCIM write have no acting user. A gesture
lands once, also when several hub replicas run.

| `entity_type` | `operation` | `changes` carries | Written by |
|---|---|---|---|
| `User` | `CREATE`, `UPDATE` | `login`, `email`, `locked`, `defaultScope`, `archivedAt`, `deletedAt`, after the write; `via: scim` for a SCIM write | the users API, `lm scope set`, JIT first login and SCIM |
| `Tenant` | `CREATE`, `UPDATE` | `code`, `name`, `archivedAt`, after the write | the tenants API: create, change, pause, reactivate |
| `Secret` | `CREATE`, `UPDATE`, `DELETE` | `name`, `description`, `rotatedAt`; `scopes` and `previousScopes` when its scopes change; never the value | `lm secret set`, `lm secret scope`, `lm secret rm` |
| `Connector` | `APPLY`, `DELETE` | `name`, `type`, `tags`, `via`; `manifest_sha256` when `via` = `manifest`. Never the configuration | see `via` below |
| `Entity` | `APPLY`, `DELETE` | `scopes`; `manifest_sha256` on `APPLY` | `lm entity apply`, `lm entity delete` |
| `Entity` | `READ` | nothing | `lm entity get`, the entity API |
| `Entity` | `EGRESS` | rows, bytes, SHA-256 of the file | `lm entity export` |
| `SearchIndex` | `APPLY`, `DELETE`, `REBUILD`, `CANCEL` | `DELETE` by an entity delete names that entity and lands in the tenant that owned the index; `REBUILD`/`CANCEL` carry the run id | `lm search …`, `lm entity delete` |
| `Metric` | `APPLY`, `DELETE` | `scope`; `manifest_sha256` on `APPLY` | `lm metric apply`, `lm metric delete` |
| `Vital` | `APPLY`, `DELETE` | `scope` and `manifest_sha256` on `APPLY` | `lm vital apply`, `lm vital rm` |
| `Units` | `APPLY`, `DELETE` | `manifest_sha256` on `APPLY` | `lm units apply`, `lm units rm` |
| `period` | `close` | `scope`, the tiers, how many subjects, the close it replaces | `lm period close` |
| `Search` | `READ` | entities hit, hit count; never the query text | `lm search query`, the PWA's Search tab |
| `SavedView` | `APPLY`, `DELETE` | `scope`; `manifest_sha256` on `APPLY` | `lm view apply`, `lm view rm` |
| `WorkflowManifest` | `APPLY`, `UPDATE`, `DELETE` | `scope`; `table`, `column` and `manifest_sha256` on `APPLY`; `enabled` on `UPDATE` | `lm workflow apply`, `disable`, `enable`, `rm` |
| `Process` | `APPLY`, `UPDATE`, `DELETE` | `scope`; `table` and `manifest_sha256` on `APPLY`; `enabled` on `UPDATE` | `lm process apply`, `disable`, `enable`, `rm` |
| `AppRegistration` | `APPLY`, `DELETE` | `scope`, `manifest_sha256`, `demoted_default` (the app that lost the default flag) on `APPLY`; nothing on `DELETE` | `lm app apply`, `lm app rm` |
| `Export` | `APPLY`, `DELETE` | `scope`, `manifest_sha256`; the entity on `APPLY` | `lm export apply`, `lm export rm` |
| `Export` | `UPDATE` | `scope`, `suspended`, `reason` | an entity or metric apply that suspends the export |
| `Export` | `EGRESS` | entity, rows, bytes, SHA-256 of the file, destination kind and location | each delivered export run |

The `via` of a `Connector` row names the gesture:

| `via` | Gesture |
|---|---|
| `manifest` | `lm apply` |
| `api` | `lm connector apply`, `lm connector delete`, the TUI's edit |
| `scope` | `lm connector scope set` |
| `csv-ingest` | `lm csv ingest` (row carries `via`, `table`, `tags`, `refreshed`) |
| `jdbc-add` | `lm source jdbc add` |

A write the hub refused leaves no row. A `Connector` `DELETE` also drops the connector's tables
and run history. App rows land in the tenant of the integrator who wrote them.

A connector and an entity applied, the entity read, then both deleted:

```
$ lm apply -f erp-customers.yaml
Applied connector "erp-customers" — 1 endpoint
$ lm entity apply -f customer.yaml
Applied entity "Customer" → connector."v_customer"
$ lm entity get Customer --filter email=jeanne.martin@example.com
CUSTOMER_ID  NAME           EMAIL                      CITY  _CONFLICTS
C-1001       Jeanne Martin  jeanne.martin@example.com  Lyon  {}
$ lm entity delete customer
Type 'delete' to delete entity customer — its view (for every tenant if the entity is shared): delete
deleted: customer
$ lm connector delete erp-customers
Type 'delete' to delete connector erp-customers (csv-file) — 3 rows of connector.t_erp_customers, its run history and RAG chunks: delete
deleted: erp-customers
```

```
lumnik=# SELECT entity_type, operation, changes FROM core.audit_event
         WHERE changes->>'name' = 'erp-customers' OR entity_key = 'Customer' ORDER BY id;
 entity_type | operation |                                                                                  changes
-------------+-----------+----------------------------------------------------------------------------------------------------------------------------------------------------------------------------
 Connector   | APPLY     | {"via": "manifest", "name": "erp-customers", "tags": ["sales"], "type": "csv-file", "manifest_sha256": "0c34eee4a4c25cb505267a808b61c1ae9402bc1609fb3926eeb1c9ee9f59c9a6"}
 Entity      | APPLY     | {"scopes": ["sales"], "manifest_sha256": "38817cb644e0b38066f8cf07f869397bbeedb01430844b891340b5cb2a44a467"}
 Entity      | READ      | {}
 Entity      | DELETE    | {"scopes": ["sales"]}
 Connector   | DELETE    | {"via": "api", "name": "erp-customers", "tags": ["sales"], "type": "csv-file"}
(5 rows)
```

To prove which file was applied, compare `manifest_sha256` with the file's digest. It matches a
UTF-8 file sent as it is, which is what `lm apply` does:

```
$ shasum -a 256 erp-customers.yaml
0c34eee4a4c25cb505267a808b61c1ae9402bc1609fb3926eeb1c9ee9f59c9a6  erp-customers.yaml
```

### Not recorded

- Anything not in the table above, e.g. webhook targets, notification rules, SCIM tokens,
  orgs, hook toggles.
- **Who opened a view or a record**, with `lm view` or in the app. Only `lm entity get` and a direct
  search are recorded.
- Who read the inbox, a metric's figures or the conflicts.
- Questions asked, the SQL that ran, chat and RAG searches.
- Connector runs (they have their own [run ledger](../connectors/index.md)), a connector's
  endpoint edits, pause and resume.

### Retention and integrity

- **A line can be missing.** When the hub cannot write it, the action still goes through, and the hub's log says
  `Audit capture skipped for …`. Set an alert on that text.
- A nightly purge deletes rows older than `LUMNIK_AUDIT_RETENTION_DAYS` (default 365; `0` keeps
  forever). There is no per-row erasure.
- No read surface: query the table directly, as above, as `lumnik_admin` or as `lumnik_app`
  inside the tenant.
- Append-only for `lumnik_app`: `UPDATE`, `DELETE` and `TRUNCATE` are revoked. Only
  `lumnik_admin`, which runs the purge, can delete.

### Refusals

Refusals are logged, not audited. Each leaves one `WARN` line, never a token; point your SIEM at
them. [Reading the logs](../recipes/logs.md)

| Gate | Log line |
|---|---|
| role | `Access denied: required=[…], actual=[…], method=…` |
| scope | `Access denied: scope not granted, granted=[…]` |
| SCIM | `SCIM auth refused: GET /scim/v2/… reason=missing`, `reason=unknown-or-revoked` or `reason=tenant-deactivated` |
| platform API | `Platform API refused: GET /api/platform/secrets status=403 user=12 actual=[lm_user] required=lm_integrator`; `status=401 user=-` for a call without a token |
| tenant | `Access denied: tenant not granted, tenant=2, asked=1`: the caller's tenant, then the one in the address |
| what every tenant shares | `Access denied: deployment-wide, required=[lm_superadmin], actual=[…], method=…` |
| token without what the hub reads in it, or no token | `JWT auth rejected: <reason>` |
| token the hub does not take | `JWT auth rejected: GET /api/… status=401 expired token`, `token for another audience`, `token of another issuer` or `invalid token` |
| impersonation | `acting_as_tenant claim rejected: bearer lacks lm_superadmin` |
| deactivated user | `login denied: user is deactivated` or `login denied: external identity is deactivated` |

- The path is written as it came, escaped, without its query, up to 200 characters. `user` is the caller's number in lumnik, never a name.
- Past 120 lines in a minute, the platform API's `401`, its `403`, the two kinds of refused token and SCIM are each counted
  instead. The next line of that kind says how many were left out: `401: 940 more refusals since … were not written`.
- An `expired token` line is ordinary: a tool that calls with its last token before it renews it leaves one. Many
  `invalid token` lines are not.

## Not built yet

Collect these for your risk register.

**Keys & data at rest**

- No master-key rotation. Changing `LUMNIK_SECRET_MASTER_KEY` or `LUMNIK_CRYPTO_SECRET_KEY`
  makes every secret it protects undecryptable; losing it makes them unrecoverable.
- The backup script does not cover `.env`, which holds these two keys and a third one nothing replaces:
  [what to back up separately](../operations/backup-restore.md).
- The keys sit in `.env` on the host, in clear. A copy of `.env` plus a database dump decrypts
  every stored secret.
- Ingested data, the RAG corpus and backups are plaintext.

**Personal data**

- No DSAR export endpoint. No automated hard-delete of user accounts. No deletion propagation
  from sources to mirror tables. No command to erase a row set aside, a closed period or a resolved
  identity.
  [GDPR](gdpr.md#not-built-yet-recorded-not-hidden)

**Database trust boundary**

- Whoever holds `lumnik_admin` or the superuser reads every tenant. Code on the admin datasource
  filters by tenant itself; RLS will not catch a bug there.
- RLS trusts the tenant the hub resolved from the JWT.
- Entities, views, apps, metrics, vitals, units and the inbox's decisions are kept apart by the hub, not
  by the database. The rows a view shows go through RLS.
- The business-scope boundary inside a tenant is a guard on generated SQL, not a database policy.

**Capacity & recovery**

- Rate limiting is in-memory: N replicas means up to N× the configured limit.
- The limits count authenticated calls only. A burst of bad tokens gets `401`, never `429`.
  Throttle failed logins at your proxy (Caddy `rate_limit`, your gateway's policy).
- A dump at your cron interval, no point-in-time recovery: the RPO is that interval.
- Changing the hub's public origin re-keys every JIT identity: pick it once, early.
  [Keep the same public address](byo-idp.md#keep-the-same-public-address)

**Identity**

- `lm_integrator` gates the whole platform API but is absent from the roles catalog
  (`GET /api/platform/roles` lists `lm_superadmin`, `lm_admin`, `lm_user`). An RBAC inventory
  taken from that catalog misses it. [Roles & permissions](role-management.md#after-each-upgrade-the-roles-catalog)
- The permission catalog is declarative: endpoints are gated by role name.
- Disabling an account in the IdP does not revoke a live access token: archive the hub row.
  [Offboarding](offboarding.md#the-clock)

**Edition boundary**

- lumnik Open: no JIT provisioning, no SCIM. A token without a `user_id` claim is refused:
  `401 {"error":"no external identity resolution in this edition (user_id claim required)"}`.
- lumnik Open: the `view-generate` and `search` rate-limit buckets exist; the three chat and RAG
  search buckets do not, nor do their endpoints.

**Supply chain**

- The hub image is published without a signature or an SBOM attestation.

**Exported files**

- A text that starts with `=`, `+`, `-` or `@` can become a formula when Excel opens the file:
  [open it as text](../apps/exports.md#open-it-in-excel).

**The model**

- No filter sits between ingested text and the model: a source row carrying instructions can
  steer an answer. It cannot widen the SQL's rights: the query still runs as `lumnik_readonly`,
  under RLS, behind the guards.
- The hub keeps no conversation history; a cloud provider, if you configure one, keeps its own.

## See also

- [RLS & database roles](rls.md) · [Roles & permissions](role-management.md) ·
  [Tenants, users & scopes](identity-admin.md)
- [Bring your own IdP](byo-idp.md) · [SCIM deprovisioning](scim.md) ·
  [Offboarding the integrator](offboarding.md) · [GDPR & personal data](gdpr.md)
- [Ask honesty](../transparency/ask-honesty.md): the guards between a question and a query.
