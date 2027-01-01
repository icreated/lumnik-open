# Connectors

> Connectors ingest your legacy sources — files, databases, APIs, event topics — into
> hub tables, read-only and declaratively: one YAML manifest, three commands —
> validate, apply, run.

## Which connector for which source?

| Your source | Connector | Page |
|---|---|---|
| CSV exports — dropped locally, on SFTP, or in S3 | `csv-file` | [CSV & files](csv.md) |
| A live database — PostgreSQL; Oracle (**Pro**) | `jdbc-generic` | [JDBC](jdbc.md) |
| An HTTP/JSON API (Stripe, HubSpot, …) | `rest-generic` | [REST](rest.md) |
| A GraphQL API | `rest-generic`, GraphQL shape | [GraphQL](graphql.md) |
| A SOAP middleware (Siebel, SAP PI, …) | `rest-generic`, SOAP shape | [SOAP](soap.md) |
| An event broker (Kafka, Redpanda, Event Hubs) | `kafka` — **Pro** | [Kafka](kafka.md) |

There are **five connector types**: `csv-file`, `jdbc-generic`, `rest-generic`, `kafka` and
`hello-world` (a smoke-test connector with no page of its own). GraphQL and SOAP are not types:
they are request shapes of a `rest-generic` endpoint, with the same auth, retry and rate limits.

## The pipeline

```mermaid
flowchart LR
  src["legacy source"] --> t["transport / engine"] --> p["parser"]
  p --> m["mapping & transforms"] --> tbl["hub table"] --> use["views · entities ·<br/>questions · exports"]
```

Every connector reads the source and writes a hub table. Each tenant sees only its own rows.

- A `csv-file` connector can repair the data on the way: [Transformers](transformers.md).
- On lumnik Pro with the AI on, `lm ask` answers questions over the table, in its
  [scope](../rag/scopes.md).

## The lifecycle — every connector, same three commands

Assumes a deployed hub and an authenticated `lm` — see [Quickstart](../quickstart/installer.md).

1. Write a manifest (`kind: Connector`) — every connector uses the same envelope:

    ```yaml
    apiVersion: connectors.lumnik.io/v1
    kind: Connector
    metadata:
      name: <kebab-case-name>
      connector_type: <csv-file|jdbc-generic|rest-generic|kafka>
      scopes: [<scope>]                    # the scope(s) this connector's tables are askable in
    spec:
      # type-specific — see your connector's page
      ...
    ```

2. `lm validate -f manifest.yaml` — check it without touching anything.
3. `lm apply -f manifest.yaml` — register or update the connector (safe to re-run).
4. `lm connector run <name>` — run it now. Or schedule it:
    - `spec.schedule: "0 6 * * *"` — cron, evaluated in UTC (here: daily at 06:00 UTC).
    - `spec.window: "22:00-07:00"` — scheduled runs start only inside this UTC window. The end
      is exclusive: `07:00` keeps the `06:00` slot inside.

    What the three commands print, on a small orders export:

    ```
    $ lm validate -f orders.yaml
    ✓ orders.yaml — valid
    $ lm apply -f orders.yaml
    Applied connector "orders" — 1 endpoint
    $ lm connector run orders
    run scheduled: c777a877-3973-434c-8ba2-0912f327b8ef
    ```

    "Scheduled" is not "done" — the result lands in the run ledger a few seconds later:

    ```
    $ lm run list --connector orders
    ID        CONNECTOR  ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
    c777a877  orders     default   Completed  10  8    2        2             2026-12-24 16:00  2026-12-24 16:00  2026-12-24 16:00
    $ lm dlq list --run c777a877-3973-434c-8ba2-0912f327b8ef
    ID        CONNECTOR  RUN       REASON           ATTEMPTS  RESOLUTION  MESSAGE
    971416c1  orders     c777a877  MalformedSource  1                     sales-orders.csv:9 — Record has 2 values but 3 columns are d…
    a2e505cd  orders     c777a877  MalformedSource  1                     sales-orders.csv:6 — Record has 5 values but only 3 columns …
    ```

    Ten rows read, eight written, two set aside in the dead-letter queue with their reason.

    A connector with several endpoints starts one run per endpoint. `lm connector run` prints
    one `run scheduled:` line for each, and `lm run list --connector <name>` shows them all.
5. Watch it in the TUI ([CLI & TUI](../cli/lm-reference.md)): `:sources` (connectors),
   `:runs` (history), `:dlq` (rejected rows).

### Several runs at once

- A schedule changed to an hour already past today runs tomorrow, not at once.
- A hub runs at most **4** scheduled endpoints at once. The others wait; a waiting endpoint has
  no run in `lm run list` yet.
- **When several tenants have scheduled connectors, one tenant takes at most 3 of the 4.** The last place is kept for the
  others. With the run queue on, queued manual runs take the same places, and every tenant with an enabled connector counts.
- `lm run cancel <id>` stops a run: at once when it waits for its source, after the current batch when it is writing.
  A refresh of a whole file is undone. If it was just ending, the cancel comes too late: the run says `Completed`, and its
  rows are there.
