# Entities — join a metric

> A customer has a credit limit. Beside it, you want what the customer still has on order, as the
> hub computes it from the orders. A metric join brings a stored metric's values onto each row.

One metric beside each row: start here. A formula over two metrics:
[Compose a figure from several metrics](#compose-a-figure-from-several-metrics).

## Join a table or a metric

| | **Join a table** (`table:`) | **Join a metric** (`metric:`) |
|---|---|---|
| Brings | the lookup table's columns, as they are | a metric's values, per group |
| Example | a product's category name | a customer's open amount, summed from the orders |
| The values change | at each run of the lookup's connector | at each new result of the metric |
| Requires | the table exists | the metric is stored: `materialize: true` |

A join of either kind never merges rows and never adds one.

## The case

The customers come from the ERP export. The orders come from the typed orders export. Land both and
run their connectors, as the [demo desk](apps/demo-desk.md#landing-the-sources) does. Then apply the
orders' entity, as [Metrics](apps/metrics.md#set-it-up-yourself) does:

```
$ lm apply -f docs/apps/demo/sources/10-erp.yaml
Applied connector "acme-desk-erp" — 1 endpoint
$ lm apply -f docs/apps/demo/sources/31-orders-typed.yaml
Applied connector "acme-desk-orders-typed" — 1 endpoint
$ lm entity apply -f docs/apps/demo/entities/56-order.yaml
Applied entity "DeskOrder" → connector."v_deskorder"
```

The metric sums the orders still in progress, per customer. It is stored: `materialize: true`.

```yaml
--8<-- "docs/apps/demo/metrics/15-open-by-customer.yaml"
```

```
$ lm metric apply -f docs/apps/demo/metrics/15-open-by-customer.yaml
Applied metric "open_by_customer" (definition version 1)
$ lm metric get open_by_customer
En cours par client

CODE    OPEN_AMOUNT  OPEN_ORDERS  _DISPUTED
P-1000  1890         2            0
P-1005  15.75        1            0
P-1011  55           1            0

  open_amount: EUR
  open_amount = sum(amount) where status~cours, by code
  open_orders = count(rows) where status~cours, by code
  data as of: 2026-12-11T18:00:00.576154Z (held by acme-desk-orders-typed/default)
  computed 2026-12-11T18:00:07.302431Z
```

## The join

```yaml
--8<-- "docs/apps/demo/entities/15-customer-exposure.yaml"
```

```
$ lm entity apply -f docs/apps/demo/entities/15-customer-exposure.yaml
Applied entity "CustomerExposure" → connector."v_customerexposure"
$ lm entity get CustomerExposure
CODE    NAME                       CREDIT_LIMIT  OPEN_AMOUNT  OPEN_ORDERS  _CONFLICTS
P-1000  Hydraulique Lyon 1000      500           1890         2            {}
P-1001  Roulements Bruxelles 1001  637           0            0            {}
P-1002  Fixations Milano 1002      774           0            0            {}
P-1003  Pneumatique Porto 1003     911           0            0            {}
P-1004  Étanchéité Kraków 1004     1048          0            0            {}
P-1005  Transmission Aarhus 1005   1185          15.75        1            {}
P-1006  Outillage Valencia 1006    1322          0            0            {}
P-1007  Levage Bristol 1007        1459          0            0            {}
P-1008  Filtration Lyon 1008       1596          0            0            {}
P-1009  Soudure Bruxelles 1009     1733          0            0            {}
P-1010  Hydraulique Milano 1010    1870          0            0            {}
P-1011  Roulements Porto 1011      2007          55           1            {}
```

| The metric has, for the customer | `open_amount`, `open_orders` |
|---|---|
| a group (P-1000, P-1005, P-1011) | that group's values |
| no group: no order in progress (P-1001) | `0` for a sum or a count; empty for anything else (`min`, `max`, `avg`…) |
| no result yet: it was just applied | empty, until it is computed |
| an invalid metric: `lm metric list` says why | empty, until the metric is repaired |
| two groups once the keys are compared (`1` and `1.0`) | empty: which one is not guessed |

A row without its key (an empty `code`) meets no group: its values are empty, never 0.

## When the metric is computed again

Nothing is applied again. The entity reads the metric's latest result. Here SO-000005 is delivered:

```bash
docker compose -f docker-compose.selfhost.yml cp docs/apps/demo/data/acme-orders-delivered.csv hub:/tmp/drop/1/acme-desk/acme-orders.csv
lm connector run acme-desk-orders-typed
```

Once the run is `Completed`, the hub computes the metric again. A moment later:

```
$ lm metric get open_by_customer
En cours par client

CODE    OPEN_AMOUNT  OPEN_ORDERS  _DISPUTED
P-1000  1250         1            0
P-1005  15.75        1            0
P-1011  55           1            0

  open_amount: EUR
  open_amount = sum(amount) where status~cours, by code
  open_orders = count(rows) where status~cours, by code
  data as of: 2026-12-11T18:00:18.706606Z (held by acme-desk-orders-typed/default)
  computed 2026-12-11T18:00:22.268265Z
$ lm entity get CustomerExposure
CODE    NAME                       CREDIT_LIMIT  OPEN_AMOUNT  OPEN_ORDERS  _CONFLICTS
P-1000  Hydraulique Lyon 1000      500           1250         1            {}
P-1001  Roulements Bruxelles 1001  637           0            0            {}
P-1002  Fixations Milano 1002      774           0            0            {}
P-1003  Pneumatique Porto 1003     911           0            0            {}
P-1004  Étanchéité Kraków 1004     1048          0            0            {}
P-1005  Transmission Aarhus 1005   1185          15.75        1            {}
P-1006  Outillage Valencia 1006    1322          0            0            {}
P-1007  Levage Bristol 1007        1459          0            0            {}
P-1008  Filtration Lyon 1008       1596          0            0            {}
P-1009  Soudure Bruxelles 1009     1733          0            0            {}
P-1010  Hydraulique Milano 1010    1870          0            0            {}
P-1011  Roulements Porto 1011      2007          55           1            {}
```

Each row also carries what it was read from, in the entity's view: `_<metric>_generation`,
`_<metric>_definition_version`, `_<metric>_as_of` and `_<metric>_computed_at`, and
`_<metric>_windows` when the join maps a [period's window](#join-a-periods-window). They are not
listed by `lm entity get`.

**Its date.** What reads the entity is as old as its oldest source, and the joined result is one
of them: a view, a chat answer, a metric computed over the entity. A joined metric with no result
yet leaves no date ([What `data as of` tells you](apps/metrics.md#what-data-as-of-tells-you)).
A materialised metric over the entity is computed again when a joined metric has a new result.
The hub notices within a minute; the operator can change that delay
([Scheduled background work](operations/observability.md#scheduled-background-work)).

## Watch its rows with a process

**Be told when a customer's open orders pass 1 500 €.** A process can watch the entity's view, as
it watches [any entity](apps/processes.md#watch-an-entity). The joined columns are columns like the
others: `when`, the message and `emit.fields` may read them.

`docs/apps/demo/processes/15-exposure-over-1500.yaml`:

```yaml
apiVersion: apps.lumnik.io/v1
kind: Process
metadata:
  name: encours-au-dela-de-1500
spec:
  scope: desk
  on:
    event: data.row.changed
    table: connector.v_customerexposure
  when:
    - open_amount>1500
  emit:
    type: decision.encours-au-dela-de-1500
    message: "Client {code} ({name}) : {open_amount} € encore en commande"
    key: code
```

```
$ lm process apply -f docs/apps/demo/processes/15-exposure-over-1500.yaml
Applied process "encours-au-dela-de-1500" → table connector.v_customerexposure, emits decision.encours-au-dela-de-1500
warning: managed index on connector.t_acme_desk_erp is pending; Entity Process reads may be slower until it is ready
$ lm process list
NAME                     ON                            EMIT                              ENABLED  STATE
encours-au-dela-de-1500  connector.v_customerexposure  decision.encours-au-dela-de-1500  true     observing
$ lm inbox list
ID  WHEN  PROCESS  MESSAGE  ENTITY_KEY
```

P-1000 already owes 1890: it is the starting point, not a decision. Deliver SO-000005, as
[above](#when-the-metric-is-computed-again): P-1000 drops to 1250, below the threshold, and
nothing decides. Then the order comes back in progress:

```bash
docker compose -f docker-compose.selfhost.yml cp docs/apps/demo/data/acme-orders.csv hub:/tmp/drop/1/acme-desk/acme-orders.csv
lm connector run acme-desk-orders-typed
```

The ERP's customer row did not change. The metric's new result did, and P-1000 enters the
condition:

```
$ lm inbox list
ID  WHEN      PROCESS                  MESSAGE                                                            ENTITY_KEY
14  just now  encours-au-dela-de-1500  Client P-1000 (Hydraulique Lyon 1000) : 1890 € encore en commande  P-1000
$ lm inbox get 14
DECISION   14 · encours-au-dela-de-1500 · 2026-12-10 23:58 · open
MESSAGE    Client P-1000 (Hydraulique Lyon 1000) : 1890 € encore en commande
KEY        P-1000
JOINED     En cours par client · result 3 · as of 2026-12-10 23:58
           open_amount: 1890 EUR  (sum(amount) where status~cours, by code)
```

- **What a new result re-evaluates:** the rows of the groups whose figures changed, appeared or
  disappeared. A customer who paid everything leaves the metric: its rows read 0 and are evaluated
  again. On a key of several columns, every row that shares the group's first column in `on` is read
  again; only those that enter the condition decide. Put the most selective column first: the
  customer before the date.
- **The first result, or a new definition of the metric:** a starting point, read silently. So
  is a change of the entity's join. Applying the same manifest again changes nothing: no decision is lost, none is raised.
- **What the decision keeps:** the result it read (its number, its date), each joined value its
  condition, its message or its `emit.fields` read, with its unit and its definition. A formula's
  definition names every measure it reads, as a decision on a metric cites it, with its `parts`
  ([What a decision cites](apps/processes-metrics.md#what-a-decision-cites)). `lm inbox get` prints them under
  `JOINED`, the app under *Métriques jointes*, each part once per metric. A row that read no result
  says `no result read`.

## Export it

**Send the sales desk what each customer still has on order.** An Export over the entity writes
the joined columns like the others, and may filter on them. Each run records which result of the
metric its rows were read from.

`docs/apps/demo/exports/15-exposure-to-the-sales-desk.yaml`:

```yaml
apiVersion: apps.lumnik.io/v1
kind: Export
metadata:
  name: exposure-to-the-sales-desk
spec:
  scope: desk
  source:
    entity: CustomerExposure
  columns: [code, name, credit_limit, open_amount, open_orders]
  order: [code]
  format: { kind: csv }
  mode: snapshot
  destination:
    kind: sftp
    host: 127.0.0.1
    port: 2288
    user: desk
    path: /out/exposure.csv
    password_env: SALES_DESK_SFTP
    host_key_fingerprint: "SHA256:FINGERPRINT_READ_AT_REPLAY"
```

Write the server's real fingerprint in `host_key_fingerprint`, and store its password with
`lm secret set SALES_DESK_SFTP -`, then `lm secret scope SALES_DESK_SFTP desk`
([Exports](apps/exports.md)).

```
$ lm export apply -f 15-exposure.yaml
Applied export "exposure-to-the-sales-desk" → entity CustomerExposure, scope desk
$ lm export run exposure-to-the-sales-desk
export run 982f6c95-8644-4e8b-90f3-49238b90f071 accepted
• the hub accepted the run; delivery is not confirmed yet — follow it with: lm export status exposure-to-the-sales-desk 982f6c95-8644-4e8b-90f3-49238b90f071
$ lm export status exposure-to-the-sales-desk 982f6c95-8644-4e8b-90f3-49238b90f071
Run           982f6c95-8644-4e8b-90f3-49238b90f071
Export        exposure-to-the-sales-desk
Entity        CustomerExposure
Scope         desk
Destination   sftp
Status        Completed
Trigger       manual
Attempt       1
Started       2026-12-11 00:00:26
Ended         2026-12-11 00:00:27
Rows          12
Bytes         665
SHA-256       832e555e084b9d8ad1596f89b1b10161152391950ff4698634c38a394889e6cd
Location      /out/exposure.csv
Read          open_by_customer · result 7 · as of 2026-12-10 23:59
```

The file on the sales desk's server:

```
"code","name","credit_limit","open_amount","open_orders"
"P-1000","Hydraulique Lyon 1000","500","1890","2"
"P-1001","Roulements Bruxelles 1001","637","0","0"
"P-1002","Fixations Milano 1002","774","0","0"
"P-1003","Pneumatique Porto 1003","911","0","0"
"P-1004","Étanchéité Kraków 1004","1048","0","0"
"P-1005","Transmission Aarhus 1005","1185","15.75","1"
"P-1006","Outillage Valencia 1006","1322","0","0"
"P-1007","Levage Bristol 1007","1459","0","0"
"P-1008","Filtration Lyon 1008","1596","0","0"
"P-1009","Soudure Bruxelles 1009","1733","0","0"
"P-1010","Hydraulique Milano 1010","1870","0","0"
"P-1011","Roulements Porto 1011","2007","55","1"
```

- **`Read`:** the metric, the result's number, and the date of its data. `-o json` gives it as
  `metricsRead`, with the definition version.
- **Nothing read, nothing recorded:** a run that writes and filters on no joined column, or keeps
  no row, has no `Read` line.
- **A metric with no result yet:** the run fails before it writes anything, with failure
  `generation`: `metric open_by_customer has no result yet: the columns joined from it would be
  empty — run the export again once it is computed`.
- **An invalid metric:** the run fails the same way, and says why: `metric open_by_customer is invalid: …`.
- `lm entity export` (the one-shot CSV of the entity) still writes the entity's own columns only.

## Ask about it

The chat's card lists the joined columns as columns of the entity. Each is described by its
metric's definition: the figure of the row's group, the same on each of its rows.

```
$ lm source schema --scope desk | grep -A5 "^connector.v_customerexposure"
connector.v_customerexposure
  code                     text
  name                     text
  credit_limit             text
  open_amount              numeric
  open_orders              numeric
```

A joined sum is read as the metric's own sum. *Les commandes de plus de 1 500 €* is never answered
with the customers whose open total passes 1 500 €. When the query it wrote compares `open_amount`
with a number, the chat answers:

> Je n'exécuterai pas cette requête : elle compare « open_amount » de « En cours par client », la
> somme de amount par groupe, et je ne sais pas si la question porte sur chaque ligne de DeskOrder ou
> sur ce total. Pour chaque ligne, demandez son amount ; pour le total, ajoutez « au total ».

*Quels clients ont plus de 1 500 € en cours au total ?* reads the total.

- **Added over rows that are not its groups:** a `sum` or an `avg` of a joined column counts each
  group once per row (a customer's open total times its number of orders). The chat refuses it and
  says to ask for it per group, or to read the metric. On an entity whose rows are the groups,
  such as CustomerExposure, read alone, it is each row's own figure; joined to its orders, it is
  not any more.
- **A metric with no result yet:** every joined value is empty, so the chat says the metric is being
  computed, never « none ».

## The manifest's `joins[]`, with `metric:`

| Field | Meaning |
|---|---|
| `metric` | a metric of the same owner as the entity, with `materialize: true` |
| `on` | `metric column: entity column`, for every column of the metric's `by` |
| `map` | `metric column: new column`: a measure, a column of a `periods` entry ([Join a period's window](#join-a-periods-window)), or a column an `across` or `over_time` entry adds, such as a class and its statistics; a new name must not collide with another column, nor start with `_` |

- A join names a `table` or a `metric`, never both.
- The entity's `scopes` are exactly the metric's `scope`.
- A metric grouped by a period (`by: [{ month: … }]`) cannot be joined. A metric with `periods` can.
- `on` pairs a column and a key of the same kind: a number or a text (compared as a
  [table join's keys](entities-joins.md#the-manifests-joins) are, `1000` = `1000.0`), a date, or a date and time
  (compared as instants). A date column does not meet a date-and-time key.

## Refusals

The metric keeps what the entity reads. Deleting it, or applying it in a way that breaks the join, is
refused, naming the entity. Here `open-not-materialised.yaml` is the metric above with
`materialize: false`:

```
$ lm metric delete open_by_customer
Error: API error 409: metric 'open_by_customer' is joined by entity CustomerExposure: remove the join first
$ lm metric apply -f open-not-materialised.yaml
Error: API error 409: metric 'open_by_customer' is joined by entity CustomerExposure: it is not materialised (materialize: true) — change the entity's join first
```

| Refused | When |
|---|---|
| `lm metric delete`, `409` | an entity joins it |
| `lm metric apply`, `409` | it would stop being stored, change its `by` or its scope, change the kind of a joined column or key (a number or a text, a date, a date and time), change what a missing group reads (a `sum` turned `avg`), turn a joined column from a measure into a column of a [`periods` entry](#join-a-periods-window) or back, or give it another role in its entry, change a unit so that a [formula](#compose-a-figure-from-several-metrics) of the entity no longer holds its units, or be computed over an entity that reads the joining one |
| `lm entity apply`, `400` | the metric is unknown, of another owner, not stored, invalid, grouped by a period; `on` is not its whole `by`; a column and its key are not of the same kind; a `map` key is not one of its measures; the scopes differ; the join would close a cycle; a [formula](#compose-a-figure-from-several-metrics) names a column the row does not hold or a text column, or its units do not hold, or it reads [two windows](#refusals-of-a-window) |

`exposure-two-scopes.yaml` is the entity above with `scopes: [desk, sales]`:

```
$ lm entity apply -f exposure-two-scopes.yaml
Error: API error 400: joins: metric 'open_by_customer': the entity's scopes must be exactly its scope [desk] (entity: [desk, sales])
```

## Compose a figure from several metrics

**What share of a customer's orders is still in progress?** The open amount comes from one metric.
Everything the customer ordered comes from another. A formula on the entity divides one by the
other, on each row.

### Set it up

Start from [The case](#the-case): the orders' entity and `open_by_customer` are applied. The entity
below reads the ERP's customers through a typed copy of their file. There, `credit_limit` is a
number, so a formula can read it ([Units](#units)):

```yaml
--8<-- "docs/apps/demo/sources/11-erp-typed.yaml"
```

```
$ lm apply -f docs/apps/demo/sources/11-erp-typed.yaml
Applied connector "acme-desk-erp-typed" — 1 endpoint
$ lm connector run acme-desk-erp-typed
run scheduled: f9dc5a91-8f19-4f47-81a7-396b745c8c0a
```

The second metric sums every order, whatever its status:

```yaml
--8<-- "docs/apps/demo/metrics/17-ordered-by-customer.yaml"
```

```
$ lm metric apply -f docs/apps/demo/metrics/17-ordered-by-customer.yaml
Applied metric "ordered_by_customer" (definition version 1)
```

A moment later, once it is computed:

```
$ lm metric get ordered_by_customer
Commandé par client

CODE    ORDERED_AMOUNT  _DISPUTED
P-1000  1890            0
P-1001  380.5           0
P-1002  2200            0
P-1003  90              0
P-1004  77              0
P-1005  15.75           0
P-1006  3000            0
P-1008  4100            0
P-1009  999.99          0
P-1010  120             0
P-1011  55              0

  ordered_amount: EUR
  ordered_amount = sum(amount), by code
  data as of: 2026-12-11T18:00:34.936695Z (held by acme-desk-orders-typed/default)
  computed 2026-12-11T18:00:42.054724Z
```

P-1007 has no order: it is in neither metric.

### The formula

The entity joins both metrics. `formulas` declares a new column, computed from the others of the
row:

```yaml
--8<-- "docs/apps/demo/entities/16-customer-open-share.yaml"
```

```
$ lm entity apply -f docs/apps/demo/entities/16-customer-open-share.yaml
Applied entity "CustomerOpenShare" → connector."v_customeropenshare"
$ lm entity get CustomerOpenShare
CODE    NAME                       CREDIT_LIMIT  OPEN_AMOUNT  ORDERED_AMOUNT  PART_EN_COURS  _CONFLICTS
P-1000  Hydraulique Lyon 1000      500           1890         1890            100.0          {}
P-1001  Roulements Bruxelles 1001  637           0            380.5           0.0            {}
P-1002  Fixations Milano 1002      774           0            2200            0.0            {}
P-1003  Pneumatique Porto 1003     911           0            90              0.0            {}
P-1004  Étanchéité Kraków 1004     1048          0            77              0.0            {}
P-1005  Transmission Aarhus 1005   1185          15.75        15.75           100.0          {}
P-1006  Outillage Valencia 1006    1322          0            3000            0.0            {}
P-1007  Levage Bristol 1007        1459          0            0                              {}
P-1008  Filtration Lyon 1008       1596          0            4100            0.0            {}
P-1009  Soudure Bruxelles 1009     1733          0            999.99          0.0            {}
P-1010  Hydraulique Milano 1010    1870          0            120             0.0            {}
P-1011  Roulements Porto 1011      2007          55           55              100.0          {}
```

| On the row | `part_en_cours` |
|---|---|
| both metrics have the customer's group (P-1000) | computed: 1890 / 1890 → 100.0 |
| a metric has no group for the customer: its sum reads 0 (P-1001 in `open_by_customer`) | computed with 0 |
| a division by 0 (P-1007 ordered nothing) | empty, never 0 |
| a metric has no stored result yet | empty |
| the row has no key, or meets two groups | empty |

- **What a formula reads:** the columns of its own row. A mapped column, a column of a joined
  table, a joined measure, or another formula of the entity. No `sum`, no `where`: a formula
  computes on one row.
- **Its language** is a metric's `formula`: `+ - * /`, parentheses, `round`, `abs`, `coalesce`,
  `least`, `greatest` ([A rate over the same rows](apps/metrics.md#a-rate-over-the-same-rows)).
  An empty operand gives an empty result, `least` and `greatest` included. Only `coalesce`
  turns an empty into a value.
- **When it changes:** at each new result of either metric, as a joined column does. Nothing is
  applied again.
- **No `coalesce` on a joined measure:** a joined `sum` already reads 0 for a customer its result
  has no group for. `coalesce(open_amount, 0)` only writes 0 where the row should read empty: no
  result yet, no key, or two groups.

### Units

The formula's `unit` is the unit a decision, a close and the chat cite. The apply checks it:

- `+`, `-`, `coalesce`, `least` and `greatest` take operands of a known unit, all the same, or a
  number written in the formula. A joined measure has its metric's unit. A column with a fixed
  `unit` has that unit ([its unit](entities.md#a-value-its-unit-and-when-it-was-measured-unit-observed_at)).
  A column whose unit is read from another column (`unit: "{currency}"`) has no known unit at apply.
- `*` and `/` take any number. The unit you declare is taken as written: `%` here.
- A formula of one column (`round(temperature, 1)`) comes out in that column's unit: declare the
  same one.
- A declared unit must be the one the formula comes out in: `open_amount - ordered_amount` is in
  EUR, so `unit: "%"` is refused.

`open-share-over-limit.yaml` is the entity above with one more formula,
`over_limit: { formula: "open_amount - credit_limit", unit: EUR }`:

```
$ lm entity apply -f open-share-over-limit.yaml
Error: API error 400: formulas.over_limit.formula: '-' needs operands of a known unit: credit_limit has none declared
```

`open_amount` is in EUR: its metric says so. `credit_limit` comes from the ERP's file, and nothing
declares its unit: `columns: { credit_limit: { unit: EUR } }` would. A division by it applies as it
is: `round(open_amount / credit_limit * 100, 1)` with `unit: "%"`.

### Watch it with a process

**Be told when most of a customer's orders are still in progress.** A process reads a formula as
any column: `when`, the message and `emit.fields` may name it.

```yaml
--8<-- "docs/apps/demo/processes/16-open-share-over-80.yaml"
```

```
$ lm process apply -f docs/apps/demo/processes/16-open-share-over-80.yaml
Applied process "part-en-cours-au-dela-de-80" → table connector.v_customeropenshare, emits decision.part-en-cours-au-dela-de-80
warning: managed index on connector.t_acme_desk_erp_typed is pending; Entity Process reads may be slower until it is ready
$ lm process list
NAME                         ON                             EMIT                                  ENABLED  STATE
encours-au-dela-de-1500      connector.v_customerexposure   decision.encours-au-dela-de-1500      true     observing
part-en-cours-au-dela-de-80  connector.v_customeropenshare  decision.part-en-cours-au-dela-de-80  true     observing
$ lm inbox list --process part-en-cours-au-dela-de-80
ID  WHEN  PROCESS  MESSAGE  ENTITY_KEY
```

P-1000, P-1005 and P-1011 are already at 100.0: the starting point, not decisions. Deliver
SO-000005, as [above](#when-the-metric-is-computed-again). P-1000 has 1250 € in progress out of
1890 € ordered, below 80:

```
$ lm entity get CustomerOpenShare
CODE    NAME                       CREDIT_LIMIT  OPEN_AMOUNT  ORDERED_AMOUNT  PART_EN_COURS  _CONFLICTS
P-1000  Hydraulique Lyon 1000      500           1250         1890            66.1           {}
P-1001  Roulements Bruxelles 1001  637           0            380.5           0.0            {}
P-1002  Fixations Milano 1002      774           0            2200            0.0            {}
P-1003  Pneumatique Porto 1003     911           0            90              0.0            {}
P-1004  Étanchéité Kraków 1004     1048          0            77              0.0            {}
P-1005  Transmission Aarhus 1005   1185          15.75        15.75           100.0          {}
P-1006  Outillage Valencia 1006    1322          0            3000            0.0            {}
P-1007  Levage Bristol 1007        1459          0            0                              {}
P-1008  Filtration Lyon 1008       1596          0            4100            0.0            {}
P-1009  Soudure Bruxelles 1009     1733          0            999.99          0.0            {}
P-1010  Hydraulique Milano 1010    1870          0            120             0.0            {}
P-1011  Roulements Porto 1011      2007          55           55              100.0          {}
```

Then the order comes back in progress, as in [Watch its rows with a
process](#watch-its-rows-with-a-process). P-1000 is back to 100.0 and enters the condition:

```
$ lm inbox list --process part-en-cours-au-dela-de-80
ID  WHEN      PROCESS                      MESSAGE                                                                         ENTITY_KEY
27  just now  part-en-cours-au-dela-de-80  Client P-1000 (Hydraulique Lyon 1000) : 100 % de ses commandes encore en cours  P-1000
$ lm inbox get 27
DECISION   27 · part-en-cours-au-dela-de-80 · 2026-12-10 23:59 · open
MESSAGE    Client P-1000 (Hydraulique Lyon 1000) : 100 % de ses commandes encore en cours
KEY        P-1000
JOINED     En cours par client · result 7 · as of 2026-12-10 23:59
           open_amount: 1890 EUR  (sum(amount) where status~cours, by code)
JOINED     Commandé par client · result 8 · as of 2026-12-10 23:59
           ordered_amount: 1890 EUR  (sum(amount), by code)
COMPOSED   part_en_cours: 100.0 %  (formula(round((open_amount / ordered_amount) * 100, 1)); open_amount ← open_by_customer: sum(amount) where status~cours, by code; ordered_amount ← ordered_by_customer: sum(amount), by code)
```

- **What the decision keeps:** the formula's value and unit, and its definition unfolded to each
  metric (`open_amount ← open_by_customer: …`). Its `parts` hold the same, one entry each: the formula
  as written, then each column it reads. A formula over a window has none. `lm inbox get` prints it
  under `COMPOSED`, the app under *Chiffres composés*, where a column two formulas read is written
  once.
- **No single date:** each metric the formula read has its own `JOINED` head, with its own result
  number and date. The two metrics are computed apart; a formula has no date of its own.
- **A change of the entity's formulas** (one added, removed or rewritten) is a new starting point
  for every process on the entity, read silently. Even a process that reads no formula starts again.
- **A period close** keeps the formula too: [What a close keeps](apps/periods.md#what-a-close-keeps).

### Send it in an Export

An Export over the entity writes the formula, and may filter on it. Its run records the result of
every metric the formula read.

```yaml
--8<-- "docs/apps/demo/exports/16-open-share-to-the-sales-desk.yaml"
```

Copy it as `16-open-share.yaml`, write the server's real fingerprint in it and store the password, as
in [Export it](#export-it). Then apply your copy:

```
$ lm export apply -f 16-open-share.yaml
Applied export "open-share-to-the-sales-desk" → entity CustomerOpenShare, scope desk
$ lm export run open-share-to-the-sales-desk
export run 2aaa1a0a-b1ba-4e15-8955-804bafa261fd accepted
• the hub accepted the run; delivery is not confirmed yet — follow it with: lm export status open-share-to-the-sales-desk 2aaa1a0a-b1ba-4e15-8955-804bafa261fd
$ lm export status open-share-to-the-sales-desk 2aaa1a0a-b1ba-4e15-8955-804bafa261fd
Run           2aaa1a0a-b1ba-4e15-8955-804bafa261fd
Export        open-share-to-the-sales-desk
Entity        CustomerOpenShare
Scope         desk
Destination   sftp
Status        Completed
Trigger       manual
Attempt       1
Started       2026-12-11 00:00:33
Ended         2026-12-11 00:00:33
Rows          12
Bytes         527
SHA-256       0441531ae34d2535b29e80b13e08743c5442fabf5b1d47e5e5e3245c1e0aa847
Location      /out/open-share.csv
Read          open_by_customer · result 7 · as of 2026-12-10 23:59
Read          ordered_by_customer · result 8 · as of 2026-12-10 23:59
```

The file on the sales desk's server:

```
"code","name","part_en_cours"
"P-1000","Hydraulique Lyon 1000","100.0"
"P-1001","Roulements Bruxelles 1001","0.0"
"P-1002","Fixations Milano 1002","0.0"
"P-1003","Pneumatique Porto 1003","0.0"
"P-1004","Étanchéité Kraków 1004","0.0"
"P-1005","Transmission Aarhus 1005","100.0"
"P-1006","Outillage Valencia 1006","0.0"
"P-1007","Levage Bristol 1007",
"P-1008","Filtration Lyon 1008","0.0"
"P-1009","Soudure Bruxelles 1009","0.0"
"P-1010","Hydraulique Milano 1010","0.0"
"P-1011","Roulements Porto 1011","100.0"
```

- **One `Read` line per metric** the formula read, each with its own result. `-o json` lists them
  in `metricsRead`.
- **Filtered, not written:** a run that only filters on the formula records its metrics too.

### Ask about it in the chat

The chat's card describes `part_en_cours` as a figure declared on CustomerOpenShare. It gives the
definition, unfolded to each metric, and says the figure is computed on each row from the columns
it names. A query that reads it row by row, such as `WHERE part_en_cours > 80`, runs as written,
and the answer comes from its rows.

A sum or an average of it over rows means nothing: 100 % plus 0 % is not a share. The chat refuses
it before it runs:

```
$ lm ask --scope desk "Quelle est la somme de part_en_cours sur tous les clients ?"
I won't run this: 'part_en_cours' is a figure its Entity computes on each row from the columns its formula names, such as a rate: it is read per row, never added or averaged over rows. Ask for it per row, or read the metrics 'En cours par client', 'Commandé par client'.

  no rows returned

  SQL: SELECT SUM("part_en_cours") AS total_part_en_cours FROM "connector"."v_customeropenshare"
LIMIT 500
```

- **A metric the formula reads has no result yet:** the formula is empty, and the chat says that
  metric is being computed, never « none ».
- **A figure the formula already declares is read, never built again:** asked *Quels clients ont
  plus de 80 % de leurs commandes encore en cours ?*, a model may write
  `WHERE (open_amount / ordered_amount) * 100 > 80`. The chat refuses a query that works a
  declared formula out again from its operands, before it runs, and names the column to read
  (`'part_en_cours'`). The same division with brackets, a cast, `round` or a factor of 100 is
  refused too. A query that reads the column, or reads an operand for another purpose
  (`open_amount > 0`, `sum(open_amount) / sum(ordered_amount)`), runs as written.
- **Not caught yet:** a formula that only scales one joined sum, such as `open_amount / 1000`, is
  still that group's total. Asked about each row, the chat does not recognise it as a total,
  unlike `open_amount`, which it recognises as a total ([Ask about it](#ask-about-it)).

### The manifest's `formulas`

| Field | Meaning |
|---|---|
| `formulas.<name>` | a new column of the entity: a letter, then letters, digits or `_` (at most 63). It must not collide with another column, in any case, nor be a match column, nor start with `_` |
| `formula` | an expression over the columns of the same row, at most 200 characters. It may name another formula, never in a cycle |
| `unit` | required: the unit the formula comes out in ([Units](#units)) |

- At most 16 formulas per entity.
- Formulas that name each other many times can pass the hub's size limit. The refusal names the first
  formula past it.
- Every operand is a number. A text column is refused, with how to type it in its connector.
- A formula reads one period's window at most: [Join a period's window](#join-a-periods-window).

## Join a period's window

**Tell each family's team when its quarter falls behind.** `family_quarter` compares each product
family's quarter to date with the same days of the quarter before
([a period that follows the calendar](apps/metrics-periods.md)). An entity joins the columns of its
`periods` entry as it joins a measure. Each row then carries the window its figures were read over.

### Set it up

Start from [Set it up yourself](apps/metrics-periods.md#set-it-up-yourself): the invoice lines,
`DeskInvoiceLine` and `family_quarter`, on 1 July. The desk also keeps a list of its product families,
with the team that follows each one. Pneumatique is new: no invoice line names it yet.

```yaml
--8<-- "docs/apps/demo/sources/98-families.yaml"
```

```bash
docker compose -f docker-compose.selfhost.yml cp docs/apps/demo/data/acme-families.csv \
  hub:/tmp/drop/1/acme-desk/acme-families.csv
```

```
$ lm apply -f docs/apps/demo/sources/98-families.yaml
Applied connector "acme-desk-families" — 1 endpoint
$ lm connector run acme-desk-families
run scheduled: 05a1f411-3272-49e2-b1be-073a9aeacad8
```

### The join

```yaml
--8<-- "docs/apps/demo/entities/92-family-quarter.yaml"
```

- `map` takes an entry's columns as it takes a measure: its two sides, its formulas, its four bounds,
  `_days` and `_coverage_as_of`. Keep their names, or give new ones.
- `ecart_ca` is a [formula](#compose-a-figure-from-several-metrics) over the window: the euros gained
  or lost against the same days of the quarter before.

On 1 July, the quarter has no complete day yet:

```
$ lm entity apply -f docs/apps/demo/entities/92-family-quarter.yaml
Applied entity "DeskFamilyQuarter" → connector."v_deskfamilyquarter"
$ lm entity get DeskFamilyQuarter
FAMILLE      POLE          TRIMESTRE_CA_CURRENT  TRIMESTRE_CA_PREVIOUS  TRIMESTRE_CROISSANCE_CA  TRIMESTRE_CURRENT_START  TRIMESTRE_CURRENT_END  TRIMESTRE_DAYS  ECART_CA  _CONFLICTS
Filtration   Fluides                                                                             2026-07-01               2026-07-01             0                         {}
Hydraulique  Fluides                                                                             2026-07-01               2026-07-01             0                         {}
Pneumatique  Fluides                                                                             2026-07-01               2026-07-01             0                         {}
Roulements   Transmission                                                                        2026-07-01               2026-07-01             0                         {}
```

The bounds are there, and `TRIMESTRE_DAYS` is 0: no side is compared yet. On 10 August, after the
ERP's next export ([Reading it](apps/metrics-periods.md#reading-it)):

```
$ lm entity get DeskFamilyQuarter
FAMILLE      POLE          TRIMESTRE_CA_CURRENT  TRIMESTRE_CA_PREVIOUS  TRIMESTRE_CROISSANCE_CA  TRIMESTRE_CURRENT_START  TRIMESTRE_CURRENT_END  TRIMESTRE_DAYS  ECART_CA  _CONFLICTS
Filtration   Fluides       1250                  1500                   -16.7                    2026-07-01               2026-08-10             40              -250      {}
Hydraulique  Fluides       4750                  3200                   48.4                     2026-07-01               2026-08-10             40              1550      {}
Pneumatique  Fluides       0                     0                                               2026-07-01               2026-08-10             40              0         {}
Roulements   Transmission  1970                  2100                   -6.2                     2026-07-01               2026-08-10             40              -130      {}
```

- **Filtration, Hydraulique, Roulements** read their family's group: the figures of
  `lm metric get family_quarter` on the same day.
- **Pneumatique** has no invoice, so the metric has no group for it. Its sides read 0, over the same
  window. `trimestre_croissance_ca`, a formula of the entry, is empty: the metric computes it for its
  groups only. `ecart_ca`, the entity's own formula, is computed: 0.

| The metric has, for the family | its sides | the entry's formulas | the bounds and `_days` |
|---|---|---|---|
| a group (Filtration) | the group's values | the group's values | the result's window |
| no group (Pneumatique), and the window holds a complete day | `0` | empty | the result's window |
| no group, on the period's first day (1 July) | empty | empty | the result's window |
| no stored result yet; the row has no key, or meets two groups | empty | empty | empty |

The view also carries `_family_quarter_windows`: each entry's bounds, complete days and coverage, as
the result it read held them. `lm entity get` does not list it.

### Watch it with a process

Two processes watch the entity's rows. The first is the rule of the
[process on the metric](apps/metrics-periods.md#watch-it-with-a-process). Its message names the
family's team:

```yaml
--8<-- "docs/apps/demo/processes/73-family-quarter-decline.yaml"
```

The second tells the team when a family has invoiced nothing for 20 days of a quarter:

```yaml
--8<-- "docs/apps/demo/processes/75-family-nothing-invoiced.yaml"
```

Both read a joined window, so both declare `roll`
([`rearm` or `continue`](apps/metrics-periods.md#rearm-or-continue)). Apply them on 10 August:

```
$ lm process apply -f docs/apps/demo/processes/73-family-quarter-decline.yaml
Applied process "family-quarter-decline" → table connector.v_deskfamilyquarter, emits decision.family-quarter-decline
warning: managed index on connector.t_acme_desk_families is pending; Entity Process reads may be slower until it is ready
$ lm process apply -f docs/apps/demo/processes/75-family-nothing-invoiced.yaml
Applied process "family-nothing-invoiced" → table connector.v_deskfamilyquarter, emits decision.family-nothing-invoiced
$ lm inbox
ID  WHEN  PROCESS  MESSAGE  ENTITY_KEY
```

Filtration is already 16.7 % behind, and Pneumatique has invoiced nothing for 40 days. That is the
starting point, not news: nothing decides.

### The next day

The ERP exports again on 11 August. No invoice was added, but the calendar moved: Roulements'
previous window now holds its invoice of 11 May.

```
$ lm inbox
ID  WHEN      PROCESS                 MESSAGE                                                                  ENTITY_KEY
12  just now  family-quarter-decline  Roulements (pôle Transmission) : trimestre à date -27 %, -730 € d'écart  Roulements
$ lm inbox get 12
DECISION   12 · family-quarter-decline · 2026-12-11 00:02 · open
MESSAGE    Roulements (pôle Transmission) : trimestre à date -27 %, -730 € d'écart
KEY        Roulements
JOINED     Trimestre à date par famille · result 3 · as of 2026-08-11 20:00
           trimestre_ca_current: 1970 EUR  (sum(greatest(montant_ht, 0)), by famille; over date_piece, the quarter to date (Europe/Paris): ca over the current window; current [2026-07-01, 2026-08-11), previous [2026-04-01, 2026-05-12), 41 complete days, coverage 2026-08-11T18:00:00Z)
           trimestre_ca_previous: 2700 EUR  (sum(greatest(montant_ht, 0)), by famille; over date_piece, the previous quarter to the same day (Europe/Paris): ca over the previous window; current [2026-07-01, 2026-08-11), previous [2026-04-01, 2026-05-12), 41 complete days, coverage 2026-08-11T18:00:00Z)
           trimestre_croissance_ca: -27.0 %  (formula(round(((trimestre_ca_current - trimestre_ca_previous) / trimestre_ca_previous) * 100, 1)); trimestre_ca_current = ca over the current window; trimestre_ca_previous = ca over the previous window; ca = sum(greatest(montant_ht, 0)); over: by famille; over date_piece, the quarter to date against the previous quarter to the same day (Europe/Paris); current [2026-07-01, 2026-08-11), previous [2026-04-01, 2026-05-12), 41 complete days, coverage 2026-08-11T18:00:00Z)
           trimestre_days: 41 days  (over date_piece, the quarter to date against the previous quarter to the same day (Europe/Paris): the complete days in the current window; current [2026-07-01, 2026-08-11), previous [2026-04-01, 2026-05-12), 41 complete days, coverage 2026-08-11T18:00:00Z)
COMPOSED   ecart_ca: -730 EUR  (formula(trimestre_ca_current - trimestre_ca_previous); trimestre_ca_current ← family_quarter: sum(greatest(montant_ht, 0)), by famille; over date_piece, the quarter to date (Europe/Paris): ca over the current window; trimestre_ca_previous ← family_quarter: sum(greatest(montant_ht, 0)), by famille; over date_piece, the previous quarter to the same day (Europe/Paris): ca over the previous window; current [2026-07-01, 2026-08-11), previous [2026-04-01, 2026-05-12), 41 complete days, coverage 2026-08-11T18:00:00Z)
```

- **`JOINED`:** the values the process read. Each one comes with its definition, then its window.
  The window is the bounds, the complete days and the coverage. A decision on the metric cites the
  same text ([What a decision cites](apps/metrics-periods.md#what-a-decision-cites)).
- **`COMPOSED`:** the formula, unfolded to its two sides, then its window, once.
- **No `SINCE` line:** a decision on rows cites the window it read, not since when the group was
  inside.

`-o json` gives each value its `window` object, as on the metric. Here the first joined value,
without its `parts`:

```
$ lm inbox get 12 -o json | jq '.evidence.metrics[0].values[0] | del(.parts)'
{
  "unit": "EUR",
  "value": 1970,
  "column": "trimestre_ca_current",
  "window": {
    "days": 41,
    "entry": "trimestre",
    "current_end": "2026-08-11",
    "previous_end": "2026-05-12",
    "current_start": "2026-07-01",
    "coverage_as_of": "2026-08-11T18:00:00Z",
    "previous_start": "2026-04-01"
  },
  "measure": "trimestre_ca_current",
  "definition": "sum(greatest(montant_ht, 0)), by famille; over date_piece, the quarter to date (Europe/Paris): ca over the current window; current [2026-07-01, 2026-08-11), previous [2026-04-01, 2026-05-12), 41 complete days, coverage 2026-08-11T18:00:00Z"
}
```

### A new quarter

The ERP exports on 5 October (`acme-invoice-lines-oct05.csv`, at 18:00 UTC). The current window now
starts on 1 October:

```
$ lm entity get DeskFamilyQuarter
FAMILLE      POLE          TRIMESTRE_CA_CURRENT  TRIMESTRE_CA_PREVIOUS  TRIMESTRE_CROISSANCE_CA  TRIMESTRE_CURRENT_START  TRIMESTRE_CURRENT_END  TRIMESTRE_DAYS  ECART_CA  _CONFLICTS
Filtration   Fluides       0                     0                                               2026-10-01               2026-10-05             4               0         {}
Hydraulique  Fluides       400                   0                                               2026-10-01               2026-10-05             4               400       {}
Pneumatique  Fluides       0                     0                                               2026-10-01               2026-10-05             4               0         {}
Roulements   Transmission  0                     0                                               2026-10-01               2026-10-05             4               0         {}
$ lm inbox
ID  WHEN      PROCESS                 MESSAGE                                                                  ENTITY_KEY
12  just now  family-quarter-decline  Roulements (pôle Transmission) : trimestre à date -27 %, -730 € d'écart  Roulements
```

- With `roll: rearm`, every family starts again outside, without a decision. Both processes read
  every row of the entity again.
- 4 complete days: `trimestre_days>=20` is false. Nothing decides.
- Decision 12 stays open. A roll closes and acks nothing: the inbox is human work.

The ERP exports again on 25 October:

```
$ lm inbox
ID  WHEN      PROCESS                  MESSAGE                                                                            ENTITY_KEY
21  just now  family-quarter-decline   Filtration (pôle Fluides) : trimestre à date -13.8 %, -110 € d'écart               Filtration
20  just now  family-quarter-decline   Roulements (pôle Transmission) : trimestre à date -39.1 %, -450 € d'écart          Roulements
19  just now  family-nothing-invoiced  Pneumatique (pôle Fluides) : rien facturé depuis le 2026-10-01, 24 jours complets  Pneumatique
12  just now  family-quarter-decline   Roulements (pôle Transmission) : trimestre à date -27 %, -730 € d'écart            Roulements
$ lm inbox get 19
DECISION   19 · family-nothing-invoiced · 2026-12-11 00:03 · open
MESSAGE    Pneumatique (pôle Fluides) : rien facturé depuis le 2026-10-01, 24 jours complets
KEY        Pneumatique
JOINED     Trimestre à date par famille · result 5 · as of 2026-10-25 19:00
           trimestre_ca_current: 0 EUR  (sum(greatest(montant_ht, 0)), by famille; over date_piece, the quarter to date (Europe/Paris): ca over the current window; current [2026-10-01, 2026-10-25), previous [2026-07-01, 2026-07-25), 24 complete days, coverage 2026-10-25T18:00:00Z)
           trimestre_current_start: 2026-10-01  (over date_piece, the quarter to date against the previous quarter to the same day (Europe/Paris): the first day of the current window; current [2026-10-01, 2026-10-25), previous [2026-07-01, 2026-07-25), 24 complete days, coverage 2026-10-25T18:00:00Z)
           trimestre_days: 24 days  (over date_piece, the quarter to date against the previous quarter to the same day (Europe/Paris): the complete days in the current window; current [2026-10-01, 2026-10-25), previous [2026-07-01, 2026-07-25), 24 complete days, coverage 2026-10-25T18:00:00Z)
```

- **Roulements and Filtration** are behind the same 24 days of the third quarter. Each decides
  again, for this quarter. Decision 20 cites `[2026-10-01, 2026-10-25)`, decision 12
  `[2026-07-01, 2026-08-11)`: the two quarters never merge.
- **Pneumatique** has no group in this result either. Its row reads 0 over the quarter's 24 complete
  days, and decides. The 0 is cited with its window, as a group's value is.

### What a new result reads again

- **The rows of the groups whose figures changed,** as for any [joined figure](#watch-its-rows-with-a-process).
- **Every row, at a new period,** for a process under `rearm`: its first result reads every row again,
  from the first.
- **Every row, when the new result can change the verdict of a row with no group:** a column that
  goes from empty to 0, `_days` or a side, on the period's first complete day. `trimestre_days>=20`
  changes its verdict when `_days` crosses 20, not at each result: on 25 October, from 4 to 24,
  Pneumatique decides.

A new period follows the metric's rules ([`rearm` or `continue`](apps/metrics-periods.md#rearm-or-continue)):

- `roll: continue`: the state crosses the period. A family inside at the end of a quarter, and still
  inside at the first result of the next, decides nothing.
- A process that reads two windows, of two metrics, rolls when either one starts a new period.
- A period moving back is no new period: the process starts again silently
  ([When the period moves back](apps/metrics-periods.md#when-the-period-moves-back)).
- A new definition of the metric starts every process on the entity again silently, at its first
  result. So does an entity apply that changes its metric joins or its formulas.

### Refusals of a window

A formula over two windows is refused. `93-refused-two-windows.yaml` divides the last complete month
(`family_months`, [Complete periods](apps/metrics-periods.md#complete-periods-and-span)) by the
quarter to date. Each window has its own bounds: a figure across both would hold neither. Apply
`family_months` first (`docs/apps/demo/metrics/81-family-months.yaml`), or the refusal is that it
does not exist.

```
$ lm entity apply -f docs/apps/demo/entities/93-refused-two-windows.yaml
Error: API error 400: formulas.part_du_mois.formula: it reads two windows, mois of family_months and trimestre of family_quarter; a formula reads one window at most
```

A process on the rows that reads a window and declares no `roll` is refused.
`74-refused-row-no-roll.yaml` is `73-family-quarter-decline.yaml` without it:

```
$ lm process apply -f docs/apps/demo/processes/74-refused-row-no-roll.yaml
Error: API error 400: spec.roll is required: the Process reads trimestre_croissance_ca, joined from the periods entry trimestre of family_quarter; declare roll: rearm (a new period starts every subject outside) or roll: continue (the state crosses the period)
```

| Refused at apply, `400` | When |
|---|---|
| `lm entity apply` | a formula reads two windows, or a window and a figure of a metric that is no window: the quarter to date over the family's whole `ca` |
| `lm process apply` | it reads a joined window, or a formula over one, in `when`, the message or `emit.fields`, without `roll`; or it declares `roll` and reads no window |

An entity apply is refused too, with `409`, when it would leave the `roll` of an enabled process wrong.
A column the process reads becomes a window, directly or through a formula, and the process has no
`roll`. Or the last window a process with `roll` reads goes. Nothing is applied. The refusal names
the processes you see and the column. Disable the process, apply the entity, apply the process again
with `roll` (or without it), then enable it. A process in a scope you do not hold refuses the apply
too, without its name: an integrator who holds every scope of the entity's processes applies it. On a
shared entity, another tenant's process never refuses the apply, and the answer does not mention it:
the apply disables it, and that tenant reads why in `lm process list`. A disabled process never
blocks an entity: enabling it is refused, `409`, until its `roll` fits.

`95-refused-family-without-window.yaml` is `92-family-quarter.yaml` without its join, applied while
both processes are enabled. The refusal names each one:

```
$ lm entity apply -f docs/apps/demo/entities/95-refused-family-without-window.yaml
Error: API error 409: entity DeskFamilyQuarter would leave the roll of a row process unfit: process family-nothing-invoiced declares a roll and would read no column of a periods entry; process family-quarter-decline declares a roll and would read no column of a periods entry — disable each, apply the entity, apply each again with roll (or without it where it reads no column of a periods entry), then enable it
```

## Not yet

These do not read a metric's values yet:

| | |
|---|---|
| A SearchIndex | refused, naming the column and its metric |
| A workflow on the entity's view | refused when its status, key, order or due date is a joined column |
| A metric over the entity | the joined columns are not among its columns |
| Another entity built on its view | refused when it maps a joined column |
| The entity's CSV snapshot (`lm entity export`) | the joined columns are not written |

A [formula](#compose-a-figure-from-several-metrics) follows the same limits: none of these reads it.

The entity keeps that promise too. An entity apply is refused, with `409`, when it would make a
column an enabled workflow watches (its status, key, order or due date) a joined column or a
formula. Nothing is applied. The refusal names the workflows you see and the column. Keep the column
as the entity's rows hold it, or disable or delete the workflow first. A workflow in a scope you do
not hold refuses the apply too, without its name. On a shared entity, another tenant's workflow never
refuses the apply: the apply disables it, and that tenant reads why in `lm workflow list`
(`REASON`). A disabled workflow never blocks an entity: enabling it is refused, `409`, until it is
applied again on a column the rows hold. The refusal names the entity, the workflow, the column and
the metric:

```text
entity <Entity> would make a column a workflow watches a figure computed elsewhere: workflow <workflow> watches '<column>', which it would join from metric <metric> — a workflow does not watch a metric's columns or a formula yet: keep the column as the entity's rows hold it, or disable or delete the workflow first
```

## See also

- [Entities — joins](entities-joins.md): a lookup table.
- [Metrics](apps/metrics.md#heavy-metrics): a stored metric, and when it is computed.
