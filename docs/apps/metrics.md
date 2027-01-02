# Metrics — declare a figure once

> A metric is a figure with a name: what it counts or adds, over which rows, in which unit. Everyone then reads the same
> number: `lm`, the app, the chat, an export, an alert.

Six sales lines:

| line | product | amount |
|---|---|---|
| 1 | A | 100 |
| 2 | A | 70 |
| 3 | A | *(empty)* |
| 4 | B | 30 |
| 5 | C | -20 |
| 6 | D | *(empty)* |

```yaml
--8<-- "docs/apps/demo/metrics/05-by-hand.yaml"
```

| product | lines | priced | sales | average | big | big_rate |
|---|---|---|---|---|---|---|
| A | 3 | 2 | 170 | 85 | 2 | 100.0 |
| B | 1 | 1 | 30 | 30 | 0 | 0.0 |
| C | 1 | 1 | -20 | -20 | 0 | 0.0 |
| D | 1 | 0 | *(empty)* | *(empty)* | 0 | *(empty)* |

Do it again by hand, for A:

- `lines`: 3 lines. `priced`: 2 lines have an amount.
- `sales`: 100 + 70 = 170. The empty amount is skipped, not read as 0.
- `average`: 170 / 2 = 85, not 170 / 3.
- `big_rate`: 2 / 2 × 100 = 100.0.

D has no known amount. Its sales are **empty, not 0**. A division by 0 is empty too.

!!! note "A metric reads the entity's rows, not the file's lines"
    Two lines with the same `match` key are one row. To add order lines, the entity's `match` must name the line, not only
    the order.

## Which page do I need?

