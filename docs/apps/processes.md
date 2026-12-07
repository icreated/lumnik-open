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
- **[Decides when a group enters, on a metric.](#watch-a-metric)** A product that enters class A
  decides once, with the numbers that made it true. One already there decides nothing.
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
evaluated. `lm run get --wait-evaluated` waits until every enabled process has read them:

```
$ lm run get 46824174 --wait-evaluated
ID        CONNECTOR               ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE          EVALUATED
46824174  acme-desk-orders-typed  default   Completed  13  13   0        0             2026-12-05 00:17  2026-12-05 00:17  2026-12-05 00:17  yes
```

Once `EVALUATED` reads `yes`, an empty inbox means no decision, not "not yet". `--wait-evaluated`
exits `1` when the hub cannot tell (a process changed during the run): run it again.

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
| `spec.when[]` | yes (≥ 1) | conditions in the [view filter grammar](views.md#filter-grammar), ANDed. The right-hand side may name another column of the row: [`{column}`](#compare-two-columns-of-the-same-row) |
| `spec.emit.type` | yes | **must start with `decision.`** |
| `spec.emit.message` | yes | the human sentence, `{col}`-templated |
| `spec.emit.fields` | no | columns the payload's `fields` carries besides those the message names — what an automation needs but a reader should not see; each must be a column of `on.table` |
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
  A process applied on such a key by an older hub keeps running, slowly: change the key, then apply the process again.
- **A change in a lookup:** see [below](#a-change-in-a-lookup).
- **An Entity that joins a metric:** a new result of the metric re-evaluates the rows of the groups
  whose figures changed. See
  [Entities — join a metric](../entities-metric-joins.md#watch-its-rows-with-a-process).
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
- **Nulls:** a null on either side never matches, as for a literal.
- **Dates:** a date and a timestamp compare as instants. A date is read as midnight UTC.
- **Two bounds:** conditions are ANDed. For "before the start **or** after the end", declare two processes.
- **Views:** a view filter stays literal-only. This is for processes.

## Message templating

`{col}` inserts the row's value — `"Commande {order_no} du client {code} en litige — {amount} €"`.

- A `NULL` renders as an empty string.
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
run scheduled: fbcd9c63-57de-4b7c-a14f-86b520dc7fad
```

The run lands, the metric computes its new result, and each process reads it. A few seconds later:

```
$ lm inbox
ID  WHEN      PROCESS            MESSAGE                                    ENTITY_KEY
11  just now  product-over-4500  P-1003 dépasse 4 500 € commandés — 5090 €  {"code":"P-1003"}
10  just now  product-enters-a   P-1003 passe en classe A — 5090 €          {"code":"P-1003"}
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
    "id": 11,
    "occurredAt": "2026-11-29T22:15:26.057683Z",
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
        "as_of": "2026-11-29T22:15:16.614971Z",
        "title": "Valeur commandée par produit (suivie)",
        "generation": 3,
        "computed_at": "2026-11-29T22:15:21.016495Z",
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
        "last_outside_generation": 2
      }
    }
  }
]
```

| Field | Says |
|---|---|
| `metric` | the result read: its `generation`, `as_of` (when its data last landed, `null` if none had), `computed_at`, the metric's `definition_version`, and its `by`: the group's keys in their declared order |
| `subject` | the group, every key. Its keys come in no fixed order: `metric.by` gives the metric's, which `lm inbox get` and the app follow |
| `condition` | `when:` as you wrote it |
| `values` | each column the decision shows, once: the condition's, then the message's, then `emit.fields`'. Each with its unit and its definition, both from the metric. A key the message or `emit.fields` names is in `subject`, and `_disputed` in `disputed`, not here. A formula's definition names every measure it reads, so the decision explains its figure on its own: `formula(round(taux, 1)); taux = formula((en_litige / commandes) * 100); en_litige = count(rows) filter (status~litige); commandes = count(rows); over: by client`. `over:` is the rows every measure is taken over: the metric's `where` and `by` |
| `margin` | how far inside: only for one comparison with a number. `product-enters-a` has none: a class has no distance. It reads the condition only, as `condition` does |
| `entered_since` | the last result where the group did not meet the condition: outside it, or without a row. Here 2, the result the processes started from |
| `disputed` | the `_disputed` count behind the group's value: the group's own rows, or its whole partition's for a metric with `across`. It never stops a decision |
| `scope` | the process's scope, which is the metric's |

A JSON object's keys come in no fixed order: read them by name. The numbers are the metric's, never
a model's. A decision about a row has no `evidence`. `entity` names where the group lives: the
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

### The detail of one decision

`lm inbox get <id>` reads the evidence for you: the result, the group, why, since when, and what
would end it.

```
$ lm inbox get 8
DECISION   8 · product-over-4500 · 2026-12-06 18:09 · open
MESSAGE    P-1003 dépasse 4 500 € commandés — 5090 €
METRIC     Valeur commandée par produit (suivie) · result 2 · as of 2026-12-06 18:09
SUBJECT    code P-1003
WHY        order_value > 4500: 5090 EUR, 590 inside  (sum(amount), by code)
SINCE      not met at result 1
ENDS WHEN  order_value <= 4500
DISPUTED   0
$ lm inbox get 7
DECISION   7 · product-enters-a · 2026-12-06 18:09 · open
MESSAGE    P-1003 passe en classe A — 5090 €
METRIC     Valeur commandée par produit (suivie) · result 2 · as of 2026-12-06 18:09
SUBJECT    code P-1003
WHY        abc_class = A: A  (pareto(order_value, bounds [80, 95], labels [A, B, C]) over every group, prior mass, null and ≤ 0 unclassified: this group's class; null when unclassified)
CITED      order_value: 5090 EUR  (sum(amount), by code)
SINCE      not met at result 1
ENDS WHEN  abc_class is no longer A
DISPUTED   0
```

This capture comes from a later run of the same steps, so its decision ids, dates and result
numbers differ from the inbox above.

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
$ lm inbox get 11 -o json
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
| `value`, `unit`, `definition` | the value that met the condition, from the metric |
| `operand` | what it is compared with. `kind` is `numeric` or `temporal` (after `<` `<=` `>` `>=`), `text` (after `=` and `~`, a class too), or `column`, with that column's value |
| `endOperator` | what ends the condition: `<=`, `<`, `>=`, `>`, `not_equal`, `not_contains` |
| `cited` | beside `conditions`: each other value the evidence cites, what the message and `emit.fields` show, with its `value`, `unit` and `definition`. Absent when there is none. `CITED` and the app print each one |

The observed value comes from the metric and keeps its type. The operand comes from the condition the
decision recorded and keeps its writing: `1e3` stays `1e3`, `0042` stays `0042`. A decision about a
row has no `reading`, nor one whose evidence the hub cannot read: `lm inbox get` then shows what it
carries. The same detail opens in the business app when you [tap a decision](pwa.md#inbox-decisions).

### The model's explanation

On request, the model puts a decision into a sentence or two. It reads the decision's evidence and
its message, nothing else: no row, no other decision. It tells the condition apart from the figures
the message only shows. It decides nothing.
Its sentence comes after the detail, never in its place, and says it is the model's.

```
$ lm inbox get 11 --explain
DECISION   11 · product-over-4500 · 2026-11-29 23:15 · open
MESSAGE    P-1003 dépasse 4 500 € commandés — 5090 €
METRIC     Valeur commandée par produit (suivie) · result 3 · as of 2026-11-29 23:15
SUBJECT    code P-1003
WHY        order_value > 4500: 5090 EUR, 590 inside  (sum(amount), by code)
SINCE      not met at result 2
ENDS WHEN  order_value <= 4500
DISPUTED   0
EXPLAINED  The decision was opened because the order value for product P-1003 exceeded 4,500 €, as evidenced by the reading of 5,090 €. The decision will end when the order value is 4,500 € or less.
           (written by the model, from this decision's evidence only)
```

`--lang fr` asks for it in French. In the business app, **Expliquer** in the decision's sheet asks
the same, in French. The button shows on a decision of a process on a metric, when the hub has a
model:

![A decision's detail, then the model's sentence, marked as written by the model from the evidence only](img/pwa-10-decision-explained.png){ width="260" }

The hub checks every sentence before you see it. The sentence may use the figures, codes and class
of the evidence and of the message (`5090`, `4 500`, `P-1003`; `A` for decision 10). It is refused
when it holds:

- a figure that neither the evidence nor the message holds, a threshold included;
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
or does not answer gives `Error: API error 503: model unavailable`, and the app says « Explication
indisponible pour le moment. ». Only a decision of a process on a metric has an explanation; any
other answers `refused (not a decision its evidence can explain)`. `-o json` adds `explanation`: the
hub's answer, `text` and `lang`, or `refused`.

With the AI switched off (`LUMNIK_AI_ENABLED=false`), or in the Open edition, there is no model. The
app shows no **Expliquer**. `lm` prints the detail, then the hub's answer:

```
$ lm inbox get 11 --explain
DECISION   11 · product-over-4500 · 2026-11-29 23:15 · open
MESSAGE    P-1003 dépasse 4 500 € commandés — 5090 €
METRIC     Valeur commandée par produit (suivie) · result 3 · as of 2026-11-29 23:15
SUBJECT    code P-1003
WHY        order_value > 4500: 5090 EUR, 590 inside  (sum(amount), by code)
SINCE      not met at result 2
ENDS WHEN  order_value <= 4500
DISPUTED   0
Error: API error 503: no model
```

The decision and its detail are the same with or without the AI.

What the check does not see:

- a number written in words ("deux semaines");
- a cause or advice in plain words: the model is told not to give one, nothing more;
- a column or a thing named by an ordinary word. In the app above, the model calls the product
  P-1003 « la commande »: the words around the figures are the model's;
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

### Turn a process off

```
$ lm process disable litige-ouvert
process litige-ouvert enabled=false
$ lm process list
NAME             ON                     EMIT                      ENABLED  STATE
grosse-commande  connector.v_deskorder  decision.grosse-commande  true     observing
litige-ouvert    connector.v_deskorder  decision.litige-ouvert    false    observing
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
| apply refused: `spec.on.table '…' is the view of an Entity whose stored definition cannot be read` | the Entity was applied by another hub version | apply the Entity again, then the process |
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
| `lm process list` shows `suspended: …` | the metric changed under the process: deleted, invalid, no longer materialised, a column gone | fix the metric, or apply the process again to match it; it resumes by itself |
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
