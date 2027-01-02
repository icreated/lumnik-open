# kind: Process — react

> Be told, once, when a row enters a condition you declared: an order in dispute, a stock under its minimum. The decision
> lands in the [inbox](inbox.md). A webhook carries it on to n8n, Make, Zapier or your own endpoint.

| | |
|---|---|
| **Kind** | `Process` — `apps.lumnik.io/v1` |
| **Watches** | the table a connector fills, an [Entity](#watch-an-entity), or a [metric](processes-metrics.md) |
| **Conditions** | the [filters of a view](views.md#filter-grammar), all of them true at once |
| **Gives** | one `decision.<name>` each time a row [enters](#decided-on-entry) the condition, with your sentence and its values |
| **Commands** | `lm process apply` · `list` · `disable` · `enable` · `rm` — all need `lm_admin` |
| **Edition** | Open |

A process changes nothing and calls no one. What is already true when you apply it decides nothing. A process whose table
is gone is skipped: the others keep deciding.

## Quickstart

!!! note "Every screen on this page reads the demo desk that ships with the repo"
    An order book whose export arrives every morning, under `docs/apps/demo/`. Land it first —
    [The demo desk](demo-desk.md#landing-the-sources) has the commands.

The process watches the desk's orders through the `DeskOrder` [Entity](../entities.md), matched on
the order number: the export is a CSV, which declares no key, so the Entity is what keeps one order
one order from one export to the next. Land the typed orders first:

```
$ lm apply -f docs/apps/demo/sources/31-orders-typed.yaml
Applied connector "acme-desk-orders-typed" — 1 endpoint
$ lm connector run acme-desk-orders-typed
run scheduled: 06a808c5-609c-4cee-a25e-e0ffcaef8518
```

Wait until the run reads `Completed` in `lm run list`, then apply the Entity:

```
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
run scheduled: 4505332a-d0b1-44d1-86ae-19b67ace6328
```

(`hub` is the hub's service in the self-host stack; the file goes on the hub's disk.)

Wait until the process has read the run, with the id you were given:

```
$ lm run get 4505332a --wait-evaluated
ID        CONNECTOR               ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE          EVALUATED
4505332a  acme-desk-orders-typed  default   Completed  13  13   0        0             2026-12-28 21:53  2026-12-28 21:53  2026-12-28 21:53  yes
```

Thirteen rows read, one of them new. `EVALUATED` reads `yes`: the decision is ready.

```
$ lm inbox --process litige-ouvert
ID  WHEN      PROCESS        MESSAGE                                                ENTITY_KEY
12  just now  litige-ouvert  Commande SO-000013 du client P-1007 en litige — 860 €  SO-000013
```

One decision for the one order that entered. `ENTITY_KEY` is its number (`key: order_no`).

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

## More a Process can do

| You want to | Read |
|---|---|
| decide once for the level reached: a bonus, a tier, an alert that rises | <a id="a-table-of-bands"></a><a id="which-band-a-row-is-in"></a><a id="what-decides"></a><a id="a-descent"></a><a id="only-from-some-bands"></a><a id="a-re-apply"></a><a id="a-row-deleted"></a><a id="the-decision"></a><a id="a-table-on-a-metric"></a>[A table of bands](processes-bands.md) |
| watch a figure computed over many rows: a class, a total, a share | <a id="watch-a-metric"></a><a id="what-a-decision-cites"></a><a id="the-detail-of-one-decision"></a><a id="the-models-explanation"></a><a id="a-descents-explanation"></a><a id="what-a-process-on-a-metric-needs"></a><a id="when-the-metric-changes"></a>[Watch a metric](processes-metrics.md) |
| decide because time passes: a silence, a state that lasts, a reading too old | <a id="a-condition-that-reads-the-clock"></a><a id="held-for-a-duration"></a><a id="a-reading-too-old-to-judge"></a>[Time](processes-time.md) |
| decide on how a value moved, or on the minutes spent above a limit | [The reading before](../entities-readings.md#the-reading-before-previous), [Time in a condition](../entities-readings.md#time-in-a-condition-spans) |
| name the devices behind a zone's alert, or raise one alert for one fault | <a id="the-members-that-put-it-there"></a><a id="one-fault-one-obligation"></a>[Groups](processes-groups.md) |
| decide when a joined row changes: an instrument's register, a room's reading | <a id="a-change-in-a-lookup"></a><a id="a-change-in-a-joined-entity"></a>[When a joined row changes](../entities-joins.md#when-a-joined-row-changes) |

## Wait for a run's decisions

A run ends a few seconds before its rows are evaluated. `lm run get ID --wait-evaluated`, as in the
[quickstart](#quickstart), waits until the processes reading the run's table when it started have read them: a process on
that table, or on an Entity that fuses it.

**The other examples of these pages leave this command out.** Run it after each `lm connector run`, before you read the inbox.

Once `EVALUATED` reads `yes`, an empty inbox means no decision, not "not yet". A process on another
table changes nothing here: apply, enable or disable one during the run, and the run still reads `yes`.

While a process reads its [starting point](#decided-on-entry), or the minute's pass of a process
that [reads the clock](processes-time.md#a-condition-that-reads-the-clock), `EVALUATED` stays `no`. It turns `yes`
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

A process on an Entity that only joins the run's table ([a lookup](../entities-joins.md#a-change-in-a-lookup)) is not
waited for: its decisions reach the inbox a little later, and `--wait-evaluated` does not wait for
them. A run on that table with no other process reading it exits `1`.

A run whose endpoint names no table is judged against every process of the tenant on rows,
whatever table it reads. A process changed anywhere in the tenant makes that run unknown.

A [Process on a metric](processes-metrics.md#watch-a-metric) reads no run's rows: `--wait-evaluated` does not wait for
it. It decides once the metric's new result is published: wait until `lm metric get` shows that
result (its `computed` or `coverage` line), then read the inbox.

## The manifest

| Field | Required | Meaning |
|---|---|---|
| `metadata.name` | yes | kebab-case (`[a-z0-9-]+`), at most 112 characters; becomes the event's `process` |
| `spec.scope` | yes | the scope whose [schema card](../rag/http-api.md#schema-admin) declares `on.table`; on a metric, the metric's own scope |
| `spec.on.event` | yes | `data.row.changed` for rows, or `metric.published` for a metric's results ([Watch a metric](processes-metrics.md#watch-a-metric)) |
| `spec.on.table` | with `data.row.changed` | the table the connector fills (`connector.t_<name>`) — see [Watch the table the connector fills](#watch-the-table-the-connector-fills) |
| `spec.on.metric` | with `metric.published` | the [materialised metric](metrics.md#be-told-when-a-new-result-is-published) whose results the process watches |
| `spec.when[]` | yes (≥ 1), unless `spec.bands` | conditions in the [view filter grammar](views.md#filter-grammar), ANDed. The right-hand side may name another column of the row, [`{column}`](#compare-two-columns-of-the-same-row), or the clock, [`now-12h`](processes-time.md#a-condition-that-reads-the-clock) |
| `spec.hold` | no; with `spec.when` on rows | how long the `when` must [hold](processes-time.md#held-for-a-duration) before it decides: `30m`, `2h`, `1d`, or a number column of the row, `"{hold_minutes}m"` |
| `spec.bands[]`, `spec.default`, `spec.descent` | in place of `spec.when`, on rows | a [table of bands](processes-bands.md#a-table-of-bands): one decision for the band entered |
| `spec.emit.type` | yes | **must start with `decision.`** |
| `spec.emit.message` | yes, unless `spec.bands` | the human sentence, `{col}`-templated. With `spec.bands`, each band carries its own |
| `spec.emit.fields` | no | columns the payload's `fields` carries besides those the message names — what an automation needs but a reader should not see; each must be a column of `on.table` |
| `spec.held_by` | no | `{ process, key }`: the parent Process whose condition holds this one's decisions, and the column holding the parent row's key — [Groups](processes-groups.md#one-fault-one-obligation) |
| `spec.emit.members` | no | the members of the row's group the decision names — [Groups](processes-groups.md#the-members-that-put-it-there) |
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
single source holds: a credit limit from the ERP and a segment from the CRM. When a row leaves a source's file, or takes
another key, its fused row is evaluated again too, with what the other sources say.
Deleting a connector or an endpoint re-evaluates nothing.

```yaml
spec:
  scope: desk
  on: { event: data.row.changed, table: connector.v_acmecustomer }
  when: [ city=Lyon ]
  emit: { type: decision.lyon, message: "Client {name} à Lyon" }
```

The full file is `docs/apps/demo/processes/30-lyon-customer.yaml`.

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
- **A change in a lookup:** see [Entities — joins](../entities-joins.md#a-change-in-a-lookup). **In another Entity it joins:** see
  [A change in a joined Entity](../entities-joins.md#a-change-in-a-joined-entity).
- **An Entity that joins a metric:** a new result of the metric re-evaluates the rows of the groups
  whose figures changed. See
  [Entities — join a metric](../entities-metric-joins.md#watch-its-rows-with-a-process). A process
  may read a formula of the Entity too: its decision cites it under `COMPOSED`, with each metric it
  read ([Compose a figure](../entities-metric-joins.md#compose-a-figure-from-several-metrics)). A
  column joined from a `periods` window needs `roll`
  ([Join a period's window](../entities-metric-joins.md#join-a-periods-window)).
- **The rows already there when the process is applied** are its starting point, read once, silently
  ([Decided on entry](#decided-on-entry)).
- **An Entity applied again with another match key** gives the process a new starting point: it reads
  the rows once more, silently ([Decided on entry](#decided-on-entry)).

An Entity that matches on a decimal applies. A process on it does not
(`docs/apps/demo/entities/66-partner-by-amount.yaml`, `docs/apps/demo/processes/63-refused-decimal-key.yaml`).
Its rows come from the connector of `docs/apps/demo/sources/72-due-partner-typed.yaml`, applied and run first:

```
$ lm entity apply -f docs/apps/demo/entities/66-partner-by-amount.yaml
Applied entity "PartnerByAmount" → connector."v_partnerbyamount"
$ lm process apply -f docs/apps/demo/processes/63-refused-decimal-key.yaml
Error: API error 400: an index on connector.t_due_partner cannot serve this key: it is read through trim_scale, and under row-level security PostgreSQL does not let an index serve a call to it — use a text, a whole-number or a timestamptz match key
```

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
  inside. In a [table of bands](processes-bands.md#which-band-a-row-is-in), such a line says nothing (`?`).
- **Dates:** a date and a timestamp compare as instants. A date is read as midnight UTC.
- **Two bounds:** conditions are ANDed. For "before the start **or** after the end", declare two processes.
- **Views:** a view filter stays literal-only. This is for processes.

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
operator's minimum's unit ([Two sources, two units](../units.md#two-sources-two-units-units)):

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
  `fields`'. In a [table of bands](processes-bands.md#a-table-of-bands), the band it decides on.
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
  read reaches it is part of the starting point. If a run is writing the table when you apply, its rows are part of it too:
  `lm process list` says `baselining` meanwhile. A re-apply that changes the table or the condition reads again; one that
  changes the message, the type, the key or the fields keeps what was seen.
- **You apply the Entity again.** The process takes a new starting point when the change can alter a value: `match:`, the
  sources or their order, the column read, a join, `prefer:`, a formula, a unit. A new label, or a column added or removed,
  changes nothing.
- **You delete the connector that fills the table.** Its rows go, and the process waits
  ([below](#the-connector-of-a-watched-table-is-deleted)).
- **Off, then on.** `lm process enable` starts again from a new silent read: what changed while it
  was off was not seen ([Turn a process off](#turn-a-process-off)).
- **Two runs within a few seconds.** The process looks at a row as it is when its turn comes, every 5
  seconds. A row that enters the condition and leaves it in between decides nothing. A
  [Workflow's entry](workflows-entries.md) counts every version instead.
- **An empty value is not « outside ».** When a column the condition reads is empty (a `NULL`, a
  lookup row missing), the row keeps where it was. A row inside stays inside, and does not decide
  again when the value comes back. A row empty since the process started does not decide either
  when its value comes: it was never seen outside.
- **A row removed from the source** counts as outside after at most ten minutes. If it comes back
  inside after that, it decides again. If it comes back sooner, it does not.
- **While a large table is read**, the changes that arrive wait and are evaluated at the end: an
  order the read found outside that comes inside meanwhile decides, once.

### The connector of a watched table is deleted

`stock-ko` watches the table of the `stock-status` connector. The connector is deleted:

```
$ lm connector delete stock-status --force
deleted: stock-status
$ lm process list
NAME      ON                        EMIT               ENABLED  STATE
stock-ko  connector.t_stock_status  decision.stock-ko  true     baselining: the connector that filled its table was deleted: it starts again after the first run that fills it to the end
```

Apply the connector again, and run it:

```
$ lm apply -f stock-status.yaml
Applied connector "stock-status" — 1 endpoint
$ lm run get 64fc9cf4
ID        CONNECTOR     ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE          EVALUATED
64fc9cf4  stock-status  default   Completed  2   2    0        0             2026-12-31 10:44  2026-12-31 10:44  2026-12-31 10:44  no
$ lm process list
NAME      ON                        EMIT               ENABLED  STATE
stock-ko  connector.t_stock_status  decision.stock-ko  true     observing
```

- **What the first run brings in decides nothing**: it is the new starting point. After it, a row that enters the condition
  decides, as before.
- **Several endpoints fill the table?** The process waits until each has read its source to the end.
- **The table came from `lm csv ingest`?** Load the file again.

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

A [table of bands](processes-bands.md#a-table-of-bands) is refused at apply, with a `400`, when:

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
run scheduled: 0b9107ad-…
$ lm run get 0b9107ad --wait-evaluated
ID        CONNECTOR               ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE          EVALUATED
0b9107ad  acme-desk-orders-typed  default   Completed  14  14   0        0             2026-12-28 21:54  2026-12-28 21:54  2026-12-28 21:54  yes
$ lm inbox
ID  WHEN      PROCESS          MESSAGE                                                 ENTITY_KEY
27  just now  litige-ouvert    Commande SO-000014 du client P-1003 en litige — 5000 €  SO-000014
26  just now  grosse-commande  Grosse commande SO-000014 : 5000 € pour P-1003          SO-000014
14  just now  litige-ouvert    Commande SO-000013 du client P-1007 en litige — 860 €   SO-000013
```

The orders already above 1 000 € when it was applied are its starting point: only SO-000014 enters. SO-000013 is the decision of day 2.

**Result:** two processes, two decisions on SO-000014, the same `ENTITY_KEY`.

`amount` is a number in `DeskOrder`. On a table whose columns are text, as every raw CSV column
is, `amount>1000` still compares it as a number: a process compares numbers and dates like a
[view filter](views.md#filter-grammar). A CSV amount must then be a plain decimal (`5000.00`); a
date is read as UTC.

### Decide once when a salesperson enters a bonus band

Declare the bands, highest first, in one process: the
[manifest of the bands](processes-bands.md#a-table-of-bands). Then:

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
silent read: what changed while it was off is its starting point. Applied again while it is off, a process stays off, and the
apply says so: `warning: still disabled, as it was before this apply: lm process enable litige-ouvert turns it on`. `rm` removes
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
| `lm process list` and `lm status` say `suspended: metric m_open, joined by its entity, is invalid: …` | the metric no longer computes, so the column the condition reads is empty | read the end of the message: it says what the metric misses, often a column its entity lost. Put it back. The process then goes on by itself |
| apply refused: `an index on … cannot serve this key … join the two columns as text …` | a join compares a date or a timestamp with a text column | give both columns the same kind in the connector or the Entity |
| a lookup change decided nothing yet | the work runs in the background, and waits for its index | wait; the decisions arrive in `lm inbox`. A process turned off waits too |
| apply refused `409`: `Entity … was applied while this process was: apply the process again` | the Entity changed between the check and the write | apply the process again |
| an Entity's metric got a new result and nothing decided | it was its first result, or a new definition: a starting point, read silently | expected — the next result decides for the rows that enter |
| apply refused: `spec.on.table '…' is the view of an Entity whose stored definition cannot be read — its owner applies it again first, …` | the Entity was applied by another hub version | its owner applies the Entity again (the hub's administrator, for a shared Entity), then apply the process |
| apply refused: `spec.on.table '…' fuses connector.t_…, which cannot fire` | no connector fills one of the Entity's source tables | run the connector that fills it, then apply again |
| apply refused: `spec.on.table '…' cannot fire …` | the table is in the card but no connector writes rows into it | declare the process on a `connector.t_*` or an `ext.*` table |
| a process on an `ext.*` table never fired on the rows already there | it was applied after those rows landed | expected ([Processes on REST tables](#processes-on-rest-tables)). Only new rows and source changes fire |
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
| `lm process list` shows `baselining: the connector that filled its table was deleted: …` | the table's rows went with their connector | apply a connector that fills it, and run each of its endpoints to its end; or remove the process (`lm process rm`) |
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
