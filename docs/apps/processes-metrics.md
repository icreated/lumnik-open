# Processes — watch a metric

> Be told when a figure crosses a line: a product that enters class A, a customer whose open orders pass a limit.

Start with [Processes](processes.md): its quickstart lands the orders and the `DeskOrder` entity this page reads.
[Metrics](metrics.md) builds the figure.

## Be told when a product enters class A { #watch-a-metric }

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

The run lands, the metric computes its new result, and each process reads it. Wait until `lm metric get product_value` shows
P-1003 at 5090, then read the inbox:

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
a model's. A decision about a row has [its own](processes.md#what-a-decision-on-a-row-cites). `entity` names where the group lives: the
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

**A table of bands' decision carries `band`.** A decision of a [table of bands](processes-bands.md#a-table-of-bands)
has one more key, `band`, in `lm inbox -o json` and in the webhook's payload. A process with `when:`
has none. The rise of V-01, a salesperson of [that page](processes-bands.md#the-decision):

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

A [descent](processes-bands.md#a-descent) of a table on a metric is explained too, from its `band` and its evidence's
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

## See also

- [A table of bands](processes-bands.md#a-table-on-a-metric) — several levels over one metric
- [Metrics — this period against the last](metrics-periods.md#watch-it-with-a-process) — what a new period does to a process
