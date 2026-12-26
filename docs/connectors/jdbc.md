# JDBC

> Read tables from a live PostgreSQL or Oracle database into hub tables — the whole table
> once, then only what changed, on a schedule.

| | |
|---|---|
| **Type** | `jdbc-generic` |
| **Dialect** | postgres — Open; [oracle](#oracle) — **Pro only** |
| **Target** | `connector.t_<table>`, or `connector.t_<target>` |
| **Schedulable** | cron |
| **Edition** | Open for PostgreSQL. Oracle ships only in lumnik Pro — see [Oracle](#oracle) |

The connection is opened read-only, and every read is a `SELECT`. What the DBA sees:

- **At most 5 connections per source.**
- **None while the hub is quiet**: an idle connection closes within a minute.
- **A changed password needs no restart.** Once the hub can read the new one, the next
  connection opens with it.

## Quickstart — one table, three commands, a look at the ledger

```yaml
--8<-- "docs/connectors/jdbc/10-full-dump.yaml"
```

The screens on this page read a demo source in the hub's **own** PostgreSQL — four tables and a
view — so they replay on the [self-host stack](../deploy.md) alone. Create it first:

```bash
docker compose -f docker-compose.selfhost.yml exec -T postgres psql -U lumnik -d lumnik < docs/connectors/jdbc/data/demo-source.sql
```

??? note "What that script creates"

    ```sql
    --8<-- "docs/connectors/jdbc/data/demo-source.sql"
    ```

The manifest names its password `LUMNIK_READONLY_DB_PASSWORD`. The stack keeps it in `.env`. Put
it in `lm secret` once:

```bash
grep '^LUMNIK_READONLY_DB_PASSWORD=' .env | cut -d= -f2- | lm secret set LUMNIK_READONLY_DB_PASSWORD -
lm secret scope LUMNIK_READONLY_DB_PASSWORD billing   # the scope of this page's connectors
```

Then, from the repository root:

```
$ lm validate -f docs/connectors/jdbc/10-full-dump.yaml
✓ 10-full-dump.yaml — valid
$ lm apply -f docs/connectors/jdbc/10-full-dump.yaml
Applied connector "demo-invoices" — 1 endpoint
$ lm connector run demo-invoices
run scheduled: 47028eb3-2c55-4e6a-b942-a3d2e7fbaccf
```

"Scheduled" is not "done" — the run ledger is where the result lands:

```
$ lm run list --connector demo-invoices
ID        CONNECTOR      ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
47028eb3  demo-invoices  invoices  Completed  4   4    0        0             2026-12-26 11:55  2026-12-26 11:55  2026-12-26 11:55
```

`STARTED` / `ENDED` print in **your terminal's** time zone (these screens: Paris).
`schedule` is evaluated in UTC.

What landed in `connector.t_invoices` — every source column:

```
 invoice_id |   customer    |  total  | status |       updated_at
------------+---------------+---------+--------+------------------------
       1001 | Northwind Ltd | 1250.00 | paid   | 2026-09-01 09:15:00+00
       1002 | Contoso SA    |  480.50 | open   | 2026-09-01 11:40:00+00
       1003 | Fabrikam Oy   | 2310.75 | open   | 2026-09-02 08:05:00+00
       1004 | Adventure BV  |  199.90 | draft  | 2026-09-02 16:20:00+00
```

- **`jdbc-generic` is a 1:1 dump.** There is no column filter. The per-column knobs are
  `rename:` and [`promote:`](#a-json-column-one-key-in-a-column-of-its-own). To read fewer columns or rows, [read a view](#reading-a-view).
- **There is no `mapping` block.** Transformers and Kotlin scripts run on a
  [csv-file](csv.md) connector, or on a
  [REST endpoint](rest.md#run-hooks-over-the-promoted-columns). A `mapping:` here is refused:
  `spec.mapping — jdbc-generic has no mapping block — rows land as the source holds them, so nothing declared here would run`.
- **`invoice_id` reads `1001`, `total` reads `1250.00`**, as the source holds them — see
  [Column types](#column-types).
- **The password never sits in the manifest.** `password_env` names an `lm secret` entry of your
  tenant. The one used here is the hub's own read-only password: it was put there before the first
  run, above.

## Two modes — `full` and `watermark`

Both modes remember where the last run stopped:

- **`mode: full`** remembers the **last primary key** it read. The next run continues past it. A row saved late, with a
  lower key, is missed.
- **`mode: watermark`** remembers the **last value of a column that moves on every change**,
  plus that row's key. The next run starts a little before that value
  ([why](#a-change-that-arrives-late)).

| | `mode: full` | `mode: watermark` |
|---|---|---|
| ordered by | primary key | watermark column, then primary key |
| a row **inserted** with a higher key | read | read |
| a row **inserted** with a lower key (a backfill) | **never read** | read — the insert stamps the column |
| a row **updated** in place | **never read again** | read again |
| a row **deleted** | never noticed | never noticed |
| a run with nothing changed | 0 rows | the last rows, for 10 minutes; then 0 rows |
| declares | `pk_columns` | `pk_columns` **and** `watermark_column` |

### The watermark manifest

The quickstart's connector, read incrementally. `mode` and `watermark_column` sit under
`defaults:`, which holds what every table of the connector shares:

```yaml
--8<-- "docs/connectors/jdbc/20-watermark.yaml"
```

### The same table, five runs

Runs 1 and 2 use the quickstart manifest; run 3 applies the one above over the same connector.

```sql
-- between run 1 and run 2: one insert, one update
INSERT INTO demo.invoices VALUES (1005, 'Tailspin AG', 640.00, 'open', '2026-09-08 07:30:00');
UPDATE demo.invoices SET status = 'paid', updated_at = '2026-09-08 07:45:00' WHERE invoice_id = 1002;

-- between run 3 and run 4: one update
UPDATE demo.invoices SET status = 'paid', updated_at = '2026-09-08 09:10:00' WHERE invoice_id = 1003;
```

```
$ lm run list --connector demo-invoices
ID        CONNECTOR      ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
c80be15e  demo-invoices  invoices  Completed  1   1    0        0             2026-12-26 11:55  2026-12-26 11:55  2026-12-26 11:55
609cb567  demo-invoices  invoices  Completed  3   3    0        0             2026-12-26 11:55  2026-12-26 11:55  2026-12-26 11:55
4707c1f6  demo-invoices  invoices  Completed  5   5    0        0             2026-12-26 11:55  2026-12-26 11:55  2026-12-26 11:55
02cd31fa  demo-invoices  invoices  Completed  1   1    0        0             2026-12-26 11:55  2026-12-26 11:55  2026-12-26 11:55
47028eb3  demo-invoices  invoices  Completed  4   4    0        0             2026-12-26 11:55  2026-12-26 11:55  2026-12-26 11:55
```

| run | mode | source change before it | `IN` | why |
|---|---|---|---|---|
| 47028eb3 | full | — | 4 | first read, no cursor |
| 02cd31fa | full | 1 insert, 1 update | **1** | only the insert — its key sorts past the cursor. The update is invisible to a key cursor |
| 4707c1f6 | watermark | the manifest changed mode | 5 | the table restarts — see [What restarts a table](#resume-restart-reset) |
| 609cb567 | watermark | 1 update | **3** | the changed row, and the two rows of that morning, read again |
| c80be15e | watermark | — | 1 | the last row, read again. Later on, 0: [a change that arrives late](#a-change-that-arrives-late) |

After run 2 the hub still said invoice 1002 was `open` while the source said `paid`: `mode: full`
does not see updates.

### Which one to declare

- **`watermark`, whenever the source stamps a column that moves on every write.** ERPs
  usually have one: `updated_at`, `updated`, `modified_at`, `last_modified`.
- **`full`, for a table that only grows** — an append-only ledger, a reference table nobody
  edits in place.
- **`full` on a table that *is* edited in place will not see the edits.** Expose a timestamp
  column on the source, or re-read the table with
  [`lm endpoint reset-cursor`](#restarting-a-table-on-purpose) before each run.

!!! warning "A watermark column that does not move is worse than `full`"
    The hub cannot check that the column moves. Two ways to get it wrong, both silent:

    - **A column the application forgets to touch** on some writes — those changes never
      reach the hub.
    - **A numeric primary key as the watermark.** `lm source jdbc discover` suggests one when
      it finds no timestamp (see `price_list` [below](#discover)) — it behaves like `mode: full`.

### A change that arrives late { #a-change-that-arrives-late }

A change can carry the same date as the last row read, or a slightly older one when someone was still saving it while
the run passed. So each run starts **10 minutes before the last value it read**.

- **`IN` counts the rows read again.** A row that did not change is not written, and raises no event.
- **It stops by itself.** On a table that no longer changes, `IN` goes back to 0 after the margin has passed.
- **Your source saves in long batches?** Give a longer margin, on the table or under `defaults`:

    ```yaml
    lookback: 2h        # s, m or h; 10m by default
    ```

    Apply it: the next run looks that far back, with nothing to reset.

- **The column is a date without a time,** or its last value is a round one like `07:45:00`: each run reads the last day
  again, and the one before, until the day after.
- **The column is rounded to the month or the week:** give a `lookback` that long, in hours: `lookback: 750h`.
- **The column is a number:** only the rows with the last number are read again, at each run. A number saved late, below
  it, is still missed: prefer a date.
- **Thousands of rows share one date,** after a bulk import for instance: the runs of the next 10 minutes read them all
  again; for a date without a time, those of the next day. If that is too long, `lookback: 0s` starts right after the
  last row read. A late change can then be missed.
- **The source writes its local time, without a time zone:** in autumn, one hour happens twice. `lookback: 2h` covers it.

## Connection

```yaml
connection:
  url: jdbc:postgresql://db.acme.io:5432/billing   # required
  user: ro_user                                    # required
  password_env: ACME_DB_PASSWORD                   # required — the name of an lm secret
  dialect: postgres                                # optional, inferred from the url
  zone: Europe/Paris                               # optional, UTC when absent
```

- **Dialect**: PostgreSQL (`postgres`, alias `postgresql`) ships with every edition; Oracle
  (`oracle`) only with lumnik Pro — see [Oracle](#oracle). A declared `dialect` that is not
  installed, or does not accept the URL, fails validation. An absent one is inferred when exactly
  one installed dialect accepts the URL.
- **Zone**: the time zone the database writes its dates-and-times in when it stores no zone
  with them — see [A time without a time zone](#a-time-without-a-time-zone). An unknown zone
  fails validation. A connector made by [`lm source jdbc add`](#guided-flow-lm-source-jdbc) has
  no zone option: it reads such times as UTC.
- **Grants**: `USAGE` on the schema and `SELECT` on the tables. Nothing more.
- **Reachability is the hub's, not yours.** The URL is resolved where the hub runs: a
  database on your Mac is `host.docker.internal` for a hub in Docker, not `localhost`.

### Where the password comes from

Resolved at run time, first match wins:

| | Source | Notes |
|---|---|---|
| 1 | **Attached credential** | Stored encrypted, created by [`lm source jdbc add`](#guided-flow-lm-source-jdbc) as `<source-name>--credential`. `lm apply` never sets one. |
| 2 | `password` in the manifest | Plain text, dev and test only. It **wins over** `password_env`; `lm validate` warns. |
| 3 | `password_env` | The name of an [`lm secret`](../cli/lm-reference.md#data-runs-answers) entry of your tenant. None at run time fails the run, naming it. |

- `password_env` is **required by validation** even when `password` is present.
- Set it with `lm secret set ACME_DB_PASSWORD`: no hub restart.
- The connector reads it only when it carries all the secret's scopes: `lm secret scope ACME_DB_PASSWORD billing`.
- The hub's environment is not read: it holds the hub's own passwords.
- The attached credential is encrypted under `LUMNIK_CRYPTO_SECRET_KEY` — see
  [Security → Secrets at rest](../security/rls.md#secrets-at-rest-the-master-key).

The quickstart connector re-applied with `password_env: ACME_DB_PASSWORD`, a name `lm secret`
does not hold:

```
$ lm connector run demo-invoices
run scheduled: 3570bbf6-29f5-4b1c-99a9-5e6e0aec810e
$ lm run get 3570bbf6
ID        CONNECTOR      ENDPOINT  STATUS  IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED
3570bbf6  demo-invoices  invoices  Failed  0   0    0        0             2026-10-19 07:24  2026-10-19 07:24
✖ run failed: password_env 'ACME_DB_PASSWORD' is not in lm secret
```

## Source — one entry per table

```yaml
--8<-- "docs/connectors/jdbc/40-two-tables.yaml"
```

Each entry in `source.tables[]` is an **endpoint** of the connector:

- the endpoint name is the table name;
- one `lm connector run` runs all of them;
- **each endpoint writes its own row in the run ledger** — two rows per run here.

```
$ lm run list --connector demo-erp
ID        CONNECTOR  ENDPOINT    STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
65f0ccd0  demo-erp   warehouses  Completed  1   1    0        0             2026-12-26 11:55  2026-12-26 11:55  2026-12-26 11:55
39dfd7ed  demo-erp   price_list  Completed  0   0    0        0             2026-12-26 11:55  2026-12-26 11:55  2026-12-26 11:55
c4c6be28  demo-erp   warehouses  Completed  2   2    0        0             2026-12-26 11:55  2026-12-26 11:55  2026-12-26 11:55
d72d7f7f  demo-erp   price_list  Completed  3   3    0        0             2026-12-26 11:55  2026-12-26 11:55  2026-12-26 11:55
```

The first run read `warehouses` (2 rows) and `price_list` (3); the second found nothing
new: it read the last row of `warehouses` again ([why](#a-change-that-arrives-late)).
`ENDPOINT` is also the second half of the endpoint commands' address:
`lm endpoint reset-cursor demo-erp/warehouses`.

### Per-table keys

| Key | Required | What it does |
|---|---|---|
| `name` | yes | The source table. Also names the hub table, `connector.t_<name>`, unless `target` does |
| `target` | no | Names the hub table `connector.t_<target>` instead |
| `schema` | yes (here or in `defaults`) | The source schema |
| `mode` | yes (here or in `defaults`) | `full` or `watermark` |
| `watermark_column` | when `mode: watermark` | The column that moves on every change |
| `lookback` | no | How far before the last value a `watermark` run starts: `10m` by default, `0s` for none ([why](#a-change-that-arrives-late)) |
| `pk_columns` | yes (here or in `defaults`) | The paging key and the hub table's key: one row per key. It must be unique **together** |
| `indexes` | no | Postgres indexes to create on the hub table |
| `rename` | no | Source column name → hub column name |
| `promote` | no | One key of a JSON column, in a column of its own: see [A JSON column](#a-json-column-one-key-in-a-column-of-its-own) |

- **`chunk_size` is refused**; any other key gets a warning, `unknown key — ignored by the
  runtime` — see [Validation rules](#validation-rules).

!!! tip "`pk_columns` is the paging key, read whole"
    The reader orders by every entry and resumes on all of them at once. A composite key pages
    exactly like a single-column one. `demo.order_lines` is 700 lines over 100 orders, seven each:

    ```yaml
    --8<-- "docs/connectors/jdbc/60-composite-key.yaml"
    ```

    The full read, then a second run that finds nothing:

    ```
    $ lm run list --connector demo-lines --limit 2
    ID        CONNECTOR   ENDPOINT     STATUS     IN   OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED
    a04d56c9  demo-lines  order_lines  Completed  0    0    0        0             2026-10-19 01:42  2026-10-19 01:42
    17ce005f  demo-lines  order_lines  Completed  700  700  0        0             2026-10-19 01:41  2026-10-19 01:41
    note: result hit the limit of 2 — there may be more
    ```

    - **The order of the entries is the paging order.** Reversing it restarts the table (see
      [What restarts a table](#resume-restart-reset)).
    - **The key must be unique together.** `lm source jdbc add` writes the discovered primary
      key; a hand-written manifest may not. A run that meets two rows under one key fails, and
      that read writes nothing. `demo.order_lines` declared on `order_id` alone:

    ```
    $ lm run get 0fdd0a87
    ID        CONNECTOR   ENDPOINT     STATUS  IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED
    0fdd0a87  demo-lines  order_lines  Failed  0   0    0        0             2026-10-19 01:42  2026-10-19 01:42
    ✖ run failed: pk_columns (order_id) does not identify one row of demo.order_lines: two rows share the key where a read ends, and paging past it would skip one — declare the columns of the source table's primary key
    ```

### `defaults`

`defaults:` holds fallbacks for every table; a table that declares the same key wins.

- The merge is **per key, not deep**: a table's `rename:` replaces the one in `defaults:`.
- `mode`, `watermark_column` and `schema` are the usual ones — see
  [the watermark manifest](#the-watermark-manifest).

## The hub table

Rows land in the `connector` schema as `connector.t_<table-name>`, one table per source
table, created on the first run from the columns the source returned.

!!! warning "The hub table is named after the source table, not the connector"
    Two connectors of a tenant reading a table of the same name land in the same
    `connector.t_<name>`. The second one's run is refused; give it its own hub table with
    `target:` — see
    [Two connectors reading a table of the same name](#two-connectors-reading-a-table-of-the-same-name).

### Column types

The hub types each column from the source's declared type:

| Source type | Hub column |
|---|---|
| `smallint`, `integer`, `bigint` | `BIGINT` |
| `real`, `double precision`, `numeric`, `decimal` | `NUMERIC` |
| `timestamp` (no time zone) | `TIMESTAMPTZ`, the time read in the connection's `zone`, UTC without one ([below](#a-time-without-a-time-zone)) |
| `timestamptz` | `TIMESTAMPTZ`, the same instant |
| `date` | `DATE` |
| `boolean`, `bit` | `BOOLEAN` |
| everything else | `TEXT` |

- **Oracle has its own list** and refuses a column outside it — see [Oracle](#oracle).
- **A `NUMERIC` column keeps the value as the source holds it.** `195.08765` is stored
  `195.08765`; a `numeric(20,0)` id is stored whole.
- **An older table may still have `NUMERIC(18,4)` columns.** The first value such a column cannot
  hold widens it to `NUMERIC`. The values already there do not change.
- <a id="a-time-without-a-time-zone"></a>**A time without a time zone is read in the
  connection's `zone`**, UTC when it declares none, wherever the hub runs. A `timestamptz` keeps
  its instant. `ordered_at` is a `timestamp` at the source, `paid_at` a `timestamptz` holding the
  same instants — read on a hub running in Paris, no `zone` declared:

    ```
     order_id |       ordered_at       |        paid_at
    ----------+------------------------+------------------------
            1 | 2026-08-02 23:30:00+00 | 2026-08-02 23:30:00+00
            2 | 2026-01-15 23:30:00+00 | 2026-01-15 23:30:00+00
    ```

    An ERP that writes Paris time declares it: `zone: Europe/Paris` under `connection`. Each time
    is then read at its own offset, UTC+2 in summer, UTC+1 in winter. A `date` keeps its day:

    ```
     order_id |       ordered_at       |   due_on
    ----------+------------------------+------------
            1 | 2026-08-02 21:30:00+00 | 2026-08-02
            2 | 2026-01-15 22:30:00+00 | 2026-01-15
    ```

    The zone applies to the rows a run reads. On a table already written, re-apply the
    connector, then read the table again:

    ```
    $ lm apply -f erp.yaml
    Applied connector "erp" — 1 endpoint
    $ lm endpoint reset-cursor erp/orders
    $ lm connector run erp
    run scheduled: a97e7633-c3d3-43f6-8aac-a3dd0711aed7
    $ lm run list
    ID        CONNECTOR  ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED
    a97e7633  erp        orders    Completed  2   2    0        0             2026-10-20 15:33  2026-10-20 15:33
    ```

    Each row it reads again is rewritten in place, at the right instant. Without
    `reset-cursor`, the run reads only what is new and the old rows keep their time. An unknown
    zone is refused before anything is written:

    ```
    $ lm apply -f erp.yaml
    ✗ erp.yaml — 1 error(s), 0 warning(s)

      ERROR    spec.connection.zone
              'zone' is not a time zone: "Europe/Pariss" (for example Europe/Paris or UTC)
    ```

- **A table the hub already created keeps the types it was created with.** To retype it, delete
  the connector (which drops its tables) and re-ingest, or `ALTER` the columns yourself.

### Seven reserved column names

`id`, `_row_hash`, `_ingested_at`, `_source`, `_run_id`, `_mapping_version`, `tenant_id` —
the hub adds these to every table it creates. A source column of one of those names fails the run:

```
$ lm run get ded8b2ac
ID        CONNECTOR        ENDPOINT    STATUS  IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED
ded8b2ac  demo-price-list  price_list  Failed  0   0    0        0             2026-10-19 01:41  2026-10-19 01:41
✖ run failed: source column 'id' collides with a hub system column (_ingested_at, _mapping_version, _row_hash, _run_id, _source, id, tenant_id); it must reach the hub under another name — jdbc: source.tables[].rename; csv: a map-columns row hook under spec.mapping; kafka: no rename exists, the field must be renamed in the topic payload
```

A column named [`_row_hash_form_one`](../operations/upgrade.md#a-column-named-row-hash-form-one) fails the run too, with its own message: the hub
keeps that name for its own use on every table.

`rename:` is the fix:

```yaml
--8<-- "docs/connectors/jdbc/30-rename-reserved-column.yaml"
```

```
$ lm connector run demo-price-list
run scheduled: ee29d37e-843e-4cd3-8972-9422ea54b36e
$ lm run list --connector demo-price-list
ID        CONNECTOR        ENDPOINT    STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED
ee29d37e  demo-price-list  price_list  Completed  3   3    0        0             2026-10-19 01:41  2026-10-19 01:41
ded8b2ac  demo-price-list  price_list  Failed     0   0    0        0             2026-10-19 01:41  2026-10-19 01:41
```

```
 price_list_id |   sku    | price
---------------+----------+--------
             1 | PUMP-075 | 349.00
             2 | HOSE-32M |  59.90
             3 | FILT-A1  | 129.50
```

- The rename applies **in the hub table only**. Nothing is renamed on the source.
- `lm validate` refuses a rename *into* one of the seven, and two source columns renamed onto the
  same hub column.

### A JSON column — one key in a column of its own

A JSON column lands as text, the JSON as the source holds it. An Odoo 16+ product name is one:
`{"en_US": "Office chair", "fr_FR": "Chaise de bureau"}`. `promote:` reads one key of it into a
column of its own:

```yaml
--8<-- "docs/connectors/jdbc/70-promote-json-key.yaml"
```

The hub table gets `name_fr` beside `name`:

```
 id |                          name                          |     name_fr
----+--------------------------------------------------------+------------------
  1 | {"en_US": "Office chair", "fr_FR": "Chaise de bureau"} | Chaise de bureau
  2 | {"en_US": "Desk lamp"}                                 | Desk lamp
  3 |                                                        |
```

| Key | Required | What it does |
|---|---|---|
| `name` | yes | The new column. Not the name of a source column |
| `column` | yes | The source column that holds the JSON: `jsonb`, `json`, a CLOB, any text |
| `path` | yes | A JSONPath to one value, e.g. `$.fr_FR` |
| `fallback` | no | A second JSONPath, read when `path` gives nothing |
| `type` | yes | `text`, `bigint`, `integer`, `decimal`, `boolean`, `date` or `timestamptz` |
| `transform` | no | As on a [REST promoted value](rest.md#transform-a-promoted-value) |

- **The first value found wins**: `path`, then `fallback`. Neither found, the cell is empty.
- **The source column stays.** Every other language is still in it.
- **Text that is not JSON, or a value that is an object or a list, gives an empty cell.** The run
  counts it as a cell error, and still writes the row.
- **The language is written in the manifest.** The hub never picks it from the reader's language.
- **A `column` the table does not have fails the run**, and names it. So does a `name` the table
  already has.
- **`promote:` is written per table**, never in `defaults:`. `lm validate` refuses a `rename:` onto
  a promoted column, and a misspelt key in an entry.
- **The other way: a view in the source database** (`COALESCE(name->>'fr_FR', name->>'en_US')`),
  [read like a table](#reading-a-view). It asks the source's DBA to write in that database;
  `promote:` does not.

### One row per key — a changed row replaces its version

The hub table holds one row per `pk_columns` value:

- **A row read again unchanged is left as it is.**
- **A row changed at the source replaces its previous version.**

After the five runs above, `t_invoices` holds five rows for five invoices:

```
 invoice_id | status |       updated_at
------------+--------+------------------------
       1001 | paid   | 2026-09-01 09:15:00+00
       1002 | paid   | 2026-09-08 07:45:00+00
       1003 | paid   | 2026-09-08 09:10:00+00
       1004 | draft  | 2026-09-02 16:20:00+00
       1005 | open   | 2026-09-08 07:30:00+00
```

The hub table is the source's current state; it keeps no history.

!!! note "`OUT` counts rows delivered, not rows written"
    Rows skipped because they did not change are counted in `OUT` too, which is why a re-read
    that changes nothing still reports a non-zero `OUT`.

### Deletes are never propagated

A row deleted at the source stays in the hub table, in both modes. To resync from nothing,
delete the connector, then apply and run it again.

### Emptying one endpoint on its own

A `jdbc-generic` endpoint cannot be purged on its own. `lm endpoint purge` refuses before any
confirmation prompt:

```
$ lm endpoint purge demo-invoices/invoices
Error: API error 400: This endpoint writes to a connector table whose rows are not tracked per endpoint, so it cannot be purged on its own. Deleting the connector removes its data, along with its run history.
```

Delete the connector instead. `--dry-run` states what goes:

```
$ lm connector delete demo-invoices --dry-run
Would delete connector demo-invoices (jdbc-generic) — 5 rows of connector.t_invoices, its run history and RAG chunks (dry run, nothing deleted)
$ lm connector delete demo-invoices --force
deleted: demo-invoices
```

- Without `--force`, `lm` asks you to type `delete` first.
- If an entity (here `invoice`) is built on the table, it blocks the delete, before any question:

    ```
    $ lm connector delete demo-invoices --dry-run
    Error: API error 409: table connector.t_invoices feeds entity invoice — remove the entity first (lm entity delete invoice)
    ```

- The connectors `lm source jdbc add` made share the source's stored credential
  (`<source>--credential`). It goes with the last of them, and that one's statement names it:
  `…, credential demo-src--credential, its run history and RAG chunks`.
- Re-apply the manifest and run it to start clean.

The same holds for `csv-file` and `kafka` endpoints.

### Two connectors reading a table of the same name

Two sites, one ERP: `erp-north` and `erp-south` differ only by `defaults.schema`, and both read
`customers`. `erp-north` ran first and writes `connector.t_customers`; the run of `erp-south` is
refused, naming the holder:

```
$ lm run list --connector erp-south
ID        CONNECTOR  ENDPOINT   STATUS  IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED
501528ee  erp-south  customers  Failed  0   0    0        0             2026-10-19 01:42  2026-10-19 01:42
$ lm run get 501528ee
ID        CONNECTOR  ENDPOINT   STATUS  IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED
501528ee  erp-south  customers  Failed  0   0    0        0             2026-10-19 01:42  2026-10-19 01:42
✖ run failed: connector.t_customers is already written by connector 'erp-north'; a second connector cannot write it — give this one its own hub table: jdbc: source.tables[].target; csv: the table is named after the connector, rename it; kafka: the endpoint's name
```

Name the second one's hub table with `target:`, apply, run:

```yaml
  source:
    tables:
      - name: customers
        target: customers_south
        mode: full
        pk_columns: [customer_id]
```

```
$ lm apply -f erp-south.yaml
Applied connector "erp-south" — 1 endpoint
$ lm connector run erp-south
run scheduled: bf0b74c8-6132-4df7-b789-3ac960d069ee
$ lm run list --connector erp-south
ID        CONNECTOR  ENDPOINT   STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED
bf0b74c8  erp-south  customers  Completed  3   3    0        0             2026-10-19 01:42  2026-10-19 01:42
501528ee  erp-south  customers  Failed     0   0    0        0             2026-10-19 01:42  2026-10-19 01:42
$ lm data tables | grep -E '^(MAPPING|jdbc:)'
MAPPING                               SCHEMA     TABLE                      ROWS
jdbc:customers                        connector  t_customers                2
jdbc:customers_south                  connector  t_customers_south          3
```

- **The endpoint keeps the source table's name** — `customers` in `lm run list` and in
  `lm endpoint reset-cursor erp-south/customers`; only the hub table changes.
- **Another tenant may read a `customers` table too.** Neither sees the other's rows.
- **The rule holds across connector types**: a `csv-file` connector named `customers` writes
  `connector.t_customers` too.

### Indexes on the hub table

Index a column your views, exports or entities filter on. `indexes:` is declared **per table**:

```yaml
indexes:
  - { columns: [customer], unique: false }     # unique defaults to false
```

Each entry is `{ columns: [non-empty strings], unique?: bool }`; a malformed entry fails validation.
The table is shared with the other tenants that ingest under the same name. Each index holds
your tenant only: a plain one starts with `tenant_id`, and a `unique` one covers your rows only
(`WHERE tenant_id = <yours>`). Another tenant's rows never break your `unique`, and yours never
break theirs.

## Resume, restart, reset

- **An interrupted run continues at the next run**, with nothing doubled and nothing skipped.
- **A row inserted while a run reads belongs to the next run.**
- **Give the watermark column a value on every row.**
  - A row where it is empty is read at most once, by the first run. On a large table, maybe never.
  - The other rows keep flowing.
  - A table where it is empty on every row is read again at each run.
  - To be sure of every row, fill the column or read the table in `mode: full`.
- **Changing `mode`, `watermark_column` or `pk_columns` reads the table again once.** `IN` shows
  the full count; the table does not grow (run 4707c1f6 above).

### Restarting a table on purpose

`lm endpoint reset-cursor <connector>/<endpoint>` drops the stored cursor; for jdbc the endpoint is
the table name. It prints nothing; the next run's `IN` is the proof:

```
$ lm endpoint reset-cursor demo-invoices/invoices
$ lm connector run demo-invoices
run scheduled: d85fb5cf-d37d-4dfe-9003-9a0aaef5deef
$ lm run list --connector demo-invoices --limit 2
ID        CONNECTOR      ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
d85fb5cf  demo-invoices  invoices  Completed  5   5    0        0             2026-12-26 11:55  2026-12-26 11:55  2026-12-26 11:55
c80be15e  demo-invoices  invoices  Completed  1   1    0        0             2026-12-26 11:55  2026-12-26 11:55  2026-12-26 11:55
note: result hit the limit of 2 — there may be more
```

## Scheduling

```yaml
spec:
  schedule: "*/30 * * * *"   # cron, UTC
  window: "22:00-06:00"      # optional fence, UTC
```

- **`schedule`** applies to the connector as a whole: all its tables ingest on the same
  trigger.
- **Both clocks are UTC**, not the server's local zone.
- **`window`** fences the schedule: no scheduled run starts outside it. A window may cross
  midnight.
- **A slot outside the window is skipped, not delayed.** The next slot inside the window runs.
- **The end is exclusive.** A nightly `0 6 * * *` needs a window ending later than `06:00`,
  for instance `22:00-07:00`.
- **A manual `lm connector run` ignores the window.**
- **Re-applying without the key lifts it.** An absent `schedule` unschedules; an absent
  `window` removes the fence.

On a production database, a window is usually the DBA's condition for granting the `SELECT`
account — see [Sizing & load tests](../operations/sizing.md).

## Guided flow — `lm source jdbc`

Four commands, no YAML: `test` and `discover` explore, `add` creates the connectors, `list-tables`
lists them. They need the `lm_integrator` and `lm_admin` roles. The password is **never a flag**:

| You are | What happens |
|---|---|
| at a keyboard | `Password for <user>: ` is prompted, and what you type is not shown |
| piping, with `--password-stdin` | the first line of stdin is the password |
| piping, without the flag | same, plus a warning on stderr naming the flag |

Use it to explore a base you do not know, and to stand up a table quickly. Write a manifest
for `rename`, `indexes`, a view, a composite or undiscoverable key, or config kept in version
control.

### `test`

```
$ printf '%s\n' "$DB_PASSWORD" | lm source jdbc test --password-stdin --url jdbc:postgresql://postgres:5432/lumnik --user lumnik_readonly
OK       : true
Dialect  : postgres
Version  : 16.15 (Debian 16.15-1.pgdg12+2)
Latency  : 1 ms
Schemas  : connector, core, demo, ext, identity, information_schema, pg_catalog, platform, public, rag
```

`Schemas` lists every schema of the database, granted or not.

### `discover`

```
$ printf '%s\n' "$DB_PASSWORD" | lm source jdbc discover --password-stdin --url jdbc:postgresql://postgres:5432/lumnik --user lumnik_readonly --schema demo
SCHEMA     NAME                            ROWS  COLS PK                   WATERMARK       UNSUPPORTED
demo       audit_log                          1     3                      -               -
demo       invoices                           4     5 invoice_id           updated_at      -
demo       order_lines                      700     3 order_id,line_no     -               -
demo       price_list                         3     3 id                   id              -
demo       warehouses                         2     4 warehouse_id         updated_at      -
```

| Column / flag | Meaning |
|---|---|
| `--schema` | defaults to `public`; an ERP in its own schema names it here |
| `ROWS` | the planner's estimate, `-1` when the table was never analyzed |
| `PK` | empty: no primary key — that table needs a manifest or a view |
| `WATERMARK` | a **suggestion**. Check that the column moves on every write: a numeric key, as `price_list` suggests `id`, is not one ([above](#which-one-to-declare)) |
| `UNSUPPORTED` | the columns the dialect cannot read, as `COLUMN TYPE` (`-` when none). `add` refuses such a table by name; the interactive picker marks it `[!]`. Always `-` on PostgreSQL |
| `--include-views` | adds the schema's views to the listing, with their columns and `UNSUPPORTED` like a table. `PK` is empty (a view has none; declare `pk_columns` in the manifest), and `ROWS` carries no estimate (`-1` on PostgreSQL). `add` still refuses a view: [read it from a manifest](#reading-a-view) |
| `--skip-pattern` | replaces the dialect's default exclusions (PostgreSQL: `pg_*,information_schema*,t_*`) |
| `-o json` / `-o yaml` | the whole descriptor, `unsupportedColumns` included |

### `add`

```
$ printf '%s\n' "$DB_PASSWORD" | lm source jdbc add --password-stdin demo-src --url jdbc:postgresql://postgres:5432/lumnik --user lumnik_readonly --schema demo --tables warehouses
Created 1 connectors:
  • demo-src--warehouses
$ lm source jdbc list-tables demo-src
TABLE                          CONNECTOR                                STATUS
warehouses                     demo-src--warehouses                     active
$ lm connector run demo-src--warehouses
run scheduled: b2e594a3-bd79-4944-b50b-1642b5edc066
$ lm run list --connector demo-src--warehouses
ID        CONNECTOR             ENDPOINT    STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED
b2e594a3  demo-src--warehouses  warehouses  Completed  2   2    0        0             2026-10-19 01:43  2026-10-19 01:43
```

What it creates, per requested table:

- one connector named `<source-name>--<table>`;
- one encrypted credential per source, `<source-name>--credential` — the password never lands in
  a file;
- `mode: watermark` when a watermark column was found, `mode: full` otherwise. There is no `--mode`.

Flags:

- `--interactive` opens a TUI table picker instead of `--tables`, pre-filled with the discovered
  suggestions.
- `--schedule-cron` sets the schedule, in the 5-field form `schedule:` takes, e.g. `*/30 * * * *`.
  It is checked like the manifest's: anything else is refused with `invalid cron expression: …`
  and nothing is created.

What it refuses, by name and reason, before anything is created:

```
$ printf '%s\n' "$DB_PASSWORD" | lm source jdbc add --password-stdin demo-src ... --tables audit_log
Error: API error 400: table demo.audit_log has no primary key — jdbc-generic pages by primary key; declare pk_columns in a manifest instead
$ printf '%s\n' "$DB_PASSWORD" | lm source jdbc add --password-stdin demo-src ... --tables nope
Error: API error 400: table demo.nope not found among the base tables of that schema — check the schema and the connection user's SELECT grant; a view is declared in a manifest, not through the guided add
```

- a table it cannot find in that schema, and a **view**;
- a table without a primary key;
- a table whose name is not a plain identifier.

A table whose connector already exists is skipped, not re-created:

```
$ printf '%s\n' "$DB_PASSWORD" | lm source jdbc add --password-stdin demo-src ... --tables warehouses
Created 0 connectors:
Skipped 1 (already exist):
  • demo-src--warehouses
```

## Oracle

**lumnik Pro.** Oracle 12c and later, with its own names and types:
[JDBC — Oracle](jdbc/oracle.md).

## Reading a view

A view is how a table reaches the hub when the table itself cannot: no primary key, a
reserved column name, or more rows than the team needs.

```yaml
--8<-- "docs/connectors/jdbc/50-view.yaml"
```

```
$ lm run list --connector demo-open-invoices
ID        CONNECTOR           ENDPOINT         STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED
22356ffd  demo-open-invoices  v_open_invoices  Completed  2   2    0        0             2026-10-19 01:42  2026-10-19 01:42
```

The columns named in `pk_columns` must be unique together and stable — they are what the
reader pages on.

## Validation rules

`lm validate` refuses before `lm apply` does, and both name the path:

```
$ lm validate -f bad-chunk.yaml
✗ bad-chunk.yaml — 1 error(s), 0 warning(s)

  ERROR    spec.source.tables[0].chunk_size
          chunk_size is not a knob — jdbc chunking is fixed at 500 rows per read; remove it
          → The engine reads its chunk size from the connector type, never from the manifest

Fix errors above before running 'lm apply -f bad-chunk.yaml'.
Error: validation failed: 1 error(s)
```

| Rule | Severity | Path |
|---|---|---|
| `connection.url` matches `jdbc:<dialect>:...` | ERROR | `spec.connection.url` |
| Dialect is installed and accepts the URL | ERROR | `spec.connection.dialect` (declared) or `spec.connection.url` (inferred) |
| A declared `dialect` matches the URL scheme | ERROR | `spec.connection.dialect` |
| `connection.user` and `connection.password_env` present | ERROR | `spec.connection.*` |
| A plain-text `connection.password` | WARNING | `spec.connection.password` |
| A declared `connection.zone` is a time zone | ERROR | `spec.connection.zone` |
| `source.tables[]` non-empty | ERROR | `spec.source.tables` |
| `mode` present and in {watermark, full} | ERROR | `spec.source.tables[i].mode` |
| `schema` present, on the table or in `defaults` | ERROR | `spec.source.tables[i].schema` |
| `mode: watermark` declares `watermark_column` | ERROR | `spec.source.tables[i].watermark_column` |
| `lookback` is a number of `s`, `m` or `h` | ERROR | `spec.source.tables[i].lookback` |
| `pk_columns` is a non-empty list | ERROR | `spec.source.tables[i].pk_columns` |
| `chunk_size` is refused — chunking is fixed at 500 | ERROR | `spec.source.tables[i].chunk_size` |
| No unknown per-table key | WARNING | `spec.source.tables[i].<key>` |
| `indexes` entries are `{ columns: [...], unique?: bool }` | ERROR | `spec.source.tables[i].indexes[j]` |
| No duplicate table names | ERROR | `spec.source.tables[i].name` |
| `target` is a plain identifier | ERROR | `spec.source.tables[i].target` |
| No two tables of the connector land in one hub table | ERROR | `spec.source.tables[i].name` |
| `rename` targets are plain identifiers | ERROR | `spec.source.tables[i].rename` |
| `rename` targets none of the seven reserved names | ERROR | `spec.source.tables[i].rename` |
| No two `rename` sources hit the same target | ERROR | `spec.source.tables[i].rename` |
| `schedule` is a valid cron | ERROR | `spec.schedule` |
| `window` is `HH:MM-HH:MM` and not empty | ERROR | `spec.window` |
| No unknown key at the root of `spec` | WARNING | `spec.<key>` |
| `metadata.scopes` declared | WARNING | `metadata.scopes` |

## Troubleshooting

| Symptom | Cause | Gesture |
|---|---|---|
| `password_env '...' is not in lm secret` | the tenant's `lm secret` does not hold that name | `lm secret set <NAME>`, or attach a credential through the guided flow |
| `lm validate`: `required field missing` at `spec.source.tables[i].schema` | no `schema` on the table nor in `defaults` | add `schema:` — see [Per-table keys](#per-table-keys) |
| `source column 'id' collides with a hub system column` | the source has a column named like one of the seven | add `rename: { id: source_id }` on that table |
| `source column '_row_hash_form_one' is a name the hub keeps for a full refresh's own use` | the source has a column of that name | add a `rename:` for it on that table |
| run `Failed`: `connector.t_… is already written by connector '…'` | another connector of the tenant already writes that hub table | add `target: <name>` on that table — see [Two connectors reading a table of the same name](#two-connectors-reading-a-table-of-the-same-name) |
| the run reads 0 rows and nothing is wrong | the cursor is already past everything | expected — change a row at the source, or `lm endpoint reset-cursor` |
| updated rows never arrive | `mode: full`, or a watermark column the application does not move | switch to `watermark` on a column that moves |
| the hub log says the cursor was persisted by another configuration | `mode`, `watermark_column` or `pk_columns` changed | expected once; the table restarts and unchanged rows are skipped |
| a deleted source row is still in the hub table | deletes are never propagated | delete the connector, then re-apply and run |
| run `Failed`: `could not reach public.workorder (SQLSTATE 08001): host not resolved` | the hub cannot reach the source: an unknown host (`host not resolved`), nothing answering on the port (`connection failed`), or a network cut. The run stops there; the rows already written stay | check the source from where the hub runs. For a source retired on purpose, `lm connector pause NAME`: what it wrote stays readable |
| a table is in `discover` but `add` refuses it | no primary key, or it is a view | declare `pk_columns` in a manifest |
| `discover` lists nothing in a schema `test` shows | the wrong `--schema` (default `public`), or no `SELECT` grant on its tables | pass `--schema <name>`; grant `USAGE` on the schema and `SELECT` on its tables |
| run `Failed`: `pk_columns (…) does not identify one row of …` | the declared `pk_columns` is not unique | declare the whole primary key — see [Per-table keys](#per-table-keys) |

## See also

- [Connectors overview](index.md)
- [CSV & files](csv.md) — the same hub table, fed by files
- [Scopes](../rag/scopes.md)
- [Diagnosing a failed run](../recipes/diagnose-a-run.md)
