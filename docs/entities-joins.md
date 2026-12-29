# Entities — joins

> A product references its category. A join brings the category's fields onto each product,
> without merging products and without adding a row.

## Fuse or join

| | **Fuse** (`match` + `sources[]`) | **Join** (`joins[]`) |
|---|---|---|
| The question | several systems describe the *same* object | one object *references* another |
| Example | the ERP's customer and the CRM's customer | a product and its category |
| Rows | merged into one per `match` key | never merged, never multiplied |
| Disagreement | kept in `_conflicts` | none: a lookup is not an opinion |

`match: [category_id]` is **not** a join: it would merge every product of a category into one row.

## The case

Four products, and a category table with a gap and a duplicate:

```csv
--8<-- "docs/apps/demo/data/m_product.csv"
```

```csv
--8<-- "docs/apps/demo/data/m_product_category.csv"
```

The entity declares the category table as a lookup:

```yaml
--8<-- "docs/apps/demo/entities/30-product-with-category.yaml"
```

Land and apply. The manifests read `acme-catalogue/` in your tenant's folder of the hub's
[local root](connectors/csv.md#local-the-hubs-disk-not-yours): `/tmp/drop/1/` on the self-host stack, once
`LUMNIK_CSV_LOCAL_ROOT=/tmp/drop` is set in `.env` and `deploy/selfhost/up.sh` run again (with `--build` if the stack runs from source):

```bash
docker compose -f docker-compose.selfhost.yml exec hub mkdir -p /tmp/drop/1/acme-catalogue
docker compose -f docker-compose.selfhost.yml cp docs/apps/demo/data/. hub:/tmp/drop/1/acme-catalogue
lm apply -f docs/apps/demo/sources/40-products.yaml
lm apply -f docs/apps/demo/sources/50-product-categories.yaml
lm connector run products && lm connector run product-categories
lm entity apply -f docs/apps/demo/entities/30-product-with-category.yaml
```

Wait for both runs to read `Completed` in `lm run list` before the entity apply.

## The result

```
$ lm entity get ProductWithCategory
PRODUCT_ID  CATEGORY_ID  PRODUCT_NAME  CATEGORY_NAME  CATEGORY_DESCRIPTION        _CONFLICTS
P1          C1           Pump 50       Pumps          Centrifugal and gear pumps  {}
P2          C1           Pump 80       Pumps          Centrifugal and gear pumps  {}
P3          C9           Spare gasket                                             {}
P4          C2           Valve DN15                                               {"category_name": [{"src": "t_product_categories", "value": "Valves"}, {"src": "t_product_categories", "value": "Valves (old)"}], "category_description": [{"src": "t_product_categories", "value": "Ball valves"}, {"src": "t_product_categories", "value": "Superseded listing"}]}
```

| The lookup has, for the key | The joined columns | `_conflicts` |
|---|---|---|
| no row (P3, category `C9`) | empty; the product is **kept** | nothing: an absence is not an opinion |
| exactly one row (P1, P2) | that row's values | nothing |
| **several rows** (P4, category `C2` listed twice) | empty, even when the rows are identical | every row, per column: the ambiguity is shown, never guessed |

`lm view` shows a lookup ambiguity under *Ambiguïtés et divergences*, and `lm conflicts list`
lists it with the source conflicts.

## The manifest's `joins[]`

| Field | Meaning |
|---|---|
| `table` | the lookup's table in the `connector` schema; not also a source. It may be another Entity's view, `v_<name>`. When `to` is that entity's match key, a change in it reaches the processes on this entity ([A change in a joined Entity](#a-change-in-a-joined-entity)) |
| `from` | a column of the fused entity: the value looked up |
| `to` | a column of the lookup table: the key it is matched on |
| `map` | `lookup column: new column`; a new name must not collide with another column |

- Joined columns are readable, filterable, askable and exportable like any other.
- A join reads only the fused entity's columns: joins cannot chain.
- On a [`resolution:`](entities-resolution.md) entity, joins read the resolved rows.

| `lm entity apply` refuses | When |
|---|---|
| `400` | `from` is not a column of the entity, a joined name collides, or the lookup is also a source |
| `400` naming the table and column | `to` or a `map` key is not in the lookup table |
| `409` *run the source connectors first* | the lookup table does not exist yet |

??? note "How keys are compared"
    Keys match as written. A plain number matches by value: `1000021` = `1000021.0`, `1.5` = `1.50`.
    Nothing else is folded: `01` ≠ `1`, `C1` ≠ `c1`. When both sides are dates or times, a date
    matches every time of its day.

To bring a metric's values instead of a table's, see [Entities — join a metric](entities-metric-joins.md).

## When a joined row changes

A [Process](apps/processes.md#watch-an-entity) on a joined entity reads the joined columns too. So a change in the joined table
can make it decide.

### A change in a lookup

An Entity can enrich its rows from a lookup table (`joins:`): a register of instruments beside the
results, for instance. A change in the lookup re-evaluates **every fused row it reaches**, and each
that enters the rule decides. A recalibration in the register re-evaluates every result of that
instrument: those measured after it ran out decide, those already decided before stay silent.

```yaml
spec:
  scope: lab
  on: { event: data.row.changed, table: connector.v_labresult }
  when: [ "measured_at>{calib_valid_until}" ]   # the date is the register's, the result is the other table's
  emit: { type: decision.out-of-calibration, message: "{result_id} was measured out of calibration", key: result_id }
```

- **How many rows:** as many as the lookup row reaches. Nothing caps it.
- **When the decisions come:** not at once. They appear in `lm inbox` as the background work
  progresses. The hub log says when it is over:
  `process fan-out done: process 'out-of-calibration', … 42317 keys reached`.
- **If the database is down** when the lookup row changes, the hub log says the change was not
  queued (`could not be queued — its fused rows are NOT re-evaluated`). Save the lookup row again.
- **A restart is safe.** The work resumes. A row is never decided twice for the same change.
- **The lookup key:** a lookup row without a key, or deleted, reaches nothing. A lookup row whose key
  changed reaches the rows of its new key only.
- **Speed:** the hub builds an index by itself first. Until it is ready the work waits. Nothing is lost.
- **Join keys it can serve:** text, numbers, and two dates or two timestamps. A date or a timestamp
  joined to a **text** column is refused at apply:
  `an index on connector.t_results cannot serve this key: … — join the two columns as text, as numbers, or as two dates or two timestamps`.
  Give both columns the same kind.
- **A process switched off** does not decide. Its work waits until you turn it on again.

### A change in a joined Entity

A join may read another Entity's view (`v_<name>`): a meeting beside its room's latest CO₂ reading. The
reading is the room's (`DeskRoom`, see [A stream of readings](entities-readings.md#a-stream-of-readings-latest_by)); the
decision is the meeting's. A new reading of the room re-evaluates **every meeting booked in it**, as a
change in a lookup does:

```yaml
--8<-- "docs/apps/demo/entities/87-meeting.yaml"
```

```yaml
--8<-- "docs/apps/demo/processes/84-meeting-stale-air.yaml"
```

Three meetings (`acme-desk/meetings.csv`, read by `docs/apps/demo/sources/92-meetings.yaml`), two in
R-101; the rooms' readings of [A stream of readings](entities-readings.md#a-stream-of-readings-latest_by):

```text
--8<-- "docs/apps/demo/data/meetings.csv"
```

The files are the [demo desk](apps/demo-desk.md#landing-the-sources)'s, in `acme-desk/`: land them, with the first readings of
the rooms.

```bash
for n in 91-room-co2 92-meetings; do lm apply -f docs/apps/demo/sources/$n.yaml; done
for n in room-co2 meetings; do lm connector run acme-desk-$n; done
```

Once both runs read `Completed` in `lm run list`:

```console
$ lm entity apply -f docs/apps/demo/entities/85-room.yaml
Applied entity "DeskRoom" → connector."v_deskroom"
$ lm entity apply -f docs/apps/demo/entities/87-meeting.yaml
Applied entity "DeskMeeting" → connector."v_deskmeeting"
$ lm entity get DeskMeeting
MEETING  ROOM   ORGANISER  STARTS_AT             CO2_PPM  MEASURED_AT           _CONFLICTS
M-1      R-101  Ada        2026-12-09T09:30:00Z  950      2026-12-09T09:05:00Z  {}
M-2      R-101  Linus      2026-12-09T10:00:00Z  950      2026-12-09T09:05:00Z  {}
M-3      R-102  Grace      2026-12-09T09:30:00Z  600      2026-12-09T09:04:00Z  {}
$ lm process apply -f docs/apps/demo/processes/84-meeting-stale-air.yaml
Applied process "meeting-stale-air" → table connector.v_deskmeeting, emits decision.meeting-stale-air
warning: managed index on connector.t_acme_desk_meetings is pending; Entity Process reads may be slower until it is ready
$ lm inbox --process meeting-stale-air
ID  WHEN  PROCESS  MESSAGE  ENTITY_KEY
```

R-101 reads 1010 ppm at 09:10:

```bash
docker compose -f docker-compose.selfhost.yml cp docs/apps/demo/data/room-co2-next.csv hub:/tmp/drop/1/acme-desk/room-co2.csv
```

The run lands the reading; the two meetings in R-101 decide, M-3 does not:

```console
$ lm connector run acme-desk-room-co2
run scheduled: 3d2aa44f-ebe7-468e-8402-fc9474ca5305
$ lm inbox --process meeting-stale-air
ID  WHEN      PROCESS            MESSAGE                                                            ENTITY_KEY
9   just now  meeting-stale-air  M-2 (Linus) in R-101: CO₂ 1010 ppm, measured 2026-12-09T09:10:00Z  M-2
8   just now  meeting-stale-air  M-1 (Ada) in R-101: CO₂ 1010 ppm, measured 2026-12-09T09:10:00Z    M-1
```

- **By its match key only.** The join reads the other Entity by its `match:` column: the one value a
  change of its row carries. A join by another column applies, but a process on it is refused
  (`docs/apps/demo/entities/88-meeting-by-reading-time.yaml`, `docs/apps/demo/processes/85-refused-meeting-by-reading.yaml`):

  ```console
  $ lm process apply -f docs/apps/demo/processes/85-refused-meeting-by-reading.yaml
  Error: API error 400: spec.on.table 'connector.v_deskmeetingbyreading' joins connector.v_deskroom by measured_at, which is not the match key of Entity DeskRoom (room): a change of DeskRoom would not name the rows it reaches — join it by room
  ```

- **Each source of the other Entity counts.** A change in any table it fuses re-evaluates the rows that
  join it; each of those tables must be one a connector fills, or the process apply is refused.
- **Not at once.** The meetings' decisions reach the inbox a few seconds after the run, as for
  [a lookup](#a-change-in-a-lookup).
- **One level.** The other Entity's own joins do not reach this one: joins do not chain.
- **Not covered:** the other Entity applied again with another match key. The rows that join it are
  re-evaluated at their next change only.

## Deliver it

A joined entity exports like any other: [Exports](apps/exports.md). The demo ships one,
`docs/apps/exports/30-product-catalogue-s3.yaml`.
