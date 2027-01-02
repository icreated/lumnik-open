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

- **At most 5 connections per source.** A cancelled run gives its connection back at once.
- **A cancelled query stops on most servers.** See [When you cancel a run](#when-you-cancel-a-run).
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
run scheduled: c2634c28-36d9-4f0f-9483-6fdbd8ae2eea
```

"Scheduled" is not "done" — the run ledger is where the result lands:

```
$ lm run list --connector demo-invoices
ID        CONNECTOR      ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
c2634c28  demo-invoices  invoices  Completed  4   4    0        0             2026-12-28 16:15  2026-12-28 16:15  2026-12-28 16:15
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
8b4efb86  demo-invoices  invoices  Completed  1   1    0        0             2026-12-28 16:15  2026-12-28 16:15  2026-12-28 16:15
79ac1ec6  demo-invoices  invoices  Completed  3   3    0        0             2026-12-28 16:15  2026-12-28 16:15  2026-12-28 16:15
e9f1ce5b  demo-invoices  invoices  Completed  5   5    0        0             2026-12-28 16:15  2026-12-28 16:15  2026-12-28 16:15
030bb09f  demo-invoices  invoices  Completed  1   1    0        0             2026-12-28 16:15  2026-12-28 16:15  2026-12-28 16:15
c2634c28  demo-invoices  invoices  Completed  4   4    0        0             2026-12-28 16:15  2026-12-28 16:15  2026-12-28 16:15
```

| run | mode | source change before it | `IN` | why |
|---|---|---|---|---|
| c2634c28 | full | — | 4 | first read, no cursor |
| 030bb09f | full | 1 insert, 1 update | **1** | only the new invoice. `mode: full` goes on after the highest key it read: it does not see an update |
| e9f1ce5b | watermark | the manifest changed mode | 5 | the table restarts — see [What restarts a table](#resume-restart-reset) |
| 79ac1ec6 | watermark | 1 update | **3** | the changed row, and the two rows of that morning, read again |
| 8b4efb86 | watermark | — | 1 | the last row, read again. Later on, 0: [a change that arrives late](#a-change-that-arrives-late) |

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
run scheduled: 171906d0-1d30-44f1-809c-a276249add65
$ lm run get 171906d0
ID        CONNECTOR      ENDPOINT  STATUS  IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
171906d0  demo-invoices  invoices  Failed  0   0    0        0             2026-12-28 16:15  2026-12-28 16:15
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
1d4b3968  demo-erp   warehouses  Completed  1   1    0        0             2026-12-28 16:15  2026-12-28 16:15  2026-12-28 16:15
abb36e24  demo-erp   price_list  Completed  0   0    0        0             2026-12-28 16:15  2026-12-28 16:15  2026-12-28 16:15
b5174da8  demo-erp   warehouses  Completed  2   2    0        0             2026-12-28 16:15  2026-12-28 16:15  2026-12-28 16:15
f4c4e584  demo-erp   price_list  Completed  3   3    0        0             2026-12-28 16:15  2026-12-28 16:15  2026-12-28 16:15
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
    ID        CONNECTOR   ENDPOINT     STATUS     IN   OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
    b66d042e  demo-lines  order_lines  Completed  0    0    0        0             2026-12-28 16:15  2026-12-28 16:15  2026-12-28 16:15
    2bf766ee  demo-lines  order_lines  Completed  700  700  0        0             2026-12-28 16:15  2026-12-28 16:15  2026-12-28 16:15
    note: result hit the limit of 2 — there may be more
    ```

    - **The order of the entries is the paging order.** Reversing it restarts the table (see
      [What restarts a table](#resume-restart-reset)).
    - **The key must be unique together.** `lm source jdbc add` writes the discovered primary
      key; a hand-written manifest may not. A run that meets two rows under one key fails, and
      that read writes nothing. `demo.order_lines` declared on `order_id` alone:

    ```
    $ lm run get 55214648
    ID        CONNECTOR   ENDPOINT     STATUS  IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
    55214648  demo-lines  order_lines  Failed  0   0    0        0             2026-12-28 16:15  2026-12-28 16:15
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
| `money` | `NUMERIC`: `$1,234.50` is `1234.5`. A currency without two decimals, a yen or a dinar, is `TEXT` |
| everything else (`citext`, an `enum`, an array…) | `TEXT`, as PostgreSQL writes it |

- **A `date` that becomes a `timestamp` at the source stops the run.** See
  [A date that gains a time](#a-date-that-gains-a-time).
- **A key or a watermark is a number, a text, a date, a time, a boolean or a `uuid`.** For another type, read a view: see
  [A key of another type](#a-key-of-another-type).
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
    run scheduled: 1aebea7c-7415-495b-b8b8-08fbbb64448c
    $ lm run list --connector erp --limit 1
    ID        CONNECTOR  ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
    1aebea7c  erp        orders    Completed  2   2    0        0             2026-12-28 16:15  2026-12-28 16:15  2026-12-28 16:15
    note: result hit the limit of 1 — there may be more
    ```

    Each row it reads again is rewritten in place, at the right instant. Without
    `reset-cursor`, the run reads only what is new and the old rows keep their time. An unknown
    zone is refused before anything is written:

    ```
    $ lm apply -f erp.yaml
    ✗ erp.yaml — 1 error(s), 0 warning(s)

      ERROR    spec.connection.zone
              'zone' is not a time zone: "Europe/Pariss" (for example Europe/Paris or UTC)

    Fix errors above before running 'lm apply -f erp.yaml'.
    Error: validation failed: 1 error(s)
    ```

- **A table the hub already created keeps the types it was created with.** To retype it, delete
  the connector (which drops its tables) and re-ingest, or `ALTER` the columns yourself.
    - A source column turns from number to text: the run fails, and says what to do.
    - Another connector writes the same table: deleting yours leaves the table, with its types. Give yours a table of its
      own, with `target:`.

### Seven reserved column names

`id`, `_row_hash`, `_ingested_at`, `_source`, `_run_id`, `_mapping_version`, `tenant_id` —
the hub adds these to every table it creates. A source column of one of those names fails the run:

```
$ lm run get b6ab5d53
ID        CONNECTOR        ENDPOINT    STATUS  IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
b6ab5d53  demo-price-list  price_list  Failed  0   0    0        0             2026-12-28 16:15  2026-12-28 16:15
✖ run failed: source column 'id' collides with a hub system column (_ingested_at, _mapping_version, _row_hash, _run_id, _source, id, tenant_id); it must reach the hub under another name — jdbc: source.tables[].rename; csv: a map-columns row hook under spec.mapping; kafka: no rename exists, the field must be renamed in the topic payload
```

`rename:` is the fix. If you ran `demo-erp` above, delete it first with `lm connector delete demo-erp`: it already writes the
`price_list` table.

```yaml
--8<-- "docs/connectors/jdbc/30-rename-reserved-column.yaml"
```

```
$ lm connector run demo-price-list
run scheduled: dd23332e-de0b-458b-bd48-33b501febab1
$ lm run list --connector demo-price-list
ID        CONNECTOR        ENDPOINT    STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
dd23332e  demo-price-list  price_list  Completed  3   3    0        0             2026-12-28 16:15  2026-12-28 16:15  2026-12-28 16:15
b6ab5d53  demo-price-list  price_list  Failed     0   0    0        0             2026-12-28 16:15  2026-12-28 16:15
```

```
 price_list_id |   sku    | price
---------------+----------+--------
             1 | PUMP-075 | 349.00
             2 | HOSE-32M |  59.90
             3 | FILT-A1  | 129.50
```

- The rename applies **in the hub table only**. Nothing is renamed on the source.
- **Choose the name before the first run.** Later, the rows already in the table stay empty under the new name, and every
  run fails if the column is a key. `lm apply` warns you. Delete the connector (its rows go with it), apply it again, run it.
- `lm validate` refuses a rename *into* one of the seven, and two source columns renamed onto the
  same hub column.
- `_file`, `_file_at`, `_file_run` and `_file_before` are refused too. Rename them the same way.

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
ID        CONNECTOR  ENDPOINT   STATUS  IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
7e605df6  erp-south  customers  Failed  0   0    0        0             2026-12-28 16:15  2026-12-28 16:15
$ lm run get 7e605df6
ID        CONNECTOR  ENDPOINT   STATUS  IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
7e605df6  erp-south  customers  Failed  0   0    0        0             2026-12-28 16:15  2026-12-28 16:15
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
run scheduled: 50ec2c89-9b5e-40ea-9945-39ccb95504dc
$ lm run list --connector erp-south
ID        CONNECTOR  ENDPOINT   STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
50ec2c89  erp-south  customers  Completed  3   3    0        0             2026-12-28 16:15  2026-12-28 16:15  2026-12-28 16:15
7e605df6  erp-south  customers  Failed     0   0    0        0             2026-12-28 16:15  2026-12-28 16:15
$ lm data tables | grep -E '^(MAPPING|jdbc:customers)'
MAPPING               SCHEMA     TABLE              ROWS
jdbc:customers        connector  t_customers        2
jdbc:customers_south  connector  t_customers_south  3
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
  the full count; the table does not grow (run e9f1ce5b above).
- **Changing the `url`, the `schema` or the `target` reads the table from the start too.** See
  [Point a connector at another database](#point-a-connector-at-another-database).

### Point a connector at another database

Change the `url` and apply. `lm apply` tells you what the next run does:

```
$ lm apply -f acme-invoices.yaml
Applied connector "acme-invoices" — 1 endpoint
! acme-invoices.yaml — 0 error(s), 1 warning(s)

  WARN     spec
          endpoint invoice: url changed since the last run — the next run reads the source from its start, and the rows already in the hub table stay
          → To start from an empty table instead: lm connector delete acme-invoices, then apply again
```

- **Another database:** delete the connector first, as the message says. Otherwise the table holds the rows of both.
- **The same database under a new host name:** just apply. Everything is read once more, and nothing is doubled.
- **Another `schema` or `target`:** the same warning. With a new `target`, the old rows stay in the old hub table.
- **Apply between two runs.** A new `url` ends the run in progress, `Failed`. A new `schema` or `target` waits for the next run.

### Restarting a table on purpose

`lm endpoint reset-cursor <connector>/<endpoint>` drops the stored cursor; for jdbc the endpoint is
the table name. It prints nothing; the next run's `IN` is the proof: 1 before, 5 after. If you deleted `demo-invoices`
above, apply `20-watermark.yaml` again and run it twice first.

```
$ lm endpoint reset-cursor demo-invoices/invoices
$ lm connector run demo-invoices
run scheduled: f399cfa6-7454-49c0-97d5-b665043fbab4
$ lm run list --connector demo-invoices --limit 2
ID        CONNECTOR      ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
f399cfa6  demo-invoices  invoices  Completed  5   5    0        0             2026-12-28 16:15  2026-12-28 16:15  2026-12-28 16:15
19a04423  demo-invoices  invoices  Completed  1   1    0        0             2026-12-28 16:15  2026-12-28 16:15  2026-12-28 16:15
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
Version  : 18.6 (Debian 18.6-1.pgdg12+2)
Latency  : 18 ms
Schemas  : connector, connector_refresh, core, demo, ext, identity, information_schema, pg_catalog, platform, public, rag
```

`Schemas` lists every schema of the database, granted or not.

When there is no connection, the end of the message says what to correct:

```
$ printf '%s\n' "$DB_PASSWORD" | lm source jdbc test --password-stdin --url jdbc:postgresql://erp-db:5432/erp --user billing_reader
Error: API error 502: JDBC test failed (SQLSTATE 28P01): the source refused the user or the password
$ printf '%s\n' "$DB_PASSWORD" | lm source jdbc test --password-stdin --url jdbc:postgresql://erp-db:5432/erp2 --user postgres
Error: API error 502: JDBC test failed (SQLSTATE 3D000): the source has no database of that name
$ printf '%s\n' "$DB_PASSWORD" | lm source jdbc test --password-stdin --url jdbc:postgresql://erp-dbb:5432/erp --user postgres
Error: API error 502: JDBC test failed (SQLSTATE 08001): host not resolved
$ printf '%s\n' "$DB_PASSWORD" | lm source jdbc test --password-stdin --url jdbc:postgresql://erp-db:5439/erp --user postgres
Error: API error 502: JDBC test failed (SQLSTATE 08001): connection failed
```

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

One connector writes a table. If you ran `demo-erp` above, delete it first with `lm connector delete demo-erp`: it holds the
`warehouses` table.

```
$ printf '%s\n' "$DB_PASSWORD" | lm source jdbc add --password-stdin demo-src --url jdbc:postgresql://postgres:5432/lumnik --user lumnik_readonly --schema demo --tables warehouses
Created 1 connectors:
  • demo-src--warehouses
$ lm source jdbc list-tables demo-src
TABLE                          CONNECTOR                                STATUS
warehouses                     demo-src--warehouses                     active
$ lm connector run demo-src--warehouses
run scheduled: da779adc-2822-4573-9be6-a1a2242d818c
$ lm run list --connector demo-src--warehouses
ID        CONNECTOR             ENDPOINT    STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
da779adc  demo-src--warehouses  warehouses  Completed  2   2    0        0             2026-12-28 16:15  2026-12-28 16:15  2026-12-28 16:15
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
- a table whose name is not a plain identifier, or is longer than 61 characters.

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
ID        CONNECTOR           ENDPOINT         STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
42ebc5e8  demo-open-invoices  v_open_invoices  Completed  2   2    0        0             2026-12-28 16:15  2026-12-28 16:15  2026-12-28 16:15
```

The columns named in `pk_columns` must be unique together and stable — they are what the
reader pages on. They must hold a value in every row, too. A `LEFT JOIN` may leave one empty: the run
then fails and names the column. Leave such rows out of the view (`WHERE customer_id IS NOT NULL`).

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
| The hub table's name is at most 61 characters after `t_`: a longer `name` needs a `target` | ERROR | `spec.source.tables[i].name` or `.target` |
| No two tables of the connector land in one hub table | ERROR | `spec.source.tables[i].name` |
| `rename` targets are plain identifiers | ERROR | `spec.source.tables[i].rename` |
| `rename` targets none of the seven reserved names | ERROR | `spec.source.tables[i].rename` |
| No two `rename` sources hit the same target | ERROR | `spec.source.tables[i].rename` |
| `schedule` is a valid cron | ERROR | `spec.schedule` |
| `window` is `HH:MM-HH:MM` and not empty | ERROR | `spec.window` |
| No unknown key at the root of `spec` | WARNING | `spec.<key>` |
| `metadata.scopes` declared | WARNING | `metadata.scopes` |

## When you cancel a run

`lm run cancel` ends the run, and the query on the database with it. Here the DBA looks before, then two seconds after:

```
$ psql -c "select pid, state, left(query,60) q from pg_stat_activity where query like '%total_by_day%' and pid<>pg_backend_pid()"
 pid | state  |                              q                               
-----+--------+--------------------------------------------------------------
 100 | active | SELECT "k" FROM "public"."total_by_day" ORDER BY "k" DESC LI
(1 row)

$ lm run cancel 34870658
• cancellation requested — the run ends at once, or after the batch it is writing; re-read with: lm run get 34870658-42bf-42fb-bccf-19aaa9b360f9
$ psql -c "select pid, state, left(query,60) q from pg_stat_activity where query like '%total_by_day%' and pid<>pg_backend_pid()"
 pid | state | q 
-----+-------+---
(0 rows)
```

| Your source | The cancelled query |
|---|---|
| Oracle | stops at once |
| PostgreSQL 14 and later, on Linux | stops within a second or two |
| PostgreSQL 15 and later, on macOS, illumos or a BSD | stops once the DBA has run the command below |
| any other PostgreSQL, or one that refuses the setting | runs to its end |

```sql
ALTER ROLE cmms_reader SET client_connection_check_interval = '1s';
```

`cmms_reader` is the hub's user on the source. If your DBA already set `client_connection_check_interval`, the hub keeps
that value: `30s` stops the query within 30 seconds, `0` lets it run to its end.

## When a column changes, or is no key

### A date that gains a time

`signed_on` was a `date`. The source made it a `timestamp`, and the next run stops before it writes:

```
$ lm run get e59ad84c
ID        CONNECTOR       ENDPOINT  STATUS  IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
e59ad84c  acme-contracts  contract  Failed  0   0    0        0             2027-01-01 11:13  2027-01-01 11:13  
✖ run failed: column signed_on of connector.t_contract is a date since its first rows, and the source now gives it with a time, which would be lost: to retype it, delete the entities over this table, then `lm connector delete <connector> --force` (its rows go with it), apply the connector again and run it
```

The end of the message gives the steps, in order.

### A key of another type

The key of `order_state` is an `enum`. The run is refused:

```
$ lm run get bc92eb65
ID        CONNECTOR    ENDPOINT     STATUS  IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
bc92eb65  acme-states  order_state  Failed  0   0    0        0             2027-01-01 11:13  2027-01-01 11:13  
✖ run failed: column state of public.order_state cannot be the key or the watermark: the hub cannot go on from a value of its type, state — read the table through a view that gives the column as text, or declare other columns
```

Create the view at the source, and name it in the manifest in place of the table:

```sql
CREATE VIEW v_order_state AS SELECT state::text AS state, n FROM order_state;
```

```
$ lm run get 108da2be
ID        CONNECTOR    ENDPOINT       STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
108da2be  acme-states  v_order_state  Completed  1   1    0        0             2027-01-01 11:13  2027-01-01 11:13  2027-01-01 11:13
```

`bytea`, `citext`, `inet` and `money` are refused the same way.

## Troubleshooting

| Symptom | Cause | Gesture |
|---|---|---|
| `password_env '...' is not in lm secret` | the tenant's `lm secret` does not hold that name | `lm secret set <NAME>`, or attach a credential through the guided flow |
| `lm validate`: `required field missing` at `spec.source.tables[i].schema` | no `schema` on the table nor in `defaults` | add `schema:` — see [Per-table keys](#per-table-keys) |
| `source column 'id' collides with a hub system column` | the source has a column named like one of the seven | add `rename: { id: source_id }` on that table |
| run `Failed`: `connector.t_… is already written by connector '…'` | another connector of the tenant already writes that hub table | add `target: <name>` on that table — see [Two connectors reading a table of the same name](#two-connectors-reading-a-table-of-the-same-name) |
| the run reads 0 rows and nothing is wrong | the cursor is already past everything | expected — change a row at the source, or `lm endpoint reset-cursor` |
| updated rows never arrive | `mode: full`, or a watermark column the application does not move | switch to `watermark` on a column that moves |
| the hub log says the cursor was persisted by another configuration | `mode`, `watermark_column` or `pk_columns` changed | expected once; the table restarts and unchanged rows are skipped |
| a deleted source row is still in the hub table | deletes are never propagated | delete the connector, then re-apply and run |
| run `Failed`: `could not reach public.workorder (SQLSTATE 08001): host not resolved` | the hub cannot reach the source: an unknown host (`host not resolved`), nothing answering on the port (`connection failed`), or a network cut. The run stops there; the rows already written stay | check the source from where the hub runs. For a source retired on purpose, `lm connector pause NAME`: what it wrote stays readable |
| run `Failed`: `could not open public.workorder (SQLSTATE 28P01): the source refused the user or the password` | the name or the password is wrong | correct `connection.user`, or the secret `password_env` names: `lm secret set <NAME>` |
| run `Failed`: `could not open … (SQLSTATE …): the source refused the login` | the user may not connect, or not from the hub's address | ask the DBA to let this user in from the hub |
| run `Failed`: `could not open … (SQLSTATE 3D000): the source has no database of that name` | the end of the `url` names a database the server does not have | correct `connection.url` |
| a table is in `discover` but `add` refuses it | no primary key, or it is a view | declare `pk_columns` in a manifest |
| `discover` lists nothing in a schema `test` shows | the wrong `--schema` (default `public`), or no `SELECT` grant on its tables | pass `--schema <name>`; grant `USAGE` on the schema and `SELECT` on its tables |
| run `Failed`: `pk_columns (…) does not identify one row of …` | the declared `pk_columns` is not unique | declare the whole primary key — see [Per-table keys](#per-table-keys) |
| run `Failed`: `pk_columns (…) is NULL in at least one row of …` | a row has no value in its key, often from a `LEFT JOIN` in a view | leave such rows out of the view, or declare columns that always hold a value. The next run reads the table again from the start if it has to |
| run `Failed`: `watermark_column … is infinity in at least one row of …` | the column is a « valid until », not the time of the last change | declare a column that says when the row changed, or use `mode: full` |

## See also

- [Connectors overview](index.md)
- [CSV & files](csv.md) — the same hub table, fed by files
- [Scopes](../rag/scopes.md)
- [Diagnosing a failed run](../recipes/diagnose-a-run.md)
