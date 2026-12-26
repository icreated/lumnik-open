# kind: Process — react

> A **declarative watcher** on ingested rows, or on a metric's results. When a row enters your
> conditions, or a group of a metric enters them, the process emits a `decision.*`
> event. It always lands in the [inbox](inbox.md). A webhook subscription carries it on to n8n,
> Make, Zapier or your own endpoint.

| | |
|---|---|
| **Kind** | `Process` — `apps.lumnik.io/v1` |
| **Trigger** | `data.row.changed` on a raw `connector.t_*` table, or on a REST connector's `ext.*` table; `metric.published` on a [materialised metric](#watch-a-metric) |
| **Conditions** | the [view filter grammar](views.md#filter-grammar), ANDed, over the table's own columns, or the metric's row |
| **Emits** | one `decision.<name>` event per row that [enters](#decided-on-entry) the conditions, or per group that enters, `{col}`-templated, fields included |
| **Commands** | `lm process apply` · `list` · `disable` · `enable` · `rm` — all need `lm_admin` |
| **Edition** | Open |

A process changes nothing and calls no one: it says, once, that a row worth a human's attention
just entered a condition, or that a group of a metric just did, in the data's own words. The complete event flow is in [How lumnik breathes](../respiration.md).

## Features

- **[Decides when a row enters.](#decided-on-entry)** An order that comes into dispute decides
  once. One that stays in dispute, or is read again, decides nothing. The orders already in dispute
  when you apply it are the starting point.
- **[Decides once for the band entered.](#a-table-of-bands)** A table of bands, highest first: a
  salesperson who jumps from no band to the top one decides once, as the top one.
- **[Decides when a group enters, on a metric.](#watch-a-metric)** A product that enters class A
  decides once, with the numbers that made it true. One already there decides nothing.
- **[Decides once a condition has held.](#held-for-a-duration)** `hold: 30m`: a room above its CO₂
  maximum for half an hour decides once; a short peak owes nothing.
- **[Decides as time passes.](#a-condition-that-reads-the-clock)** `last_seen<now-{heartbeat_minutes}m`:
  a detector that stops beating decides once, with no new file. Each subject keeps its own period.
- **[Decides on how a value moved.](../entities.md#the-reading-before-previous)** A compressor
  whose pressure rises while its flow falls decides when it happens: `pressure_rise>={rise_bar}`.
- **[One fault, one obligation.](#one-fault-one-obligation)** A site gone dark decides; its zones,
  whose Process is held by the site's, stay silent while it is dark. A zone still silent once the site
  is heard again decides then.
- **[Names the members that put a group there.](#the-members-that-put-it-there)** A zone's
  decision lists its silent detectors, each with its last heartbeat: the technician goes to a
  detector, not to a zone.
- **[Decides on time spent in a condition.](../entities.md#time-in-a-condition-spans)** The Entity
  counts the minutes a stream of readings spent above a limit within each row's interval;
  `exposed_minutes>{tolerance_minutes}` reads them. Each lot exposed beyond its own tolerance decides.
- **[Conditions in the view grammar.](#the-manifest)** `status=EN LITIGE`, `amount>1000`,
  `city~lyon` — validated at apply against the trigger table.
- **[The row's own words.](#message-templating)** `{col}` placeholders are validated at apply;
  every referenced column also rides in the event as data.
- **[Refused at apply, never silent at fire time.](#refusals)** Each refusal is a `400` that
  names the fix.
- **[Reversible, and removable.](#turn-a-process-off)** `lm process disable` stops it firing and
  keeps the manifest; `lm process rm` removes it.
- **One broken process stops alone.** A process whose table vanished is skipped; the others keep
  firing.
- **[Delivery is a subscription.](#delivery-is-opt-in)** The inbox always has the decision;
  a webhook has it once one is registered.

## Quickstart

!!! note "Every screen on this page reads the demo desk that ships with the repo"
    An order book whose export arrives every morning, under `docs/apps/demo/`. Land it first —
    [The demo desk](demo-desk.md#landing-the-sources) has the commands.

The process watches the desk's orders through the `DeskOrder` [Entity](../entities.md), matched on
the order number: the export is a CSV, which declares no key, so the Entity is what keeps one order
one order from one export to the next. Land the typed orders and apply the Entity first:

```
$ lm apply -f docs/apps/demo/sources/31-orders-typed.yaml
Applied connector "acme-desk-orders-typed" — 1 endpoint
$ lm connector run acme-desk-orders-typed
run scheduled: 06a808c5-609c-4cee-a25e-e0ffcaef8518
$ lm entity apply -f docs/apps/demo/entities/56-order.yaml
Applied entity "DeskOrder" → connector."v_deskorder"
```

```yaml
--8<-- "docs/apps/demo/processes/10-litige.yaml"
```

```
$ lm process apply -f docs/apps/demo/processes/10-litige.yaml
Applied process "litige-ouvert" → table connector.v_deskorder, emits decision.litige-ouvert
warning: managed index on connector.t_acme_desk_orders_typed is pending; Entity Process reads may be slower until it is ready
$ lm process list
NAME           ON                     EMIT                    ENABLED  STATE
litige-ouvert  connector.v_deskorder  decision.litige-ouvert  true     observing
$ lm inbox
ID  WHEN  PROCESS  MESSAGE  ENTITY_KEY
```

Nothing fired: the two orders already in `EN LITIGE` were there before the process. The apply read
every order once, silently, before it answered: what is in dispute then is its starting point
([Decided on entry](#decided-on-entry)). Now load **day 2** — the next morning's export, with one
new order in dispute:

```
$ docker compose -f docker-compose.selfhost.yml cp docs/apps/demo/data/acme-orders-day2.csv hub:/tmp/drop/1/acme-desk/acme-orders.csv
$ lm connector run acme-desk-orders-typed
run scheduled: 46824174-ef4a-4f45-a93f-3b7875620c54
$ lm run list --connector acme-desk-orders-typed
ID        CONNECTOR               ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE          EVALUATED
46824174  acme-desk-orders-typed  default   Completed  13  13   0        0             2026-12-05 00:17  2026-12-05 00:17  2026-12-05 00:17  yes
aff167f5  acme-desk-orders-typed  default   Completed  12  12   0        0             2026-12-05 00:16  2026-12-05 00:16  2026-12-05 00:16  —
```

(`hub` is the hub's service in the self-host stack; the file goes on the hub's disk.)
Thirteen rows read, one of them new. A few seconds later:

```
$ lm inbox --process litige-ouvert
ID  WHEN      PROCESS        MESSAGE                                                ENTITY_KEY
12  just now  litige-ouvert  Commande SO-000013 du client P-1007 en litige — 860 €  SO-000013
```

One decision for the one order that entered. `ENTITY_KEY` is its number (`key: order_no`).

**The run's decisions, without guessing when.** A run ends a few seconds before its rows are
evaluated. `lm run get --wait-evaluated` waits until the processes reading the run's table when it
started have read them: a process on that table, or on an Entity that fuses it.

```
$ lm run get 46824174 --wait-evaluated
ID        CONNECTOR               ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE          EVALUATED
46824174  acme-desk-orders-typed  default   Completed  13  13   0        0             2026-12-05 00:17  2026-12-05 00:17  2026-12-05 00:17  yes
```

Once `EVALUATED` reads `yes`, an empty inbox means no decision, not "not yet". A process on another
table changes nothing here: apply, enable or disable one during the run, and the run still reads `yes`.

While a process reads its [starting point](#decided-on-entry), or the minute's pass of a process
that [reads the clock](#a-condition-that-reads-the-clock), `EVALUATED` stays `no`. It turns `yes`
once that read is over. `lm process list` shows a read that does not end, and `--wait-evaluated`
then waits until its `--timeout`.

`--wait-evaluated` exits `1` when the hub cannot tell:

- no enabled process reads the run's table;
- one that does was applied, removed, enabled or disabled during the run.

No process reads the raw `acme-desk-orders` table:

```
$ lm connector run acme-desk-orders
run scheduled: 3b14e0e3-efc3-41b1-8306-94c3941acef0
$ lm run get 3b14e0e3 --wait-evaluated
Error: the hub cannot say whether kind:Process evaluated run 3b14e0e3-efc3-41b1-8306-94c3941acef0: no enabled Process reads its table, one that does changed since the run started, or the run predates the hub recording it — the decisions it made are in the inbox (lm inbox), and the connector's next run can be waited for
$ echo $?
1
```

Asking again about the same run gives the same answer. Two gestures work:

- read the inbox: the run's decisions are there whatever the answer;
- run the connector again, and wait for that run.

A process on an Entity that only joins the run's table ([a lookup](#a-change-in-a-lookup)) is not
waited for: its decisions reach the inbox a little later, and `--wait-evaluated` does not wait for
them. A run on that table with no other process reading it exits `1`.

A run whose endpoint names no table is judged against every process of the tenant on rows,
whatever table it reads. A process changed anywhere in the tenant makes that run unknown.

A [Process on a metric](#watch-a-metric) reads no run's rows: `--wait-evaluated` does not wait for
it. It decides once the metric's new result is published: wait until `lm metric get` shows that
result (its `computed` or `coverage` line), then read the inbox.

**What a webhook receives.** The same decision, as JSON. `fields` carries the columns the message
names, as data: an automation reads values, not a sentence. Add `fields:` for a value the
automation needs and the reader does not:

```yaml
  emit:
    type: decision.litige-ouvert
    message: "Commande {order_no} du client {code} en litige — {amount} €"
    key: order_no
    fields: [ordered_on]
```

```
[fake-n8n] POST /hook received:
{
  "entity": "connector.v_deskorder",
  "entity_key": "SO-000013",
  "fields": {
    "amount": 860,
    "code": "P-1007",
    "order_no": "SO-000013",
    "ordered_on": "2026-08-14"
  },
  "message": "Commande SO-000013 du client P-1007 en litige — 860 €",
  "process": "litige-ouvert"
}
```

`ordered_on` is in the payload, not in the inbox sentence. Wiring the webhook:
[Outputs](../outputs.md#wire-a-webhook).

## The manifest

| Field | Required | Meaning |
|---|---|---|
| `metadata.name` | yes | kebab-case (`[a-z0-9-]+`), at most 112 characters; becomes the event's `process` |
| `spec.scope` | yes | the scope whose [schema card](../rag/http-api.md#schema-admin) declares `on.table`; on a metric, the metric's own scope |
| `spec.on.event` | yes | `data.row.changed` for rows, or `metric.published` for a metric's results ([Watch a metric](#watch-a-metric)) |
| `spec.on.table` | with `data.row.changed` | the table the connector fills (`connector.t_<name>`) — see [Watch the table the connector fills](#watch-the-table-the-connector-fills) |
| `spec.on.metric` | with `metric.published` | the [materialised metric](metrics.md#be-told-when-a-new-result-is-published) whose results the process watches |
| `spec.when[]` | yes (≥ 1), unless `spec.bands` | conditions in the [view filter grammar](views.md#filter-grammar), ANDed. The right-hand side may name another column of the row, [`{column}`](#compare-two-columns-of-the-same-row), or the clock, [`now-12h`](#a-condition-that-reads-the-clock) |
| `spec.hold` | no; with `spec.when` on rows | how long the `when` must [hold](#held-for-a-duration) before it decides: `30m`, `2h`, `1d`, or a number column of the row, `"{hold_minutes}m"` |
| `spec.bands[]`, `spec.default`, `spec.descent` | in place of `spec.when`, on rows | a [table of bands](#a-table-of-bands): one decision for the band entered |
| `spec.emit.type` | yes | **must start with `decision.`** |
| `spec.emit.message` | yes, unless `spec.bands` | the human sentence, `{col}`-templated. With `spec.bands`, each band carries its own |
| `spec.emit.fields` | no | columns the payload's `fields` carries besides those the message names — what an automation needs but a reader should not see; each must be a column of `on.table` |
| `spec.held_by` | no | `{ process, key }`: the parent Process whose condition holds this one's decisions, and the column holding the parent row's key — [below](#one-fault-one-obligation) |
| `spec.emit.members` | no | the members of the row's group the decision names — [below](#the-members-that-put-it-there) |
| `spec.emit.key` | no | the column whose value is the decision's `ENTITY_KEY` (`key: sample`): the document a reader recognises; a column of `on.table`. Absent, or empty on the row: the row hash — [below](#key-the-decision-by-the-document). Refused on a metric: there the key is the metric's group |

`apply` refuses a key it does not know and names it — a misspelled `mesage:` is a `400`, not a
decision with no text.

A stored process is `enabled` by default (the `ENABLED` column of `lm process list`); only
enabled processes fire. See [Turn a process off](#turn-a-process-off).

### Watch the table the connector fills

`on.table` is the table a connector fills, and `when` columns are that table's own. A table the
scope's card does not carry yet is refused. So is a table no connector writes rows into: the process
could never fire.

A row is one document only when the table keeps it by a key: a `jdbc-generic` connector's
`pk_columns`, or a REST endpoint's `unique_key`. A changed row is then updated in place, and stays
one row ([Decided on entry](#decided-on-entry)). A CSV declares no key: each changed version of a
line is a new row, which may decide again. The apply says so, and does not refuse:

```yaml
--8<-- "docs/apps/demo/processes/11-litige-table.yaml"
```

```
$ lm process apply -f docs/apps/demo/processes/11-litige-table.yaml
Applied process "litige-table" → table connector.t_acme_desk_orders, emits decision.litige-table
warning: This table has no declared key. Each changed version is observed as a new row and may decide again. Watch an Entity matched on the document's key, or declare pk_columns on a jdbc-generic connector, for stable entry semantics.
```

`10-litige.yaml` watches the `DeskOrder` Entity for that reason.

### Watch an Entity

`on.table` can be the view of a `match:` Entity: `connector.v_<entity>`. A change in any of the
Entity's source tables re-evaluates the **fused row** it belongs to. So `when` may read columns that no
single source holds: a credit limit from the ERP and a segment from the CRM.

```yaml
spec:
  scope: desk
  on: { event: data.row.changed, table: connector.v_acmecustomer }
  when: [ city=Lyon ]
  emit: { type: decision.lyon, message: "Client {name} à Lyon" }
```

The full file is `docs/apps/demo/processes/30-lyon-customer.yaml`.

- **A fused row decides when it enters the rule**, keyed by its match key. A change that keeps it
  inside decides nothing; a replay of the same event decides nothing twice.
- **Columns:** `when`, `{col}` in the message, `emit.fields` and `emit.key` are columns of the
  Entity. Without `emit.key`, the decision's key is the Entity's canonical key.
- **An Entity applied again without one of those columns** is refused, `409`, while an enabled process
  reads it: in a `when` line, a `{column}` it compares with, a band's line, a message, `fields` or the
  key. The same holds for a column already missing, even when the apply changes nothing. Nothing is
  applied. Keep the column in the Entity, or first apply the process again without it,
  or disable it. `30-lyon-customer.yaml` reads `city`; the same Entity without it:

  ```text
  $ lm entity apply -f docs/apps/demo/entities/67-refused-customer-without-city.yaml
  Error: API error 409: entity AcmeCustomer would not hold a column a row process reads: process lyon-customer reads 'city' in spec.when — keep the column in the entity, or first apply it again without it, or disable it
  ```

  A process in a scope you do not hold refuses the apply too, without its name. A disabled process
  does not block the Entity: `lm process enable` is refused, `409`, until the Entity holds the column
  again or the process stops reading it:

  ```text
  $ lm process disable lyon-customer
  process lyon-customer enabled=false
  $ lm entity apply -f docs/apps/demo/entities/67-refused-customer-without-city.yaml
  Applied entity "AcmeCustomer" → connector."v_acmecustomer"
  $ lm process enable lyon-customer
  Error: API error 409: process lyon-customer cannot be enabled: spec.when reads 'city', not a column of connector.v_acmecustomer — apply it again without it, or enable it once the entity holds it again
  $ lm entity apply -f docs/apps/demo/entities/10-customer.yaml
  Applied entity "AcmeCustomer" → connector."v_acmecustomer"
  $ lm process enable lyon-customer
  process lyon-customer enabled=true
  ```

  On a shared Entity, another tenant's process never refuses
  the hub's apply: the apply disables it, and that tenant reads why in `lm process list`.

- **Isolation:** another tenant's rows with the same key are never fused in.
- **Refused at apply:** an Entity with `resolution:` (not supported yet), an Entity one of whose
  sources or lookups no connector fills, and a match or join key the hub cannot serve (below).
- **Speed:** the hub prepares an index on each source table by itself, in the background. You
  declare nothing. Until it is ready the process works, more slowly, and the apply warns:
  `managed index on connector.t_results is pending; Entity Process reads may be slower until it is ready`.
  The warning disappears once the index exists.
- **Match keys it can serve:** text, whole numbers, and timestamps with a time zone. A decimal key,
  or a date matched with a timestamp, is refused. The refusal comes at the process apply, and at an
  Entity re-apply while a process listens on it. Make the key a text or a whole number in the Entity.
- **A change in a lookup:** see [below](#a-change-in-a-lookup). **In another Entity it joins:** see
  [A change in a joined Entity](#a-change-in-a-joined-entity).
- **An Entity that joins a metric:** a new result of the metric re-evaluates the rows of the groups
  whose figures changed. See
  [Entities — join a metric](../entities-metric-joins.md#watch-its-rows-with-a-process). A process
  may read a formula of the Entity too: its decision cites it under `COMPOSED`, with each metric it
  read ([Compose a figure](../entities-metric-joins.md#compose-a-figure-from-several-metrics)). A
  column joined from a `periods` window needs `roll`
  ([Join a period's window](../entities-metric-joins.md#join-a-periods-window)).
- **The rows already there when the process is applied** are its starting point, read once, silently
  ([Decided on entry](#decided-on-entry)).
- **Not covered:** an Entity re-applied with another match key. The process does not read its rows
  again: an order already inside under its new key decides at its next change. Turn the process
  off and on (`lm process disable`, then `enable`) to start from what is there.

The first apply warns on stderr, one line per source table:

```
$ lm process apply -f docs/apps/demo/processes/30-lyon-customer.yaml
Applied process "lyon-customer" → table connector.v_acmecustomer, emits decision.lyon
warning: managed index on connector.t_acme_desk_erp is pending; Entity Process reads may be slower until it is ready
warning: managed index on connector.t_acme_desk_crm is pending; Entity Process reads may be slower until it is ready
```

A few seconds later, the same command says only the first line:

```
$ lm process apply -f docs/apps/demo/processes/30-lyon-customer.yaml
Applied process "lyon-customer" → table connector.v_acmecustomer, emits decision.lyon
```

An Entity that matches on a decimal applies. A process on it does not
(`docs/apps/demo/entities/66-partner-by-amount.yaml`, `docs/apps/demo/processes/63-refused-decimal-key.yaml`):

```
$ lm entity apply -f docs/apps/demo/entities/66-partner-by-amount.yaml
Applied entity "PartnerByAmount" → connector."v_partnerbyamount"
$ lm process apply -f docs/apps/demo/processes/63-refused-decimal-key.yaml
Error: API error 400: an index on connector.t_due_partner cannot serve this key: it is read through trim_scale, and under row-level security PostgreSQL does not let an index serve a call to it — use a text, a whole-number or a timestamptz match key
```

#### A change in a lookup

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

#### A change in a joined Entity

A join may read another Entity's view (`v_<name>`): a meeting beside its room's latest CO₂ reading. The
reading is the room's (`DeskRoom`, see [A stream of readings](../entities.md#a-stream-of-readings-latest_by)); the
decision is the meeting's. A new reading of the room re-evaluates **every meeting booked in it**, as a
change in a lookup does:

```yaml
--8<-- "docs/apps/demo/entities/87-meeting.yaml"
```

```yaml
--8<-- "docs/apps/demo/processes/84-meeting-stale-air.yaml"
```

Three meetings (`acme-desk/meetings.csv`, read by `docs/apps/demo/sources/92-meetings.yaml`), two in
R-101; the rooms' readings of [A stream of readings](../entities.md#a-stream-of-readings-latest_by):

```text
meeting,room,organiser,starts_at
M-1,R-101,Ada,2026-12-09 09:30:00
M-2,R-101,Linus,2026-12-09 10:00:00
M-3,R-102,Grace,2026-12-09 09:30:00
```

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

R-101 reads 1010 ppm at 09:10. The run lands the reading; the two meetings in R-101 decide, M-3 does not:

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

### Compare two columns of the same row

A condition can compare a column with another column of the same row. Write the other column in
braces: `{column}`. The braces tell it from a literal, so `operator=reviewer` still compares
`operator` with the text `reviewer`.

```yaml
spec:
  scope: lab
  on: { event: data.row.changed, table: ext.lab_results }
  when:
    - "measured_at>{calib_valid_until}"   # measured after the instrument's calibration ran out
  emit: { type: decision.out-of-calibration, message: "{sample} was measured out of calibration" }
```

Quote the entry: in a YAML list, a bare `{` opens a map.

- **Operators:** `=`, `>`, `>=`, `<`, `<=`. `~` takes a text, not a column.
- **Kinds:** both columns are numbers, both are dates, or both are texts. A number against a date is
  refused at apply. A type the hub cannot order (an interval, a boolean) takes `=` against its own type.
- **Texts:** `=` on two texts is exact: `01` is not `1`. `<` and `>` read a text holding a number or a date as one.
- **Names:** the name in braces must be a column of the table. `{limit-value}` works for a column called `limit-value`.
- **Nulls:** a null on either side never matches, as for a literal: under `when`, the row is not
  inside. In a [table of bands](#which-band-a-row-is-in), such a line says nothing (`?`).
- **Dates:** a date and a timestamp compare as instants. A date is read as midnight UTC.
- **Two bounds:** conditions are ANDed. For "before the start **or** after the end", declare two processes.
- **Views:** a view filter stays literal-only. This is for processes.

### A condition that reads the clock

A reading can grow old without changing. A detector that stops beating sends nothing: no new value
says it went silent. A condition can compare a date or a timestamp with the clock: `now`, moved by a
duration. The process then decides when the clock crosses the line, with no source run.

The warehouse's fire detectors land from a CSV, `acme-desk/detectors.csv`: each one's last heartbeat
and how often it must beat. The fire panel stays the authority on alarms: the file only says when each
detector last spoke.

```yaml
--8<-- "docs/apps/demo/sources/93-detectors.yaml"
```

```yaml
--8<-- "docs/apps/demo/processes/80-detector-silent.yaml"
```

`{heartbeat_minutes}` is each detector's own period, read from its row. The file is written at 20:03,
UTC:

```text
detector,zone,last_seen,heartbeat_minutes
DET-01,Z-14,2026-12-11 20:02:04,2
DET-02,Z-14,2026-12-11 20:02:04,60
DET-03,Z-15,2026-12-11 17:03:04,60
```

```
$ lm apply -f docs/apps/demo/sources/93-detectors.yaml
Applied connector "acme-desk-detectors" — 1 endpoint
$ lm connector run acme-desk-detectors
run scheduled: 0a7da691-65ab-43a5-bb09-ab17f1bc2511
$ lm process apply -f docs/apps/demo/processes/80-detector-silent.yaml
Applied process "detector-silent" → table connector.t_acme_desk_detectors, emits decision.detector-silent
warning: This table has no declared key. Each changed version is observed as a new row and may decide again. Watch an Entity matched on the document's key, or declare pk_columns on a jdbc-generic connector, for stable entry semantics.
$ lm inbox --process detector-silent
ID  WHEN  PROCESS  MESSAGE  ENTITY_KEY
```

DET-03 has been silent for three hours: it is the starting point, and decides nothing. DET-01 must
beat every 2 minutes. At 20:04:04 its last heartbeat is 2 minutes old. No file comes. Less than a
minute later:

```
$ lm inbox --process detector-silent
ID  WHEN      PROCESS          MESSAGE                                                                                             ENTITY_KEY
3   just now  detector-silent  Détecteur DET-01 (zone Z-14) muet depuis 2026-12-11T20:02:04Z — couverture de la zone non attestée  DET-01
```

A minute later, DET-01 is still silent: nothing more.

```
$ lm inbox --process detector-silent
ID  WHEN  PROCESS          MESSAGE                                                                                             ENTITY_KEY
3   1min  detector-silent  Détecteur DET-01 (zone Z-14) muet depuis 2026-12-11T20:02:04Z — couverture de la zone non attestée  DET-01
$ lm process list
NAME             ON                               EMIT                      ENABLED  STATE
detector-silent  connector.t_acme_desk_detectors  decision.detector-silent  true     observing
```

At 20:06, DET-01 beats again: the file says `DET-01,Z-14,2026-12-11 20:06:12,2`. The run lands it, and
nothing decides: a fresh heartbeat is outside, and re-arms the detector.

At 20:08:12, its heartbeat is 2 minutes old again. Less than a minute later, it decides once more:

```
$ lm inbox --process detector-silent
ID  WHEN      PROCESS          MESSAGE                                                                                             ENTITY_KEY
7   just now  detector-silent  Détecteur DET-01 (zone Z-14) muet depuis 2026-12-11T20:06:12Z — couverture de la zone non attestée  DET-01
3   4min      detector-silent  Détecteur DET-01 (zone Z-14) muet depuis 2026-12-11T20:02:04Z — couverture de la zone non attestée  DET-01
```

DET-02 beats every hour: it is not late yet. One decision when the detector goes silent, none while
it stays so.

- **The forms.** `now`, `now-12h`, `now+3d`, `now-{column}h`. Units: `m` minutes, `h` hours, `d`
  days of 24 hours. A written number is whole: write `90m`, not `1.5h`. A `{column}` holds any
  number, `1.5` included, and must be a number column of the table.
- **Operators.** `<`, `<=`, `>`, `>=`. `=` and `~` read `now` as the text `now`. On a date or a
  timestamp, `=now` is refused: an instant is never equal to now.
- **The left column** is a date or a timestamp. A date is read as midnight UTC.
- **Empty values.** An empty timestamp, or an empty `{column}`, says nothing: the subject keeps
  where it was, as for any [empty value](#decided-on-entry). A detector that never beat does not enter.
- **Which time.** The time the row carries, never the time it landed: a heartbeat measured at 20:02
  and loaded at 20:05 is 3 minutes old at 20:05. The hub's own clock reads it. A source whose clock
  is wrong moves every judgement.
- **When it decides.** A decision lands within about a minute after the clock crosses the line. On
  a large table, set `lumnik.process.clock-sweep.every` longer
  ([Scheduled jobs](../operations/observability.md)).
- **No incident at apply.** A row already past the line when you apply the process is its starting
  point, as for any condition.
- **In a table of bands,** a clock line is a line like the others.
- **A reading too old to judge** is not a band: the Entity says how long it stays valid, and past
  that no line reads its last value. [A reading too old to judge](#a-reading-too-old-to-judge).

- **On a metric,** the clock is refused: a process on a metric decides when a result is published,
  not as time passes. Watch the rows of an Entity instead.
- **Refused at apply:** a clock against a column that is not a date or a timestamp.

  ```
  $ lm process apply -f docs/apps/demo/processes/81-refused-clock-on-text.yaml
  Error: API error 400: when: 'zone<now-1h' reads the clock, and zone is a text column — the clock compares a date or a timestamp
  ```

## What a decision on a row cites

A decision keeps what it decided on, as it was then: each value it read, the unit and the instant
that go with it, and how recent the data was. The basin's values may change tomorrow. The decision
still says what it saw.

The desk follows the pools it maintains: a CSV with each basin's last free-chlorine reading, its
unit, when the probe measured it, and the operator's minimum.

```yaml
--8<-- "docs/apps/demo/sources/94-basins.yaml"
```

The Entity says which unit and which instant go with the reading
([`unit`, `observed_at`](../entities.md#a-value-its-unit-and-when-it-was-measured-unit-observed_at)).
The probe writes its unit in each row: the source says so, and each reading is held in mg/L, the
operator's minimum's unit ([Two sources, two units](../entities.md#two-sources-two-units-units)):

```yaml
--8<-- "docs/apps/demo/entities/99-basin.yaml"
```

```yaml
--8<-- "docs/apps/demo/processes/82-basin-low-chlorine.yaml"
```

The first file (its times are UTC):

```text
basin,free_chlorine,free_chlorine_unit,measured_at,chlorine_min
B-1,1.2,mg/L,2026-12-16 21:49:29,1.0
B-2,0.9,mg/L,2026-12-16 21:50:29,0.5
```

A quarter of an hour later, B-2 reads 0.3 mg/L:

```text
basin,free_chlorine,free_chlorine_unit,measured_at,chlorine_min
B-1,1.1,mg/L,2026-12-16 22:04:31,1.0
B-2,0.3,mg/L,2026-12-16 22:05:31,0.5
```

```
$ lm connector run acme-desk-basins
run scheduled: 31a310e0-0883-4f3b-895d-16a13046bc6f
$ lm inbox --process basin-low-chlorine
ID     WHEN      PROCESS             MESSAGE                                                  ENTITY_KEY
49326  just now  basin-low-chlorine  Bassin B-2 : chlore libre 0.3 mg/L, sous le minimum 0.5  B-2
$ lm inbox get 49326
DECISION   49326 · basin-low-chlorine · 2026-12-16 23:09 · open
MESSAGE    Bassin B-2 : chlore libre 0.3 mg/L, sous le minimum 0.5
KEY        B-2
READ       free_chlorine: 0.3 mg/L · observed 2026-12-16 23:05
           chlorine_min: 0.5 mg/L
           basin: B-2
DATA AS OF 2026-12-16 23:09 (held by acme-desk-basins/default)
```

`-o json` holds the same as data, under `evidence.row`:

```
$ lm inbox get 49326 -o json | jq .evidence
{
  "row": {
    "as_of": "2026-12-16T22:09:31Z",
    "values": [
      {
        "unit": "mg/L",
        "value": 0.3,
        "column": "free_chlorine",
        "observed_at": "2026-12-16T22:05:31Z"
      },
      {
        "unit": "mg/L",
        "value": 0.5,
        "column": "chlorine_min",
        "observed_at": null
      },
      {
        "unit": null,
        "value": "B-2",
        "column": "basin",
        "observed_at": null
      }
    ],
    "as_of_held_by": {
      "endpoint": "1a611096-23d6-4b6e-a1f4-5d30008b136e",
      "connector": "a0021438-d6f4-42cf-8464-5563663b3098"
    }
  }
}
```

- **Which values.** Every column the decision reads: its lines', then its message's, then its
  `fields`'. In a [table of bands](#a-table-of-bands), the band it decides on.
- **The unit and the instant** come from the Entity's `columns:`. A column that declares none has
  `null`. A process on a table, not an Entity, cites its values with no unit.
- **An instant** reads in the reader's time zone in `lm inbox get` and the app: 22:31 UTC is 23:31 in
  Paris. `-o json` keeps it in UTC. A value that is not an instant is not shown as one.
- **`as_of`** is how recent the data was: the oldest of what the sources beneath the row attest,
  as for a [metric](metrics.md#what-data-as-of-tells-you). Here, the run that brought B-2's reading.
  A decision taken while its run is still going is dated by the run before. `null` when a source
  attests nothing yet.
- **`as_of_held_by`** is that source by its ids, never its name. `lm inbox get` names it to a reader
  who may open it.
- **`evidence.row`** sits beside `evidence.metric`'s place: a decision on a row has the first, a
  decision on a metric the second.
- **A value joined from a metric** or computed by a formula is cited once, with its definition,
  under `metrics` or `formulas`
  ([Process on an Entity joining a metric](../entities-metric-joins.md)).
- The same `evidence` reaches a [webhook](../outputs.md#wire-a-webhook) and the decisions
  [Export](exports.md)'s `evidence` column.
- A decision with no `evidence` shows its message and key only.

### The members that put it there

A zone's coverage is no longer attested when one of its detectors was not heard within its period.
The technician goes to a detector, not to a zone: `emit.members` has the decision name each one.

```yaml
--8<-- "docs/apps/demo/processes/90-fire-zone-not-attested.yaml"
```

The zone (`78-fire-zone.yaml`) and its detectors (`79-fire-detector.yaml`) are two Entities of the
`fire` scope. At 11:46:08 every detector of Z-14 is heard, except D-144, never heard; the period is 3
minutes. At 11:48:25, D-142 is heard again:

```text
detector,zone,last_heartbeat_at,heartbeat_minutes
D-141,Z-14,2026-12-13 11:46:08,3
D-142,Z-14,2026-12-13 11:48:25,3
D-143,Z-14,2026-12-13 11:46:08,3
D-144,Z-14,,3
D-151,Z-15,2026-12-13 11:48:25,3
```

At 11:49 the zone's oldest heartbeat is past its period:

```console
$ lm inbox get 16
DECISION   16 · fire-zone-not-attested · 2026-12-13 12:49 · open
MESSAGE    Zone Z-14 (Quai de chargement): coverage not attested
KEY        Z-14
READ       oldest_heartbeat: 2026-12-13T11:46:08Z
           heartbeat_minutes: 3
           zone: Z-14
           label: Quai de chargement
DATA AS OF 2026-12-13 12:48 (held by acme-fire-zones/default)
MEMBERS    FireDetector: 2 of the 4 read, 1 unknown
           detector: D-141 · last_heartbeat_at: 2026-12-13T11:46:08Z
           detector: D-143 · last_heartbeat_at: 2026-12-13T11:46:08Z
```

- **The members** are the detectors whose `zone` is the zone's, read when it decides. D-151, of
  zone Z-15, is not one of them.
- **`when`** are lines of a member, in a process line's grammar, the clock included, judged at the
  decision's instant. Without `when`, every member of the group is listed. D-142, heard again, is
  not silent. D-144, never heard, is not either: its line is unknown, never true — `1 unknown`
  counts it apart, so a member never heard is not lost from sight.
- **`order`** lists them by one column, smallest first, an empty value last; **`limit`** (1 to 100,
  20 by default) cuts the list. `2 of the 4 read` counts all the members in the lines and all those
  read; past the limit, `MEMBERS` says `the first … listed`. A group of more than 10,000 members is
  read up to 10,000, said `of the first 10000 read`.
- **Frozen with the decision.** The list is `evidence.members`. The app shows it under *Membres*;
  the decisions Export carries it in its `evidence` column, as the webhook does.

  ```console
  $ lm inbox get 16 -o json | jq .evidence.members
  {
    "read": 4,
    "entity": "FireDetector",
    "listed": [
      [
        {
          "unit": null,
          "value": "D-141",
          "column": "detector",
          "observed_at": null
        },
        {
          "unit": null,
          "value": "2026-12-13T11:46:08Z",
          "column": "last_heartbeat_at",
          "observed_at": null
        }
      ],
      [
        {
          "unit": null,
          "value": "D-143",
          "column": "detector",
          "observed_at": null
        },
        {
          "unit": null,
          "value": "2026-12-13T11:46:08Z",
          "column": "last_heartbeat_at",
          "observed_at": null
        }
      ]
    ],
    "matched": 2,
    "unknown": 1
  }
  ```

  `entity` is the members' Entity. `read`, `matched` and `unknown` are the counts `MEMBERS` shows.
  `listed` holds each member's `fields`, as `evidence.row` cites a value: its unit and `observed_at`
  come from the members' Entity's `columns:`, `null` when it declares none.

- **Members that cannot be read** — their Entity applied again without the `on` column, or removed
  since the Process — never hold the decision back: it is made, and `MEMBERS` says `not read`.
- **A Process on rows only.** A metric's group decision cites its metric; `emit.members` there is
  refused.
- **Refused at apply:** an Entity with no view in the Process's scope, and an `on` column, a line,
  a field or an `order` that is not a column of its view or of the row:

```console
$ lm process apply -f docs/apps/demo/processes/91-refused-members-field.yaml
Error: API error 400: spec.emit.members.fields names battery — not a column of connector.v_firedetector
```

## One fault, one obligation

When a site's gateway stops, every detector of the site falls silent at once: the site is dark, and
each of its zones is no longer attested. The field team needs one obligation, the site's: its zones
have nothing of their own to fix while the gateway is down. `held_by` says so on the zones' Process:

```yaml
--8<-- "docs/apps/demo/processes/92-fire-site-dark.yaml"
```

```yaml
--8<-- "docs/apps/demo/processes/93-fire-zone-held.yaml"
```

The sites (`77-fire-site.yaml`) and the zones (`78-fire-zone.yaml`, with each zone's `site`) are two
Entities of the `fire` scope. At 21:45:33 every detector is heard. Site S2 goes dark after 3
minutes; S1 may stay unheard 10:

```text
site,label,gateway,newest_heartbeat,dark_minutes
S1,Entrepot Nord,GW-1,2026-12-12 21:45:33,10
S2,Bureaux Sud,GW-2,2026-12-12 21:45:33,3
zone,site,label,oldest_heartbeat,heartbeat_minutes
Z-11,S1,Quai Nord,2026-12-12 21:45:33,3
Z-21,S2,Plateau bureaux,2026-12-12 21:45:33,3
Z-22,S2,Salle serveurs,2026-12-12 21:45:33,3
```

Three minutes later, every zone's oldest heartbeat is past its period, and S2 is dark:

```console
$ lm inbox
ID  WHEN  PROCESS         MESSAGE                                                                                        ENTITY_KEY
6   1min  fire-zone-held  Zone Z-11 (Quai Nord, site S1): coverage not attested — oldest heartbeat 2026-12-12T21:45:33Z  Z-11
5   1min  fire-site-dark  Site S2 (Bureaux Sud): no detector heard since 2026-12-12T21:45:33Z — gateway GW-2 to check    S2
```

S2 decides; Z-21 and Z-22, its zones, stay silent; Z-11, whose site is heard, decides. At 21:50:07
the gateway is back: S2 is heard, and Z-22's detectors are; Z-21's oldest one still is not:

```console
$ lm inbox
ID  WHEN      PROCESS         MESSAGE                                                                                              ENTITY_KEY
13  just now  fire-zone-held  Zone Z-21 (Plateau bureaux, site S2): coverage not attested — oldest heartbeat 2026-12-12T21:45:33Z  Z-21
6   2min      fire-zone-held  Zone Z-11 (Quai Nord, site S1): coverage not attested — oldest heartbeat 2026-12-12T21:45:33Z        Z-11
5   2min      fire-site-dark  Site S2 (Bureaux Sud): no detector heard since 2026-12-12T21:45:33Z — gateway GW-2 to check          S2
```

- **A zone is held while its site (`key: site`) is dark.** A site and its zones that go silent at
  the same minute: the site decides, the zones do not.
- **Held, a child does not move.** It stays where it was, and decides at its next evaluation once the
  parent has left its condition: a change of its row, or the clock's next pass. Z-21 above, its row
  unchanged, decided at the pass after the site was heard.
- **A child decided before its parent** keeps its decision: nothing is withdrawn.
- **Nothing holds**, and the child decides, when:
    - the parent is disabled or removed;
    - the parent is applied again under another scope, on a metric, or on an Entity matched otherwise;
    - the child row has no `key` value;
    - the parent has no row for it;
    - the parent's verdict is unknown;
    - the parent cannot be judged: its view is gone, or its key is of another type.
- **A parent with bands** holds while its row is in any band; one holding for a duration
  (`spec.hold`) holds from the moment its condition is true.
- **Refused at apply:**
    - a parent that is not applied in the same scope. One of another scope is refused as one that
      does not exist;
    - a parent on a metric or on a table: its row is found by an Entity's match key, of one column;
    - a `key` that is not a column of `on.table`;
    - a chain of parents leading back to the Process: Processes holding one another would all stay
      silent.

```console
$ lm process apply -f docs/apps/demo/processes/94-refused-held-by-unknown.yaml
Error: API error 400: spec.held_by.process: no Process fire-panel-down in the 'fire' scope — apply the parent first
```

## A reading too old to judge

A probe that stops reporting leaves its last value behind. Judged on it, a basin can look fine
when nobody knows, or look unsafe on yesterday's figure. The Entity says how long a reading stays
valid, counted from when it was measured — `valid_for` in
[the basin's Entity](#what-a-decision-on-a-row-cites):

```yaml
free_chlorine: { label: "Chlore libre", unit: mg/L, observed_at: measured_at, valid_for: 12h }
```

Past 12 hours, no process line reads B-1's free chlorine: the line says nothing, and the basin
keeps where it was, as for an [empty value](#decided-on-entry). « Not attested » is said by a
process of its own, which reads the clock:

```yaml
--8<-- "docs/apps/demo/processes/83-basin-not-attested.yaml"
```

The technician enters a reading taken this morning with a test kit: B-1 at 0.4 mg/L, measured 13
hours ago, below its minimum of 1.

```text
basin,free_chlorine,free_chlorine_unit,measured_at,chlorine_min
B-1,0.4,mg/L,2026-12-11 09:36:03,1.0
B-2,0.3,mg/L,2026-12-11 22:32:03,0.5
```

```
$ lm connector run acme-desk-basins
run scheduled: 7576f152-8f80-4ae2-b79e-a13b3e35727d
$ lm inbox --process basin-low-chlorine
ID  WHEN      PROCESS             MESSAGE                                                  ENTITY_KEY
7   just now  basin-low-chlorine  Bassin B-2 : chlore libre 0.3 mg/L, sous le minimum 0.5  B-2
$ lm inbox --process basin-not-attested
ID  WHEN      PROCESS             MESSAGE                                                                       ENTITY_KEY
12  just now  basin-not-attested  Bassin B-1 : chlore libre non attesté — dernière mesure 2026-12-11T09:36:03Z  B-1
```

B-1's low chlorine is not judged on a reading that old: `basin-low-chlorine` stays silent, and
`basin-not-attested` speaks. Then the probe reports again, still 0.4 mg/L:

```text
basin,free_chlorine,free_chlorine_unit,measured_at,chlorine_min
B-1,0.4,mg/L,2026-12-11 22:35:07,1.0
B-2,0.3,mg/L,2026-12-11 22:32:07,0.5
```

```
$ lm connector run acme-desk-basins
run scheduled: 04b8c2ff-77da-403a-91af-d3c560505b9d
$ lm inbox --process basin-low-chlorine
ID  WHEN      PROCESS             MESSAGE                                                  ENTITY_KEY
17  just now  basin-low-chlorine  Bassin B-1 : chlore libre 0.4 mg/L, sous le minimum 1    B-1
7   just now  basin-low-chlorine  Bassin B-2 : chlore libre 0.3 mg/L, sous le minimum 0.5  B-2
$ lm process list
NAME                ON                     EMIT                         ENABLED  STATE
basin-low-chlorine  connector.v_deskbasin  decision.basin-low-chlorine  true     observing
basin-not-attested  connector.v_deskbasin  decision.basin-not-attested  true     observing
```

B-1 was outside before its reading went stale. Its first fresh reading is judged from there: it
enters, and decides.

- **Which band.** While a reading is too old, the subject keeps its band, whatever the last value
  says. A basin inside stays inside, silent, through its silence and its return. One outside that
  comes back inside decides.
- **At apply.** A reading already too old when the process is applied: the basin starts unknown,
  and its first fresh reading is where it starts, silently, as for an
  [empty value](#decided-on-entry).
- **The forms.** `12h`, `90m`, `2d`, or `{column}h`: each subject's own number of units, a number
  column of the Entity. Units: `m`, `h`, `d`. A written number is whole, and never 0.
- **No instant, or no duration** in the row: the reading is not attested either. A `{column}`
  that holds no number leaves every reading of the column unattested.
- **A formula** of the Entity computed from a reading too old is unknown too.
- **Only the lines.** A band's lines in the decision say what was judged: the stale value is
  empty there. The message, the fields and the [evidence](#what-a-decision-on-a-row-cites) read
  the value as it is.
- **Period closes** tier a subject the same way: a reading too old gives no tier by its last
  value ([Periods](periods.md)).
- **The same duration twice.** `valid_for` and the « not attested » process's line both say 12
  hours: change them together.
- **No new decision as time passes.** A reading going stale decides nothing by itself. "Not
  attested" is the [clock process](#a-condition-that-reads-the-clock)'s.
- `valid_for` needs `observed_at` on the same column. Refused at apply: another form, or a
  `{column}` that is not a column of the Entity.

## Held for a duration

`hold` makes a process wait: its `when` must hold **continuously** for the duration before it
decides. A room whose CO₂ stays above 1000 ppm decides; a short peak owes nothing. The rooms are
`DeskRoom`'s, with their latest reading ([A stream of readings](../entities.md#a-stream-of-readings-latest_by)):

```yaml
--8<-- "docs/apps/demo/processes/86-room-stale-air-held.yaml"
```

The process is applied on the first three readings. R-101 and R-102 then go above 1000 ppm; R-102
is back under it a minute later. Each run lands the file as it is then. The first run:

```text
room,co2_ppm,measured_at
R-101,800,2026-12-09 09:00:00
R-101,950,2026-12-09 09:05:00
R-102,600,2026-12-09 09:04:00
R-101,1010,2026-12-09 09:10:00
R-102,1040,2026-12-09 09:11:00
```

The second run, one more line:

```text
R-102,900,2026-12-09 09:12:00
```

Right after the runs, nothing; three minutes later, R-101 only:

```console
$ lm process apply -f docs/apps/demo/processes/86-room-stale-air-held.yaml
Applied process "room-stale-air-held" → table connector.v_deskroom, emits decision.room-stale-air-held
warning: managed index on connector.t_acme_desk_room_co2 is pending; Entity Process reads may be slower until it is ready
$ lm connector run acme-desk-room-co2
run scheduled: 3d842b78-2981-4fa2-9d0b-23b37b8dd954
$ lm inbox --process room-stale-air-held
ID  WHEN  PROCESS  MESSAGE  ENTITY_KEY
$ lm connector run acme-desk-room-co2
run scheduled: 2cac7ff8-a832-47ef-a18f-6bb80703f2dd
$ lm inbox --process room-stale-air-held
ID  WHEN  PROCESS  MESSAGE  ENTITY_KEY
$ lm inbox --process room-stale-air-held
ID  WHEN      PROCESS              MESSAGE                                                                                                ENTITY_KEY
18  just now  room-stale-air-held  R-101: CO₂ above 1000 ppm since 2026-12-13T11:52:44.115519Z — 1010 ppm, measured 2026-12-09T09:10:00Z  R-101
```

- **The duration:** `30m`, `2h`, `1d`, or a number column of the row, `"{hold_minutes}m"`: each
  subject its own. A row whose column is empty, or holds zero or less, cannot count it: the row is
  unknown for the process, and the hold breaks.
- **Since when:** the instant **the hub** first saw the subject inside — a run's evaluation, on the
  hub's clock — not the time the reading was taken. Above, `since 2026-12-13T11:52:44.115519Z` is when the
  first run read the 09:10 reading. `{held_since}` names it in the message.
- **When it decides:** at the first evaluation once the duration is spent: a run that changes the
  row, or the clock's pass, about once a minute. With no new reading, it decides at the clock's pass.
- **Leaving, or an unknown value,** before the duration owes nothing, and the next entry counts
  from zero. A value [too old to judge](#a-reading-too-old-to-judge) is unknown: it breaks the hold.
- **The starting point:** a subject already inside when the process is applied stays silent, as
  [on entry](#decided-on-entry), whatever the duration.
- **Once decided:** silence while it stays inside; leaving re-arms.
- **Applied again:** with another duration, a subject holding keeps its start and is judged by the new
  duration. Adding or removing `hold` reads every subject again, silently: the
  [starting point](#decided-on-entry) of the new rule.
- **`{held_since}`** is the process's word: a column of the row with that name is not read by the message.
- **Not with** `spec.bands` (a table decides on each rise), nor on a metric.
- **Refused:** anything else than minutes, hours or days, zero, or a column that is not a number:

  ```console
  $ lm process apply -f docs/apps/demo/processes/87-refused-hold-seconds.yaml
  Error: API error 400: spec.hold must be a duration: 30m, 2h, 1d or {column}m — minutes, hours or days
  ```

## Message templating

`{col}` inserts the row's value — `"Commande {order_no} du client {code} en litige — {amount} €"`.

- A `NULL` renders as an empty string.
- A number renders without trailing zeros. The day-2 file writes SO-000013's amount `860.00`; the
  [Quickstart](#quickstart)'s decision reads `860 €`. `lm inbox get` and the decision's `evidence`
  hold it as the number `860`.
- A timestamp column renders as its UTC instant, `2026-07-01T00:00:00Z`, whatever zone the hub
  runs in. A date column renders as its day, `2026-07-01`. A text column renders as stored: a CSV
  date stays as the file wrote it until a
  [`parse-date`](../connectors/transformers.md#parse-date-dates-are-31122019) types the column.
- Every `{col}` is checked at **apply** against the trigger table:

```
$ lm process apply -f docs/apps/demo/processes/61-refused-placeholder.yaml
Error: API error 400: message references {customer_name} — not a column of connector.t_acme_desk_orders
```

## Firing it

A decision appears a few seconds after the run that landed the row.

**Only entries decide.** Re-running the unchanged day-2 file leaves the inbox as it was:

```
$ lm connector run acme-desk-orders-typed
run scheduled: 2742a499-3ed2-4701-9a0d-96de090fc288
$ lm inbox
ID  WHEN      PROCESS        MESSAGE                                                ENTITY_KEY
12  just now  litige-ouvert  Commande SO-000013 du client P-1007 en litige — 860 €  SO-000013
```

**A row that enters two processes fires two decisions**, one per process —
[shown below](#watch-a-second-condition-on-the-same-orders).

## Decided on entry

A process decides when a row **enters** its conditions: it was outside, or new, and it is inside.
While the row stays inside, nothing more. Once it is seen outside, the next entry decides again. A
decision says that something became true, not that it is still true: to be told of every change,
subscribe a [webhook](../outputs.md#wire-a-webhook) to `data.row.changed`.

**Day 4** corrects an order still in dispute: SO-000013 goes from 860 to 910 €. `litige-ouvert`
watches the orders through the `DeskOrder` Entity, `litige-table` the CSV's raw table
([above](#watch-the-table-the-connector-fills)), both since day 1:

```
$ docker compose -f docker-compose.selfhost.yml cp docs/apps/demo/data/acme-orders-day4.csv hub:/tmp/drop/1/acme-desk/acme-orders.csv
$ lm connector run acme-desk-orders
run scheduled: 33149dee-6157-4458-8a0e-181dfddc3e22
$ lm connector run acme-desk-orders-typed
run scheduled: 126268b5-b3da-450d-9515-4d131aff6d91
$ lm inbox --process litige-ouvert
ID  WHEN      PROCESS        MESSAGE                                                 ENTITY_KEY
24  just now  litige-ouvert  Commande SO-000014 du client P-1003 en litige — 5000 €  SO-000014
16  just now  litige-ouvert  Commande SO-000013 du client P-1007 en litige — 860 €   SO-000013
$ lm inbox --process litige-table
ID  WHEN      PROCESS       MESSAGE                                                    ENTITY_KEY
31  just now  litige-table  Commande SO-000013 du client P-1007 en litige — 910.00 €   69e8cf613f0541041aee804ed2434a853d5efcab5c72a30eb35e2c01e19a9040
23  just now  litige-table  Commande SO-000014 du client P-1003 en litige — 5000.00 €  3a47cea8e762663021d4c5bba36b5a410ad0731a1271e17706ce6976ee8c138b
15  just now  litige-table  Commande SO-000013 du client P-1007 en litige — 860.00 €   96357a4a5750f97026f9ec5b8ce0f986517179f470e8a74b9fd013befe0e3622
```

On the Entity, SO-000013 was already in dispute: nothing new. On the raw table, the corrected line is
a new row, so it decides again — what the apply's warning announced.

- **Which row.** On an Entity, its match key: `SO-000013` stays one order from one export to the
  next. On a table kept by a key (a `jdbc-generic` connector's `pk_columns`, a REST endpoint's
  `unique_key`), the row, updated in place. On a table without a key, each changed version is a new row, and the apply warns
  ([above](#watch-the-table-the-connector-fills)).
- **The starting point.** At an apply, the process reads every row once and decides nothing: what
  the read finds inside is where it starts. A small table is read before the apply answers, and
  `lm process list` already says `observing`. A large one is read in the background
  (`baselining`, then `observing`), from where the apply stopped: a row that lands inside before the
  read reaches it is part of the starting point. A re-apply that changes the table or the condition reads again; one that
  changes the message, the type, the key or the fields keeps what was seen. An Entity applied again
  on another `match:` reads again too: each of its rows is another one.
- **Off, then on.** `lm process enable` starts again from a new silent read: what changed while it
  was off was not seen ([Turn a process off](#turn-a-process-off)).
- **An empty value is not « outside ».** When a column the condition reads is empty (a `NULL`, a
  lookup row missing), the row keeps where it was. A row inside stays inside, and does not decide
  again when the value comes back. A row empty since the process started does not decide either
  when its value comes: it was never seen outside.
- **A row removed from the source** counts as outside after at most ten minutes. If it comes back
  inside after that, it decides again. If it comes back sooner, it does not.
- **While a large table is read**, the changes that arrive wait and are evaluated at the end: an
  order the read found outside that comes inside meanwhile decides, once.

### Processes on REST tables

A REST connector's `ext.*` table can carry a process, like a `connector.t_*` table.
Apply the process after the first run completes: the table exists only then.
A REST table is kept by its `unique_key`: a new row inside decides, and so does a row whose content
changed at the source and brought it inside. A re-read that changes nothing decides nothing.
`when` and `{col}` name the table's promoted columns.

A REST connector fills `ext.lab_results` (`unique_key: $.sample`). After its first run:

```yaml
--8<-- "docs/apps/demo/processes/40-rest-over-limit.yaml"
```

```
$ lm process apply -f docs/apps/demo/processes/40-rest-over-limit.yaml
Applied process "lab-over-limit-c" → table ext.lab_results, emits decision.lab-over-limit-c
```

Nothing changed at the source:

```
$ lm connector run lab-results
run scheduled: 2d3f054d-0e61-4053-b227-54066ab3cf35
$ lm inbox --process lab-over-limit-c
ID  WHEN  PROCESS  MESSAGE  ENTITY_KEY
```

Then plate `AR-22` is counted at 2400 colonies at the source, and the connector runs again:

```
$ lm connector run lab-results
run scheduled: fc7ff0f9-64f1-4735-8cfb-4ebf0ba9d2d7
$ lm inbox --process lab-over-limit-c
ID  WHEN      PROCESS           MESSAGE                                                                                  ENTITY_KEY
8   just now  lab-over-limit-c  AR-22 (Fleming): 2400 CFU/plate, a clean plate holds at most 100 — state to_be_verified  AR-22
```

### Key the decision by the document

By default a decision's `ENTITY_KEY` is the row hash on a table, the match key on an Entity. A
reader does not recognise a hash.
`spec.emit.key` names the column that identifies the document. A value longer than 200
characters shows as a `sha256:` digest; the payload's `entity_key` keeps it whole.

```yaml
emit:
  type: decision.plate-over-limit-c
  key: sample
  message: "{sample} ({research_group}): {result} {unit}, a clean plate holds at most 100 — state {review_state}"
```

A SENAITE LIMS read over REST, after one plate is counted at 2400 colonies:

```
$ lm inbox --process scenario-senaite-over-limit-c
ID     WHEN      PROCESS                        MESSAGE                                                                                                     ENTITY_KEY
23570  just now  scenario-senaite-over-limit-c  analysisrequest-24 (Fleming group): 2400 CFU/plate, a clean plate holds at most 100 — state to_be_verified  analysisrequest-24
```

## A table of bands

A bonus has levels. A salesperson below every level can jump straight to the top one. Two
processes, one per level, would then decide twice. A **table of bands** decides once, for the band
entered, and says where the subject came from.

Over the desk's salespeople (each one's quarter: turnover `ca`, then the margin, credit-note and
collected rates in percent):

```yaml
--8<-- "docs/apps/demo/processes/35-bonus-bands.yaml"
```


| Field | Required | Meaning |
|---|---|---|
| `spec.bands[]` | in place of `spec.when` | the bands, **highest first**. `bands` and `when` are exclusive |
| `spec.bands[].name` | yes | lower-case letters, digits, `-` and `_`, at most 63: a [period close](periods.md)'s tier rule. Unique in the table. A name made of digits only is quoted: `name: "2024"` |
| `spec.bands[].when` | yes (≥ 1) | the band's lines, ANDed, in the [same grammar](views.md#filter-grammar) as `spec.when`, [`{column}`](#compare-two-columns-of-the-same-row) included |
| `spec.bands[].message` | yes | the band's sentence, `{col}`-templated |
| `spec.bands[].fields` | no | what the payload's `fields` carries besides the message's columns, as `spec.emit.fields` |
| `spec.bands[].from` | no | a list of band names, the default's allowed: the band decides only when the row comes from one of them. Absent, it decides from any band: [Only from some bands](#only-from-some-bands) |
| `spec.default.name` | yes | the band of a subject in no band. None of the bands may carry it |
| `spec.default.message`, `spec.default.fields` | no; `message` is required with `descent: decide` | the sentence and the fields of a descent into no band |
| `spec.descent` | no | `silent` (the default) or `decide`: [A descent](#a-descent) |
| `spec.emit.type`, `spec.emit.key` | as for one condition | shared by the whole table. `spec.emit.message` and `spec.emit.fields` are refused: each band carries its own |

`roll` works for the whole table, as for one condition. A table also works on a metric:
[A table on a metric](#a-table-on-a-metric).

### Which band a row is in

A line can hold, fail, or say nothing: its value is empty, or cannot be compared. So a band is:

| Shown | Means |
|---|---|
| `in` | every line holds |
| `out` | a line fails |
| `?` | no line fails, one says nothing |

The bands are read in the order written. The row is in the first band that is `in`, **unless a `?`
came before it**:

```text
palier-3 ?   palier-2 in   palier-1 in   → unknown, not palier-2
```

Nothing proves that the row is out of `palier-3`. So its band is unknown: a missing figure never
becomes a band. A row is in no band only when every band is `out`.

### What decides

No band counts as the lowest.

| Before | Now | Effect |
|---|---|---|
| anything | unknown | nothing; the row keeps its band |
| never known | a band, or no band | silent: this is where the row starts |
| a band, or no band | a higher band with no `from`, or whose `from` names the band left | **decides**: the band reached, from the one before |
| a band, or no band | a higher band whose `from` does not name the band left | silent: the row takes the band all the same |
| a band | the same band | nothing |
| a band | a lower band | the row takes the lower band. It decides only under `descent: decide`, and only when the band reached has no `from` or its `from` names the band left |
| a band | no band | the row takes no band. It decides only under `descent: decide` |

- **A jump decides once.** From `hors-palier` straight to `palier-2`: one decision, as `palier-2`.
- **A silent descent re-arms a rise.** `palier-2`, then `palier-1`, then `palier-2` again: the
  second `palier-2` decides again.
- **The starting point is silent.** At an apply, or at `lm process enable`, every row is read once,
  as for [one condition](#decided-on-entry).

#### A descent

`descent: silent`, the default, keeps a descent quiet: the row takes its lower band, and nothing
lands in the inbox. `descent: decide` decides on a descent too. The decision speaks with the band
reached's message, or with `default.message` on a descent into no band. So `default.message` is
then required.

#### Only from some bands

A band can decide only for a row that comes from certain bands. The sales manager asks "who
climbed from palier 1 to palier 2", not "who is in palier 2":

```yaml
--8<-- "docs/apps/demo/processes/95-bonus-from-palier-1.yaml"
```

Over the salespeople of [the decision below](#the-decision), applied on the first evening's export.
The second evening (`acme-salespeople-day2.csv`), V-01 jumps from `hors-palier` straight to
`palier-2`, and V-03 slips to `palier-1`. Then the first evening's file again: V-03 climbs back to
`palier-2`.

```console
$ lm process apply -f docs/apps/demo/processes/95-bonus-from-palier-1.yaml
Applied process "bonus-palier-1-to-2" → table connector.v_desksalesperson, emits decision.bonus-palier-1-to-2
warning: managed index on connector.t_acme_desk_salespeople is pending; Entity Process reads may be slower until it is ready
$ lm connector run acme-desk-salespeople
run scheduled: 3a3f7cec-87da-4862-acad-7dc986131b0f
$ lm inbox --process bonus-palier-1-to-2
ID  WHEN  PROCESS  MESSAGE  ENTITY_KEY
$ lm entity get DeskSalesperson
COMMERCIAL  CA      TAUX_MARGE  TAUX_AVOIRS  TAUX_ENCAISSE  _CONFLICTS
V-01        130000  30          2            95             {}
V-02        90000   23          4            75             {}
V-03        95000   24          4            80             {}
V-04                24          3            80             {}
$ lm connector run acme-desk-salespeople
run scheduled: 6409042f-2306-4965-80b5-7ce14fd5333d
$ lm inbox --process bonus-palier-1-to-2
ID  WHEN      PROCESS              MESSAGE                                           ENTITY_KEY
21  just now  bonus-palier-1-to-2  V-03 monte du palier 1 au palier 2 — CA 130000 €  V-03
$ lm inbox get 21
DECISION   21 · bonus-palier-1-to-2 · 2026-12-13 12:45 · open
MESSAGE    V-03 monte du palier 1 au palier 2 — CA 130000 €
BAND       palier-2 · rise from palier-1
           ca>=120000: holds (ca 130000)
           taux_marge>=25: holds (taux_marge 30)
           taux_avoirs<=3: holds (taux_avoirs 2)
           taux_encaisse>=90: holds (taux_encaisse 95)
KEY        V-03
READ       ca: 130000
           taux_marge: 30
           taux_avoirs: 2
           taux_encaisse: 95
           commercial: V-03
DATA AS OF 2026-12-13 12:45 (held by acme-desk-salespeople/default)
$ lm inbox get 21 -o json | jq .band.from
"palier-1"
```

V-01 reached `palier-2` from `hors-palier`: silent. V-03 came from `palier-1`: it decides. V-03's
slip and V-01's fall back to `hors-palier` are descents, silent.

- **`when` still sets the band.** `from` only says whether reaching it decides.
- **A move from elsewhere is silent, but the row takes the band.** V-01 is in `palier-2` all the
  same. If it falls to `palier-1` and comes back to `palier-2`, that move decides.
- **A jump is one move, from the band left.** From `a` straight to `c`, `c`'s `from` is read
  against `a`, never against a band in between.
- **The default's name is allowed:** `from: [hors-palier]` decides only for a salesperson who was
  in no band.
- **Under `descent: decide`,** `from` filters a descent into its band the same way. The default
  takes no `from`: a descent into no band decides as `descent` says.
- **Under `descent: silent`,** a `from` that names only bands above is refused: every move into the
  band would be a descent, and a silent one.
- **The starting point is silent,** as without `from`.

The decision says where the row came from: `rise from palier-1` in `BAND`, `band.from` in `-o json`.

### A re-apply

- **A change to the bands' lines, their order or their names** is a new, silent starting point.
- **A change to a message, `fields`, `from`, `type`, `key`, the default or `descent`** keeps what
  was seen.

### A row deleted

A row removed from the source is forgotten silently, after at most ten minutes, **whatever
`descent` says**. No value is left to prove a descent. If the row comes back into a band, that is a
rise from the default: it decides.

### The decision

The decision's message and fields are the band reached's, or the default's on a descent into no
band. The decision carries its band, and `lm inbox get` shows it.

Land the salespeople and their Entity, then apply the table. The export of the first evening puts
V-01 under both bands, V-02 in `palier-1`, V-03 in `palier-2`, and leaves V-04's turnover empty:

```bash
docker compose -f docker-compose.selfhost.yml cp docs/apps/demo/data/acme-salespeople.csv \
  hub:/tmp/drop/1/acme-desk/acme-salespeople.csv
```

```console
$ lm apply -f docs/apps/demo/sources/92-salespeople.yaml
Applied connector "acme-desk-salespeople" — 1 endpoint
$ lm connector run acme-desk-salespeople
run scheduled: a4d36a07-4d82-4ef3-ad6b-4b2d1f63ce00
$ lm entity apply -f docs/apps/demo/entities/96-salesperson.yaml
Applied entity "DeskSalesperson" → connector."v_desksalesperson"
$ lm process apply -f docs/apps/demo/processes/35-bonus-bands.yaml
Applied process "bonus-commercial" → table connector.v_desksalesperson, emits decision.bonus-commercial
warning: managed index on connector.t_acme_desk_salespeople is pending; Entity Process reads may be slower until it is ready
$ lm inbox --process bonus-commercial
ID  WHEN  PROCESS  MESSAGE  ENTITY_KEY
```

The apply is the starting point: nothing decides. The index warning clears by itself once the index
is ready ([Watch an Entity](#watch-an-entity)). The next evening, V-01 reaches `palier-2` and V-03
slips to `palier-1`. Copy `acme-salespeople-day2.csv` over the same file and run the connector:

```console
$ lm connector run acme-desk-salespeople
run scheduled: 4a6da8cc-6c95-4f99-950d-5d96efbcf816
$ lm inbox --process bonus-commercial
ID  WHEN      PROCESS           MESSAGE                                                    ENTITY_KEY
7   just now  bonus-commercial  V-01 entre au palier 2 (2 %) — CA 130000 €, encaissé 95 %  V-01
$ lm inbox get 7
DECISION   7 · bonus-commercial · 2026-12-10 22:50 · open
MESSAGE    V-01 entre au palier 2 (2 %) — CA 130000 €, encaissé 95 %
BAND       palier-2 · rise from hors-palier
           ca>=120000: holds (ca 130000)
           taux_marge>=25: holds (taux_marge 30)
           taux_avoirs<=3: holds (taux_avoirs 2)
           taux_encaisse>=90: holds (taux_encaisse 95)
KEY        V-01
```

V-01 jumped from `hors-palier` straight to `palier-2`: one decision, as `palier-2`. V-03's descent is
silent under `descent: silent`.

`BAND` is the band reached, the move (`rise` or `descent`), and the band it came from. Under it,
each line of the band reached, with the values it read. A descent also shows the band left, its
lines read again: `LEFT`.

Apply the table again with `descent: decide` (a change to `descent` keeps what was seen), then
copy the third evening's export, `acme-salespeople-day3.csv`, and the fourth, `acme-salespeople-day4.csv`,
running the connector after each. V-01 slips to `palier-1`, then out of both bands:

```yaml
--8<-- "docs/apps/demo/processes/36-bonus-bands-descent.yaml"
```

```console
$ lm process apply -f docs/apps/demo/processes/36-bonus-bands-descent.yaml
Applied process "bonus-commercial" → table connector.v_desksalesperson, emits decision.bonus-commercial
$ lm inbox --process bonus-commercial
ID  WHEN      PROCESS           MESSAGE                                                    ENTITY_KEY
15  just now  bonus-commercial  V-01 sort des paliers                                      V-01
11  just now  bonus-commercial  V-01 entre au palier 1 (1 %) — CA 90000 €, encaissé 75 %   V-01
7   just now  bonus-commercial  V-01 entre au palier 2 (2 %) — CA 130000 €, encaissé 95 %  V-01
$ lm inbox get 11
DECISION   11 · bonus-commercial · 2026-12-10 22:50 · open
MESSAGE    V-01 entre au palier 1 (1 %) — CA 90000 €, encaissé 75 %
BAND       palier-1 · descent from palier-2
           ca>=80000: holds (ca 90000)
           taux_marge>=22: holds (taux_marge 23)
           taux_avoirs<=5: holds (taux_avoirs 4)
           taux_encaisse>=70: holds (taux_encaisse 75)
LEFT       palier-2
           ca>=120000: fails (ca 90000)
           taux_marge>=25: fails (taux_marge 23)
           taux_avoirs<=3: fails (taux_avoirs 4)
           taux_encaisse>=90: fails (taux_encaisse 75)
KEY        V-01
```

A descent into no band has no line of its own. It speaks with the default's message. `BANDS` lists
each band, in the table's order: the salesperson is known in no band, so it is `out` of each:

```console
$ lm inbox get 15
DECISION   15 · bonus-commercial · 2026-12-10 22:51 · open
MESSAGE    V-01 sort des paliers
BAND       hors-palier · descent from palier-1
LEFT       palier-1
           ca>=80000: fails (ca 50000)
           taux_marge>=22: fails (taux_marge 10)
           taux_avoirs<=5: fails (taux_avoirs 10)
           taux_encaisse>=70: fails (taux_encaisse 10)
BANDS      palier-2 out · palier-1 out
KEY        V-01
```

The payload carries the same, under `band`: [What a decision cites](#what-a-decision-cites). The
business app shows it first in the decision's detail, under « Palier ». A period closes on the
table's bands with [`lm period close --process`](periods.md#close-by-a-table-of-bands).

### A table on a metric

A process on a metric can declare `bands`, `default` and `descent` in place of `spec.when`. The
metric's group is the subject, so there is no `emit.key`: it is refused here. Every band's lines,
message and fields name columns of the metric. A column it lacks is refused under its own path,
for example `spec.bands[0].when`.

The table works as on rows. Each new result of the metric puts each group in a band, and the
decision names the band reached under `band`. A group missing from a result is forgotten at once,
silently (a row goes after ten minutes).

One thing differs: the **« since »**. When a group rises from no band, the evidence says since
which result its lines did not hold, as for one condition. A move between two bands, and any
descent, cite none: the hub cannot prove it, so it says nothing. `band.from` names where the group
came from.

Over [the products' ordered value](#watch-a-metric), with `descent: decide`:

```yaml
--8<-- "docs/apps/demo/processes/52-product-value-bands.yaml"
```

Applied on the orders of [day 2](#decided-on-entry), every product starts where it is, silently.
The export of day 3 brings P-1003's order of 5 000 €, a rise from `petit` straight to `gros`; the
export of day 2 again, without it, a descent:

```
$ lm process apply -f docs/apps/demo/processes/52-product-value-bands.yaml
Applied process "product-value-bands" → metric product_value, emits decision.product-value-bands
$ lm inbox --process product-value-bands
ID  WHEN  PROCESS  MESSAGE  ENTITY_KEY
$ lm connector run acme-desk-orders-typed
run scheduled: ac86254f-bf61-4226-8e58-24c6929e3f6c
$ lm inbox --process product-value-bands
ID   WHEN      PROCESS              MESSAGE                                                  ENTITY_KEY
344  just now  product-value-bands  P-1003 passe parmi les gros produits — 5090 € commandés  {"code":"P-1003"}
$ lm inbox get 344
DECISION   344 · product-value-bands · 2026-12-11 19:15 · open
MESSAGE    P-1003 passe parmi les gros produits — 5090 € commandés
BAND       gros · rise from petit
           order_value>=3000: holds (order_value 5090)
METRIC     Valeur commandée par produit (suivie) · result 115 · as of 2026-12-11 19:15 (held by acme-desk-orders-typed/default)
SUBJECT    code P-1003
WHY        order_value >= 3000: 5090 EUR, 2090 inside  (sum(amount), by code)
SINCE      not met at result 107
ENDS WHEN  order_value < 3000
DISPUTED   0
$ lm connector run acme-desk-orders-typed
run scheduled: c6e3acf0-e253-4854-857a-c63660515475
$ lm inbox --process product-value-bands
ID   WHEN      PROCESS              MESSAGE                                                      ENTITY_KEY
355  just now  product-value-bands  P-1003 redescend parmi les petits produits — 90 € commandés  {"code":"P-1003"}
344  just now  product-value-bands  P-1003 passe parmi les gros produits — 5090 € commandés      {"code":"P-1003"}
$ lm inbox get 355
DECISION   355 · product-value-bands · 2026-12-11 19:15 · open
MESSAGE    P-1003 redescend parmi les petits produits — 90 € commandés
BAND       petit · descent from gros
LEFT       gros
           order_value>=3000: fails (order_value 90)
BANDS      gros out · moyen out
METRIC     Valeur commandée par produit (suivie) · result 123 · as of 2026-12-11 19:15 (held by acme-desk-orders-typed/default)
SUBJECT    code P-1003
DISPUTED   0
```

The rise cites since when its line did not hold (`SINCE not met at result 107`). The descent cites
none, and shows the band left and every band, as on rows.

With [`roll: rearm`](metrics-periods.md#rearm-or-continue), a new period starts every group in no
band. A group in a band at the period's first result rises from the default: `band.from` is the
default, and its « since » is the period that started. No descent is decided at the roll, even
under `descent: decide`.

A descent keeps its whole proof: the payload's `band` and the evidence's `values`. `lm inbox get`
and the app show it, and the model can explain it: [A descent's explanation](#a-descents-explanation).
A rise is explained as an entry.

Rename a band or the default, reorder the bands, or change a band's lines, and the watch starts
again from the next result, silently: no decision for the change. A change to a message, `fields`
or `descent` keeps what was seen.

## Watch a metric

**Be told when a product enters class A.** A process can watch a materialised metric instead of a
table. The hub keeps each new result of the metric. The process decides when a group of the
metric *enters* its condition: once, and again only after the group has left it.

The metric: each product's ordered value and its ABC class, kept after every run of the typed
orders ([Metrics](metrics.md) builds them up):

```yaml
--8<-- "docs/apps/demo/metrics/60-product-value.yaml"
```

```
$ lm metric apply -f docs/apps/demo/metrics/60-product-value.yaml
Applied metric "product_value" (definition version 1)
```

Two processes watch it. The first is told about the class:

```yaml
--8<-- "docs/apps/demo/processes/50-product-enters-a.yaml"
```

The second, `51-product-over-4500.yaml`, watches the value instead: `when: [order_value > 4500]`, with its own type and
the message `"{code} dépasse 4 500 € commandés — {order_value} €"`.

```
$ lm process apply -f docs/apps/demo/processes/50-product-enters-a.yaml
Applied process "product-enters-a" → metric product_value, emits decision.product-enters-a
$ lm process apply -f docs/apps/demo/processes/51-product-over-4500.yaml
Applied process "product-over-4500" → metric product_value, emits decision.product-over-4500
$ lm process list
NAME               ON                    EMIT                        ENABLED  STATE
product-enters-a   metric product_value  decision.product-enters-a   true     observing
product-over-4500  metric product_value  decision.product-over-4500  true     observing
$ lm inbox
ID  WHEN  PROCESS  MESSAGE  ENTITY_KEY
```

Four products are already in class A. Nothing decides: what is true when a process is applied is
its starting point, not news. `observing` says it has that starting point.

Now load **day 3**. Product P-1003 had 90 € of orders; the new order adds 5 000 €:

```
$ docker compose -f docker-compose.selfhost.yml cp docs/apps/demo/data/acme-orders-day3.csv hub:/tmp/drop/1/acme-desk/acme-orders.csv
$ lm connector run acme-desk-orders-typed
run scheduled: b9d85701-9caf-45d3-aaa8-31595e3689be
```

The run lands, the metric computes its new result, and each process reads it. A few seconds later:

```
$ lm inbox
ID   WHEN      PROCESS            MESSAGE                                    ENTITY_KEY
321  just now  product-over-4500  P-1003 dépasse 4 500 € commandés — 5090 €  {"code":"P-1003"}
320  just now  product-enters-a   P-1003 passe en classe A — 5090 €          {"code":"P-1003"}
```

One decision per process, for the one product that entered. `ENTITY_KEY` is the group: every key of
the metric's `by`. The four products that stayed in A decide nothing. A product that leaves A and
comes back decides again.

### What a decision cites

`-o json` shows the decision's **evidence**: the result it read, and the facts that made it true:

```
$ lm inbox --process product-over-4500 -o json
[
  {
    "id": 321,
    "occurredAt": "2026-12-11T18:14:27.170039Z",
    "type": "decision.product-over-4500",
    "process": "product-over-4500",
    "message": "P-1003 dépasse 4 500 € commandés — 5090 €",
    "entity": "connector.metric_product_value",
    "entityKey": "{\"code\":\"P-1003\"}",
    "acked": false,
    "evidence": {
      "scope": "desk",
      "margin": {
        "value": 5090,
        "column": "order_value",
        "operator": ">",
        "threshold": 4500,
        "distance_inside": 590
      },
      "metric": {
        "by": [
          "code"
        ],
        "name": "product_value",
        "as_of": "2026-12-11T18:14:20.292051Z",
        "title": "Valeur commandée par produit (suivie)",
        "generation": 99,
        "computed_at": "2026-12-11T18:14:22.327271Z",
        "as_of_held_by": {
          "endpoint": "c15d3c83-2b07-489d-b2dc-ce5a23eb2ed3",
          "connector": "65373ad7-b828-409e-8c84-0b9569f1e091"
        },
        "definition_version": 1
      },
      "values": [
        {
          "unit": "EUR",
          "value": 5090,
          "column": "order_value",
          "definition": "sum(amount), by code"
        }
      ],
      "subject": {
        "code": "P-1003"
      },
      "disputed": 0,
      "condition": [
        "order_value > 4500"
      ],
      "entered_since": {
        "last_outside_generation": 91
      }
    }
  }
]
```

| Field | Says |
|---|---|
| `metric` | the result read: its `generation`, `as_of` (how recent its data is: what its oldest source attests, `null` if a source attests nothing yet — [the rule](metrics.md#what-data-as-of-tells-you)), `as_of_held_by` (that source by its ids, never its name: `lm inbox get` names it to a reader who may open it — [which source](metrics.md#which-source-holds-the-date)), `computed_at`, the metric's `definition_version`, and its `by`: the group's keys in their declared order. `coverage_as_of` is present when a cited value reads an `open: coverage` [duration](metrics-durations.md): the instant its open lines were counted to |
| `subject` | the group, every key. Its keys come in no fixed order: `metric.by` gives the metric's, which `lm inbox get` and the app follow |
| `condition` | `when:` as you wrote it |
| `values` | each column the decision shows, once: the condition's, then the message's, then `emit.fields`'. Each with its unit and its definition, both from the metric. A key the message or `emit.fields` names is in `subject`, and `_disputed` in `disputed`, not here. A formula's definition names every measure it reads, so the decision explains its figure on its own: `formula(round(taux, 1)); taux = formula((en_litige / commandes) * 100); en_litige = count(rows) filter (status~litige); commandes = count(rows); over: by client`. `over:` is the rows every measure is taken over: the metric's `where` and `by`. Such a value also has `parts`: the same definition as a list, one entry per part, in its order (`"formula(round(taux, 1))"`, `"taux = formula((en_litige / commandes) * 100)"`, …, `"over: by client"`). Joined with `; `, they give `definition`. Any other value has no `parts` |
| `margin` | how far inside: only for one comparison with a number. `product-enters-a` has none: a class has no distance. It reads the condition only, as `condition` does |
| `entered_since` | the last result where the group did not meet the condition: outside it, or without a row. Here 91, the result the processes started from. The day-3 run made result 99: one sequence numbers every metric's results, and other metrics' took the numbers in between |
| `disputed` | the `_disputed` count behind the group's value: the group's own rows, or its whole partition's for a metric with `across`. It never stops a decision |
| `scope` | the process's scope, which is the metric's |

A JSON object's keys come in no fixed order: read them by name. The numbers are the metric's, never
a model's. A decision about a row has [its own](#what-a-decision-on-a-row-cites). `entity` names where the group lives: the
metric's stored result, `connector.metric_<name>`.

A result's number (`generation`) is the hub's: it grows with every result of every metric. Yours will
differ from these, and two results of one metric need not be consecutive.

A webhook subscribed to `decision.*` receives the same `evidence`, beside what it always carries:
`fields`, the columns the message names. The stand-in n8n of the [WOW demo](../wow.md#7-react-to-it-kind-process)
prints it (`evidence` shortened here: it is the one above):

```
[fake-n8n] POST /hook received:
{
  "entity": "connector.metric_product_value",
  "fields": {
    "code": "P-1003",
    "order_value": 5090
  },
  "message": "P-1003 dépasse 4 500 € commandés — 5090 €",
  "process": "product-over-4500",
  "evidence": {
    "scope": "desk",
    "margin": {
      "value": 5090,
      …
  },
  "entity_key": "{\"code\":\"P-1003\"}"
}
```

**A table of bands' decision carries `band`.** A decision of a [table of bands](#a-table-of-bands)
has one more key, `band`, in `lm inbox -o json` and in the webhook's payload. A process with `when:`
has none. The rise of V-01 above:

```console
$ lm inbox get 7 -o json
{
  "id": 7,
  "occurredAt": "2026-12-10T21:50:43.072576Z",
  "type": "decision.bonus-commercial",
  "process": "bonus-commercial",
  "message": "V-01 entre au palier 2 (2 %) — CA 130000 €, encaissé 95 %",
  "entity": "connector.v_desksalesperson",
  "entityKey": "V-01",
  "acked": false,
  "band": {
    "from": "hors-palier",
    "move": "rise",
    "name": "palier-2",
    "lines": [
      {
        "line": "ca>=120000",
        "holds": true,
        "values": [
          {
            "value": 130000,
            "column": "ca"
          }
        ]
      },
      {
        "line": "taux_marge>=25",
        "holds": true,
        "values": [
          {
            "value": 30,
            "column": "taux_marge"
          }
        ]
      },
      {
        "line": "taux_avoirs<=3",
        "holds": true,
        "values": [
          {
            "value": 2,
            "column": "taux_avoirs"
          }
        ]
      },
      {
        "line": "taux_encaisse>=90",
        "holds": true,
        "values": [
          {
            "value": 95,
            "column": "taux_encaisse"
          }
        ]
      }
    ]
  },
  "explainable": false
}
```

| Key of `band` | Says |
|---|---|
| `name` | the band reached; the default's name on a descent into no band |
| `from` | the band the row was last known in; the default's name when it came from no band |
| `move` | `rise` or `descent` |
| `lines` | each line of the band reached, in the order written: the line as written, `holds` (`true`, `false`, or `null` when it says nothing), and the `values` it read. `values` is a list of `{"column": <name>, "value": <value>}`, in the line's order: its column, then its `{column}` operand. A list, so the values keep the line's order. `[]` on a descent into no band |
| `left` | on a descent only: the band left's lines, read again, in the same shape |
| `membership` | on a descent into no band only: a list, in the table's order, of `{"band": <name>, "state": "OUTSIDE"}`. The row is known in no band, so each state is `OUTSIDE` |

On an Entity that joins metrics, the decision's `evidence` cites the metric columns read by the
lines shown in `lines` and `left`, by the message and by the fields. On a descent into no band it
cites the columns of every band's lines: they prove that each band is `OUTSIDE`.

### The detail of one decision

`lm inbox get <id>` reads the evidence for you: the result, the group, why, since when, and what
would end it.

```
$ lm inbox get 321
DECISION   321 · product-over-4500 · 2026-12-11 19:14 · open
MESSAGE    P-1003 dépasse 4 500 € commandés — 5090 €
METRIC     Valeur commandée par produit (suivie) · result 99 · as of 2026-12-11 19:14 (held by acme-desk-orders-typed/default)
SUBJECT    code P-1003
WHY        order_value > 4500: 5090 EUR, 590 inside  (sum(amount), by code)
SINCE      not met at result 91
ENDS WHEN  order_value <= 4500
DISPUTED   0
$ lm inbox get 320
DECISION   320 · product-enters-a · 2026-12-11 19:14 · open
MESSAGE    P-1003 passe en classe A — 5090 €
METRIC     Valeur commandée par produit (suivie) · result 99 · as of 2026-12-11 19:14 (held by acme-desk-orders-typed/default)
SUBJECT    code P-1003
WHY        abc_class = A: A  (pareto(order_value, bounds [80, 95], labels [A, B, C]) over every group, prior mass, null and ≤ 0 unclassified: this group's class; null when unclassified)
CITED      order_value: 5090 EUR  (sum(amount), by code)
SINCE      not met at result 91
ENDS WHEN  abc_class is no longer A
DISPUTED   0
```

- `WHY`: each condition, the value that met it, its unit and its definition. `inside` is the margin,
  when there is one. A share in `%` is shown with at most 2 decimals, any other number with at most 4:
  `27.8695857458810666 %` reads `27.87 %`. A value the rounding would put on the wrong side of its
  condition, or a margin it would turn to zero, keeps every digit: `part > 25: 25.004 %`. The TUI's
  `:inbox` detail reads the same; `-o json` and `-o yaml` keep the hub's digits.
- `CITED`: what the message and `emit.fields` show beyond the condition, each with its value, unit
  and definition. A field the message does not name is seen here only. `product-enters-a` decides on
  the class and shows the value: `order_value` is cited.
- `SINCE`: the last result where the condition was not met. The group was outside, or had no row.
- `ENDS WHEN`: what makes the group leave. One condition that stops holding is enough.

`-o json` adds `reading` beside the evidence: the hub's reading of the condition.

```
$ lm inbox get 321 -o json
…
  "reading": {
    "match": "all",
    "endsWhen": "any",
    "conditions": [
      {
        "column": "order_value",
        "operator": ">",
        "value": 5090,
        "unit": "EUR",
        "definition": "sum(amount), by code",
        "operand": {
          "kind": "numeric",
          "value": "4500"
        },
        "endOperator": "<="
      }
    ]
  }
```

| Field | Says |
|---|---|
| `match`, `endsWhen` | `all`: every condition holds. `any`: the group leaves when one of them stops holding |
| `value`, `unit`, `definition` | the value that met the condition, from the metric. `parts` too, when the evidence holds them: the app's « Pourquoi » shows each part once |
| `operand` | what it is compared with. `kind` is `numeric` or `temporal` (after `<` `<=` `>` `>=`), `text` (after `=` and `~`, a class too), or `column`, with that column's value |
| `endOperator` | what ends the condition: `<=`, `<`, `>=`, `>`, `not_equal`, `not_contains` |
| `cited` | beside `conditions`: each other value the evidence cites, what the message and `emit.fields` show, with its `value`, `unit` and `definition`, and its `parts` when the evidence holds them. Absent when there is none. `CITED` and the app print each one |

The observed value comes from the metric and keeps its type. The operand comes from the condition the
decision recorded and keeps its writing: `1e3` stays `1e3`, `0042` stays `0042`. A decision about a
row has no `reading`, nor one whose evidence the hub cannot read: `lm inbox get` then shows what it
carries. The detail also says `explainable`: whether the model can be asked about the decision
([the explanation](#the-models-explanation)). The same detail opens in the business app when you
[tap a decision](pwa.md#inbox-decisions).

### The model's explanation

On request, the model puts a decision into a sentence or two. It reads the decision's evidence and
its message, nothing else: no row, no other decision. It says what the evidence shows: the group,
the values that met the condition, and the figures the message shows. It states no threshold and
no end: the detail does, in `WHY` and `ENDS WHEN`, from the decision's condition. The model is not
given the condition's thresholds, operators or end, nor a message that writes a threshold: decision
321's message, « dépasse 4 500 € », is withheld. It decides nothing.
Its sentence comes after the detail, never in its place, and says it is the model's.

```
$ lm inbox get 321 --explain
DECISION   321 · product-over-4500 · 2026-12-11 19:14 · open
MESSAGE    P-1003 dépasse 4 500 € commandés — 5090 €
METRIC     Valeur commandée par produit (suivie) · result 99 · as of 2026-12-11 19:14 (held by acme-desk-orders-typed/default)
SUBJECT    code P-1003
WHY        order_value > 4500: 5090 EUR, 590 inside  (sum(amount), by code)
SINCE      not met at result 91
ENDS WHEN  order_value <= 4500
DISPUTED   0
EXPLAINED  The decision is about the product value. The evidence shows that the product value for code P-1003 is 5090 EUR.
           (written by the model, from this decision's evidence only)
```

`--lang fr` asks for it in French. In the business app, **Expliquer** in the decision's sheet asks
the same, in French. The button shows when the hub has a
model and says the decision is explainable (`explainable` in its detail): a decision of a process on a
metric. The sheet shows why and what would end it (« Pourquoi », « Prendrait fin », as `WHY` and
`ENDS WHEN`); the model's sentence below names the group and its values.

The hub checks every sentence before you see it. The sentence may use the figures, codes and class
of the evidence and of the message (`5090`, `P-1003`; `A` for decision 320). It is refused
when it holds:

- a threshold of the condition: `4500` or `4 500` for decision 321. A number the condition compares
  with is refused when nothing else holds it: no value of the evidence, not the disputed count, no
  figure of the message the model was given (decision 321's is not). Each is compared exactly as
  written: a value of 14.6 does not let « 15 » pass, a threshold of 2.5 does not refuse « 3 ». A
  decline's size is refused when its negative is the threshold ("une baisse de 10 %" for `< -10`),
  and so is the day of a date the condition compares with, unless a value falls on that day. A
  value equal to its threshold is the value: it passes;
- a figure that neither the evidence nor the message holds. A decline may be
  said by its size: when the evidence holds -27.0, "une baisse de 27 %", "down 27%" and "27 % de
  moins" pass. The word of the decline must come right before the figure, or "de moins" / "lower"
  right after it. "Une hausse de 27 %", "27 %" alone, "baisse jusqu'à 27 %", "fell to 27%" and
  "n'est pas en baisse de 27 %" are refused;
- a date or a time: the detail shows them, in your time;
- another class than the group's (`B` when the evidence holds `A`);
- a column name or a code that neither holds (`stock_min`, `P-1004`);
- nothing about disputed rows when `disputed` is above 0. The sentence must say that rows are
  disputed, and how many, in the same clause: "2 lignes sans litige" is refused, and so is "8 lignes
  sont contestées ; la marge est de 2 jours" when 2 rows are disputed;
- more than 600 characters.

A refused sentence is not shown, not kept, and not logged; the log keeps the reason only.

```
EXPLAINED  refused (a figure the evidence does not hold): the detail above stands alone
```

The app says « Le modèle n’a pas su l’expliquer sans s’écarter des preuves. Le détail ci-dessus fait
foi. » Nothing is stored: each request asks the model again. A user may ask ten times a minute
(`lumnik.ratelimit.decision-explanation.rpm`, [Rate limits](../operations/rate-limits.md)); the
eleventh answers `Error: rate limited (429): rate limit exceeded, retry in <n>s`. A model that fails
or does not answer gives `Error: API error 503: model unavailable` and a `hint:` line naming what an operator
checks, and the app says « Explication indisponible pour le moment. ». Only a decision of a process on a metric has an explanation, a [descent of a table on a
metric](#a-descents-explanation) included; the detail's `explainable` says which, and any other is
`not asked (not a decision its evidence can explain)`. `-o json` adds `explanation`: the
hub's answer, `text` and `lang`, or `refused`.

With the AI switched off (`LUMNIK_AI_ENABLED=false`), or in the Open edition, there is no model. The
app shows no **Expliquer**. `lm` prints the detail, then the hub's answer. On a hub with the AI
off, `product-over-4500`'s decision for P-1003 is number 33:

```
$ lm inbox get 33 --explain
DECISION   33 · product-over-4500 · 2026-12-13 12:46 · open
MESSAGE    P-1003 dépasse 4 500 € commandés — 5090 €
METRIC     Valeur commandée par produit (suivie) · result 2 · as of 2026-12-13 12:45 (held by acme-desk-orders-typed/default)
SUBJECT    code P-1003
WHY        order_value > 4500: 5090 EUR, 590 inside  (sum(amount), by code)
SINCE      not met at result 1
ENDS WHEN  order_value <= 4500
DISPUTED   0
Error: API error 503: no model
$ echo $?
1
```

The decision and its detail are the same with or without the AI.

#### A descent's explanation

A [descent](#a-descent) of a table on a metric is explained too, from its `band` and its evidence's
`values`. The hub states the facts; the model only names the subject and gives the values. In
`lm inbox get` the facts are `BAND` (the band reached, or the default on a descent into no band),
`LEFT` (the band left, each of its lines read again: `fails` is the line that put the subject out)
and `BANDS` (each band, the subject out of it). The app shows the same under « Palier ». They stand
where `WHY` and `ENDS WHEN` stand for an entry. A descent has no end to state: it is a move, not a
state that lasts.

P-1003's descent above, explained by the model:

```
$ lm inbox get 355 --explain
DECISION   355 · product-value-bands · 2026-12-11 19:15 · open
MESSAGE    P-1003 redescend parmi les petits produits — 90 € commandés
BAND       petit · descent from gros
LEFT       gros
           order_value>=3000: fails (order_value 90)
BANDS      gros out · moyen out
METRIC     Valeur commandée par produit (suivie) · result 123 · as of 2026-12-11 19:15 (held by acme-desk-orders-typed/default)
SUBJECT    code P-1003
DISPUTED   0
EXPLAINED  P-1003 moved down from gros to petit, with an order value of 90 EUR.
           (written by the model, from this decision's evidence only)
```

The model is given the subject, the values, and the move, in one short sentence the hub writes in
the answer's language: "moved down from palier-2 to palier-1", or « est descendu de palier-2 hors de
toute bande ». It is not given the bands' lines or thresholds. It is told to say that the subject
moved down, and to give the values.

An explanation that writes a threshold of the band left or reached is refused: `a threshold, which
the detail states`. On a descent into no band, the thresholds of the other bands are not checked:
the decision does not carry them.

A decision's detail says whether it can be explained: `explainable`, true or false. A decision that is
not explainable (a row's decision, a workflow's, evidence without a reading) is not offered: the app
shows no **Expliquer**, and `lm inbox get --explain` prints the detail then
`not asked (not a decision its evidence can explain)` without asking the model. `-o json --explain` then
adds `"explanation": {"refused": "evidence"}` to the hub's detail.

What the check does not see:

- a number written in words ("deux semaines");
- a direction or an end in words, without a threshold ("the decision ends when the margin falls"),
  or a value given as a limit ("ends below 5090"): the model is told to write neither, nothing more;
- a cause or advice in plain words: the model is told not to give one, nothing more;
- a column or a thing named by an ordinary word. Above, the model calls the order value « the
  product value »: the words around the figures are the model's;
- a class label that is also a word (`A` of an ABC class) can refuse an honest sentence;
- with disputed rows, a negation in the same clause for another reason ("lots non conformes
  contestés") refuses the sentence.

### What a process on a metric needs

- The metric is materialised (`materialize: true`): a metric read live keeps no result to compare.
- Its groups hold no period. A metric `by` week watches a week, and which week is the latest is
  another question:

    ```
    $ lm process apply -f docs/apps/demo/processes/65-refused-period.yaml
    Error: API error 400: spec.on.metric: orders_by_week groups by a period (week); a Process watches a metric without one: declare one without the week
    ```

- `spec.scope` is the metric's scope: a decision shows the metric's numbers.
- `when`, the message's `{col}` and `fields` name columns of the metric's row: its keys, its
  measures, its `across` columns, `_disputed`. A class label must be one the metric declares, and
  `<`, `<=`, `>` or `>=` on a key or a class is refused.
- A column of a [`periods` entry](metrics-periods.md#watch-it-with-a-process) needs `roll: rearm` or
  `roll: continue`: what a new period does to the process.
- No `emit.key`: the decision's key is the group.

A value the metric could not compute (`null`) is neither inside nor outside: the group keeps what it
was. It decides when its value is back inside, and only if it was last seen outside.

### When the metric changes

No metric is ever refused because a process watches it. A process that no longer fits the metric
is **suspended**, with the reason, within a minute:

```
$ lm metric delete product_value
metric product_value deleted
$ lm process list
NAME               ON                    EMIT                        ENABLED  STATE
product-enters-a   metric product_value  decision.product-enters-a   true     suspended: spec.on.metric: no metric named product_value
product-over-4500  metric product_value  decision.product-over-4500  true     suspended: spec.on.metric: no metric named product_value
```

It resumes by itself once the metric fits again. Unchanged, it compares the next result with what
it last saw. P-1003 is still in A, so nothing new decides:

```
$ lm metric apply -f docs/apps/demo/metrics/60-product-value.yaml
Applied metric "product_value" (definition version 2)
$ lm process list
NAME               ON                    EMIT                        ENABLED  STATE
product-enters-a   metric product_value  decision.product-enters-a   true     observing
product-over-4500  metric product_value  decision.product-over-4500  true     observing
$ lm inbox
ID  WHEN  PROCESS            MESSAGE                                    ENTITY_KEY
11  2min  product-over-4500  P-1003 dépasse 4 500 € commandés — 5090 €  {"code":"P-1003"}
10  2min  product-enters-a   P-1003 passe en classe A — 5090 €          {"code":"P-1003"}
```

A change to what the condition reads (the condition itself, or the definition of a column it
depends on) starts again from the next result, silently: a class that moved because its
definition moved is not news. So does `lm process enable` after a `disable`: what happened while
it was off was not observed.

## Delivery is opt-in

A decision always lands in [the inbox](inbox.md). Reaching an external system also needs a
**webhook subscription** for the tenant; none exists by default. A human disposes of it:

```
$ lm inbox ack 18
acked.
```

The ack is itself an event (`annotation.decision.acked`), so a webhook subscribed to
`annotation.*` learns that someone handled it. Register a subscription with `lm integration add`
(needs `lm_integrator` **and** `lm_admin`) — the
[Admin API guide](../admin-console-guide.md#send-events-out-to-another-system) walks the whole
gesture, and the [WOW demo](../wow.md#7-react-to-it-kind-process) plays it against a stand-in n8n.

## Refusals

```
$ lm process apply -f docs/apps/demo/processes/60-refused-unknown-column.yaml
Error: API error 400: when: column 'montant' is not in connector.t_acme_desk_orders — fix the column name or rediscover the scope
$ lm process apply -f docs/apps/demo/processes/61-refused-placeholder.yaml
Error: API error 400: message references {customer_name} — not a column of connector.t_acme_desk_orders
$ lm process apply -f docs/apps/demo/processes/62-refused-emit-type.yaml
Error: API error 400: spec.emit.type is required and must start with 'decision.' — the governed taxonomy
$ lm process apply -f docs/apps/demo/processes/64-refused-quoted-value.yaml
Error: API error 400: filter value 'EN LITIGE' is quoted; a value here is a bare literal, so the quotes would be compared to status too — write status=EN LITIGE
```

The last one is the [view grammar](views.md#filter-grammar): a value is a **bare literal**.

A [table of bands](#a-table-of-bands) is refused at apply, with a `400`, when:

| The hub answers | Fix |
|---|---|
| `spec.when and spec.bands are exclusive: a table declares its lines in each band` | keep one of the two |
| `spec.bands must list at least one band` | declare a band |
| `spec.bands[0].when must declare at least one condition` | give the band its lines |
| `spec.bands[0].message is required` | give the band its sentence |
| `spec.bands[0].name: lower-case letters, digits, - and _ (at most 63)` | rename it. A name of digits only, such as `name: 2024`, is read as a number: quote it, `name: "2024"` |
| `spec.bands[1].name: band palier-2 is named twice` | give each band its own name |
| `spec.default is required with spec.bands: it names the subjects in no band` | add `default: { name: … }` |
| `spec.default.name: palier-1 is also a band; the default is the band of none` | give the default a name of its own |
| `spec.default.message is required with descent: decide — a descent into no band needs words` | add `default.message`, or keep `descent: silent` |
| `spec.descent must be silent or decide` | one of the two |
| `band lumpy: spec.bands[0].from must be a list of band names` | write `from: [intermittent]`, not `from: intermittent` |
| `band lumpy: spec.bands[0].from must list at least one band` | name a band, or remove `from` |
| `band lumpy: spec.bands[0].from[0]: lower-case letters, digits, - and _ (at most 63)` | write the name as the band declares it, without spaces |
| `band lumpy: spec.bands[0].from names erratic: neither a band of the table nor the default` | name a band of the table, or the default |
| `band lumpy: spec.bands[0].from names the band itself: a row in it does not move into it` | remove the band's own name |
| `band lumpy: spec.bands[0].from names intermittent twice` | name each band once |
| `band intermittent: spec.bands[1].from names only bands above it: a move from them is a descent, and a descent decides only under descent: decide` | name a band below or the default, or declare `descent: decide` |
| `spec.default.from is refused: a descent into no band decides as spec.descent says` | remove `from` from the default |
| `spec.emit.message is for spec.when: with spec.bands each band carries its message` | move the message into each band |
| `spec.emit.fields is for spec.when: with spec.bands each band carries its fields` | move the fields into each band |
| `spec.default is for spec.bands`, `spec.descent is for spec.bands` | remove it, or declare `bands` |
| `band palier-2: when: column 'ghost' is not in connector.v_desksalesperson — fix the column name or rediscover the scope` | a band's own refusals begin with its name; fix that band |

| Who | What they can do |
|---|---|
| `lm_admin`, no `scope:` role | declare, list, disable, enable and remove processes for the whole tenant |
| `lm_admin` bound to scopes | the same, for the granted scopes only; anything else is `403 scope not granted` |
| without `lm_admin` | nothing — `API error 403 (forbidden)` |

In the TUI, `:processes` lists the declared rules; `e` re-opens a stored manifest in the `:new`
authoring loop.

## How to…

### Get told when an order lands in dispute

```bash
lm process apply -f docs/apps/demo/processes/10-litige.yaml
lm inbox
```

**Result:** every order that enters `EN LITIGE` lands as one decision in `lm inbox` (and the PWA's
*Inbox* tab), keyed by its number, with its customer and amount.

### Watch a second condition on the same orders

```yaml
--8<-- "docs/apps/demo/processes/20-grosse-commande.yaml"
```

Apply it, then load **day 3** — one more order, in dispute **and** above 1 000 €:

```
$ lm process apply -f docs/apps/demo/processes/20-grosse-commande.yaml
Applied process "grosse-commande" → table connector.v_deskorder, emits decision.grosse-commande
$ docker compose -f docker-compose.selfhost.yml cp docs/apps/demo/data/acme-orders-day3.csv hub:/tmp/drop/1/acme-desk/acme-orders.csv
$ lm connector run acme-desk-orders-typed
run scheduled: 521207fe-c9e6-48a3-808a-eea36db7d71a
$ lm inbox
ID  WHEN      PROCESS          MESSAGE                                                 ENTITY_KEY
20  just now  grosse-commande  Grosse commande SO-000014 : 5000 € pour P-1003          SO-000014
19  just now  litige-ouvert    Commande SO-000014 du client P-1003 en litige — 5000 €  SO-000014
```

The orders already above 1 000 € when it was applied are its starting point: only SO-000014 enters.

**Result:** two processes, two decisions, the same `ENTITY_KEY`.

`amount` is a number in `DeskOrder`. On a table whose columns are text, as every raw CSV column
is, `amount>1000` still compares it as a number: a process compares numbers and dates like a
[view filter](views.md#filter-grammar). A CSV amount must then be a plain decimal (`5000.00`); a
date is read as UTC.

### Decide once when a salesperson enters a bonus band

Declare the bands, highest first, in one process: the
[manifest above](#a-table-of-bands). Then:

```bash
lm process apply -f docs/apps/demo/processes/35-bonus-bands.yaml
lm inbox --process bonus-commercial
lm inbox get <id>
```

**Result:** a salesperson who enters a higher band lands as one decision, keyed by `commercial`. A
jump from `hors-palier` to `palier-2` decides once, as `palier-2`. `lm inbox get` shows the band,
where it came from, and each line with its values. At the end of the quarter, close it on the same
bands: `lm period close <name> --process bonus-commercial` ([Periods](periods.md#close-by-a-table-of-bands)).

### Turn a process off

```
$ lm process disable litige-ouvert
process litige-ouvert enabled=false
$ lm process list
NAME             ON                     EMIT                      ENABLED  STATE
grosse-commande  connector.v_deskorder  decision.grosse-commande  true     observing
litige-ouvert    connector.v_deskorder  decision.litige-ouvert    false    disabled
$ lm process enable litige-ouvert
process litige-ouvert enabled=true
$ lm process list
NAME             ON                     EMIT                      ENABLED  STATE
grosse-commande  connector.v_deskorder  decision.grosse-commande  true     observing
litige-ouvert    connector.v_deskorder  decision.litige-ouvert    true     observing
$ lm process rm litige-ouvert
process litige-ouvert deleted
$ lm process rm litige-ouvert
Error: API error 404: unknown process: litige-ouvert
```

**Result:** `disable` stops it firing and keeps the manifest; `enable` puts it back, from a new
silent read: what changed while it was off is its starting point. `rm` removes
it for good, with no prompt. In the TUI's `:processes`, the same gestures are `^P` and `Del` on
the row under the cursor. There is no `lm process get`: `e` in the TUI re-opens the stored
manifest.

**When the table leaves the scope** — its entity is applied in another scope, or its connector gets another one — the
process decides nothing more. `lm process list` shows it `suspended`, with the table and the scope. It resumes by itself
once the table is back. To follow the table, apply the process with the new `scope`. What
changed meanwhile is its starting point, as when a process is enabled: it raises nothing.

A decision already open keeps the scope it was born with. `rm`, `disable` or a new `scope` moves
none of them: the same people still see them and can ack them. The next decisions are born under
the new scope.

Each gesture is recorded in the [audit trail](../security/index.md#the-audit-trail).

## Troubleshooting

| Symptom | Cause | Gesture |
|---|---|---|
| apply refused: `unknown key(s) in the manifest: …` | a misspelled field (`mesage:`) | the message lists what `kind:Process` honors — fix the spelling |
| apply refused `404`: `no schema for scope '…' — run discovery first` | `spec.scope` is not a discovered scope | `lm source rediscover --scope <tag>` (`lm_integrator` + `lm_admin`, a scope you hold); `lm source schema --scope <tag>` shows what it holds |
| apply refused: `spec.on.table '…' is not in the '…' scope` | the scope's card does not carry that table: a misspelled name, or an `ext.*` table no run has created yet | `lm source schema --scope <tag>`, then fix the name. For an `ext.*` table, wait for the first run to complete (the hub refreshes the card itself); if the table is still missing, `lm source rediscover --scope <tag>` |
| apply refused: `spec.on.table '…' is a resolution: Entity …` | a process on an Entity that has a `resolution:` is not supported yet | declare it on a `match:` Entity, or on one of the raw tables the message names |
| apply refused: `spec.on.table '…' joins connector.t_…, which cannot fire` | no connector fills one of the Entity's lookup tables | run the connector that fills it, then apply again |
| apply refused: `an index on … cannot serve this key … join the two columns as text …` | a join compares a date or a timestamp with a text column | give both columns the same kind in the connector or the Entity |
| a lookup change decided nothing yet | the work runs in the background, and waits for its index | wait; the decisions arrive in `lm inbox`. A process turned off waits too |
| apply refused `409`: `Entity … was applied while this process was: apply the process again` | the Entity changed between the check and the write | apply the process again |
| an Entity's metric got a new result and nothing decided | it was its first result, or a new definition: a starting point, read silently | expected — the next result decides for the rows that enter |
| apply refused: `spec.on.table '…' is the view of an Entity whose stored definition cannot be read — its owner applies it again first, …` | the Entity was applied by another hub version | its owner applies the Entity again (the hub's administrator, for a shared Entity), then apply the process |
| apply refused: `spec.on.table '…' fuses connector.t_…, which cannot fire` | no connector fills one of the Entity's source tables | run the connector that fills it, then apply again |
| apply refused: `spec.on.table '…' cannot fire …` | the table is in the card but no connector writes rows into it | declare the process on a `connector.t_*` or an `ext.*` table |
| a process on an `ext.*` table never fired on the rows already there | it was applied after those rows landed | expected: see the limit above. Only new rows and source changes fire |
| apply refused: `when: column '…' is not in …`, or `'…' is not an allowed value for …` | an unknown column, or an `=` value outside its declared domain | fix the condition against the card |
| apply refused: `when: cannot compare '…' (…) with '…' (…)` | the two columns are not of one kind (a date against a number) | compare columns of the same kind |
| apply refused: `when: column '…' is not in …` on a `{column}` | the column in braces is not a column of the trigger table | fix the name |
| apply refused: `message references {…} — not a column of …` | a placeholder that is not a column of the trigger table | fix the placeholder, or drop it |
| apply refused: `spec.emit.type … must start with 'decision.'` | an emit type outside the taxonomy | `decision.<something>` |
| a process never fires on a re-run | the rows were already in the table | expected: only new rows fire |
| a declared, enabled process stopped firing | its table vanished | check the hub's log; the other processes keep firing |
| a process still fires after you meant to turn it off | it is still enabled | `lm process disable <name>`, or `lm process rm <name>` |
| apply refused: `spec.on.metric: no metric named …` | no such metric, or one in a scope you do not hold | `lm metric list` shows the metrics you can see |
| apply refused: `spec.on.metric: … is not materialised …` | the metric is read live: it keeps no result | add `materialize: true` to the metric and apply it again |
| apply refused: `spec.on.metric: … groups by a period …` | the metric's `by` holds a `week`, a `month`… | declare a metric without the period, and watch that one |
| apply refused: `spec.scope must be the scope of …` | the process's `scope` is not the metric's | write the metric's scope |
| apply refused: `spec.when: … is not a column of …` (or `spec.emit.message`, `spec.emit.fields`) | a name that is not a column of the metric's row | `lm metric get <name>` shows its columns |
| apply refused: `spec.emit.key is refused with spec.on.metric …` | a `key:` on a process that watches a metric | remove it: the group is the key |
| apply refused: `spec.when: an ordering on … is refused: it is text (a key or a class) of …` | `<`, `<=`, `>` or `>=` on a key or a class | compare a class with `=`: `abc_class=A` |
| apply refused: `spec.when: '…' is not a number or ISO date — >= needs an ordered value` | `<`, `<=`, `>` or `>=` followed by a word, such as a class label (`abc_class >= A`) | a number or a `YYYY-MM-DD` date; a class is compared with `=`: `abc_class=A` |
| apply refused: `spec.when: … is a class of …: its labels are …` | a label the metric does not declare (`D`, `a`) | write one of the labels the message lists |
| `lm process list` shows `suspended: … is not in the '…' scope` | the entity was applied in another scope, or a connector writing the table does not carry this one | apply the process in the scope the table moved to, or give the table its scope back (`lm connector scope add`, or the entity's `scopes:`) |
| `lm process list` shows `suspended: …` | the metric changed under the process: deleted, invalid, no longer materialised, a column gone | fix the metric, or apply the process again to match it; it resumes by itself |
| `lm entity apply` refused `409`: `entity … would not hold a column a row process reads: process … reads '…' in …` | the Entity's new definition drops a column an enabled process on its view reads | keep the column in the Entity; or apply the process again without it, or disable it, then apply the Entity |
| apply refused: `spec.when reads '…', not a column of …` (or another place it reads) | the Entity under the view was applied without that column; the scope's card may not show it yet | fix the process to read a column the Entity holds |
| `lm process enable` refused `409`: `process … cannot be enabled: … reads '…', not a column of …` | the Entity was applied without that column while the process was off | apply the process again without it, or apply the Entity with the column again, then enable it |
| `lm process list` shows the process off, with `an apply of entity … disabled it: … reads '…', not a column of …` | the hub's administrator applied a shared Entity without a column your process reads | the same: apply the process again without it, or wait for the Entity to hold it again, then `lm process enable` |
| a process on a metric decided nothing for groups already inside | expected: what is true at apply is its starting point | only a group that enters later decides |
| decisions show in `lm inbox` but never reach an external system | no webhook subscription for the tenant | `lm integration add` (`lm_integrator` + `lm_admin`) |
| `Error: access refused (403): scope not granted` | you are scope-bound and `spec.scope` is not one of your grants | ask for that `scope:` role, or declare under a granted scope |
| `API error 403 (forbidden): no details from the server` | you do not hold `lm_admin` | ask your administrator; no `lm` command lists your roles (`GET /api/bff/v1/me` returns them under `roles`) |
| apply warns: `This table has no declared key. …` | the table keeps every version of a row (a CSV), so a changed row is a new one and may decide again | watch an Entity matched on the document's key, or declare `pk_columns` on a `jdbc-generic` connector |
| a row already in the condition did not decide | it was inside when the process was applied (or enabled again, or its condition changed): it is the starting point | expected — it decides once it leaves the condition and enters again |
| a row that stays in the condition decides nothing more | a decision is an entry, not a state | subscribe a webhook to `data.row.changed` to hear every change |
| `lm process list` shows `baselining` for a while | the process is reading every row once, silently | wait; changes made meanwhile are evaluated when it ends |
| `lm process list` shows `baselining: the table it watches no longer exists` | the table was dropped since the apply | run its connector again, or remove the process (`lm process rm`); the hub tries the read again every two minutes |
| `lm process list` shows `baselining: the Entity view it watches no longer exists — apply the Entity again` | the Entity's view was dropped with a table it read | apply the Entity again (`lm entity apply`); running a connector does not rebuild the view |
| `lm process list` shows `baselining: a match column of its Entity no longer exists — apply the Entity again` | a column the Entity matches on is gone from its view | apply the Entity again |
| `lm process list` shows `baselining: its starting point could not be read: …` | the read failed for another reason: a database statement (its SQLSTATE between the brackets) or a step of the hub's; the hub log has the detail | the hub tries the read again every two minutes |
| a process turned off during its starting point | the reading stops, and changes made meanwhile decide nothing | expected — enabling it again takes a new starting point |

## See also

- [The demo desk](demo-desk.md) — the order book every screen here reads
- [Inbox](inbox.md) — where a human sees and disposes of the emitted decisions
- [Admin API guide — Integration Hub](../admin-console-guide.md#send-events-out-to-another-system) — the webhook subscription delivery depends on
- [Workflows](workflows.md) — declares what a status column's values *mean*, and watches for documents that stop moving
- [Kafka connector](../connectors/kafka.md) — events *into* the hub
- [Periods](periods.md) — close a period: each subject's figures and tier, evaluated on the day you close it
