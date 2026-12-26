# kind: Entity — fuse

> Fuse N legacy tables into **one canonical, queryable thing**. Each source keeps landing in
> its own table; the manifest says how their columns map onto one shape and which column
> identifies the same real-world row across systems. The hub compiles that into a SQL view —
> and every disagreement between sources is kept in a `_conflicts` ledger on the row, never
> silently resolved.

| | |
|---|---|
| **Kind** | `Entity` |
| **Compiles to** | `connector.v_<name>` — a view; each tenant sees only its own rows |
| **Sources** | any connector's table: CSV, JDBC, REST or Kafka |
| **Lookups** | optional `joins[]` — a table that [enriches](entities-joins.md) the fused rows without adding one |
| **Apply** | `lm entity apply` — `lm_admin`; a manifest that cannot compile is not saved |
| **Read** | [`lm entity get NAME`](#read-api) — `lm_user`, scope-bound; also `lm view`, and `lm ask` (Pro) |
| **Edition** | Open; asking it in plain language is Pro |

The ERP has a customer table, the CRM has another. An entity declares which one wins, exposes one
row per customer, and records per row and per column where the systems disagree.

That ledger is what a [`kind: View`](apps/views.md) shows under *Ambiguïtés et divergences*, and
what `lm conflicts list` lists across every entity you can read.

## Features

- **[Join without collapsing.](entities-joins.md)** A lookup table enriches each fused row — one row per
  product with its category — and an ambiguous lookup key is *shown*, never guessed.
- **[Priority is the source order, per column.](#fusion-semantics)** The first source that has a
  value wins that column; a source that has none lets the next one fill the gap, which is never
  a conflict.
- **[Nothing is dropped.](#the-_conflicts-ledger)** Two distinct non-null values for one column land
  in the row's `_conflicts` ledger with the source that said each.
- **[Grounding for the surfaces above.](#the-columns-grounding-block)** Labels a view renders,
  descriptions the chat reads, and a `values` domain the filters enforce — refusing what is
  outside it rather than returning an empty table.
- **[Askable immediately](#askable-immediately) (Pro).** The fused entity can be asked about as
  soon as it is applied.
- **[Time in a condition, per row.](#time-in-a-condition-spans)** Each lot of a cold store reads the
  minutes its room spent above its product's maximum while it was inside — a lot already gone
  included, a lot put in afterwards not.
- **[Refused before compiled.](#refusals)** A manifest that cannot compile is not saved. Every
  refusal names what to change.
- **[The delete interlock.](#remove)** A connector whose table feeds an entity cannot be deleted
  until the entity is — a `409` that names both.

## Quickstart

!!! note "Every screen on this page reads the demo desk that ships with the repo"
    Two customer exports that disagree and an order book, under `docs/apps/demo/`. Three
    commands land them: [The demo desk](apps/demo-desk.md#landing-the-sources).

The two exports, on two customers:

```
acme-erp.csv   code,name,city,segment,credit_limit
               P-1000,Hydraulique Lyon 1000,Lyon,GOLD,500
               P-1008,Filtration Lyon 1008,Lyon,GOLD,1596
acme-crm.csv   customer,company,town,email
               P-1000,HYDRAULIQUE LYON,Lyon,contact@hydraulique-lyon.example
               P-1008,Filtration Lyon 1008,Villeurbanne,contact@filtration-lyon.example
```

```yaml
--8<-- "docs/apps/demo/entities/10-customer.yaml"
```

```
$ lm entity apply -f docs/apps/demo/entities/10-customer.yaml
Applied entity "AcmeCustomer" → connector."v_acmecustomer"
```

There is no `lm entity validate`: apply refuses a manifest that would not compile, before
anything is written. Read the result with `lm entity get`. The name works in any case;
`--filter` is an exact match on a column:

```
$ lm entity get acmecustomer --filter city=Lyon -o json
[
  {
    "code": "P-1000",
    "name": "Hydraulique Lyon 1000",
    "city": "Lyon",
    "segment": "GOLD",
    "credit_limit": "500",
    "email": "contact@hydraulique-lyon.example",
    "_conflicts": "{\"name\": [{\"src\": \"t_acme_desk_erp\", \"value\": \"Hydraulique Lyon 1000\"}, {\"src\": \"t_acme_desk_crm\", \"value\": \"HYDRAULIQUE LYON\"}]}"
  },
  {
    "code": "P-1008",
    "name": "Filtration Lyon 1008",
    "city": "Lyon",
    "segment": "GOLD",
    "credit_limit": "1596",
    "email": "contact@filtration-lyon.example",
    "_conflicts": "{\"city\": [{\"src\": \"t_acme_desk_erp\", \"value\": \"Lyon\"}, {\"src\": \"t_acme_desk_crm\", \"value\": \"Villeurbanne\"}]}"
  }
]
```

Two customers in Lyon, and on each the CRM disagrees with the ERP. The ERP is first in
`sources[]`, so its value is in the column; the CRM's is in the ledger.

Fourteen rows in all: twelve from the ERP, two the CRM alone knows. The CRM's row with no customer
code is absent: a `NULL` match key matches nothing.

Where the systems disagree, across every entity at once:

```
$ lm conflicts list
ENTITY        KEY     COLUMNS  SOURCES
AcmeCustomer  P-1000  name     t_acme_desk_erp,t_acme_desk_crm
AcmeCustomer  P-1002  city     t_acme_desk_erp,t_acme_desk_crm
AcmeCustomer  P-1008  city     t_acme_desk_erp,t_acme_desk_crm
```

Three rows in dispute, exactly the three the hand count predicted. P-1005 is not one of them:
the ERP had no city for it, the CRM did, and the fused row simply carries Aarhus.

## The manifest

| Field | Required | Meaning |
|---|---|---|
| `kind` | yes | must be `Entity` |
| `name` | yes | a simple identifier (letters, digits, `_`), at most 61 characters. It names the view `connector.v_<name>` (lower-cased) and the entity in the chat |
| `label` | no | the entity's human name — a `kind: View` that declares no `title:` is headed with it, and the schema card shows it beside the view name. Without one, both fall back to `name` |
| `description` | no | free text for humans |
| `match` | yes (≥ 1), unless `resolution` | the canonical column(s) that identify the same real-world row across sources; several make a composite key. **Every source must map every match column, in the same case** |
| `resolution` | no | instead of `match`, when the systems share no key — see [kind: Entity — resolve](entities-resolution.md) |
| `sources[]` | yes (≥ 1) | ordered — **the order is the merge priority**; the first source wins a disagreement, unless the column names its own (`columns.<col>.prefer`) |
| `sources[].table` | yes | the source's dynamic table in the `connector` schema, without the schema prefix (`t_acme_desk_erp`) |
| `sources[].map` | yes (≥ 1) | `source column: canonical column`, per source |
| `sources[].latest_by` | no | a source column it maps, a date, a timestamp or a number: per match key, only the row of its greatest value takes part — the latest reading of a stream. See [A stream of readings](#a-stream-of-readings-latest_by) |
| `sources[].previous` | no | with `latest_by`, a duration (`10m`, `2h`, `1d`) or a number column of the row in braces (`"{window_minutes}m"`): beside the latest row, the source keeps the one taken that long before it or earlier, each column it maps as `<column>_before`. See [The reading before](#the-reading-before-previous) |
| `joins[]` | no | relational lookups that **enrich** the fused rows — see [Fuse or join](#fuse-or-join). Never fused, never add a row |
| `joins[].table` | yes | the lookup's dynamic table in the `connector` schema; it must not also be a source |
| `joins[].from` | yes | a **canonical** column of the fused entity (it may be a `match` column) — the value looked up |
| `joins[].to` | yes | a **physical** column of the lookup table — the key it is matched on (it need not appear in `map`) |
| `joins[].map` | yes (≥ 1) | `lookup column: canonical column`; the new canonical names must not collide with any source column, any other join, or a reserved name, and none may be a `match` column |
| `zone` | no | the business's time zone, a region such as `Europe/Paris`: a date meets a time on the day it has there. Without it the day is the UTC one — see [The business's day](entities-types.md#the-businesss-day) |
| `scopes` | no | the business scopes whose chat and views may read this entity. With none, the chat cannot ask it and a [scope-bound](rag/scopes.md#binding-users-to-scopes-opt-in) user cannot read it |
| `columns` | no | per-canonical-column [grounding](#the-columns-grounding-block) |
| `points[]` | no | the GPS points of the entity, at most 8 — see [Ask by distance](#ask-by-distance-points) |
| `points[].name` | yes | a simple identifier, unique in the entity |
| `points[].lat`, `points[].lon` | yes | two different canonical columns, latitude first. Both must be numbers |
| `durations` | no | delays in days between two dates of the row, at most 16 — see [A delay in days](#a-delay-in-days-durations) |
| `durations.<name>.from`, `durations.<name>.to` | yes | two different date or timestamp columns the row holds |
| `spans` | no | how long a stream of readings in another table spent in a condition while the row's interval ran, at most 8 — see [Time in a condition](#time-in-a-condition-spans) |
| `spans.<name>.readings`, `.on`, `.at`, `.at_most`, `.from`, `.when` | yes | the readings' table; `{ <column of the row>: <column of the readings> }`; the readings' time column; how long a reading holds at most (`15m`, `2h`, `1d`); the row's start; one condition on a reading |
| `spans.<name>.to` | no | the row's end; without it, the interval runs to the latest reading |

- **Column order:** every `sources[].map` value in source order, then every table `joins[].map`
  value in declared order, then the `<column>_before` columns of `previous`, then the values
  joined from metrics, then the `formulas`, then the `durations`, then the four columns of each
  span, each in declared order, then `_conflicts`.
- **Reserved names:** `_conflicts`, `_src`, `_ord`, `_entity_id`, `_resolution`, `_source_id`,
  `_handle`, `_canonical_key`.
- **Case:** `email` in one source and `Email` in another is refused, not split into two columns.
- **Every value reads as a string:** `credit_limit` reads `"500"`, not `500`.
- **A typed column keeps its type** when every source holds it with that type: a date or a timestamp
  stays one, a number stays a number and orders as one. See
  [Dates and numbers across sources](entities-types.md). Any other column is text: cast where you
  consume it.

The key set is closed: an unknown key such as `scope:` for `scopes:` is refused, not dropped:

```
$ lm entity apply -f docs/apps/demo/entities/63-refused-unknown-key.yaml
Error: API error 400: unknown key(s) in the manifest: scope — kind:Entity honors root {apiVersion, columns, description, durations, formulas, joins, kind, label, match, name, points, resolution, scopes, sources, spans, zone}, sources[] {latest_by, map, previous, table}, joins[] {from, map, metric, on, table, to}, points[] {lat, lon, name}, formulas.<name> {formula, unit}, durations.<name> {from, open, to}, spans.<name> {at, at_most, from, on, readings, to, when}, resolution {cascade, identity}, resolution.cascade[] {exact, id, propose}, resolution.cascade[].exact {fields, normalize}, resolution.cascade[].propose {acceptAbove, provider, reviewAbove}
```

## Fusion semantics

```mermaid
flowchart LR
  s1[("t_acme_desk_erp<br/>P-1000 · name: Hydraulique Lyon 1000")] --> f
  s2[("t_acme_desk_crm<br/>P-1000 · company: HYDRAULIQUE LYON")] --> f
  f["fusion — union of all sources,<br/>grouped by the match column"] --> c[("v_acmecustomer<br/>P-1000 · name: Hydraulique Lyon 1000<br/>first non-null, source order")]
  f -.-> k["_conflicts<br/>name: Hydraulique Lyon 1000 ↔ HYDRAULIQUE LYON<br/>nothing silently dropped"]
```

The compiled view unions every source and groups by the `match` column(s):

- A source row whose match column is `NULL` is **excluded**: it cannot be matched to anything.
- Every other column takes the **first non-null value, in source order**.
- The choice is made **per column**: a source that wins `name` has no claim on `city`.
- **A `NULL` is not an opinion.** A source with no value lets the next one fill the gap. That is
  never a conflict: only two or more *distinct non-null* values are.
- When sources **disagree**, the column still follows source order, and *all* the values land in
  the `_conflicts` ledger.
- A column may name the source that goes **first for it alone**: `prefer:` in its
  [`columns:` entry](#the-columns-grounding-block). The other columns keep the declared order.

Flip the order and nothing but the representatives changes. `20-crm-first.yaml` lists the CRM
first over the same two tables:

```
$ lm entity apply -f docs/apps/demo/entities/20-crm-first.yaml
Applied entity "AcmeCustomerCrmFirst" → connector."v_acmecustomercrmfirst"
$ lm entity get acmecustomercrmfirst --filter code=P-1000 -o json
[
  {
    "code": "P-1000",
    "name": "HYDRAULIQUE LYON",
    "city": "Lyon",
    "email": "contact@hydraulique-lyon.example",
    "segment": "GOLD",
    "credit_limit": "500",
    "_conflicts": "{\"name\": [{\"src\": \"t_acme_desk_crm\", \"value\": \"HYDRAULIQUE LYON\"}, {\"src\": \"t_acme_desk_erp\", \"value\": \"Hydraulique Lyon 1000\"}]}"
  }
]
```

Same fourteen rows, same three disputes; P-1000 now reads `HYDRAULIQUE LYON`, and `segment` —
which the CRM does not carry — still comes from the ERP. Each tenant sees only its own rows
through the fusion.

### When a source row changes

Run the connector again after the source changed, and the entity shows the new value. On the demo
desk, the ERP said Milano for P-1002 and the CRM said Milan — one of the three disputes above:

```
$ lm entity get acmecustomer --filter code=P-1002 -o json
[
  {
    "code": "P-1002",
    "name": "Fixations Milano 1002",
    "city": "Milano",
    "segment": "BRONZE",
    "credit_limit": "774",
    "email": "ventes@fixations-milano.example",
    "_conflicts": "{\"city\": [{\"src\": \"t_acme_desk_erp\", \"value\": \"Milano\"}, {\"src\": \"t_acme_desk_crm\", \"value\": \"Milan\"}]}"
  }
]
```

The ERP corrects its export to Milan. Change the line in a copy of the file, put it in place, run
the connector:

```bash
sed 's/^P-1002,Fixations Milano 1002,Milano,/P-1002,Fixations Milano 1002,Milan,/' \
    docs/apps/demo/data/acme-erp.csv > acme-erp.csv
docker compose -f docker-compose.selfhost.yml cp acme-erp.csv hub:/tmp/drop/1/acme-desk/acme-erp.csv
lm connector run acme-desk-erp
```

```
$ lm entity get acmecustomer --filter code=P-1002 -o json
[
  {
    "code": "P-1002",
    "name": "Fixations Milano 1002",
    "city": "Milan",
    "segment": "BRONZE",
    "credit_limit": "774",
    "email": "ventes@fixations-milano.example",
    "_conflicts": "{}"
  }
]
$ lm conflicts list
ENTITY                KEY     COLUMNS  SOURCES
AcmeCustomer          P-1000  name     t_acme_desk_erp,t_acme_desk_crm
AcmeCustomer          P-1008  city     t_acme_desk_erp,t_acme_desk_crm
AcmeCustomerCrmFirst  P-1000  name     t_acme_desk_crm,t_acme_desk_erp
AcmeCustomerCrmFirst  P-1008  city     t_acme_desk_crm,t_acme_desk_erp
```

The ERP's old value is gone from the row and from the ledger. The same holds for a `joins[]`
lookup (a renamed category shows its new name) and for a `resolution:` entity. If one export lists
the same customer twice with two different values, both stay in `_conflicts`.

The demo's ERP connector reads **one local file**, so each run is a
[full refresh](connectors/csv.md#one-file-is-the-table-full-refresh). Remove P-1011 from the file
(`grep -v '^P-1011,'`), put it in place and run again: the customer leaves the source table and the
entity.

```
$ lm run get 630cee80
ID        CONNECTOR      ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED
630cee80  acme-desk-erp  default   Completed  11  11   0        0             2026-10-19 07:28  2026-10-19 07:28
• 1 row(s) removed — the source no longer holds them
$ lm entity get acmecustomer --filter code=P-1011
no rows
```

Put Milano back in the file and run again: the dispute with the CRM returns.

```
$ lm entity get acmecustomer --filter code=P-1002 -o json
[
  {
    "code": "P-1002",
    "name": "Fixations Milano 1002",
    "city": "Milano",
    "segment": "BRONZE",
    "credit_limit": "774",
    "email": "ventes@fixations-milano.example",
    "_conflicts": "{\"city\": [{\"src\": \"t_acme_desk_erp\", \"value\": \"Milano\"}, {\"src\": \"t_acme_desk_crm\", \"value\": \"Milan\"}]}"
  }
]
```

What happens to a row deleted at the source:

| Source | A row deleted at the source |
|---|---|
| `csv-file`, one local file, or one remote file declared a snapshot | removed at the next run (above) |
| `csv-file` drop folder, `sftp`, `s3` not declared a snapshot | stays — see [CSV & files](connectors/csv.md) |
| `jdbc-generic` | stays — see [Deletes are never propagated](connectors/jdbc.md#deletes-are-never-propagated) |
| `kafka` | stays — a tombstone goes to the dead letters, see [Tombstones](connectors/kafka/when-the-topic-misbehaves.md#tombstones-a-deletion-is-not-garbage) |

### Dates and numbers across sources

`2026-07-01 14:30` and `01/07/2026`, `1500` and `1500.00`: two systems write the same value
differently. Fused as written, they disagree on every row. Typed at the door with `parse-date`
and `parse-number`, only the real disagreements stay:
[Entities — dates and numbers](entities-types.md).

### The `_conflicts` ledger

One JSON object per row, one key per disputed column, `{}` — never `null` — when everyone
agrees:

```json
{
  "city": [
    { "src": "t_acme_desk_erp", "value": "Lyon" },
    { "src": "t_acme_desk_crm", "value": "Villeurbanne" }
  ]
}
```

Where it shows:

- on every read of the entity (`lm entity get`);
- at the foot of a record's detail in a [`kind: View`](apps/views.md);
- across every entity in `lm conflicts list` — see [Aggregated conflicts](#aggregated-conflicts).

The chat cannot query it: *"where do the ERP and the CRM disagree?"* is a question for
`lm conflicts list`, not `lm ask`. An `lm ask` answer that filtered on a disputed value names the
record in a `disputed` block ([Disputed rows](transparency/ask-rules.md#disputed-rows-a-disclosure-not-a-veto)).


### A stream of readings — `latest_by`

A sensor's gateway exports one line per reading: several lines per room, in the order they reached
it, not the order they were measured. The room has one CO₂ level: its latest reading by the time
the sensor took it. `latest_by` says which column that is:

```yaml
--8<-- "docs/apps/demo/sources/91-room-co2.yaml"
```

```yaml
--8<-- "docs/apps/demo/entities/85-room.yaml"
```

The first file:

```text
room,co2_ppm,measured_at
R-101,800,2026-12-09 09:00:00
R-101,950,2026-12-09 09:05:00
R-102,600,2026-12-09 09:04:00
```

```
$ lm apply -f docs/apps/demo/sources/91-room-co2.yaml
Applied connector "acme-desk-room-co2" — 1 endpoint
$ lm connector run acme-desk-room-co2
run scheduled: bfe11182-c673-4562-8d05-5b4fb8ab3cb2
$ lm entity apply -f docs/apps/demo/entities/85-room.yaml
Applied entity "DeskRoom" → connector."v_deskroom"
$ lm entity get DeskRoom
ROOM   CO2_PPM  MEASURED_AT           _CONFLICTS
R-101  950      2026-12-09T09:05:00Z  {}
R-102  600      2026-12-09T09:04:00Z  {}
```

A reading taken at 09:02 reaches the gateway late, after the 09:05 one:

```text
room,co2_ppm,measured_at
R-101,800,2026-12-09 09:00:00
R-101,950,2026-12-09 09:05:00
R-102,600,2026-12-09 09:04:00
R-101,700,2026-12-09 09:02:00
```

```
$ lm connector run acme-desk-room-co2
run scheduled: 0f14a3ac-08b5-474b-be2b-f6ca0722f297
$ lm entity get DeskRoom
ROOM   CO2_PPM  MEASURED_AT           _CONFLICTS
R-101  950      2026-12-09T09:05:00Z  {}
R-102  600      2026-12-09T09:04:00Z  {}
```

R-101 still reads 950: the 09:02 reading is older. The next one, 09:10, is newer:

```text
room,co2_ppm,measured_at
R-101,800,2026-12-09 09:00:00
R-101,950,2026-12-09 09:05:00
R-102,600,2026-12-09 09:04:00
R-101,700,2026-12-09 09:02:00
R-101,1010,2026-12-09 09:10:00
```

```
$ lm connector run acme-desk-room-co2
run scheduled: 842e8a8a-6311-4a22-af4e-e5521c2efd68
$ lm entity get DeskRoom
ROOM   CO2_PPM  MEASURED_AT           _CONFLICTS
R-101  1010     2026-12-09T09:10:00Z  {}
R-102  600      2026-12-09T09:04:00Z  {}
```

- **Per match key**, the source keeps its one row of the greatest `latest_by`. Its other columns
  come from that row, never from an older one: a reading without a value is a reading without a
  value.
- **Whatever run brought it.** A re-run that brings only the late line does not make it the
  latest: every line the source holds is an observation.
- **A tie** (two readings of one instant) keeps one of them, the same at every read.
- **One stream, one source.** A room fusing its CO₂ readings and its occupancy events takes one
  source for each, each with its own `latest_by`.
- **A Process on the Entity** reads the latest reading: a late, older one landing changes nothing.
- **A wrong instant stays the latest.** A reading dated 19:05 by mistake stays the room's until a
  reading after 19:05 comes: the source keeps every line it read. Correct it at the source with a
  reading of its own, or on a source kept by its key (a REST `unique_key`), whose line is replaced.
- **Every line is ranked.** A stream that grows without end makes `lm entity get` of the whole
  Entity slower; a read of one room stays fast.
- **A date, a timestamp or a number.** A text would order `9:05` after `10:00`; it is refused at
  apply. So is `latest_by` on another Entity's view `v_…`, with a `resolution:`, or on a column
  the source does not map.

```
$ lm entity apply -f docs/apps/demo/entities/86-refused-latest-by-text.yaml
Error: API error 400: source 't_acme_desk_room_co2' keeps its latest row by 'room', which is neither a date, a timestamp nor a number: latest_by orders as time does — type it at the door (parse-date, parse-number)
```

### The reading before — `previous`

A latest reading says where a value is, not how it moved. A compressor's maintenance rule reads a
change: over 10 minutes, the pressure rose by 0.5 bar while the flow fell by 20 m³/h — a filter
clogging downstream. `previous` keeps, beside the latest packet, the one taken a window before it:

```yaml
--8<-- "docs/apps/demo/sources/88-compressors.yaml"
```

```yaml
--8<-- "docs/apps/demo/sources/89-compressor-telemetry.yaml"
```

```yaml
--8<-- "docs/apps/demo/entities/89-compressor.yaml"
```

The register holds one line, `C-2,10,0.5,20`. The telemetry, one packet every five minutes:

```text
asset,pressure_bar,flow_m3h,measured_at
C-2,5.5,152,2026-12-09 14:18:00
C-2,5.5,151,2026-12-09 14:23:00
C-2,5.6,150,2026-12-09 14:28:00
C-2,5.9,140,2026-12-09 14:33:00
```

```console
$ lm entity apply -f docs/apps/demo/entities/89-compressor.yaml
Applied entity "PlantCompressor" → connector."v_plantcompressor"
$ lm entity get PlantCompressor
ASSET  WINDOW_MINUTES  RISE_BAR  FLOW_DROP  PRESSURE_BAR  FLOW_M3H  MEASURED_AT           PRESSURE_BAR_BEFORE  FLOW_M3H_BEFORE  MEASURED_AT_BEFORE    PRESSURE_RISE  FLOW_FALL  _CONFLICTS
C-2    10              0.5       20         5.9           140       2026-12-09T14:33:00Z  5.5                  151              2026-12-09T14:23:00Z  0.4            11         {}
```

The latest packet, 14:33, against the one of 14:23. The next packet lands:

```text
C-2,6.2,128,2026-12-09 14:38:00
```

```console
$ lm connector run acme-plant-telemetry
run scheduled: a46c3e2f-1d44-48e9-9c0a-861a1064a82d
$ lm entity get PlantCompressor
ASSET  WINDOW_MINUTES  RISE_BAR  FLOW_DROP  PRESSURE_BAR  FLOW_M3H  MEASURED_AT           PRESSURE_BAR_BEFORE  FLOW_M3H_BEFORE  MEASURED_AT_BEFORE    PRESSURE_RISE  FLOW_FALL  _CONFLICTS
C-2    10              0.5       20         6.2           128       2026-12-09T14:38:00Z  5.6                  150              2026-12-09T14:28:00Z  0.6            22         {}
```

- **The reading before** is the source's row of the greatest `latest_by` at or before the latest
  minus the window — by event time, as the latest is. A packet landing late, older than the one
  before, changes nothing.
- **Each column the source maps**, but the match key, comes again as `<column>_before`, from that
  one row. The name must be free among the Entity's columns, and at most 63 characters long (an
  accented letter counts as two).
- **A column's unit and its `observed_at`** carry over: `pressure_bar_before` is in bar, measured
  at `measured_at_before`. A `columns.<column>_before` of its own replaces them.
- **None is unknown, never zero:** no reading that old, a row with no window, or a window of zero
  or less, or longer than a century, leaves every `_before` column empty, and a formula over it
  empty. With its first packet only, `C-2,5.5,152,2026-12-09 14:18:00`, the compressor reads:

```console
$ lm entity get PlantCompressor
ASSET  WINDOW_MINUTES  RISE_BAR  FLOW_DROP  PRESSURE_BAR  FLOW_M3H  MEASURED_AT           PRESSURE_BAR_BEFORE  FLOW_M3H_BEFORE  MEASURED_AT_BEFORE  PRESSURE_RISE  FLOW_FALL  _CONFLICTS
C-2    10              0.5       20         5.5           152       2026-12-09T14:18:00Z                                                                                      {}
```

- **The window** is written (`10m`, `2h`, `1d`: days of 24 hours) or read from a number column of
  the row: fused, joined, or a metric's value — never a formula.
- **A Process** reads the change as any column. The clogging rule, one line per limit:

```yaml
--8<-- "docs/apps/demo/processes/88-compressor-clogging.yaml"
```

```console
$ lm inbox --process compressor-clogging
ID  WHEN      PROCESS              MESSAGE                                                ENTITY_KEY
8   just now  compressor-clogging  C-2: +0.6 bar and -22 m3/h since 2026-12-09T14:28:00Z  C-2
$ lm inbox get 8
DECISION   8 · compressor-clogging · 2026-12-12 18:43 · open
MESSAGE    C-2: +0.6 bar and -22 m3/h since 2026-12-09T14:28:00Z
KEY        C-2
READ       rise_bar: 0.5 bar
           flow_drop: 20 m3/h
           asset: C-2
           measured_at_before: 2026-12-09T14:28:00Z
           pressure_bar: 6.2 bar · observed 2026-12-09 15:38
           pressure_bar_before: 5.6 bar · observed 2026-12-09 15:28
           flow_m3h: 128 m3/h · observed 2026-12-09 15:38
           flow_m3h_before: 150 m3/h · observed 2026-12-09 15:28
DATA AS OF 2026-12-12 18:43 (held by acme-plant-compressors/default)
COMPOSED   pressure_rise: 0.6 bar  (formula(pressure_bar - pressure_bar_before); pressure_bar ← the row; pressure_bar_before ← the row)
           flow_fall: 22 m3/h  (formula(flow_m3h_before - flow_m3h); flow_m3h_before ← the row; flow_m3h ← the row)
```

  It decides at 14:38, when both moved past their limits; at 14:33, +0.4 bar and −11 m³/h, it
  stays silent. The decision reads both packets, each with its unit and when it was measured
  (`lm` shows the instant in its own time zone).

- **Each subject's rows are read by its key.** A read of one compressor reads its own packets; a
  read of the whole Entity reads each compressor's. The Process's apply names the index the hub
  builds for it:

```console
$ lm process apply -f docs/apps/demo/processes/88-compressor-clogging.yaml
Applied process "compressor-clogging" → table connector.v_plantcompressor, emits decision.compressor-clogging
warning: managed index on connector.t_acme_plant_compressors is pending; Entity Process reads may be slower until it is ready
warning: managed index on connector.t_acme_plant_telemetry is pending; Entity Process reads may be slower until it is ready
```

- **Refused at apply:** `previous` without `latest_by` (there is no latest to count back from),
  with `previous`, a `latest_by` that is a number, a duration out of its grammar or written longer
  than a century, a window column that is text or not a column of the row, and a `_before` name
  already taken.

```console
$ lm entity apply -f docs/apps/demo/entities/84-refused-previous-without-latest-by.yaml
Error: API error 400: source 't_acme_plant_telemetry' keeps a previous reading without latest_by: the reading before is counted back from the latest by event time
```

## Fuse or join

Two different things happen between legacy tables:

- **Fuse** (`match` + `sources[]`): several systems describe the *same* object — the ERP's
  customer and the CRM's customer. Merged into one row; disagreements kept.
- **Join** (`joins[]`): one object *references* another — a product and its category. One row per
  product, the category's fields brought along.

Joins have their own page: [Entities — joins](entities-joins.md).

## The `columns:` grounding block

This is where you teach the surfaces what a column *means* — the input the
[ask guards](transparency/ask-honesty.md) enforce and the labels a view renders:

| Key | Meaning |
|---|---|
| `label` | the human name: the column header and field name in a `kind: View`, the field name on [Search](search/search-indexes.md#human-names-for-fields) results, and beside the raw name on the schema card |
| `description` | the business meaning. The model that writes Ask's SQL reads it, so it does not have to guess |
| `example` | an example value, for the same model |
| `values` | the allowed domain — a filter on any other value is **refused, not run** (the [domain guard](transparency/ask-rules.md#6-domain-guard-the-declared-values-contract)) |
| `prefer` | the source table that goes first **for this column**: each system is the reference for its own fields |
| `conflicts` | `false`: the sources **progress** rather than disagree — the value still follows the source order, the column is never in `_conflicts` |
| `unit` | the value's unit: a text (`mg/L`), or one column in braces read from the row (`"{free_chlorine_unit}"`). A decision citing the value carries it |
| `observed_at` | the column holding when the value was measured. A decision citing the value carries it |
| `valid_for` | how long after `observed_at` the value stays attested: `12h`, `90m`, `2d`, `{column}h`. Past it, no process line reads it: [A reading too old to judge](apps/processes.md#a-reading-too-old-to-judge) |

A terse question such as `status SO-000004` needs an `example` on the identifier column, or the
model abstains: nothing ties that shape to a column. Declare a synthetic one
(`example: SO-000001`); the schema card carries only what you declare.

The rows a question returns are sent to the configured model to phrase the answer — see
[Models](rag/models.md).

After the quickstart's manifest, the scope's card carries the labels:

```
$ lm source schema --scope desk
…
connector.v_acmecustomer
  code                     text           — Code client
  name                     text           — Raison sociale
  city                     text           — Ville
  segment                  text           — Segment
  credit_limit             text           — Encours autorisé
  email                    text           — Email
```

and a filter outside the declared domain is refused wherever the entity is read:

```
$ lm view -f docs/apps/demo/views/10-customers.yaml --filter segment=PLATINUM
Error: API error 400: 'PLATINUM' is not an allowed value for segment (allowed: GOLD, SILVER, BRONZE)
```

Apply checks the block:

- A grounded column must exist in the entity: a typo is refused.
- A declared value may not be blank, or carry leading or trailing spaces. It would never match, and
  every filter on it would return nothing:

```
$ lm entity apply -f docs/apps/demo/entities/64-refused-domain-whitespace.yaml
Error: API error 400: column 'segment' has an allowed value with leading/trailing whitespace (would never exact-match): ' SILVER'
```

### Each system for its own fields — `prefer`

The ERP is the reference for the name and the segment; the CRM, where sales update addresses, for
the city. One source order cannot say both, so the city names its source:

```yaml
--8<-- "docs/apps/demo/entities/40-customer-crm-city.yaml"
```

```
$ lm entity get acmecustomercrmcity --filter code=P-1008 -o json
[
  {
    "code": "P-1008",
    "name": "Filtration Lyon 1008",
    "city": "Villeurbanne",
    "segment": "GOLD",
    "credit_limit": "1596",
    "email": "contact@filtration-lyon.example",
    "_conflicts": "{\"city\": [{\"src\": \"t_acme_desk_crm\", \"value\": \"Villeurbanne\"}, {\"src\": \"t_acme_desk_erp\", \"value\": \"Lyon\"}]}"
  }
]
```

- The city is the CRM's; the name and the segment are still the ERP's.
- **Nothing is hidden:** the disagreement stays in `_conflicts`, the preferred value first.
- **Still first non-empty:** a customer with no city in the CRM gets the ERP's.
- Each column on its own: preferring two columns does not tie them together.
- `lm entity apply` refuses a table that is not a source, a source that does not map the column,
  and a `match` column.

### A stage several flows stamp — `conflicts: false`

When each flow says how far a line got, the flows do not contradict each other: they progress.
The order book stamps `ORDERED`, the delivery notes `DELIVERED`. The furthest flow goes first, and
the stage needs no ledger:

```yaml
--8<-- "docs/apps/demo/entities/50-order-stage.yaml"
```

Without `conflicts: false`, every delivered line is a dispute:

```
$ lm conflicts list
ENTITY      KEY  COLUMNS        SOURCES
OrderStage  L1   stage          t_stage_deliveries,t_stage_orders
OrderStage  L2   stage,article  t_stage_deliveries,t_stage_orders
```

With it, only the real one stays — L2's article:

```
$ lm entity get orderstage
LINE_ID  STAGE      ARTICLE  _CONFLICTS
L1       DELIVERED  PMP-100  {}
L2       DELIVERED  VAN-210  {"article": [{"src": "t_stage_deliveries", "value": "VAN-210"}, {"src": "t_stage_orders", "value": "VAN-200"}]}
L3       ORDERED    FLT-300  {}
$ lm conflicts list
ENTITY      KEY  COLUMNS  SOURCES
OrderStage  L2   article  t_stage_deliveries,t_stage_orders
```

- The stage still follows the source order. The other columns are still compared.
- Refused on a `match` column, and on a joined column.
- Files: `sources/55-stage-orders.yaml`, `sources/56-stage-deliveries.yaml`, their CSVs under
  `data/`, landed like the [demo desk](apps/demo-desk.md#landing-the-sources).

### A value, its unit and when it was measured — `unit`, `observed_at`

A reading means little without its unit and its time. The Entity says which go with it:

```yaml
--8<-- "docs/apps/demo/entities/99-basin.yaml"
```

A decision on a row cites each value it read with them:
[What a decision on a row cites](apps/processes.md#what-a-decision-on-a-row-cites).

- `unit` is a text, or one column in braces: each row then gives its own unit. An empty value
  there means no unit.
- `observed_at` names another column of the Entity, a date or a timestamp. A value there that is not
  an instant is not shown.
- `valid_for` says how long the value stays attested after it: past it, a process reads it as
  unknown ([A reading too old to judge](apps/processes.md#a-reading-too-old-to-judge)).
- The view, Ask and Search do not show them. A source may convert into them:
  [Two sources, two units](#two-sources-two-units-units).
- A metric, a process and a vital read `unit` when they are applied. A known unit that contradicts
  what reads it is refused, or holds a metric invalid until they agree
  ([Units](units.md#two-units-the-hub-knows-that-differ)); a unit the hub cannot judge is warned about.
- Refused at apply: a blank or padded unit, braces around anything but one column of the Entity,
  an `observed_at` naming the column itself or no column of the Entity.

```
$ lm entity apply -f docs/apps/demo/entities/69-refused-unit-brace.yaml
Error: API error 400: column 'free_chlorine' has the unit '{free_chlorine_unit': a text such as mg/L, or one column in braces such as {unit}
```

### Two sources, two units — `units`

A US system weighs in pounds and reads Fahrenheit, a European one writes kilograms and Celsius,
and a sensor sends its unit with each reading. Each source says what it writes:

```yaml
kind: Entity
name: Item
match: [sku]
columns:
  weight:      { unit: kg }
  temperature: { unit: °C }
sources:
  - table: t_us_items
    map:   { sku: sku, weight_lb: weight, temp_f: temperature }
    units: { weight: lb, temperature: °F }
  - table: t_eu_items
    map:   { sku: sku, weight: weight, temp: temperature }
  - table: t_sensors
    map:   { sku: sku, t: temperature, u: temperature_unit }
    units: { temperature: "{temperature_unit}" }
```

- `units` names a column the source maps, and the unit the source writes it in.
- A source with no `units` writes the column's own unit.
- `"{temperature_unit}"`: the unit is in each row, in another column this source maps. The row
  says `°F`, `°C` or `K`. A unit it says that is no temperature of the list, such as `KG`,
  gives no value: the view holds none, and names it in `_units`, `{"temperature": ["KG"]}`.
  A row that gives a value but no unit loses it too, named `""`: `{"temperature": [""]}`. A row
  with no value loses nothing, and names nothing.
  `lm entity get` shows `_units` beside `_conflicts`.

- The view converts each source before it fuses them. `150 lb` and `68.04 kg` are two values in
  `kg`, `68.0388555` and `68.04`: they disagree, and `_conflicts` says so.
- Only a number converts. Parse a text at the door first (`parse-number`). A number typed with its
  unit in one cell, `12,5 kg`, is split by
  [`parse-quantity`](connectors/transformers.md#parse-quantity-a-number-and-its-unit-in-one-cell-125-kg)
  into a number and a unit column, which `units: { qty: "{unit}" }` then reads. The view holds a
  converted column as a number, so every source that feeds it writes a number, even one with no
  `units`.
- Another `units` at a re-apply rescales every value of the column. Each process on the entity
  starts again from the new values, without a decision, as after another formula. Another name of
  the same unit (`lbs` for `lb`) changes nothing.

Refused at apply:

- `units` on a column the source does not map, or on a key (match, join, metric join, identity,
  a span's `on`): a key is compared as written.
- A column whose `columns.<c>.unit` is absent, or read from each row: the column needs one unit.
- Two units that cannot become one another: a mass and a volume, two currencies, a unit the hub
  does not know (unless it is written exactly as the column's).
- A source column that is not a number, in the source that declares `units` or in any other source
  that feeds the column.

```text
Error: API error 400: source 't_us_items', units.weight: L is a volume and kg a mass: one cannot become the other
```

## Askable immediately

**lumnik Pro.** If the entity declares `scopes`, it can be asked about as soon as it is applied:

```
$ lm ask --scope desk "Combien de clients GOLD sont à Lyon, et quel est leur encours autorisé total ?"
There are 2 clients GOLD in Lyon, and their total authorized credit limit is 2096.
  data as of: 2026-12-11T17:47:35.535303Z (held by acme-desk-crm/default)

  disputed — a source disagrees on a value this answer filtered on:
    P-1008  city = 'Lyon'  counted  t_acme_desk_erp: Lyon · t_acme_desk_crm: Villeurbanne

  GOLD_CUSTOMERS  TOTAL_CREDIT_LIMIT
  2               2096
  1 row returned

  SQL: SELECT COUNT(*) AS gold_customers, SUM(CAST(REPLACE(v_acmecustomer.credit_limit, ',', '') AS NUMERIC)) AS total_credit_limit
FROM (SELECT "code", "name", "city", "segment", "credit_limit", "email" FROM connector."v_acmecustomer") AS "v_acmecustomer"
WHERE v_acmecustomer.segment = 'GOLD' AND v_acmecustomer.city = 'Lyon'
LIMIT 500

  try: lm conflicts list  — where this scope has source conflicts or lookup ambiguities, row by row
```

- `data as of` is how recent the rows read are: what their oldest source attests
  ([Three dates](apps/metrics.md#three-dates-data-as-of-computed-coverage)). The parenthesis names
  that source to an integrator who holds every scope of its connector. Anyone else reads `(oldest source)`
  ([Which source holds the date](apps/metrics.md#which-source-holds-the-date)).
- `SQL:` is the query the hub ran. It reads the entity's view through the columns the chat knows,
  those of its card: `FROM (SELECT "code", "name", … FROM connector."v_acmecustomer") AS
  "v_acmecustomer"`. A column off the card does not exist for the chat.

And when the filter matches nothing, a record the fused view filtered *out* is named too:

```
$ lm ask --scope desk "Quels clients sont à Villeurbanne ?"
The query returned no rows. That can mean there are genuinely none, or that the query did not capture your question — verify the SQL before reporting that there are none.
  data as of: 2026-12-11T17:47:35.535303Z (held by acme-desk-crm/default)

  disputed — a source disagrees on a value this answer filtered on:
    P-1008  city = 'Villeurbanne'  not counted  t_acme_desk_erp: Lyon · t_acme_desk_crm: Villeurbanne

  no rows returned

  SQL: SELECT "name" FROM (SELECT "code", "name", "city", "segment", "credit_limit", "email" FROM connector."v_acmecustomer") AS "v_acmecustomer" WHERE "city" = 'Villeurbanne'
LIMIT 500

  try: lm conflicts list  — where this scope has source conflicts or lookup ambiguities, row by row
```

- The answer is in the language of `--lang`. Without it, in your terminal's locale: `LC_ALL`, then
  `LC_MESSAGES`, then `LANG` (`en_US` here, so the French questions get English answers). Only with
  neither does the model answer in the question's own language.
- The hub's own sentences (the zero-row warning above) follow the same language.
- The SQL and the lines `lm` writes (`data as of`, the table, the row count) stay in English.
- A re-apply updates what the chat knows of the entity. A scope it left, or a
  column it dropped, is no longer offered to the chat.
- If a scope is missing from the chat, `lm source rediscover --scope <tag>` refreshes it.

## Ask by distance: `points`

**lumnik Pro for the chat.** Declare which two columns are a GPS point. The chat can then answer
"which sites are within 20 km of …".

The delivery sites of [`parse-coordinates`](connectors/transformers.md#parse-coordinates-gps-points-typed-by-several-tools)
land with their coordinates as numbers. Declare the point on an Entity:

```yaml
--8<-- "docs/apps/demo/entities/70-delivery-site-point.yaml"
```

```
$ lm entity apply -f docs/apps/demo/entities/70-delivery-site-point.yaml
Applied entity "DeliverySite" → connector."v_deliverysite"
```

Ask from coordinates. Type them as a pair, latitude first:

```
$ lm ask --scope dispatch "Which sites are within 20 km of 45.764, 4.8357?"
There are 2 sites within 20 km of 45.764, 4.8357. The sites are S01 and S02.
  data as of: 2026-12-11T18:01:17.958392Z (held by delivery-sites/default)

  SITE
  S01
  S02
  2 rows returned

  SQL: SELECT "site"
FROM (SELECT "site", "city", "latitude", "longitude" FROM connector."v_deliverysite") AS "v_deliverysite"
WHERE connector.distance_m(45.764, 4.8357, "latitude", "longitude") <= 20000
LIMIT 500
```

Or from a row that has a point:

```
$ lm ask --scope dispatch "Quels sites sont à moins de 20 km du site S01 ?"
There are 2 sites within 20 km of S01. The sites are S01 and S02.
  data as of: 2026-12-11T18:01:17.958392Z (held by delivery-sites/default)

  SITE
  S01
  S02
  2 rows returned

  SQL: SELECT "site"
FROM (SELECT "site", "city", "latitude", "longitude" FROM connector."v_deliverysite") AS "v_deliverysite"
WHERE connector.distance_m("latitude", "longitude", (SELECT "latitude" FROM (SELECT "site", "city", "latitude", "longitude" FROM connector."v_deliverysite") AS "v_deliverysite" WHERE "site" = 'S01'), (SELECT "longitude" FROM (SELECT "site", "city", "latitude", "longitude" FROM connector."v_deliverysite") AS "v_deliverysite" WHERE "site" = 'S01')) <= 20000
LIMIT 500
```

A place name has no coordinates in the hub. Here the model looks for a site called Grenoble, finds
none, and the answer says so:

```
$ lm ask --scope dispatch "Which sites are within 20 km of Grenoble?"
The query returned no rows. That can mean there are genuinely none, or that the query did not capture your question — verify the SQL before reporting that there are none.
  data as of: 2026-12-11T18:01:17.958392Z (held by delivery-sites/default)

  no rows returned

  SQL: SELECT DISTINCT "site"
FROM (SELECT "site", "city", "latitude", "longitude" FROM connector."v_deliverysite") AS "v_deliverysite"
WHERE connector.distance_m("latitude", "longitude", (SELECT "latitude" FROM (SELECT "site", "city", "latitude", "longitude" FROM connector."v_deliverysite") AS "v_deliverysite" WHERE "site" = 'Grenoble'), (SELECT "longitude" FROM (SELECT "site", "city", "latitude", "longitude" FROM connector."v_deliverysite") AS "v_deliverysite" WHERE "site" = 'Grenoble')) <= 20000
LIMIT 500
```

If the model writes the coordinates of Grenoble itself, the query does not run. The answer is
"I can't measure from there: I know no coordinates for that place. Name a row that has a point, or
type the coordinates, latitude first: 45.764, 4.8357."

- **Before the query runs, the hub checks every distance.** It measures from a declared point, in
  `lat, lon` order, from one row's point, or from a pair the question typed. Anything else is
  refused.
- **A row's point is read from that row only.** A query that could take the latitude from one row
  and the longitude from another, or bring in coordinates from elsewhere, is refused.
- **A point's column next to a number is checked too, with or without a distance.** The number must
  be typed in the question, its sign with it:

```
$ lm ask --scope dispatch "Which sites are north of latitude 45.75?"
There are 4 sites north of latitude 45.75. The sites are S02, S03, S04, and S06.
  data as of: 2026-12-11T18:01:17.958392Z (held by delivery-sites/default)

  SITE
  S02
  S03
  S04
  S06
  4 rows returned

  SQL: SELECT "site" FROM (SELECT "site", "city", "latitude", "longitude" FROM connector."v_deliverysite") AS "v_deliverysite" WHERE "latitude" > 45.75
LIMIT 500
```

  A number the question did not type is refused. Here the question wrote it in words:

```
$ lm ask --scope dispatch "Which sites are north of latitude forty-six?"
I won't run this: the query compares a latitude or a longitude with a number your question does not contain. Type that number in the question (north of latitude 45.75), or ask for a distance from a row that has a point.

  no rows returned

  SQL: SELECT "site" FROM "connector"."v_deliverysite" WHERE "latitude" > 46
LIMIT 500
```

  0, 90 and 180 are always allowed: they mark the equator, the prime meridian, the poles and the date
  line, not a place.
  "Which sites are in the northern hemisphere?" runs `"latitude" > 0`.

- **This check catches the usual ways of writing a coordinate, not every one.** When an answer
  filters on a latitude or a longitude without `distance_m`, read its SQL before you trust it.
- **A typed pair is two numbers side by side**: `45.764, 4.8357`, `45.764; 4.8357` or `45.764 4.8357`.
  Decimals take a dot: `45,764` is not read as one number. A minus sign goes right before the number
  (`-33.8688`); `33.8688 S` is not read.
- **The distance is in metres**, on a sphere. Against the WGS84 ellipsoid it was within 0.3 % on
  five measured pairs: Paris–Lyon 391,499 m against 391,713 m, Paris–New York off by 0.27 %.
- **An entity without `points` cannot be measured**, whatever its columns are called.
- **A point needs two numbers.** A column of text is refused at apply. Parse it at the door first:

```
$ lm entity apply -f docs/apps/demo/entities/71-refused-point-on-text.yaml
Error: API error 400: points[0].lat: column 'city' is text, a point needs a number — parse it at the door (parse-coordinates)
```

- If a later run turns a point's column into text, the entity stays. The chat simply stops
  measuring from that point.
- The scope's raw connector tables have no point. When the model measures from one of them, the
  query is refused.
- **Each row against every other row depends on the wording** with the
  [default model](rag/models.md#which-model-does-what) (`qwen2.5-coder:7b`). "Near another site" gets no SQL:

```text
$ lm ask --scope dispatch "Quels sites sont à moins de 20 km d'un autre site ?"
I can't answer that from the data available for this scope — the question doesn't map to the declared schema.
```

  In French, "Pour chaque site, quels autres sites sont à moins de 20 km de lui ?" is answered. Here each pair
  comes back twice, once from each side:

```text
$ lm ask --scope dispatch "Pour chaque site, quels autres sites sont à moins de 20 km de lui ?"
There are 2 rows in the result. The key totals are:

- S01 is within 20 km of S02.
- S02 is within 20 km of S01.
  data as of: 2026-12-11T18:01:17.958392Z (held by delivery-sites/default)

  SITE1  SITE2
  S01    S02
  S02    S01
  2 rows returned

  SQL: SELECT 
    ds1."site" AS "site1",
    ds2."site" AS "site2"
FROM 
    (SELECT "site", "city", "latitude", "longitude" FROM connector."v_deliverysite") AS "ds1"
JOIN 
    (SELECT "site", "city", "latitude", "longitude" FROM connector."v_deliverysite") AS "ds2"
ON 
    ds1."site" <> ds2."site"
WHERE 
    connector.distance_m(ds1."latitude", ds1."longitude", ds2."latitude", ds2."longitude") <= 20000
LIMIT 500
```

  The English wording tried, "For each site, which other sites are within 20 km of it?", got no SQL either.
  When a wording gets no SQL, ask from one row at a time: "Quels sites sont à moins de 20 km du site S01 ?".
  That row comes back too, in its own answer.

## A delay in days: `durations`

**Ask a lead time as a column of the row.** `durations` turns two dates of a row into a whole number
of days. The entity's view carries it as a column: `lm entity get` shows it, and the chat names it,
filters on it and averages it.

```yaml
--8<-- "docs/apps/demo/entities/97-purchase-lead-time.yaml"
```

- `durations` maps each name to `{ from, to }`, as a metric's
  [durations](apps/metrics-durations.md#the-manifest) do. `open: empty` may be written, so a
  metric's closed duration pastes as is; it changes nothing. Any other `open` is refused.
- `from` and `to` are two different date or timestamp columns the row holds: mapped by a source,
  or looked up by a join.
- The value is `to` minus `from`, in calendar days. It is negative when `to` comes first. A
  timestamp counts as its day in the entity's `zone`. The rule is the metric's:
  [A day, not a moment](apps/metrics-durations.md#a-day-not-a-moment).
- An empty `from` or `to` gives an empty duration. A line not delivered yet has no lead time.
- `columns.delai_livraison` labels and describes it, as any column. The chat reads both.

Run the connector as in [Set it up yourself](apps/metrics-durations.md#set-it-up-yourself), then
apply the entity:

```
$ lm entity apply -f docs/apps/demo/entities/97-purchase-lead-time.yaml
Applied entity "BuyLeadTime" → connector."v_buyleadtime"
$ lm entity get BuyLeadTime
LIGNE  FOURNISSEUR    COMMANDE_LE  PROMIS_LE   RECU_LE               DELAI_LIVRAISON  _CONFLICTS
A-01   Fournisseur A  2026-03-02   2026-03-09  2026-03-09T08:10:00Z  7                {}
A-02   Fournisseur A  2026-03-05   2026-03-12  2026-03-11T14:20:00Z  6                {}
A-03   Fournisseur A  2026-03-16   2026-03-23  2026-03-25T09:45:00Z  9                {}
A-04   Fournisseur A  2026-04-01   2026-04-08  2026-04-09T10:30:00Z  8                {}
A-05   Fournisseur A  2026-04-14   2026-04-21  2026-04-21T07:55:00Z  7                {}
B-01   Fournisseur B  2026-03-03   2026-03-10  2026-03-12T11:00:00Z  9                {}
B-02   Fournisseur B  2026-03-10   2026-03-17  2026-03-31T22:30:00Z  22               {}
B-03   Fournisseur B  2026-03-20   2026-03-27                                         {}
B-04   Fournisseur B  2026-04-02   2026-04-09  2026-04-15T15:10:00Z  13               {}
B-05   Fournisseur B  2026-04-07   2026-04-14                                         {}
B-06   Fournisseur B  2026-04-14   2026-04-21                                         {}
C-01   Fournisseur C  2026-03-04               2026-03-20T13:00:00Z  16               {}
C-02   Fournisseur C  2026-03-06   2026-03-13  2026-03-26T08:40:00Z  20               {}
C-03   Fournisseur C  2026-03-25   2026-03-18  2026-03-30T16:05:00Z  5                {}
C-04   Fournisseur C  2026-04-10   2026-04-17  2026-04-16T12:15:00Z  6                {}
C-05   Fournisseur C  2026-02-20   2026-02-27  2026-03-20T09:00:00Z  28               {}
C-06   Fournisseur C  2026-04-01   2026-04-08  2026-04-10T10:00:00Z  9                {}
```

- B-02 was received at 22:30 UTC on 31 March: 00:30 on 1 April in Paris. 22 days, not 21.
- B-03, B-05 and B-06 are not delivered: no lead time.

### Ask about it in the chat

**lumnik Pro.** The chat reads `delai_livraison` as a number of the row. Played with the
[default model](rag/models.md#which-model-does-what) (`qwen2.5-coder:7b`):

```
$ lm ask --scope buy "Quel est le délai de livraison moyen par fournisseur ?"
The phrased answer stated a figure these rows do not back, so it is withheld. The rows and the SQL below are the answer.
  data as of: 2026-04-28T07:00:00Z (held by acme-buy-purchase-lines/default)

  FOURNISSEUR    DELAI_MOYEN
  Fournisseur A  7.4000000000000000
  Fournisseur B  14.6666666666666667
  Fournisseur C  14.0000000000000000
  3 rows returned

  SQL: SELECT fournisseur, AVG(delai_livraison) AS delai_moyen
FROM (SELECT "ligne", "fournisseur", "commande_le", "promis_le", "recu_le", "delai_livraison" FROM connector."v_buyleadtime") AS "v_buyleadtime"
GROUP BY fournisseur
LIMIT 500
```

- The hub withheld the model's sentence: it stated a figure the rows do not back. The table is the
  answer: 37 days over A's 5 lines, 44 over B's 3 delivered ones, 84 over C's 6.
- `AVG` skips an empty lead time: B's open lines are not counted as 0.

A filter reads it too:

```
$ lm ask --scope buy "Quelles lignes ont un délai de livraison de plus de 20 jours ?"
There are 2 lines with a delivery lead time of more than 20 days. The lines are B-02 and C-05.
  data as of: 2026-04-28T07:00:00Z (held by acme-buy-purchase-lines/default)

  LIGNE
  B-02
  C-05
  2 rows returned

  SQL: SELECT ligne
FROM (SELECT "ligne", "fournisseur", "commande_le", "promis_le", "recu_le", "delai_livraison" FROM connector."v_buyleadtime") AS "v_buyleadtime"
WHERE delai_livraison > 20
LIMIT 500
```

- **The days are read, never counted again.** A query that subtracts the two dates —
  `recu_le::date - commande_le`, `EXTRACT(EPOCH FROM (recu_le - commande_le)) / 86400`,
  `age(recu_le, commande_le)`, in either order — is refused before it runs, and the answer names
  `'delai_livraison'`. Counted again, a reception at 22:30 UTC would fall on another day than the
  entity's zone gives it.

### What else reads it

- **A change of `durations`** (one added, removed or changed) raises no decision itself. The
  processes on the entity decide from the next change of a row.
- **A metric** over the entity does not read it. Declare the metric's own
  [durations](apps/metrics-durations.md), with the same `from` and `to`: it counts the same days.

### An open line stays a metric's

A line still open, counted up to the sources' date, is a metric's `open: coverage`; an entity
refuses it. `98-refused-open-duration.yaml` is the entity above with `open: coverage`:

```
$ lm entity apply -f docs/apps/demo/entities/98-refused-open-duration.yaml
Error: API error 400: durations.delai_livraison.open must be empty: an Entity's duration is empty while its to is empty; open: coverage is a metric's, which counts an open line to the sources' coverage
```

### Its refusals

Each names the duration and its field. Nothing is applied.

```
$ lm entity apply -f lead-time-on-text.yaml
Error: API error 400: durations.delai_livraison.to: fournisseur is a text column; a duration needs a date or a timestamp
$ lm entity apply -f lead-time-without-recu.yaml
Error: API error 400: durations.delai_livraison.to: 'recu_le' is not a column of the entity
```

`lead-time-on-text.yaml` is the entity above with `to: fournisseur`. `lead-time-without-recu.yaml`
drops `recu_le` from the source's `map`: a re-apply that removes a column a duration reads is
refused, and the entity stays as it was.

The others:

- `durations.<name>.from: '…' is computed by the entity; a duration reads two dates the row holds`:
  a formula, a joined metric's value or another duration.
- `durations.<name>: from and to are the same column`.
- `durations.<name>: '…' collides (case-insensitively) with another column of the entity`, or
  `… is a match column`.
- `durations: '…' is not a duration name (…)`: the metric's rule, lower-case letters, digits and
  `_`, from a letter.
- `durations.<name>.from is required`, `must be a string`, `must not be blank`, `must not start or
  end with spaces`.
- `durations.<name>.<key> is not a key of a duration (from, open, to)`; `durations: at most 16
  durations`.

## Time in a condition: `spans`

A cold room's door stays open: the room climbs above 6 °C from 10:16 to 10:41. The quality team
owes a review to each lot that was inside while it was above its product's maximum, for longer
than the product tolerates — not to the whole room. A span reads, for each lot, the room's
readings from the lot's `loaded_at` to its `unloaded_at`:

```yaml
--8<-- "docs/apps/demo/sources/86-cold-lots.yaml"
```

```yaml
--8<-- "docs/apps/demo/sources/87-cold-room-readings.yaml"
```

```yaml
--8<-- "docs/apps/demo/entities/83-cold-lot.yaml"
```

The lots, and the room's readings up to 10:31, in the file the platform exported at 10:32. The hub
dates a `csv-file` source by the time its file was written: the readings are "data as of" 10:32.

```text
lot,asset,product,loaded_at,unloaded_at,max_c,tolerance_minutes
L-101,CR-1,yoghurts,2026-12-09 09:00:00,,6,15
L-102,CR-1,minced meat,2026-12-09 09:58:00,2026-12-09 10:18:00,4,0
L-103,CR-1,apples,2026-12-09 09:00:00,,12,120
L-104,CR-1,minced meat,2026-12-09 10:48:00,,4,0
L-105,CR-1,minced meat,2026-12-09 09:40:00,2026-12-09 10:05:00,4,0
```

```text
room,temperature_c,measured_at
CR-1,3.6,2026-12-09 10:00:00
CR-1,3.6,2026-12-09 10:05:00
CR-1,3.8,2026-12-09 10:10:00
CR-1,6.5,2026-12-09 10:16:00
CR-1,8.0,2026-12-09 10:21:00
CR-1,9.5,2026-12-09 10:26:00
CR-1,10.2,2026-12-09 10:31:00
```

```console
$ lm entity get ColdLot
LOT    ASSET  PRODUCT      LOADED_AT             UNLOADED_AT           MAX_C  TOLERANCE_MINUTES  EXPOSED_MINUTES  EXPOSED_FROM          EXPOSED_TO            EXPOSED_GAP_MINUTES  _CONFLICTS
L-101  CR-1   yoghurts     2026-12-09T09:00:00Z                        6      15                 16               2026-12-09T10:16:00Z  2026-12-09T10:31:00Z  60                   {}
L-102  CR-1   minced meat  2026-12-09T09:58:00Z  2026-12-09T10:18:00Z  4      0                  2                2026-12-09T10:16:00Z  2026-12-09T10:16:00Z  2                    {}
L-103  CR-1   apples       2026-12-09T09:00:00Z                        12     120                0                                                            60                   {}
L-104  CR-1   minced meat  2026-12-09T10:48:00Z                        4      0                                                                                                    {}
L-105  CR-1   minced meat  2026-12-09T09:40:00Z  2026-12-09T10:05:00Z  4      0                  0                                                            20                   {}
```

Four columns per span, named after it:

- **`exposed_minutes`**: the time a reading in `when` held within the lot's interval. L-102 left at
  10:18: the 10:16 reading held 2 of its minutes. L-101 counts 16: 10:16 to 10:32, the 10:31 reading
  holding until what the export attests.
- **`exposed_from`, `exposed_to`**: the first and the last reading counted.
- **`exposed_gap_minutes`**: the time no reading with a value covers. L-101 was in from 09:00,
  the room's first reading is 10:00: 60 minutes nobody measured. A gap is never in the condition:
  `exposed_minutes` counts only what a reading covers.
- **L-104 is empty, not 0:** it came in at 10:48, and the readings are known up to 10:32 only.
  Nothing was observed while it was inside: it is unknown, not cleared. Once the later readings
  land, it reads 0 below.

The rest of the readings land, in the platform's export of 10:57:

```text
CR-1,9.0,2026-12-09 10:36:00
CR-1,5.0,2026-12-09 10:41:00
CR-1,3.9,2026-12-09 10:46:00
CR-1,3.6,2026-12-09 10:51:00
CR-1,3.6,2026-12-09 10:56:00
```

```console
$ lm entity get ColdLot
LOT    ASSET  PRODUCT      LOADED_AT             UNLOADED_AT           MAX_C  TOLERANCE_MINUTES  EXPOSED_MINUTES  EXPOSED_FROM          EXPOSED_TO            EXPOSED_GAP_MINUTES  _CONFLICTS
L-101  CR-1   yoghurts     2026-12-09T09:00:00Z                        6      15                 25               2026-12-09T10:16:00Z  2026-12-09T10:36:00Z  60                   {}
L-102  CR-1   minced meat  2026-12-09T09:58:00Z  2026-12-09T10:18:00Z  4      0                  2                2026-12-09T10:16:00Z  2026-12-09T10:16:00Z  2                    {}
L-103  CR-1   apples       2026-12-09T09:00:00Z                        12     120                0                                                            60                   {}
L-104  CR-1   minced meat  2026-12-09T10:48:00Z                        4      0                  0                                                            0                    {}
L-105  CR-1   minced meat  2026-12-09T09:40:00Z  2026-12-09T10:05:00Z  4      0                  0                                                            20                   {}
```

- **A reading holds until the next one**, at most `at_most`. Past it, the time is a gap.
- **The latest reading holds until the readings' ["data as of"](apps/metrics.md#what-data-as-of-tells-you)**:
  what the last run of their connector attests. A `csv-file` source attests its file's write time; a
  REST or database source, its run's start. That is why L-101 read 16 at 10:32, and 25 once the
  later readings came. A reading dated after it holds nothing yet.
- **Before the readings' first run**, the latest reading holds nothing. Its minutes count once a
  later reading makes them sure.
- **A second connector filling the same readings table:** until its first run, the latest reading
  counts no minutes. A lot just past its tolerance can drop below it and rise again.
- **The interval** runs from `from` to `to`, two timestamps of the row.
    - Without a `to` (a lot still in), it runs as far as the latest reading holds.
    - A `to` still to come: the time not read yet counts as gap.
    - No span at all — unknown, never a zero nor a gap — for a row with no `from`, a `to` before
      its `from`, no value in the column `when` reads (`{max_c}`), or no `to` and no reading
      holding past its `from` yet.
- **`when`** compares one column of a reading with a number (`temperature_c>8`) or with a column of
  the row in braces (`{max_c}`), with `>`, `>=`, `<`, `<=` or `=`. A reading without a value is
  neither in nor out of the condition: its time is a gap.
- **The readings of a row** are those whose `on` column equals the row's: two texts or two numbers
  as they are. Their `at` is a timestamp; a timestamp without a time zone reads as UTC. A date is
  refused: a span counts minutes, a date is a day — that is [`durations`](#a-delay-in-days-durations).
- **When they change:** a reading lands, a run of the readings ends, or the row changes.

A reading taken at 10:33 reaches the platform late. It lands in the export of 11:02, after the
10:57 one:

```text
CR-1,5.5,2026-12-09 10:33:00
```

```console
$ lm connector run acme-cold-room-temp
run scheduled: d1e30794-00df-4c6a-982c-f1274487c02d
$ lm entity get ColdLot
LOT    ASSET  PRODUCT      LOADED_AT             UNLOADED_AT           MAX_C  TOLERANCE_MINUTES  EXPOSED_MINUTES  EXPOSED_FROM          EXPOSED_TO            EXPOSED_GAP_MINUTES  _CONFLICTS
L-101  CR-1   yoghurts     2026-12-09T09:00:00Z                        6      15                 22               2026-12-09T10:16:00Z  2026-12-09T10:36:00Z  60                   {}
L-102  CR-1   minced meat  2026-12-09T09:58:00Z  2026-12-09T10:18:00Z  4      0                  2                2026-12-09T10:16:00Z  2026-12-09T10:16:00Z  2                    {}
L-103  CR-1   apples       2026-12-09T09:00:00Z                        12     120                0                                                            60                   {}
L-104  CR-1   minced meat  2026-12-09T10:48:00Z                        4      0                  0                                                            0                    {}
L-105  CR-1   minced meat  2026-12-09T09:40:00Z  2026-12-09T10:05:00Z  4      0                  0                                                            20                   {}
```

- **A late reading corrects the minutes.** 5.5 °C is not above L-101's 6 °C. The 10:31 reading
  now holds until 10:33, not 10:36: L-101 reads 22, not 25.

### Watch it with a process

```yaml
--8<-- "docs/apps/demo/processes/89-cold-lot-exposed.yaml"
```

Applied before the door opened:

```console
$ lm process apply -f docs/apps/demo/processes/89-cold-lot-exposed.yaml
Applied process "cold-lot-exposed" → table connector.v_coldlot, emits decision.cold-lot-exposed
warning: managed index on connector.t_acme_cold_lots is pending; Entity Process reads may be slower until it is ready
```

It decides once for each lot exposed beyond its own tolerance, here after the run of 10:32:

```console
$ lm inbox --process cold-lot-exposed
ID  WHEN  PROCESS           MESSAGE                                                                                                             ENTITY_KEY
12  1min  cold-lot-exposed  L-101 (yoghurts): 16 min above 6 °C, from the reading of 2026-12-09T10:16:00Z to the one of 2026-12-09T10:31:00Z    L-101
11  1min  cold-lot-exposed  L-102 (minced meat): 2 min above 4 °C, from the reading of 2026-12-09T10:16:00Z to the one of 2026-12-09T10:16:00Z  L-102
```

- **Both were decided at the 10:32 run**: L-102 had left, and L-101 had passed its 15 minutes —
  16, by what the export attests. A decision says what was sure when it was made: the later
  readings bring L-101 to 25, and decide nothing again. L-103 (apples, 12 °C), L-104 (put in at
  10:48) and L-105 (gone at 10:05) owe nothing.
- **A lot is decided within about a minute** of the run that made its exposure sure, even when
  that run brought no new reading.
- **A new reading re-evaluates every row of its room**, as a change in a joined table does.
- **Another span** (one added, removed or changed) raises no decision itself. The processes on the
  entity decide from the next change of a row.

### Its refusals

Each names the span and its key. Nothing is applied.

```console
$ lm entity apply -f docs/apps/demo/entities/82-refused-span-when.yaml
Error: API error 400: spans.exposed.when: 'temperature_c > max_c' is not a condition on a reading — write column>number or column>{column of the row} (>, >=, <, <=, =)
```

The others:

- `spans.<name>.readings: '…' is another Entity's view — a span reads a table a connector writes`.
- `spans.<name>.on: one column of the row, equal to one of the readings`, or `'…' is not a column
  the sources fuse`.
- `spans.<name>.at_most: '…' — write a duration such as 15m, 2h or 1d`.
- `spans.<name>.from: '…' is not a column of the entity`, `spans.<name>: from and to are the same
  column`.
- `spans.<name>.when: '…' is not a column of the row`; at apply, `… is a text column of <table> — a
  reading is compared as a number`, `spans.<name>.at: … is not a timestamp of <table>`, and
  `spans.<name>: … is a date, not an instant of the row — a span counts minutes between two
  timestamps`.
- `spans.<name>: '<name>_minutes' collides (case-insensitively) with another column of the
  entity`; `spans: '…' is not a span name (…)`: at most 51 characters.
- `spans.<name> is required to carry readings, on, at, at_most, from and when — … is missing`;
  `spans.<name>.<key> is not a key of a span (…)`; `spans: at most 8 spans`.

## Refusals

Apply refuses with the exact problem. The ones an integrator meets first, each with a file under
`docs/apps/demo/entities/`:

```
$ lm entity apply -f docs/apps/demo/entities/60-refused-no-match-column.yaml
Error: API error 400: source 't_acme_desk_crm' does not map the match column: code
$ lm entity apply -f docs/apps/demo/entities/61-refused-case-collision.yaml
Error: API error 400: canonical column 'email' conflicts with 'Email' across sources (case-insensitive collision); use one consistent case
$ lm entity apply -f docs/apps/demo/entities/62-refused-reserved.yaml
Error: API error 400: source 't_acme_desk_erp': canonical column '_src' is reserved
$ lm entity apply -f docs/apps/demo/entities/65-refused-missing-table.yaml
Error: API error 409: source relation "connector.t_acme_desk_nowhere" does not exist — the entity fuses tables its source connectors create; run the source connectors first, then apply again
```

The last one is a `409`, not a `400`: the manifest is fine, the world is not ready for it yet.

| Refusal | Meaning | Fix |
|---|---|---|
| `kind must be 'Entity'` | wrong or missing `kind` | `kind: Entity` |
| `name must be a simple identifier (letters, digits, _) — it becomes the SQL view name v_<name> advertised to the chat: …` | the name flows into SQL and the chat | rename |
| `name has 62 characters; at most 61 — its view v_<name> must fit PostgreSQL's 63-byte names` | PostgreSQL would cut the view's name short | shorten the name |
| `match must declare at least one column` | an entity needs a key to fuse on | declare the `match` column, or a [`resolution:`](entities-resolution.md) block |
| `match declares a duplicate column (case-insensitive): …` | the same key listed twice | remove the duplicate |
| `sources must have at least one source` / `source '…' map must have at least one column` | an entity fuses real tables | declare table + map |
| `source '…': canonical column '…' is reserved` | the name is one of the [reserved names](#the-manifest) | pick another canonical name |
| `source '…' maps duplicate canonical column (case-insensitive): …` | two source columns feeding one canonical column in the same source | keep one |
| `canonical column '…' conflicts with '…' across sources (case-insensitive collision); use one consistent case` | `email` vs `Email` would silently become two SQL columns | one consistent spelling |
| `source '…' does not map the match column: …` | every source must produce the match column, same case — else its rows could never be matched | add it to that source's `map` |
| `scope must be lowercase, start with a letter, then letters/digits/_/- (max 41): …` | a scope is a Keycloak role name — the same rule as connector scopes, see [Scopes](rag/scopes.md) | rename the scope |
| `'zone' is not a time zone: "…"` / `'zone' must name a region, not an offset: "…"` | a `zone:` the hub does not read, or an offset such as `+02:00` | a region name: `Europe/Paris`, `America/New_York`, `UTC` |
| `unknown key(s) in the manifest: …` | a key `kind:Entity` does not honor — `scope:` for `scopes:` | the message lists what it honors |
| `columns references unknown canonical column '…' (known: …)` | grounding for a column that does not exist — almost always a typo | use a canonical name |
| `column '…' has a blank allowed value` / `… has an allowed value with leading/trailing whitespace …` | a domain value that can never match makes the guard lie | trim or remove it |
| `points[0].lat: column '…' is text, a point needs a number — parse it at the door (parse-coordinates)` | a point's column is not a number in the fused view | read the coordinates with [`parse-coordinates`](connectors/transformers.md#parse-coordinates-gps-points-typed-by-several-tools), then re-apply |
| `points[0].lat '…' is not a canonical column of the entity` / `points[0]: 'lat' and 'lon' must be two different columns` / `points: at most 8 (got …)` | a point the manifest cannot hold | name two canonical columns, latitude first |
| `409 source relation "…" does not exist — … run the source connectors first` | a `sources[].table` no connector has created yet (bound to scopes: a 403, below, until one of your connectors registers it) | run the source connector, then re-apply |
| `400 source table … is not a table a connector writes …` | a `sources[].table` or `joins[].table` that is one of the hub's own tables (bound to scopes: the 403 below) | name a `t_…` table, a REST target, or another entity's `v_…` view |
| `409 … is entity …'s view, and no entity … is applied: apply entity … first` | a `v_…` source or lookup whose entity is not applied — or one in scopes you do not hold | apply that entity first, then this one |
| `403 scope not granted`, at apply | you are bound to scopes, and a `sources[].table` or `joins[].table` has a writer that lacks one of this entity's `scopes:`, or no connector of your tenant writes it yet | keep this entity's `scopes:` among those of every connector writing the table, or ask a tenant-wide integrator to apply it |
| `400 … is entity …'s view, scoped [...]: this entity's scopes [...] must be among them` | this entity declares a scope the entity it reads does not carry: that scope's users would read its rows | keep this entity's `scopes:` among the other's, or leave them out |
| `400 source table …: column "…" does not exist — check the sources[].map keys …` | a `sources[].map` key the physical table does not have: a typo, or a column renamed upstream since the last apply | fix the key to the column the connector creates, then re-apply |
| `409 entity … would not hold a column a row process reads: …` | the new definition drops a column an enabled [process](apps/processes.md#watch-an-entity) on the entity's view reads | keep the column; or apply the process again without it, or disable it, first |
| `409 entity … would not hold a column a workflow watches: …` | the new definition drops the status, key, order or due date column of an enabled workflow on the entity's view | keep the column, or disable or delete the workflow first |

### What watches the entity

A process or a workflow on the entity's view reads its columns. An apply is refused, `409`, as long
as an enabled process or workflow reads a column the view would not return: one the apply drops, or
one already missing, even when the apply changes nothing. Nothing is applied. The refusal names each
one you see, and the column; one refusal names them all:

```text
$ lm entity apply -f docs/apps/demo/entities/67-refused-customer-without-city.yaml
Error: API error 409: entity AcmeCustomer would not hold a column a row process reads: process lyon-customer reads 'city' in spec.when — keep the column in the entity, or first apply it again without it, or disable it
$ lm entity apply -f docs/apps/demo/entities/68-refused-customer-without-segment.yaml
Error: API error 409: entity AcmeCustomer would not hold a column a workflow watches: workflow acme-customer-segment watches 'segment' — keep the column in the entity, or disable or delete the workflow first
```

The process is `processes/30-lyon-customer.yaml`, which reads `city`; the workflow is
`workflows/30-customer-segment.yaml`, whose status column is `segment`.

- **A process** is judged on every column it reads: its `when` lines and the `{column}` they compare
  with, its bands' lines, its messages, `fields` and its key.
- **A workflow** is judged on its status, key, order and due date columns.
- **In a scope you do not hold,** a process refuses the apply too, without its name:
  `entity AcmeCustomer would not hold a column a row process reads; it must be applied by an
  integrator who holds every scope of its processes`. Only an integrator holding its scope sees
  which one.
- **Disabled,** it never blocks the entity. Enabling it is refused, `409`, until the entity holds the
  column again or it is applied again without it.
- **On a shared entity,** another tenant's process or workflow never refuses the apply. The apply
  disables it, and that tenant reads why in `lm process list` or `lm workflow list`.

Here `hubadmin` applies the shared `AcmeCustomer` again without `city`. Tenant 1 runs
`lyon-customer` on it:

```console
$ lm --context hubadmin entity apply -f docs/apps/demo/entities/67-refused-customer-without-city.yaml
Applied entity "AcmeCustomer" → connector."v_acmecustomer"
$ lm process list
NAME           ON                        EMIT           ENABLED  STATE
lyon-customer  connector.v_acmecustomer  decision.lyon  false    disabled: an apply of entity AcmeCustomer disabled it: spec.when reads 'city', not a column of connector.v_acmecustomer — apply it again without it, or enable it once the entity holds it again
```

## Read API

```
lm entity get NAME [--filter COLUMN=VALUE]… [--limit N] [--offset N] [-o table|json|yaml]
```

`lm_user`. The fused rows, each with its `_conflicts` ledger (`{}` when no conflict). The name is
case-insensitive; an unknown entity is a `404`, an empty result prints `no rows`.

| Option | Effect |
|---|---|
| `--filter COLUMN=VALUE` | exact match on a column; repeatable (AND). A name that is not a column is refused: `Error: API error 400: filter _conflicts is not a column of AcmeCustomer; filterable columns: code, name, city, segment, credit_limit, email` |
| `--limit N` | 1..1000, default 100; a full page prints `note: result hit the limit` on stderr |
| `--offset N` | skip N rows, to page further |

How a value reads and filters depends on the column's type:

- A [date column](entities-types.md) reads as its UTC instant, `2026-07-01T14:30:00Z`, or as its
  day, `2026-07-02`.
- `--filter due=2026-07-01` on a date column is equal as an instant: the day's midnight in the
  entity's [zone](entities-types.md#the-businesss-day), UTC without one. A view's filter is always UTC.
- A [number column](entities-types.md) is equal by value: `--filter amount=1500.00` finds `1500`.
- Every other column is text, and `--filter` matches it exactly.
- A timestamp held as text reads in UTC, `2026-07-01 00:00:00+00`, whatever zone the hub runs in.

- A scope-bound user who holds none of the entity's scopes gets `403 scope not granted`
  (see [Scopes](rag/scopes.md)).
- `lm` refuses a column filtered twice.
- A `resolution:` entity also filters by `_entity_id`, the key a search hit links to.
- For a `resolution:` entity, the history behind a row is on
  [kind: Entity — resolve](entities-resolution.md).
- From a script or another system: `GET /api/entities/{name}`, with `?<column>=value`, `?limit=`,
  `?offset=`.

### Aggregated conflicts

**Where do my entities hold a source conflict or a lookup ambiguity, across every entity I may
read?**

```
$ lm conflicts list
ENTITY        KEY     COLUMNS  SOURCES
AcmeCustomer  P-1000  name     t_acme_desk_erp,t_acme_desk_crm
AcmeCustomer  P-1002  city     t_acme_desk_erp,t_acme_desk_crm
AcmeCustomer  P-1008  city     t_acme_desk_erp,t_acme_desk_crm
```

With several entities, `--entity` narrows the list to one, and the whole `--limit` is spent on it:

```
$ lm conflicts list --entity member_a
ENTITY    KEY     COLUMNS    SOURCES
member_a  M-1001  full_name  t_scenario_member_gestion_a,t_scenario_member_portail_a
member_a  M-1003  plan       t_scenario_member_gestion_a,t_scenario_member_portail_a

$ lm conflicts list --entity no_such_entity
Error: API error 404: entity no_such_entity not found
```

An entity outside your scopes answers `403 scope not granted`, as `lm entity get` does.

`lm_user`. One row per record still in dispute, by entity then match key; `--limit N` (default 200,
up to 1000). The TUI's `:conflicts` page shows the full ledger under `d`.

- A `resolution:` entity's key is the record's entity id, or `<source table>:<source id>` while
  nothing has resolved it.
- A scope-bound user's list **omits** the entities they hold no scope for, without a `403`.
- An entity whose view cannot be read is left out; the hub log names it. The rest still answers.
- Over HTTP: `GET /api/entities/conflicts?limit=N&entity=NAME`. Without `limit`, the hub answers
  100 rows.

## Remove

```
$ lm connector delete acme-desk-erp
Error: API error 409: table connector.t_acme_desk_erp feeds entity acmecustomer — remove the entity first (lm entity delete acmecustomer)
$ lm entity delete acmecustomer
Type 'delete' to delete entity acmecustomer — its view (for every tenant if the entity is shared): delete
deleted: acmecustomer
$ lm connector delete acme-desk-erp
Error: API error 409: table connector.t_acme_desk_erp feeds entity acmecustomercrmfirst — remove the entity first (lm entity delete acmecustomercrmfirst)
$ lm entity delete acmecustomercrmfirst
Type 'delete' to delete entity acmecustomercrmfirst — its view (for every tenant if the entity is shared): delete
deleted: acmecustomercrmfirst
$ lm connector delete acme-desk-erp
Type 'delete' to delete connector acme-desk-erp (csv-file) — 11 rows of connector.t_acme_desk_erp, its run history and RAG chunks: delete
deleted: acme-desk-erp
```

The `409` names one entity at a time: delete each entity that reads the table, then the connector.

- `lm entity delete` (`lm_admin`) drops the view, the manifest and every search index over the
  entity. Questions can no longer read it. The prompt names the search indexes when there are some.
- **An entity belongs to the tenant that applied it:** deleting it touches that tenant only. One applied
  from `hubadmin` is shared: deleting it removes it for every tenant.
- In a script, pass `--force`; without it and without a keyboard nothing is deleted:
  `aborted: no confirmation read (EOF) — pass --force in a script`.
- A scope-bound integrator must hold **all** the entity's scopes. An unknown name is a `404`.

## Several hub nodes

You can run the hub on more than one machine. Apply or delete an entity on any of them: the others follow, with no
restart.

- It takes **a few seconds** (3 by default). In that time another machine still shows the old entity.
- Add a source to an entity: processes on the other machines react to that source's changes from then on. A change that
  arrives during those seconds, on a machine that has not caught up, does not trigger them.
- If an entity cannot be read, the machine keeps the last one it could read, and the log says which.
- To change the delay, set `lumnik.entity.registry.refresh-every`, for example `1s`.

## How to…

### Hide a column from an audience

A salary is for HR. The rest of the employee record is for everyone. Give each audience its own
entity over the same table.

The connector carries the `hr` scope only:

```yaml
--8<-- "docs/apps/demo/sources/90-hr-employees.yaml"
```

The HR entity maps every column:

```yaml
--8<-- "docs/apps/demo/entities/80-employee.yaml"
```

The staff entity reads the same table without the salary:

```yaml
--8<-- "docs/apps/demo/entities/81-directory.yaml"
```

The file is `docs/apps/demo/data/hr-employees.csv`.
[Landing the sources](apps/demo-desk.md#landing-the-sources) copies it with the rest of the demo.

```
$ lm apply -f docs/apps/demo/sources/90-hr-employees.yaml
Applied connector "hr-employees" — 1 endpoint
$ lm connector run hr-employees
run scheduled: 76a3ebe9-80c5-4446-9eda-aafce813129c
```

Wait until `lm run list` shows the run `Completed`. Then apply both entities:

```
$ lm entity apply -f docs/apps/demo/entities/80-employee.yaml
Applied entity "Employee" → connector."v_employee"
$ lm entity apply -f docs/apps/demo/entities/81-directory.yaml
Applied entity "Directory" → connector."v_directory"
```

A user who holds `scope:staff` reads the directory. The salary is not in it:

```
$ lm --context staff entity get directory
CODE   NAME           DEPARTMENT  _CONFLICTS
E-101  Alice Martin   Sales       {}
E-102  Bruno Lefevre  Support     {}
E-103  Chloe Durand   Sales       {}
$ lm --context staff entity get employee
Error: access refused (403): scope not granted
```

A user who holds `scope:hr` reads the salary:

```
$ lm --context hr entity get employee
CODE   NAME           DEPARTMENT  SALARY  _CONFLICTS
E-101  Alice Martin   Sales       4200    {}
E-102  Bruno Lefevre  Support     3900    {}
E-103  Chloe Durand   Sales       4600    {}
```

A view of the `staff` scope shows the directory. A view that asks for the salary is refused:

```
$ lm --context staff view -f docs/apps/demo/views/70-directory.yaml
Staff directory

code   name           department
E-101  Alice Martin   Sales
E-102  Bruno Lefevre  Support
E-103  Chloe Durand   Sales
$ lm --context staff view -f docs/apps/demo/views/71-refused-salary.yaml
Error: API error 400: column 'salary' is not in the 'staff' schema for table connector.v_directory — fix the column name or add it to the scope's entity
```

The chat of a `staff` user answers from `Directory` only. It has no salary to read. `lm ask` needs
`lm_integrator`, so try it with an integrator account bound to `scope:staff`:

```
$ lm --context staff-integrator ask "What is Alice Martin's salary?" --scope staff
I can't answer that from the data available for this scope — the question doesn't map to the declared schema.
$ lm --context staff-integrator ask "Who works in Sales?" --scope staff
There are 2 people who work in Sales. Their names are Alice Martin and Chloe Durand.

  NAME
  Alice Martin
  Chloe Durand
  2 rows returned

  SQL: SELECT name FROM (SELECT "code", "name", "department" FROM connector."v_directory") AS "v_directory" WHERE department = 'Sales'
LIMIT 500
```

Three rules keep the salary hidden:

- **Keep the `staff` scope off every connector that writes the table.** With it, `staff` reads the
  whole table. This holds for a later scope change too. `lm connector get hr-employees` lists
  the scopes under `tags:`.
- **Give every staff user a `scope:staff` role.** A user with no `scope:*` role reads the whole
  tenant, salaries included. See [Scopes](rag/scopes.md).
- **Apply `Directory` as an `lm_admin` who holds no scope.** One bound to `hr` is refused:
  `Error: access refused (403): scope not granted`.

### See which source said what, on one record

```
$ lm view P-1008 -f docs/apps/demo/views/10-customers.yaml
Clients ACME / P-1008

  Code client        P-1008
  Raison sociale     Filtration Lyon 1008
  Ville              Lyon
  Segment            GOLD
  Encours autorisé   1596

  (!) Ambiguïtés et divergences
  Ville   t_acme_desk_erp «Lyon» · t_acme_desk_crm «Villeurbanne»
```

**Result:** the record's ledger, rendered under *Ambiguïtés et divergences* ("ambiguities and
divergences"); a record with neither ends with *✓ aucune ambiguïté ni divergence* instead. The
view is [`kind: View`](apps/views.md), one file over the entity.

### Give the fusion a third opinion

Add a third entry to `sources[]` — a legacy table, a Kafka topic's `t_*` — mapping the match
column and whatever else it knows. **Result:** columns only that source has appear in the shape;
a three-way disagreement lists three entries in the ledger; the source that wins one column has
no claim on another.

## Troubleshooting

| Symptom | Cause | Gesture |
|---|---|---|
| `404` on `lm entity get NAME` (or `GET /api/entities/{name}`) | no entity by that name has been applied (lookup is case-insensitive, so casing is not it) | check the name against what `apply` reported, or apply the manifest |
| `Error: access refused (403): scope not granted` on a read | you hold none of the entity's `scopes` | ask an integrator to grant one of those `scope:` roles |
| apply refused `409`: `source relation … does not exist` | a `sources[].table` does not exist yet — that source connector never ran | run the source connector, then re-apply |
| apply refused `409`: `this name is already taken on this hub: choose another` | another tenant holds an entity of that name | choose another name ([who owns a manifest](security/role-management.md#on-a-hub-with-several-tenants)) |
| apply or delete refused `403`: `deployment-wide: this hub serves several tenants, …` | on a hub with several tenants, only `lm_superadmin` writes entities | add `lm_superadmin` to your roles ([several tenants](security/role-management.md#on-a-hub-with-several-tenants)) |
| `lm connector delete` refused `409`: `table … feeds entity …` | the interlock — the entity still fuses that table | `lm entity delete <name>` first |
| a row you expected is missing from the fusion | its match column is `NULL` in that source — excluded by construction | give it a key at the source, or accept that it cannot be matched |
| the wrong system's value shows | source order is the priority, per column | reorder `sources[]`; the other value is in `_conflicts` either way |
| a number is a string (`"500"`) | every value reads as a string; the column orders as a number only when every source holds a number | type the CSV column with [`parse-number`](connectors/transformers.md#parse-number-numbers-are-1-23456-or-123) (its table is created again, as for a date), then `lm entity apply` — see [Numbers across sources](entities-types.md) |
| ids or amounts sort as text (`100` before `12`) | one source holds the column as text | the same: every source must hold a number |
| a date is a string, or two sources "disagree" on the same day | one source holds the date as text (a CSV left as written) | type that column with [`parse-date`](connectors/transformers.md#parse-date-dates-are-31122019): [four steps](entities-types.md#type-it-at-the-door-four-steps), its table is created again |
| an entity is missing from `lm conflicts list` | you hold none of its `scopes`, or its view is gone or fails when read | check your grants, or the hub log for "compiled view missing" / "compiled view unreadable" |
| entity applied fine, but chat cannot discuss it | no `scopes` declared | add `scopes:` and re-apply; apply rediscovers the cards for you |
| `403` with an **empty body** | you do not hold the role the command requires (`lm_admin` for apply and delete, `lm_user` for reads) | no `lm` command lists your roles: `GET /api/bff/v1/me` returns them under `roles` |

## See also

- [kind: Entity — resolve](entities-resolution.md) — when the systems share no key: rules, review, corrections
- [The demo desk](apps/demo-desk.md) — the sources every screen here reads, and the hand count
- [kind: View](apps/views.md) — see the fused entity; the detail shows one record's ledger
- [WOW demo](wow.md) — the full fusion walkthrough, two legacy sources to one Customer
- [Ask honesty — the guards](transparency/ask-honesty.md) — what the `columns:` grounding feeds
- [Scopes](rag/scopes.md) — the boundary the read API answers within
- [CLI & TUI reference](cli/lm-reference.md) — `lm conflicts list` and the `:conflicts` screen
