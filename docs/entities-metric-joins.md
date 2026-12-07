# Entities — join a metric

> A customer has a credit limit. Beside it, you want what the customer still has on order, as the
> hub computes it from the orders. A metric join brings a stored metric's values onto each row.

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
  data as of: 2026-12-05T12:22:18.812617Z (last completed run)
  computed 2026-12-05T12:22:22.060706Z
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
| no stored result yet (just applied, invalid, or computed before this version: the entity's apply asks for a new one) | empty |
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
  data as of: 2026-12-05T12:22:25.265042Z (last completed run)
  computed 2026-12-05T12:22:27.045472Z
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
`_<metric>_definition_version`, `_<metric>_as_of` and `_<metric>_computed_at`. They are not
listed by `lm entity get`.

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
12  just now  encours-au-dela-de-1500  Client P-1000 (Hydraulique Lyon 1000) : 1890 € encore en commande  P-1000
$ lm inbox get 12
DECISION   12 · encours-au-dela-de-1500 · 2026-12-05 18:23 · open
MESSAGE    Client P-1000 (Hydraulique Lyon 1000) : 1890 € encore en commande
KEY        P-1000
JOINED     En cours par client · result 3 · as of 2026-12-05 18:23
           open_amount: 1890 EUR  (sum(amount) where status~cours, by code)
```

- **What a new result re-evaluates:** the rows of the groups whose figures changed, appeared or
  disappeared. A customer who paid everything leaves the metric: its rows read 0 and are evaluated
  again. On a key of several columns, every row that shares the group's first column in `on` is read
  again; only those that enter the condition decide. Put the most selective column first: the
  customer before the date.
- **The first result, or a new definition of the metric:** a starting point, read silently. So
  is a change of the entity's join.
- **What the decision keeps:** the result it read (its number, its date), each joined value its
  condition, its message or its `emit.fields` read, with its unit and its definition. A formula's
  definition names every measure it reads, as a decision on a metric cites it
  ([What a decision cites](apps/processes.md#what-a-decision-cites)). `lm inbox get` prints them under
  `JOINED`, the app under *Métriques jointes*. A row that read no result says `no result read`.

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
export run 8d5fc18f-8e30-4d2a-a2fe-9d8ae33cf946 accepted
• the hub accepted the run; delivery is not confirmed yet — follow it with: lm export status exposure-to-the-sales-desk 8d5fc18f-8e30-4d2a-a2fe-9d8ae33cf946
$ lm export status exposure-to-the-sales-desk 8d5fc18f-8e30-4d2a-a2fe-9d8ae33cf946
Run           8d5fc18f-8e30-4d2a-a2fe-9d8ae33cf946
Export        exposure-to-the-sales-desk
Entity        CustomerExposure
Scope         desk
Destination   sftp
Status        Completed
Trigger       manual
Attempt       1
Started       2026-12-05 20:17:43
Ended         2026-12-05 20:17:44
Rows          12
Bytes         665
SHA-256       832e555e084b9d8ad1596f89b1b10161152391950ff4698634c38a394889e6cd
Location      /out/exposure.csv
Read          open_by_customer · result 1 · as of 2026-12-05 20:17
```

The file on the sales desk's server:

```
"code","name","credit_limit","open_amount","open_orders"
"P-1000","Hydraulique Lyon 1000","500","1890","2"
"P-1001","Roulements Bruxelles 1001","637","0","0"
…
"P-1005","Transmission Aarhus 1005","1185","15.75","1"
…
"P-1011","Roulements Porto 1011","2007","55","1"
```

- **`Read`:** the metric, the result's number, and the date of its data. `-o json` gives it as
  `metricsRead`, with the definition version.
- **Nothing read, nothing recorded:** a run that writes and filters on no joined column, or keeps
  no row, has no `Read` line.
- **A metric with no result yet:** the run fails before it writes anything, with failure
  `generation`: `metric open_by_customer has no result yet: the columns joined from it would be
  empty — run the export again once it is computed`.
- `lm entity export` (the one-shot CSV of the entity) still writes the entity's own columns only.

## Ask about it

The chat's card lists the joined columns as columns of the entity. Each is described by its
metric's definition: the figure of the row's group, the same on each of its rows.

```
$ lm source schema --scope desk
…
connector.v_customerexposure
  code                     text
  name                     text
  credit_limit             text
  open_amount              numeric
  open_orders              numeric
…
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
| `map` | `metric measure: new column`; a new name must not collide with another column, nor start with `_` |

- A join names a `table` or a `metric`, never both.
- The entity's `scopes` are exactly the metric's `scope`.
- A metric grouped by a period (`by: [{ month: … }]`) cannot be joined.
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
| `lm metric apply`, `409` | it would stop being stored, change its `by` or its scope, change the kind of a joined column or key (a number or a text, a date, a date and time), change what a missing group reads (a `sum` turned `avg`), or be computed over an entity that reads the joining one |
| `lm entity apply`, `400` | the metric is unknown, of another owner, not stored, invalid, grouped by a period; `on` is not its whole `by`; a column and its key are not of the same kind; a `map` key is not one of its measures; the scopes differ; the join would close a cycle |

`exposure-two-scopes.yaml` is the entity above with `scopes: [desk, sales]`:

```
$ lm entity apply -f exposure-two-scopes.yaml
Error: API error 400: joins: metric 'open_by_customer': the entity's scopes must be exactly its scope [desk] (entity: [desk, sales])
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

## See also

- [Entities — joins](entities-joins.md): a lookup table.
- [Metrics](apps/metrics.md#heavy-metrics): a stored metric, and when it is computed.