- A run that stays `Running` for too long: [A source that goes silent](#a-source-that-goes-silent).
- Raising the limit, and queuing manual runs:
  [Turning on the run queue](../operations/upgrade.md#turning-on-the-run-queue).

### A source that goes silent

`lm run list` shows a run `Running` for much longer than usual, and its `IN` no longer moves:

- **A REST source** that sends nothing for 60 seconds is asked again, 5 times in all. Then the run ends `Failed`, with
  `timeout`.
- **A database** the network no longer reaches is noticed in 2 to 15 minutes, and the run ends `Failed`. A slow query is
  never cut: a database that is there but does not answer keeps its run, and its place among the scheduled ones, until you
  cancel it. When such runs hold all your places, your other schedules wait. Another tenant has the last place, unless you held
  all 4 before it came: then cancel one of them.
- **An SFTP server** that stops answering ends the run `Failed` after about 10 minutes.
- **In every case**, `lm run cancel <id>` ends the run at once. What it was reading is thrown away, and the next run
  starts where the last batch written ended. On most
  servers, the query stops on the database too: [JDBC](jdbc.md#when-you-cancel-a-run) says which.

### Take a table out of the manifest

Remove a table (JDBC) or an endpoint (REST) from the file and apply it again: no run reads it any more. The rows it wrote
stay, and `lm apply` says it:

```
$ lm apply -f erp.yaml
Applied connector "erp" — 1 endpoint
! erp.yaml — 0 error(s), 1 warning(s)

  WARN     spec.source.tables
          orders is no longer in the manifest: no run reads it any more. The rows it wrote stay, and date their table from its last run
          → to read it again, put it back in the manifest and apply it
          → if you only renamed it, give it its old name back, or the table keeps that date

$ lm connector run erp
run scheduled: dce6f89d-8b13-4a24-9e80-5b992ebfe4b5
```

Put it back in the manifest and apply: it is read again, from where it stopped.

**Do not only rename a table or an endpoint in the manifest.** For the hub, the old one left and another arrived. The rows
still land, but `lm status` and each figure show the date of the old one's last run. Give it its old name back. To start
over under the new name, delete the connector with its rows, then apply and run it.

### Freshness follows the schedule

A change in the source appears at the next run that reads it.

- A row deleted at the source stays in the hub table. One exception: a `csv-file` connector
  reading one local file, or one remote file declared a snapshot, where the table follows the file
  ([full refresh](csv.md#one-file-is-the-table-full-refresh)).
- A JDBC watermark connector re-reads only the rows whose watermark moved.

## Validate before apply

| Command | Purpose |
|---|---|
| `lm validate -f manifest.yaml` | Validate without applying. Exit 0 if valid (warnings allowed), 1 if errors. |
| `lm apply -f manifest.yaml` | Apply. The server runs the same checks: on errors nothing is written and you get the same report. Warnings do not block the apply. |
| `lm describe connector-type <kind>` | Show the schema of a connector type: fields, types, required/optional, docs, and the rules each key carries (see below). |

### What a connector type asks for

`lm describe connector-type <kind>` lists every key with its meaning. Under a key come the rules
`lm validate` applies to it:

- `default: …` — the value used when the key is absent.
- `required when …` — another key's value makes this one mandatory.
- `read only when …` — under any other value, the key is ignored, and `lm validate` says so.
- `→ …` — the hint a refusal gives.

At the end of a block come `at least one of …` and the keys that are `refused when given`.
Excerpt, from `lm describe connector-type csv-file`:

```
$ lm describe connector-type csv-file
Connector type: csv-file

transport            REQUIRED  [NESTED, HIGH]
  Transport block
  kind                 REQUIRED  [STRING, HIGH]
    Transport mechanism
    one of: local, sftp, s3
  path                 optional  [STRING, HIGH]
    File path (local) or glob path (sftp)
    required when kind is local or sftp
    → Set path: imports/*.csv (local, relative to the tenant's folder of the hub's local root) or a remote glob (sftp)
  host                 optional  [STRING, HIGH]
    SFTP host
    required when kind = sftp
  user                 optional  [STRING, HIGH]
    SFTP user
    required when kind = sftp
  port                 optional  [INT, LOW]
    SFTP port
    default: 22
  strict_host_key      optional  [BOOLEAN, LOW]
    Verify the SFTP host key against host_key_fingerprint
    default: true
  host_key_fingerprint optional  [STRING, MEDIUM]
    SFTP host key fingerprint (SHA256:… as ssh-keygen -lf prints it)
    required when kind is sftp and strict_host_key is not off
    → Read it with `ssh-keyscan -p <port> <host> | ssh-keygen -lf -` (the run's refusal prints the same), confirm it out of band, then set host_key_fingerprint: "SHA256:…"
  …
```

### Valid

```
$ lm validate -f stripe.yaml
✓ stripe.yaml — valid
```

### Errors only

```
$ lm validate -f bad.yaml
✗ bad.yaml — 2 error(s), 0 warning(s)

  ERROR    spec.auth
          at least one of token_env, token_value is required when kind is bearer
          → Use `lm secret set <NAME> ...` then reference via token_env: <NAME>

  ERROR    spec.endpoints[0].id
          must match kebab-case identifier

Fix errors above before running 'lm apply -f bad.yaml'.
Error: validation failed: 2 error(s)
```

### Warnings only (still valid, exit 0)

```
$ lm validate -f noscopes.yaml
! noscopes.yaml — 0 error(s), 1 warning(s)

  WARN     metadata.scopes
          no scopes declared — a user bound to a scope will not see this connector, its runs or its dead letters
          → Add: scopes: [compta]  (a user must hold the role scope:compta)
```

`lm apply` prints the same warnings, and applies. A warning never fails `lm validate` or
`lm apply`.

### Exit codes

| Exit | Meaning |
|---|---|
| 0 | No errors (warnings allowed) |
| 1 | Validation errors, and every other failure (file not found, unparsable YAML, hub unreachable) |