| I want… | Write | Page |
|---|---|---|
| a count, a sum, an average, a rate, per product or per month | `measures`, `by`, `where` | this page |
| each product's share, rank, ABC class or quartile | `across` | [Position among the others](metrics-across.md) |
| how regular it is over the weeks: mean, spread, XYZ, rare demand | `over_time` | [Regularity over time](metrics-over-time.md) |
| this quarter against the last, this month against the one before | `periods` | [This period against the last](metrics-periods.md) |
| a number of days: late, waiting, paid after | `durations` | [A delay in days](metrics-durations.md) |
| the figure beside each customer, or two metrics in one formula | `joins: metric:`, `formulas` on the entity | [Join a metric](../entities-metric-joins.md) |
| be told when it crosses a threshold | a Process | [Watch a metric](processes-metrics.md#watch-a-metric) |
| know if you can believe it this morning | a Vital | [Vitals and Lux](lux.md) |
| a slow metric, or « how old is this number? » | `materialize: true` | [Heavy metrics](#heavy-metrics) |

`over_time`, `periods` and an open delay (`open: coverage`) need `materialize: true`.

## Set it up yourself

Copy the demo's files into your tenant's folder first, as the [demo desk](demo-desk.md#landing-the-sources) does.

### Play the six sales lines

The source reads `hand-lines.csv`. The entity makes one row per line of the file: `match: [line]`.

```yaml
--8<-- "docs/apps/demo/entities/57-hand-line.yaml"
```

```
$ lm apply -f docs/apps/demo/sources/32-hand-lines.yaml
Applied connector "hand-lines" — 1 endpoint
$ lm connector run hand-lines
run scheduled: d78f0fd4-2342-410a-aeb4-6404c26d6d95
```

Once the run is `Completed`:

```
$ lm entity apply -f docs/apps/demo/entities/57-hand-line.yaml
Applied entity "HandLine" → connector."v_handline"
$ lm metric apply -f docs/apps/demo/metrics/05-by-hand.yaml
Applied metric "by_hand" (definition version 1)
$ lm metric get by_hand
Sales by product

PRODUCT  LINES  PRICED  SALES  AVERAGE               BIG  BIG_RATE  _DISPUTED
A        3      2       170    85.0000000000000000   2    100.0     0
B        1      1       30     30.0000000000000000   0    0.0       0
C        1      1       -20    -20.0000000000000000  0    0.0       0
D        1      0                                    0              0

  sales: EUR
  average: EUR
  big_rate: %
  lines = count(rows), by product
  priced = count(amount), by product
  sales = sum(amount), by product
  average = avg(amount), by product
  big = count(rows) filter (amount>=50), by product
  big_rate = formula(round((big / priced) * 100, 1)), by product
  data as of: 2026-12-28T14:26:40Z (held by hand-lines/default)
```

These are the figures of the table above. `lm` prints an average with all its decimals.

### Land the typed orders

The orders come from `docs/apps/demo/data/acme-orders.csv`. This source reads it with `amount` typed as a
number, because a metric sums numbers only:

```yaml
--8<-- "docs/apps/demo/sources/31-orders-typed.yaml"
```

```
$ lm apply -f docs/apps/demo/sources/31-orders-typed.yaml
Applied connector "acme-desk-orders-typed" — 1 endpoint
$ lm connector run acme-desk-orders-typed
run scheduled: 226782a9-f4ad-4cc6-8a0a-92873055cbbc
```

Wait until the run says `Completed`:

```
$ lm run list --connector acme-desk-orders-typed
ID        CONNECTOR               ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
226782a9  acme-desk-orders-typed  default   Completed  12  12   0        0             2026-12-28 15:40  2026-12-28 15:40  2026-12-28 01:47
```

### Apply the entity

```yaml
--8<-- "docs/apps/demo/entities/56-order.yaml"
```

Look at the `STATUS` column. The four orders in progress are spelled three ways:

```
$ lm entity apply -f docs/apps/demo/entities/56-order.yaml
Applied entity "DeskOrder" → connector."v_deskorder"
$ lm --context desk entity get deskorder
ORDER_NO   CODE    STATUS     AMOUNT  ORDERED_ON  _CONFLICTS
SO-000001  P-1000  En cours   1250    2026-08-02  {}
SO-000002  P-1001  fini       380.5   2026-08-03  {}
SO-000003  P-1002  TERMINE    2200    2026-08-03  {}
SO-000004  P-1003  BROUILLON  90      2026-08-05  {}
SO-000005  P-1000  encours    640     2026-08-06  {}
SO-000006  P-1008  EN LITIGE  4100    2026-08-07  {}
SO-000007  P-1005  En cours   15.75   2026-08-09  {}
SO-000008  P-1009  Terminé    999.99  2026-08-10  {}
SO-000009  P-1010             120     2026-08-11  {}
SO-000010  P-1004  EN LITIGE  77      2026-08-12  {}
SO-000011  P-1006  BROUILLON  3000    2026-08-12  {}
SO-000012  P-1011  En cours   55      2026-08-13  {}
```

SO-000001, SO-000005, SO-000007 and SO-000012 come to 1960.75.

### Apply the metric

```
$ lm metric apply -f docs/apps/demo/metrics/10-open-orders.yaml
Applied metric "open_orders" (definition version 1)
$ lm metric list
NAME         TITLE               ENTITY     SCOPE  STATUS  MATERIALIZED  REASON
by_hand      Sales by product    HandLine   desk   valid
open_orders  Commandes en cours  DeskOrder  desk   valid
```

### Read it without the chat

`lm metric get` prints the numbers, the unit, how each one is computed, and the date of the data:

```
$ lm --context desk metric get open_orders
Commandes en cours

OPEN_AMOUNT  OPEN_ORDERS  _DISPUTED
1960.75      4            0

  open_amount: EUR
  open_amount = sum(amount) where status~cours
  open_orders = count(rows) where status~cours
  data as of: 2026-12-28T00:47:27Z (held by acme-desk-orders-typed/default)
```

- `_DISPUTED` counts the orders whose sources disagree on a column the metric reads.
- `data as of` is how recent the data is: what the oldest source under the entity attests
  ([Three dates](#three-dates-data-as-of-computed-coverage)).

## What the chat answers, before and after

The desk's orders come from an old ERP. Its users typed the status by hand: `En cours`, `encours`,
`TERMINE `. Ask the chat how many orders are in progress. It cannot say:

```
$ lm --context desk ask "Combien de commandes sont en cours ?" --scope desk
I can't answer that from the data available for this scope — the question doesn't map to the declared schema.
```

The metric declares that number once:

```yaml
--8<-- "docs/apps/demo/metrics/10-open-orders.yaml"
```

- `scope` is who may read the metric. It must be one of the entity's scopes.
- `where: status~cours` keeps every status that contains `cours`, in any case. One filter catches
  `En cours`, `encours`, and an `EN COURS` typed tomorrow.
- `where: ordered_at>=2026-08-01` starts at midnight in the entity's [`zone`](../entities-types.md), as the
  months of `by: [{ month: ordered_at }]` do.
  Without a `zone`, midnight is UTC. To name an instant yourself, write its offset:
  `ordered_at>=2026-08-01T00:00:00Z`.
- `where: valid_to>2026-08-01` also counts a contract with no end, when the database writes it `infinity`.
- `count: rows` counts the orders that pass `where`.
- `sum: amount` adds their amounts. A sum always carries a `unit`. A count has none. When the
  column holds another unit of the same kind (`kg` for a sum in `t`), the hub converts the figure
  ([A measure in another unit](../units.md#a-measure-in-another-unit)).

Ask the same question again. Look at the `metric:` line under the answer:

```
$ lm --context desk ask "Combien de commandes sont en cours ?" --scope desk
4
  data as of: 2026-12-11T17:47:35.538031Z (held by acme-desk-orders-typed/default)
  metric: Commandes en cours — count(rows) where status~cours

  OPEN_ORDERS
  4
  1 row returned

  SQL: SELECT "open_orders" FROM (SELECT "open_amount", "open_orders" FROM connector."metric_open_orders") AS "metric_open_orders"
LIMIT 500
```

The amount comes with its unit, taken from the manifest:

```
$ lm --context desk ask "Quel est le montant total des commandes en cours ?" --scope desk
The total amount of open orders is 1960.75.
  data as of: 2026-12-11T17:47:35.538031Z (held by acme-desk-orders-typed/default)
  metric: Commandes en cours — sum(amount) where status~cours (EUR)

  TOTAL_AMOUNT
  1960.75
  1 row returned

  SQL: SELECT SUM("open_amount") AS total_amount FROM (SELECT "open_amount", "open_orders" FROM connector."metric_open_orders") AS "metric_open_orders"
LIMIT 500
```

The `desk` context above is an integrator bound to `scope:desk`. `lm ask` needs only `lm_user`.

## A rate over the same rows

A rate is honest when its two counts read the same rows. The share of invoices paid on time, of
orders in dispute, of batches rejected: the part and the whole come from one metric.

The metric's `where` filters every measure. A measure can carry its own `where` too:

```yaml
--8<-- "docs/apps/demo/metrics/16-dispute-rate.yaml"
```

- `commandes` counts every order.
- `en_litige` counts the orders whose status contains `litige`.
- `taux_litige` divides the second by the first.

```
$ lm metric apply -f docs/apps/demo/metrics/16-dispute-rate.yaml
Applied metric "dispute_rate" (definition version 1)
$ lm metric get dispute_rate
Taux de litige

COMMANDES  EN_LITIGE  MONTANT_EN_LITIGE  TAUX_LITIGE  _DISPUTED
12         2          4177               16.7         0

  montant_en_litige: EUR
  taux_litige: %
  commandes = count(rows)
  en_litige = count(rows) filter (status~litige)
  montant_en_litige = sum(amount) filter (status~litige)
  taux_litige = formula(round((en_litige / commandes) * 100, 1))
  data as of: 2026-12-28T00:47:27Z (held by acme-desk-orders-typed/default)
```

SO-000006 and SO-000010 are `EN LITIGE`: 2 orders out of 12, 4100 + 77 = 4177 EUR.

- **The same words as `where`.** A measure's `where` is a list of filters, written as the metric's
  `where`. The metric's `where` applies first. The measure's narrows that measure only.
- **The definition names it.** `filter (status~litige)` is in the definition `lm metric get` prints,
  the chat cites, and a decision carries when it cites `en_litige`. A formula's definition names its
  measures, not their filters.
- **Quoted when needed.** A value that holds a closing bracket, a comma, ` and ` or a quote is
  written in quotes in the definition: `filter (status='a, b')`. Two different filters never read
  the same.
- **A sum of empty values.** When rows pass the filter but their amounts are all empty, the sum
  stays empty, not 0.
- **A group where no row passes.** A count is 0. A sum is 0. An average, a `min` or a `max` stays
  empty: there is nothing to average.
- **A denominator of 0.** A division by 0 gives an empty value, never 0.
- **An empty operand.** `least` and `greatest` give an empty value when one of their operands is
  empty, as `+` and `/` do: `greatest(retard, 0)` never writes 0 for an unknown delay. `coalesce`
  is the one function that turns an empty into a value, and only where you write it:
  `greatest(coalesce(retard, 0), 0)`.
- **A minimum population.** A rate over 2 invoices says little. Keep the count beside the rate,
  and let the [Process](processes.md) that reads it ask for both: `commandes>=6` and
  `taux_litige>=10`.

A `formula` takes no `where`: it is computed between measures. Filter the measures it names:

```
$ lm metric apply -f dispute-rate.yaml
Error: API error 400: spec.measures.taux_litige: a formula takes no where; filter the measures it names
```

A filter names a column of the entity, as the metric's `where` does:

```
$ lm metric apply -f dispute-rate.yaml
Error: API error 400: spec.measures.en_litige.where[0]: DeskOrder has no column 'statut'
```

## Reading the `metric:` line

### The line is there

Each row of the answer is a row the metric holds, whole. The line gives its title, how it is computed and its unit,
as in [Before and after](#what-the-chat-answers-before-and-after).

### The line says `(disputed)`

Some records behind the metric disagree between their sources. The demo's `OrderDue` fuses the ERP's
orders and a partner's copy. They disagree on the due date of SO-2. Land both sources, the entity,
and a metric that reads the due date:

```yaml
--8<-- "docs/apps/demo/metrics/20-due-orders.yaml"
```

```
$ lm apply -f docs/apps/demo/sources/70-due-erp.yaml
Applied connector "due-erp" — 1 endpoint
$ lm apply -f docs/apps/demo/sources/72-due-partner-typed.yaml
Applied connector "due-partner" — 1 endpoint
$ lm connector run due-erp
run scheduled: 3a27ec02-0113-454b-8a92-4d57dd78437e
$ lm connector run due-partner
run scheduled: 0aecbf4d-07a5-4bf7-bc5f-aeb8828e6ada
```

Wait until `lm run list` shows both runs `Completed`. Then apply the entity and the metric:

```
$ lm entity apply -f docs/apps/demo/entities/55-order-due.yaml
Applied entity "OrderDue" → connector."v_orderdue"
$ lm metric apply -f docs/apps/demo/metrics/20-due-orders.yaml
Applied metric "due_orders" (definition version 1)
```

`_DISPUTED` counts one order:

```
$ lm --context desk metric get due_orders
Commandes à échéance

DUE_AMOUNT  DATED_ORDERS  _DISPUTED
2480.5      2             1

  due_amount: EUR
  due_amount = sum(amount)
  dated_orders = count(due)
  data as of: 2026-12-28T00:47:27Z (held by due-erp/default)
```

The chat says it on the `metric:` line, and points to the conflicts:

```
$ lm --context desk ask "Quel est le montant des Commandes à échéance ?" --scope desk
The amount of Due Orders is 2480.5.
  data as of: 2026-12-11T17:47:35.539336Z (held by due-erp/default)
  metric: Commandes à échéance — sum(amount) (EUR) (disputed)

  DUE_AMOUNT
  2480.5
  1 row returned

  SQL: SELECT "due_amount" FROM (SELECT "due_amount", "dated_orders" FROM connector."metric_due_orders") AS "metric_due_orders"
LIMIT 500

  try: lm conflicts list  — where this scope has source conflicts or lookup ambiguities, row by row
```

`lm conflicts list` names the record and the column:

```
$ lm --context desk conflicts list --entity OrderDue
ENTITY    KEY   COLUMNS  SOURCES
OrderDue  SO-2  due      t_due_erp,t_due_partner
```

`(disputed)` also shows when the hub could not check the answer in time. Then `lm conflicts list`
lists nothing. Ask again, or read the number with `lm metric get`.

### There is no line

The line is there only when the answer shows the metric's own figures, as the metric holds them.
It is not there when the chat computed something else: a share, a spread, a count of the metric's
rows, a figure read from another table, or a row that mixes the metric with a label from the
entity or a second metric. It is not there either when the answer shows no measure of the metric,
only its keys. The answer may still be right, but it is not the metric's figure.

Read the `SQL` line, then ask again in the metric's words.

Ask for the amount of the ERP's table instead. The chat sums that table on its own:

```
$ lm --context desk ask "Quel est le montant total de la table t_due_erp ?" --scope desk
The total amount of the table t_due_erp is 2480.50.
  data as of: 2026-12-11T17:47:35.539336Z (held by due-erp/default)

  TOTAL_AMOUNT
  2480.50
  1 row returned

  SQL: SELECT SUM(amount) AS total_amount FROM (SELECT "order_no", "due_at", "amount" FROM connector."t_due_erp") AS "t_due_erp"
LIMIT 500
```

The figure matches, but it is one source's sum, and nobody declared it. Read the `SQL` line.

When the chat counts the metric's own row instead of reading its number, the hub does not run it:

```
$ lm --context desk ask "How many open orders are there?" --scope desk
I won't run this: 'Commandes en cours' is a declared metric that already holds its figures in one row: counting that row does not count the records. Ask for its value instead: open_amount, open_orders.

  no rows returned

  SQL: SELECT COUNT(*) FROM "connector"."metric_open_orders"
LIMIT 500
```

Ask in the metric's words. The French question above reads `4`.

A sum per group is not its rows either. On a scope that holds the orders and a metric summing their
`amount` per product, "Liste les codes produit des commandes de plus de 1500 EUR" compares each
order. Read as `WHERE order_value > 1500`, it would name a product whose two orders are 1250 and
640 EUR. The hub does not run it, and the chat answers:

```text
Je n'exécuterai pas cette requête : elle compare « order_value » de « Valeur commandée par produit », la somme de amount par groupe, et je ne sais pas si la question porte sur chaque ligne de deskorder ou sur ce total. Pour chaque ligne, demandez son amount ; pour le total, ajoutez « au total ».
```

Say which one you mean. "…des commandes dont le montant dépasse 1500 EUR" reads each order.
"…de plus de 1500 EUR au total" reads the metric. Only a `sum` of a column is refused this way:
"plus de 3 commandes" is a count, and reads.

## When the entity changes

A metric follows its entity. Remove `amount: amount` from the entity's `map` and apply it again:

```yaml
    map: { order_no: order_no, code: code, status: status, ordered_on: ordered_on }
```

The entity is applied. The metric it can no longer compute is named on the way:

```
$ lm entity apply -f docs/apps/demo/entities/56-order.yaml
Applied entity "DeskOrder" → connector."v_deskorder"
metric dispute_rate is now invalid: spec.measures.montant_en_litige.sum: DeskOrder has no column 'amount'
metric open_orders is now invalid: spec.measures.open_amount.sum: DeskOrder has no column 'amount'
$ lm metric list
NAME          TITLE                 ENTITY     SCOPE  STATUS   MATERIALIZED  REASON
by_hand       Sales by product      HandLine   desk   valid
dispute_rate  Taux de litige        DeskOrder  desk   invalid                spec.measures.montant_en_litige.sum: DeskOrder has no column 'amount'
due_orders    Commandes à échéance  OrderDue   desk   valid
open_orders   Commandes en cours    DeskOrder  desk   invalid                spec.measures.open_amount.sum: DeskOrder has no column 'amount'
$ lm --context desk metric get open_orders
Error: API error 409: metric open_orders is invalid: spec.measures.open_amount.sum: DeskOrder has no column 'amount'
```

An invalid metric serves no number, to `lm` or to the chat. Put `amount: amount` back and apply the
entity again. The metric is valid again, with no gesture of its own:

```
$ lm entity apply -f docs/apps/demo/entities/56-order.yaml
Applied entity "DeskOrder" → connector."v_deskorder"
$ lm metric list
NAME          TITLE                 ENTITY     SCOPE  STATUS  MATERIALIZED  REASON
by_hand       Sales by product      HandLine   desk   valid
dispute_rate  Taux de litige        DeskOrder  desk   valid
due_orders    Commandes à échéance  OrderDue   desk   valid
open_orders   Commandes en cours    DeskOrder  desk   valid
```

A metric never blocks its entity.

## What a figure can be made of

| Write | Gives | Empty values |
|---|---|---|
| `count: rows` | the rows | counted |
| `count: amount` | the rows with an amount | left out |
| `count_distinct: client` | the different clients | left out |
| `sum`, `avg`, `min`, `max` of a column | the figure | skipped; empty when all are |
| `sum: "qty * price"` | the products, added | a row missing one of them is skipped |
| `formula: "a / b"` | computed between measures | empty if one is empty, or if `b` is 0 |

- **In an expression:** `+ - * / ( )`, `round(x, 1)`, `abs(x)`, `least`, `greatest`, `coalesce(x, 0)`.
- **`by`** takes columns, and one period: `{ day: d }`, `{ week: d }`, `{ month: d }` or `{ year: d }`. There is no quarter.
- **`where`:** `col=value` exact, `col~text` contains, `col>value`, `<`, `>=`, `<=`. All must hold.
- **On a date with a time,** a bare date starts at midnight: `at<=2026-04-30` leaves out most of 30 April. Write
  `at<2026-05-01`.

## Refusals

A metric the hub cannot compute honestly is refused at apply. Nothing is created.

### A text column in a `sum`

The demo's first orders source, `30-orders.yaml`, lands every column as text. An entity over it,
`raw-order.yaml`:

```yaml
kind: Entity
name: RawOrder
match: [order_no]
scopes: [desk]
sources:
  - table: t_acme_desk_orders
    map: { order_no: order_no, status: status, amount: amount }
```

A metric that sums its `amount`, `raw-open-amount.yaml`:

```yaml
apiVersion: apps.lumnik.io/v1
kind: Metric
metadata:
  name: raw_open_amount
spec:
  scope: desk
  title: Open amount
  source:
    entity: RawOrder
  where:
    - status~cours
  measures:
    open_amount: { sum: amount, unit: EUR }
```

```
$ lm apply -f docs/apps/demo/sources/30-orders.yaml
Applied connector "acme-desk-orders" — 1 endpoint
$ lm connector run acme-desk-orders
run scheduled: 0767d1ba-9343-457d-9062-6c57bd519cfb
```

Once the run is `Completed`:

```
$ lm entity apply -f raw-order.yaml
Applied entity "RawOrder" → connector."v_raworder"
$ lm metric apply -f raw-open-amount.yaml
Error: API error 400: spec.measures.open_amount.sum: amount is text in RawOrder. To retype it: type it in the connector's mapping (`parse-number`), delete the entities over its table, `lm connector delete <connector> --force` (drops the table and its rows), apply the connector, run it, apply the entities, then the metrics again.
$ lm entity delete RawOrder --force
deleted: RawOrder
```

The hub never turns text into a number for you: a value such as `1 234,56 €` would break the read
for everyone. Type the column where it lands. `31-orders-typed.yaml` above does exactly that, with
`parse-number` on `amount`.

### An unknown column

```yaml
  measures:
    open_total: { sum: total, unit: EUR }
```

```
$ lm metric apply -f unknown-column.yaml
Error: API error 400: spec.measures.open_total.sum: DeskOrder has no column 'total'
```

The columns are the entity's, as its manifest maps them.

### A unit that does not match

A `formula` keeps the unit of the measure it reads:

```yaml
  measures:
    open_amount: { sum: amount, unit: EUR }
    open_weight: { formula: open_amount, unit: kg }
```

```
$ lm metric apply -f unit-mismatch.yaml
Error: API error 400: spec.measures.open_weight.unit: the unit is kg, but open_amount is EUR
```

### The name `apply`

```yaml
metadata:
  name: apply
```

```
$ lm metric apply -f apply.yaml
Error: API error 400: metadata.name: 'apply' is reserved (it is the apply door's own path)
```

Choose another name: lower case, digits and `_`, starting with a letter, 40 characters at most.

## Heavy metrics

A metric is computed when it is read. On a large entity, that read takes time. With
`materialize: true`, the hub computes the metric after a run of its sources changes its rows, and
stores the computed result. A read then returns the stored numbers.

### When to set it

There is no fixed threshold. These all count:

- the entity's size;
- its fusion: over an entity fused from several sources, a `where` applies after every row is
  fused, unless it filters on the entity's `match` column;
- how many rows `by` makes;
- how often its sources change: each run that changes a row of a table the metric's entity reads
  computes it again.

As a guide: on the hub's bench, a read over an entity fused from two sources takes more than 1 s
from about 100 000 rows. Between 500 000 and 600 000 rows, it passes the reader's 5 s timeout, and
the read fails.

A metric without the flag is not computed after a run. It is computed when it is read, from the
data as it is then. Keep small metrics that way.

### Set it

```yaml
--8<-- "docs/apps/demo/metrics/30-orders-by-week.yaml"
```

- `materialize: true` stores the computed result. `false`, the default, computes at read.
- `by: [{ week: ordered_on }]` gives one row per week.

Land the typed orders and apply the entity, as in [Set it up yourself](#set-it-up-yourself). Then
apply the metric. Right after the apply, it is not computed yet:

```
$ lm metric apply -f docs/apps/demo/metrics/30-orders-by-week.yaml
Applied metric "orders_by_week" (definition version 1)
$ lm metric get orders_by_week
Error: metric orders_by_week is not computed yet (since 2026-12-28T14:40:17.281063Z) — retry in a moment
$ lm metric list
NAME            TITLE                  ENTITY     SCOPE  STATUS  MATERIALIZED  REASON
by_hand         Sales by product       HandLine   desk   valid
dispute_rate    Taux de litige         DeskOrder  desk   valid
due_orders      Commandes à échéance   OrderDue   desk   valid
open_orders     Commandes en cours     DeskOrder  desk   valid
orders_by_week  Commandes par semaine  DeskOrder  desk   valid   yes
```

The hub computes it in the background. A moment later:

```
$ lm metric get orders_by_week
Commandes par semaine

WEEK        WEEKLY_AMOUNT  WEEKLY_ORDERS  _DISPUTED
2026-07-27  1250           1              0
2026-08-03  7426.25        6              0
2026-08-10  4251.99        5              0

  weekly_amount: EUR
  weekly_amount = sum(amount), by week of ordered_on, UTC
  weekly_orders = count(rows), by week of ordered_on, UTC
  data as of: 2026-12-28T00:47:27Z (held by acme-desk-orders-typed/default)
  computed 2026-12-28T14:40:18.050584Z
```

- `computed` is when the hub computed this result.
- `data as of` is what its oldest source attests, as its line says. It is not the time of the
  computation. [Three dates](#three-dates-data-as-of-computed-coverage) sets them side by side.

Each of these states lasts a few seconds: you may not see them.

### After a new run

A run of a source the entity reads either changes a row of a table the entity reads, or it does
not. The hub looks at the table, not at the rows the metric selects:

- A run that changed a row of such a table makes the metric refreshing, even when the metric's
  `where` filters that row out. The hub computes it again.
- A run that changed no row keeps the numbers and `computed`. It moves `data as of` only when its
  source attests something newer: a database or an API that answered, a new file.

A run counts when it ends, whatever its status. A run that ends `Failed` or `Cancelled` may have
written rows before it stopped. Those rows count too. The metric becomes refreshing within about a
minute.

#### A run that changes nothing

The ERP has not exported a new file. Run the connector. The file it finds is the one it last read,
so the run reads nothing: `IN 0`.

```
$ lm connector run acme-desk-orders-typed
run scheduled: 1862c96b-a4f1-4e3d-9334-392a581dc8fa
$ lm run list --connector acme-desk-orders-typed
ID        CONNECTOR               ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
1862c96b  acme-desk-orders-typed  default   Completed  0   0    0        0             2026-12-28 15:40  2026-12-28 15:40  
226782a9  acme-desk-orders-typed  default   Completed  12  12   0        0             2026-12-28 15:40  2026-12-28 15:40  2026-12-28 01:47
$ lm metric get orders_by_week
Commandes par semaine

WEEK        WEEKLY_AMOUNT  WEEKLY_ORDERS  _DISPUTED
2026-07-27  1250           1              0
2026-08-03  7426.25        6              0
2026-08-10  4251.99        5              0

  weekly_amount: EUR
  weekly_amount = sum(amount), by week of ordered_on, UTC
  weekly_orders = count(rows), by week of ordered_on, UTC
  data as of: 2026-12-28T00:47:27Z (held by acme-desk-orders-typed/default)
  computed 2026-12-28T14:40:18.050584Z
```

The numbers, `computed` and `data as of` are the same. The run attests nothing: the file it found is
the one the numbers came from. However long the export stays missing, the date does not move.

A source the hub queries, a database or an API, attests each run's start, even when it returns
nothing new. There, the same run moves `data as of` to its start.

#### A run that changes a row

The ERP exports again, with one more order. Add it to the file in your tenant's folder
([demo desk](demo-desk.md#landing-the-sources)):

```bash
docker compose -f docker-compose.selfhost.yml exec -u root hub sh -c \
  'echo "SO-000013,P-1012,En cours,410.00,2026-08-14" >> /tmp/drop/1/acme-desk/acme-orders.csv'
```

`-u root` is needed: a file you copied into the container does not belong to the hub's user.

Run the connector. The run writes the new order to a table the entity reads. The metric is
refreshing at once.

While refreshing, the metric serves the numbers computed before the run. Its `data as of` is what
the sources of those numbers attested, as its line says. It is older than the new file:

```
$ lm connector run acme-desk-orders-typed
run scheduled: f4aaf1a6-9c3c-49cf-9353-fe20bc923717
$ lm run list --connector acme-desk-orders-typed
ID        CONNECTOR               ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
f4aaf1a6  acme-desk-orders-typed  default   Completed  13  13   0        0             2026-12-28 15:40  2026-12-28 15:40  2026-12-28 15:40
1862c96b  acme-desk-orders-typed  default   Completed  0   0    0        0             2026-12-28 15:40  2026-12-28 15:40  
226782a9  acme-desk-orders-typed  default   Completed  12  12   0        0             2026-12-28 15:40  2026-12-28 15:40  2026-12-28 01:47
$ lm metric get orders_by_week
Commandes par semaine

WEEK        WEEKLY_AMOUNT  WEEKLY_ORDERS  _DISPUTED
2026-07-27  1250           1              0
2026-08-03  7426.25        6              0
2026-08-10  4251.99        5              0

  weekly_amount: EUR
  weekly_amount = sum(amount), by week of ordered_on, UTC
  weekly_orders = count(rows), by week of ordered_on, UTC
  data as of: 2026-12-28T00:47:27Z (held by acme-desk-orders-typed/default, as served)
  computed 2026-12-28T14:40:18.050584Z, refreshing since 2026-12-28T14:40:20.450415Z
```

`refreshing since` is when the result became stale. Once the new result is computed, it replaces
the old one whole. The week of 2026-08-10 now counts the new order:

```
$ lm metric get orders_by_week
Commandes par semaine

WEEK        WEEKLY_AMOUNT  WEEKLY_ORDERS  _DISPUTED
2026-07-27  1250           1              0
2026-08-03  7426.25        6              0
2026-08-10  4661.99        6              0

  weekly_amount: EUR
  weekly_amount = sum(amount), by week of ordered_on, UTC
  weekly_orders = count(rows), by week of ordered_on, UTC
  data as of: 2026-12-28T14:40:20.364032Z (held by acme-desk-orders-typed/default)
  computed 2026-12-28T14:40:23.004367Z
```

A `left out:` line counts the rows the entity left out of the figures: without a key, or with a unit the hub does not know.
See [What the entity leaves out](lux-repairs.md#what-lux-does-not-see).

### Three dates: `data as of`, `computed`, `coverage`

Under a result, up to three lines carry a date. They answer three different questions.

| Line | Answers | Moves when |
|---|---|---|
| `data as of` | how recent is the data? What the oldest source under the metric attests: the newest file a run read, or a run's start for a database ([below](#what-data-as-of-tells-you)). The parenthesis names that source ([below](#which-source-holds-the-date)) | a run attests a newer instant. It moves back only when a source of one file [gets an older export](../connectors/csv.md) |
| `computed` | when did the hub compute these numbers? | a new result is computed |
| `coverage` | up to when does the result count? The instant it was cut at. Only a metric that counts time has it: an [`over_time`](metrics-over-time.md#the-coverage) series, a [`periods`](metrics-periods.md) window, or a [duration](metrics-durations.md) with `open: coverage` | a new result is cut at a newer coverage, or at an older one when an older export was put back |

`COVERAGE` in `lm run list` and `lm run get` is the instant one run attests, in your time. A
result's `coverage` is cut from those of its sources.

In [A delay in days](metrics-durations.md), the buyer's ERP exports its purchase lines at 07:00 UTC
on 28 April, then again at 16:00 UTC the same day. Both files are read. The second one does not
change the day, so the result is not computed again:

```
$ lm run list --connector acme-buy-purchase-lines
ID        CONNECTOR                ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
22d63357  acme-buy-purchase-lines  default   Completed  17  17   0        0             2026-12-28 15:41  2026-12-28 15:41  2026-04-28 18:00
183005d5  acme-buy-purchase-lines  default   Completed  17  17   0        0             2026-12-28 15:41  2026-12-28 15:41  2026-04-28 09:00
$ lm metric get supplier_promises | tail -3
  data as of: 2026-04-28T16:00:00Z (held by acme-buy-purchase-lines/default)
  computed 2026-12-28T14:41:12.026445Z
  coverage 2026-04-28T07:00:00Z
```

- `data as of` is 16:00 UTC: the newest file, from the second run (18:00 in Paris, as `lm run list`
  shows it).
- `coverage` is 07:00 UTC: the result was cut at the first file. A delay in days moves only with a
  new day.
- `computed` is when the hub computed it: in December, when this page was played, long after the
  files' dates.

Without a time measure, a metric has no `coverage` line: its numbers count every row. A metric
computed at each read ([Heavy metrics](#heavy-metrics)) has no `computed` line either: it is computed
when you read it.

### What `data as of` tells you

`data as of` is the date of your oldest source. If one feed stops, the date stops. `lm run list` shows which one. The same
rule dates a metric, the chat's answers, a view, and a decision on a metric.

??? note "Every case: a disabled endpoint, a partial run, a file already read"

    - **Each source.** A source is a connector, or each of its endpoints whose runs wrote the table,
      even rows it already held. It is as recent as the newest instant its runs attest:
        - a database, an API or a topic: a `Completed` run's start, whatever it returned;
        - a file: when the newest file a `Completed` run read to its end was written;
        - a `Partial` run that read its source to the end, the same. It guessed the file's encoding, or
          the source deleted records before it read them.
        - a `Partial` run that stopped before the end: its start. It wrote everything it read.
    - **Which endpoints.**
        - A stuck endpoint holds its own table only.
        - An endpoint just added counts once one of its runs writes the table.
        - A disabled endpoint still counts, with what its runs last attested: its rows stop there.
    - **What attests nothing.** A file already read, or no file at all: the expected export did not
      come. A `Failed` or `Cancelled` run. A run still running.
    - **The oldest one.** A metric reads several tables, through its entity, its joins and other
      entities' views. Its date is the oldest of their sources. One stuck feed holds it.
    - **A joined metric.** An entity that [joins a metric](../entities-metric-joins.md) reads its
      result. That result's own `data as of` counts as one more source. A joined metric with no result
      yet leaves no date.
    - **No date.** A source with no run that attests has no date, so neither has what reads it. The
      same for a table that no connector writes any more, its connector deleted: nothing attests it.
      The same for a table only a deleted endpoint wrote.
    - **After an upgrade from before 1.17.** The runs from before it attest nothing. A file source has
      no date until a run reads a new file. A database, an API or a topic gets one at its next run. An
      endpoint that has not written since the upgrade counts for every table of its connector until one
      of its runs writes its table.

### Which source holds the date

The line names the oldest source in its parenthesis. Its format:

```
data as of: <date> (held by <connector>/<endpoint>)
```

- **The name.** The connector, then its endpoint after a `/` when an endpoint holds the date. A
  connector whose runs carry no endpoint is named alone. A [joined metric](../entities-metric-joins.md)
  that holds the date is named `metric <name>`. A chat answer read from a heavy metric's result names
  that result's source, as `lm metric get` does.
- **Who sees the name.** Only who may open that source:
    - a connector: an integrator, unscoped or holding every one of its scopes as it is tagged now.
      A user without the integrator role never sees a connector's name;
    - a joined metric: whoever may read that metric.

    Anyone else reads `(oldest source)`. The line never names a scope. Here, a user who holds
    `lm_user` and `scope:desk`, without the integrator role:

    ```
    $ lm --context desk-user metric get open_orders
    Commandes en cours

    OPEN_AMOUNT  OPEN_ORDERS  _DISPUTED
    1960.75      4            0

      open_amount: EUR
      open_amount = sum(amount) where status~cours
      open_orders = count(rows) where status~cours
      data as of: 2026-12-13T11:55:29.491751Z (oldest source)
    ```

- **When it is not named.** A connector or an endpoint deleted since. A result or a decision from
  an older hub reads `(oldest source)` until a run moves its date or its numbers.
- **A decision keeps its source.** A decision on a metric records which source held its date when it
  was raised: its id, never its name. It names that source when you read it, under the rule above,
  even after the metric is computed again.

The same name is on every line that shows the date: `lm metric get`, `lm ask` and the terminal UI's
answers, a decision on a metric (`lm inbox get`, after `as of`), a view and the app. In the app,
it reads `source la plus ancienne : <connector>/<endpoint>`. Over the HTTP API it is the
`dataAsOfHeldBy` field: `{"connector": …, "endpoint": …}` or `{"metric": …}`.

`lm run list` shows the last time the hub looked, and in `COVERAGE` what each run attests: a
`Completed` run, or a `Partial` one that read its source to the end. A run that attests nothing
moves no date. The purchase lines of [A delay in days](metrics-durations.md), run again with no new
export:

```
$ lm connector run acme-buy-purchase-lines
run scheduled: 0358c9eb-019c-4096-9b8f-68dd61204e92
$ lm run get 0358c9eb
ID        CONNECTOR                ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
0358c9eb  acme-buy-purchase-lines  default   Completed  0   0    0        0             2026-12-28 15:41  2026-12-28 15:41  
• 1 file(s) unchanged since they were last read — not read again
$ lm metric get supplier_promises | tail -3
  data as of: 2026-04-29T16:00:00Z (held by acme-buy-purchase-lines/default)
  computed 2026-12-28T14:41:23.002502Z
  coverage 2026-04-29T16:00:00Z
```

The run read nothing, so its `COVERAGE` is empty, and `data as of` stays at the export of 29 April.
A feed that stops this way holds the date of every metric that reads it.

Two moments to know:

- A run that ends while the metric is being computed: the metric is computed again once that
  computation ends.
- A run still running: the rows it already wrote are not in the numbers yet. Another run that ends
  meanwhile can still move `data as of`. Wait until the first one ends.

Over the HTTP API, this date is the `dataAsOf` field.

### The three states

Each tenant has its own computed result, so each tenant has its own state. The hub's own tenant,
`hubadmin`, has no computed result of a shared materialised metric: it reads not computed yet.
Read the metric from another tenant.

| State | `lm metric get` | The chat |
|---|---|---|
| computed | the numbers, `computed <when>` | answers from them |
| refreshing | the numbers computed before, `computed <when>, refreshing since <when>` | answers from the numbers computed before, with their date |
| not computed yet | `metric <name> is not computed yet (since <when>) — retry in a moment` | does not answer: it says the metric is being computed, and since when |

A metric is not computed yet:

- right after its apply;
- after each apply of its entity;
- after `lm endpoint purge` of a table its entity reads. The numbers computed from the purged rows
  are withdrawn at once. The metric is computed again over what remains, within seconds: until then,
  it is not computed yet.

It never reads as zero while it is not computed yet. Over the HTTP API, the read answers `503`
with `Retry-After: 60` ([errors](../rag/http-api.md#errors)).

### Be told when a new result is published

A team's tool can learn that a new result is there, instead of asking every few minutes. Subscribe
a webhook to `metric.published`. `$RECEIVER` is your receiver's URL, one the hub can reach
([Wire a webhook](../outputs.md#wire-a-webhook)):

```
$ echo "$SECRET" | lm integration add metric-feed --url "$RECEIVER" --secret-stdin --events metric.published
registered: metric-feed (id 1000) — forwards subscribed events from now on
```

When the metric's next result is computed, the webhook receives one event:

```
$ lm outputs list
ID    INTEGRATION  EVENT             STATUS  WHEN              ERROR
1000  metric-feed  metric.published  ok      2026-11-28 13:37
```

The body names the metric and the result. `computed_at` is the `computed` date `lm metric get`
prints, and `as_of` its `data as of`:

```json
{"as_of":"2026-11-28T12:37:11.344813Z","metric":"orders_by_week","generation":1,"computed_at":"2026-11-28T12:37:28.036528Z","definition_version":1}
```

- One event per new result, per tenant. A run that changed no row publishes nothing.
- An apply of the metric or of its entity computes it again, and publishes, even when no number
  moved.
- A purge withdraws the result without an event, then the metric is computed again over what
  remains, within seconds. That result is published, even when nothing remains: it has no row.
- The event carries no number. Read the result with `lm metric get` or `GET /api/metrics/{name}`:
  by then, a newer one may be current.
- `as_of` is `null` when a source of the metric attests nothing yet.
- A metric without `materialize: true` publishes nothing.

To be told when a *group* changes, not every result: a process can watch the metric and decide
when a group enters a condition — [Watch a metric](processes-metrics.md#watch-a-metric).

An Export can send each new result to a partner as a file, on SFTP or S3:
[On each publication](exports-metric.md#on-each-publication).

### Re-applying the same manifest

Each apply of a metric gives it a new definition version, even when the manifest has not changed.
A materialised metric is then computed again, and reads not computed yet until it is:

```
$ lm metric apply -f docs/apps/demo/metrics/30-orders-by-week.yaml
Applied metric "orders_by_week" (definition version 2)
$ lm metric get orders_by_week
Error: metric orders_by_week is not computed yet (since 2026-12-28T14:40:23.159747Z) — retry in a moment
```

Apply a materialised metric when its manifest changes, not on every deployment.

### When a computation fails

The result computed before keeps serving. `lm metric get` gives the reason on a `last error:` line.
The hub tries again after 1 minute, then waits twice as long after each failure, up to 1 hour. A run that
changes the rows is not made to wait: correct the file, run its connector, and the metric is computed again at once. Only a
`timeout` keeps its wait.

A metric that is not materialised is computed when you read it. When a figure is too large, the read says so, with a
`422`: correct the source, then run its connector again.

Two settings of the hub stop a computation:

- `lumnik.metric.materialize.timeout` (env `LUMNIK_METRIC_MATERIALIZE_TIMEOUT`), 2 minutes by
  default. The error is `timeout`.
- `lumnik.metric.materialize.max-points` (env `LUMNIK_METRIC_MATERIALIZE_MAX_POINTS`), 1 000 000
  rows of the metric by default.

Here the hub was restarted with `lumnik.metric.materialize.max-points=2`. The metric has three
weeks. A new order landed, and its computation failed. This capture comes from another run of the same
steps, so its dates differ from the ones before:

```
$ lm metric get orders_by_week
Commandes par semaine

WEEK        WEEKLY_AMOUNT  WEEKLY_ORDERS  _DISPUTED
2026-07-27  1250           1              0
2026-08-03  7426.25        6              0
2026-08-10  4661.99        6              0

  weekly_amount: EUR
  weekly_amount = sum(amount), by week of ordered_on, UTC
  weekly_orders = count(rows), by week of ordered_on, UTC
  data as of: 2026-12-28T14:46:45.190790Z (held by acme-desk-orders-typed/default, as served)
  computed 2026-12-28T14:46:50.012789Z, refreshing since 2026-12-28T14:46:57.702521Z
  last error: the metric has more than 2 groups
```

`data as of` is still what the sources of the served numbers attested. The run that just landed
is not in them.

## Limits

- **Size.** A metric without `materialize: true` is computed when it is read. Between 500 000 and
  600 000 rows of a fused entity, a read takes longer than the reader's 5 s timeout. See
  [Heavy metrics](#heavy-metrics).
- **No `!=` in `where`.** "Every order not finished" cannot be declared yet. Filter on what the rows
  contain, such as `status~cours`. The apply refuses `status!=done` and `status<>done`, and names
  the operator:

    ```
    $ lm metric apply -f not-done.yaml
    Error: API error 400: spec.where[0]: '!=' is not an operator — use col=value (exact), col~text (contains), or col>value col<value col>=value col<=value (ordered)
    ```

- **A column named `rows`.** `count: rows` always counts the rows. A column literally named `rows`
  cannot be counted with `count:`.
- **Dates and text.** A `min` or `max` of a date or a text is not shown as a `metric:` line in the
  chat. `lm metric get` shows it.
- **The metric's words.** The chat reads a metric reliably when the question uses the metric's own
  words. The demo's titles are French, so a French question finds them more reliably.

### Other tables on the same scope

The [demo desk](demo-desk.md#landing-the-sources) also lands `30-orders.yaml`. Its untyped orders
table sits on the same `desk` scope, with the same column names. There, the count question
abstains:

```
$ lm --context desk ask "Combien de commandes sont en cours ?" --scope desk
I can't answer that from the data available for this scope — the question doesn't map to the declared schema.
```

The amount question still reads the metric. `lm metric get open_orders` reads the number without the
chat, whatever else the scope holds.

## Reference

| | |
|---|---|
| **Kind** | `Metric` — `apps.lumnik.io/v1` |
| **Over** | one [Entity](../entities.md), in one of its scopes |
| **Declares** | measures (`count`, `count_distinct`, `sum`, `avg`, `min`, `max`, `formula`; each but a formula with an optional `where` of its own, [a rate over the same rows](#a-rate-over-the-same-rows)), an optional `where`, optional `by` columns, a unit on every amount, an optional `materialize: true` ([Heavy metrics](#heavy-metrics)), an optional `across` ([position among peers](metrics-across.md)), an optional `over_time` ([a measure over time](metrics-over-time.md)), an optional `periods` ([a period that follows the calendar](metrics-periods.md)), an optional `durations` ([a delay in days](metrics-durations.md)) |
| **Commands** | `lm metric apply -f` · `lm metric delete` — `lm_integrator`. `lm metric list` · `lm metric get` — `lm_user`, only the scopes you hold |
| **Edition** | Open. The chat (`lm ask`) needs Pro |

## See also

- [Entities](../entities.md) — what a metric reads.
- [Which page do I need?](#which-page-do-i-need) — the other metric pages.
- [Scopes](../rag/scopes.md) — who reads a metric.
- [When Ask refuses](../transparency/ask-honesty.md) — the `metric:` line among the others.
- [HTTP API](../rag/http-api.md#analytic-response-mode-analytic) — the `metrics` field of an Ask answer.
