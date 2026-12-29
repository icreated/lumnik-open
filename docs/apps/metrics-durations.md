# kind: Metric — a delay in days

> `durations` turns two dates of a row into a whole number of days: how late a delivery came, how
> long a payment waited. The metric's measures and filters read it as a number of the row. A line
> still open is counted to the day the sources attest, never to the server's clock, or left empty:
> `open` says which.

## What it gives

A buyer asks which supplier stops keeping its promises when the season starts. On 28 April,
Fournisseur B has 6 lines ordered in March and April. 3 of them are more than 7 days past their
promise: 50 %. Two of the three are not delivered yet. They count, as late as the sources attest:
the lines that are the latest are the ones still open.

The next day, no line was delivered. The sources now attest 29 April: each open line is one day
later. One more passes 7 days: 4 lines out of 6, 66.7 %. A Process can be told.

## The manifest

```yaml
--8<-- "docs/apps/demo/metrics/83-supplier-promises.yaml"
```

- `durations` declares two durations, `delai_promis` and `retard`. Each name is a number of days,
  computed on each line of the entity.
- `from` and `to` are two different columns of the entity, each a date or a timestamp. The duration
  is `to` minus `from`, in calendar days. It is negative when `to` comes first: a line delivered
  early.
- `open` says what an empty `to` means. It is required: there is no default, the choice is the
  business's.
  - `open: coverage`: a line still open is counted to the day the sources attest. `retard` of an
    undelivered line grows with the coverage.
  - `open: empty`: a line still open has no duration. Only the closed lines are measured.
- **With `open: coverage`, a line not due yet is negative.** Promised on 20 October, read on 1 October: `retard` is -19. It
  pulls the average down, and passes `retard<=0` as if it were delivered on time. Keep a rate on `retard>7`, count only real
  lateness with `sum: "greatest(retard, 0)"`, or measure the closed lines alone with `open: empty`.
- `where` reads a duration as a number: `delai_promis>=1` and `delai_promis<=30` keep the plausible
  promises, 1 to 30 days after the order. `commande_le` selects the season.
- `lignes` is `count: retard`: the lines that have a `retard`. It is the denominator of the rate.
  See [The denominator](#the-denominator).
- `en_retard` counts the lines more than 7 days late: a measure's `where` reads `retard>7`.
- `taux_retard` divides one by the other. `retard_moyen` is the average delay, in days.
- `materialize: true` is required by `open: coverage`: the coverage is read when a result is built.
  See [Heavy metrics](metrics.md#heavy-metrics).

A duration is never a column of the result. One row of the result is a supplier, many lines: a
line's delay has no place on it. Measures read it; the result holds the measures.

### Set it up yourself

The ERP exports its purchase lines into one file. The warehouse scanner writes a reception time in
UTC; an empty `recu_le` is a line still open. The connector types the three dates:

```yaml
--8<-- "docs/apps/demo/sources/99-purchase-lines.yaml"
```

The entity reads the lines in Paris time:

```yaml
--8<-- "docs/apps/demo/entities/94-purchase-line.yaml"
```

A file attests the time it was written ([The coverage](metrics-over-time.md#the-coverage)). Copy the
export of 28 April, and give it the time the ERP wrote it, 07:00 UTC:

```bash
docker compose -f docker-compose.selfhost.yml exec hub mkdir -p /tmp/drop/1/acme-buy
docker compose -f docker-compose.selfhost.yml cp docs/apps/demo/data/acme-purchase-lines.csv \
  hub:/tmp/drop/1/acme-buy/acme-purchase-lines.csv
docker compose -f docker-compose.selfhost.yml exec -u root hub \
  touch -d '2026-04-28 07:00 UTC' /tmp/drop/1/acme-buy/acme-purchase-lines.csv
```

`-u root` is needed: a file you copied into the container does not belong to the hub's user.

Then apply the connector, run it, and apply the entity and the metric:

```
$ lm apply -f docs/apps/demo/sources/99-purchase-lines.yaml
Applied connector "acme-buy-purchase-lines" — 1 endpoint
$ lm connector run acme-buy-purchase-lines
run scheduled: 183005d5-14ba-494c-8d11-c13e7489a72a
$ lm run get 183005d5
ID        CONNECTOR                ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
183005d5  acme-buy-purchase-lines  default   Completed  17  17   0        0             2026-12-28 15:41  2026-12-28 15:41  2026-04-28 09:00
$ lm entity apply -f docs/apps/demo/entities/94-purchase-line.yaml
Applied entity "BuyPurchaseLine" → connector."v_buypurchaseline"
$ lm metric apply -f docs/apps/demo/metrics/83-supplier-promises.yaml
Applied metric "supplier_promises" (definition version 1)
$ lm metric list
NAME               TITLE                           ENTITY           SCOPE  STATUS  MATERIALIZED  REASON
supplier_promises  Promesses fournisseurs, saison  BuyPurchaseLine  buy    valid   yes
```

`COVERAGE` is the instant the run attests, in your time: 07:00 UTC is 09:00 in Paris, 28 April
([Three dates](metrics.md#three-dates-data-as-of-computed-coverage)).
The files carry the ERP's dates, given with `touch`; the runs themselves ran later. So `STARTED` and
`computed` show when they ran, and `COVERAGE` and `data as of` show the export they read.

## Reading it

A moment later, once it is computed:

```
$ lm metric get supplier_promises
Promesses fournisseurs, saison

FOURNISSEUR    LIGNES  EN_RETARD  TAUX_RETARD  RETARD_MOYEN            _DISPUTED
Fournisseur A  5       0          0.0          0.40000000000000000000  0
Fournisseur B  6       3          50.0         12.6666666666666667     0
Fournisseur C  3       1          33.3         4.6666666666666667      0

  taux_retard: %
  retard_moyen: days
  lignes = count(retard) where commande_le>=2026-03-01 and commande_le<=2026-04-30 and delai_promis>=1 and delai_promis<=30, by fournisseur; delai_promis = days from commande_le to promis_le (Europe/Paris), an open line left empty; retard = days from promis_le to recu_le (Europe/Paris), an open line counted to the sources' coverage
  en_retard = count(rows) filter (retard>7) where commande_le>=2026-03-01 and commande_le<=2026-04-30 and delai_promis>=1 and delai_promis<=30, by fournisseur; delai_promis = days from commande_le to promis_le (Europe/Paris), an open line left empty; retard = days from promis_le to recu_le (Europe/Paris), an open line counted to the sources' coverage
  taux_retard = formula(round((en_retard / lignes) * 100, 1)) where commande_le>=2026-03-01 and commande_le<=2026-04-30 and delai_promis>=1 and delai_promis<=30, by fournisseur; delai_promis = days from commande_le to promis_le (Europe/Paris), an open line left empty; retard = days from promis_le to recu_le (Europe/Paris), an open line counted to the sources' coverage
  retard_moyen = avg(retard) where commande_le>=2026-03-01 and commande_le<=2026-04-30 and delai_promis>=1 and delai_promis<=30, by fournisseur; delai_promis = days from commande_le to promis_le (Europe/Paris), an open line left empty; retard = days from promis_le to recu_le (Europe/Paris), an open line counted to the sources' coverage
  delai_promis = days from commande_le to promis_le (Europe/Paris), an open line left empty
  retard = days from promis_le to recu_le (Europe/Paris), an open line counted to the sources' coverage
  data as of: 2026-04-28T07:00:00Z (held by acme-buy-purchase-lines/default)
  computed 2026-12-28T14:41:12.026445Z
  coverage 2026-04-28T07:00:00Z
```

### The words

- **One line per duration**, after the measures: `retard = days from promis_le to recu_le
  (Europe/Paris), an open line counted to the sources' coverage`. Under `open: empty`, it ends
  `an open line left empty`. `(Europe/Paris)` is the entity's `zone`.
- **A measure that reads a duration says it.** Its definition ends with `; <name> = <rule>`, one
  clause per duration it reads, in the declared order. A measure reads a duration when its own
  expression or filters name it, when the metric's `where` does, or through a formula's measures.
  Here the metric's `where` names `delai_promis`: every measure carries both.
- **`coverage`** is the instant the result was cut at: every open line of this result is counted to
  its day, 28 April in Paris.

### Line by line

Fournisseur B, on 28 April:

| Line | Promised | Received | `retard` |
|---|---|---|---|
| B-01 | 10 March | 12 March | 2 |
| B-02 | 17 March | 31 March, 22:30 UTC | 15 |
| B-03 | 27 March | open | 32 |
| B-04 | 9 April | 15 April | 6 |
| B-05 | 14 April | open | 14 |
| B-06 | 21 April | open | 7 |

- **More than 7 days:** B-02, B-03 and B-05. 3 lines out of 6: 50.0 %.
- **Open lines** are counted to 28 April. B-06 is 7 days late: not more than 7.
- **A timestamp is read as its day in the entity's zone.** B-02 was received at 22:30 UTC on 31
  March: 00:30 on 1 April in Paris. 15 days, not 14. The average shows it: 76 days over 6 lines,
  12.67. Read in UTC, it would be 12.5.
- **The coverage is read the same way.** 07:00 UTC on 28 April is 28 April in Paris.

Fournisseur A delivered every line, one of them a day early: A-02, -1. Its average is 0.4 day.

Fournisseur C has six lines; three are measured:

- C-01 has no promise. `delai_promis` is empty, and an empty duration fails every filter: the line
  is out.
- C-03 was promised a week before its order, a typing error: `delai_promis` is -7, outside 1 to 30.
- C-05 was ordered on 20 February, before the season.

C-02 is 13 days late, C-04 a day early, C-06 2 days late: 1 line out of 3, 33.3 %.

### The denominator

`count: retard` counts the lines whose `retard` is not empty, as `count: <column>` leaves out the
empty values of a column. It leaves out a line whose delay cannot be measured.

`count: rows` counts every line the filters keep. A line with no promise has no `retard`: it would
sit in the denominator, never in `en_retard`. The line would count as on time though nothing was
measured. In this manifest, the `where` on `delai_promis` already drops it. A metric without that
filter still measures only what it can, with `count: retard`.

## A day, not a moment

A duration is a whole number of days. Only the coverage's day, in the entity's zone, changes it.

### The same day

The ERP exports again at 16:00 UTC on 28 April, 18:00 in Paris. No line changed:

```bash
docker compose -f docker-compose.selfhost.yml exec -u root hub \
  touch -d '2026-04-28 16:00 UTC' /tmp/drop/1/acme-buy/acme-purchase-lines.csv
```

```
$ lm connector run acme-buy-purchase-lines
run scheduled: 22d63357-7a5e-4541-b4cb-31e8f5937a5c
$ lm run get 22d63357
ID        CONNECTOR                ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
22d63357  acme-buy-purchase-lines  default   Completed  17  17   0        0             2026-12-28 15:41  2026-12-28 15:41  2026-04-28 18:00
$ lm metric get supplier_promises
Promesses fournisseurs, saison

FOURNISSEUR    LIGNES  EN_RETARD  TAUX_RETARD  RETARD_MOYEN            _DISPUTED
Fournisseur A  5       0          0.0          0.40000000000000000000  0
Fournisseur B  6       3          50.0         12.6666666666666667     0
Fournisseur C  3       1          33.3         4.6666666666666667      0

  taux_retard: %
  retard_moyen: days
  lignes = count(retard) where commande_le>=2026-03-01 and commande_le<=2026-04-30 and delai_promis>=1 and delai_promis<=30, by fournisseur; delai_promis = days from commande_le to promis_le (Europe/Paris), an open line left empty; retard = days from promis_le to recu_le (Europe/Paris), an open line counted to the sources' coverage
  en_retard = count(rows) filter (retard>7) where commande_le>=2026-03-01 and commande_le<=2026-04-30 and delai_promis>=1 and delai_promis<=30, by fournisseur; delai_promis = days from commande_le to promis_le (Europe/Paris), an open line left empty; retard = days from promis_le to recu_le (Europe/Paris), an open line counted to the sources' coverage
  taux_retard = formula(round((en_retard / lignes) * 100, 1)) where commande_le>=2026-03-01 and commande_le<=2026-04-30 and delai_promis>=1 and delai_promis<=30, by fournisseur; delai_promis = days from commande_le to promis_le (Europe/Paris), an open line left empty; retard = days from promis_le to recu_le (Europe/Paris), an open line counted to the sources' coverage
  retard_moyen = avg(retard) where commande_le>=2026-03-01 and commande_le<=2026-04-30 and delai_promis>=1 and delai_promis<=30, by fournisseur; delai_promis = days from commande_le to promis_le (Europe/Paris), an open line left empty; retard = days from promis_le to recu_le (Europe/Paris), an open line counted to the sources' coverage
  delai_promis = days from commande_le to promis_le (Europe/Paris), an open line left empty
  retard = days from promis_le to recu_le (Europe/Paris), an open line counted to the sources' coverage
  data as of: 2026-04-28T16:00:00Z (held by acme-buy-purchase-lines/default)
  computed 2026-12-28T14:41:12.026445Z
  coverage 2026-04-28T07:00:00Z
```

The run attests 18:00, still 28 April in Paris. The result stays: `computed` and `coverage` do not
move. Only `data as of` does, to the time of the new file.

### The next day

To see a Process decide on this page, apply it before this export: do the first step of
[Watch it with a Process](#watch-it-with-a-process) here.

The ERP exports again at 16:00 UTC on 29 April. No line was delivered:

```bash
docker compose -f docker-compose.selfhost.yml exec -u root hub \
  touch -d '2026-04-29 16:00 UTC' /tmp/drop/1/acme-buy/acme-purchase-lines.csv
```

```
$ lm connector run acme-buy-purchase-lines
run scheduled: 075a5a50-98c7-45bf-ae87-cc5a96c52344
$ lm run get 075a5a50
ID        CONNECTOR                ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
075a5a50  acme-buy-purchase-lines  default   Completed  17  17   0        0             2026-12-28 15:41  2026-12-28 15:41  2026-04-29 18:00
$ lm metric get supplier_promises
Promesses fournisseurs, saison

FOURNISSEUR    LIGNES  EN_RETARD  TAUX_RETARD  RETARD_MOYEN            _DISPUTED
Fournisseur A  5       0          0.0          0.40000000000000000000  0
Fournisseur B  6       4          66.7         13.1666666666666667     0
Fournisseur C  3       1          33.3         4.6666666666666667      0

  taux_retard: %
  retard_moyen: days
  lignes = count(retard) where commande_le>=2026-03-01 and commande_le<=2026-04-30 and delai_promis>=1 and delai_promis<=30, by fournisseur; delai_promis = days from commande_le to promis_le (Europe/Paris), an open line left empty; retard = days from promis_le to recu_le (Europe/Paris), an open line counted to the sources' coverage
  en_retard = count(rows) filter (retard>7) where commande_le>=2026-03-01 and commande_le<=2026-04-30 and delai_promis>=1 and delai_promis<=30, by fournisseur; delai_promis = days from commande_le to promis_le (Europe/Paris), an open line left empty; retard = days from promis_le to recu_le (Europe/Paris), an open line counted to the sources' coverage
  taux_retard = formula(round((en_retard / lignes) * 100, 1)) where commande_le>=2026-03-01 and commande_le<=2026-04-30 and delai_promis>=1 and delai_promis<=30, by fournisseur; delai_promis = days from commande_le to promis_le (Europe/Paris), an open line left empty; retard = days from promis_le to recu_le (Europe/Paris), an open line counted to the sources' coverage
  retard_moyen = avg(retard) where commande_le>=2026-03-01 and commande_le<=2026-04-30 and delai_promis>=1 and delai_promis<=30, by fournisseur; delai_promis = days from commande_le to promis_le (Europe/Paris), an open line left empty; retard = days from promis_le to recu_le (Europe/Paris), an open line counted to the sources' coverage
  delai_promis = days from commande_le to promis_le (Europe/Paris), an open line left empty
  retard = days from promis_le to recu_le (Europe/Paris), an open line counted to the sources' coverage
  data as of: 2026-04-29T16:00:00Z (held by acme-buy-purchase-lines/default)
  computed 2026-12-28T14:41:23.002502Z
  coverage 2026-04-29T16:00:00Z
```

- The coverage crossed a day: the result is computed again.
- B's three open lines each grow by one day: B-03 33, B-05 15, B-06 8. B-06 passes 7 days: 4 lines
  out of 6, 66.7 %. The average is 79 days over 6 lines, 13.17.
- A and C have no open line: nothing moves.
- A coverage two days later adds two days to each open line. A line the new data closes is measured
  to its `to`. A line with an empty `from` stays empty.

The server's clock is never read. The same sources at the same coverage give the same result, today
or in a month.

## Watch it with a Process

**Be told when more than half of a supplier's lines are over 7 days late.** A Process on the metric
reads `taux_retard` like any other column ([Watch a metric](processes-metrics.md#watch-a-metric)):

```yaml
--8<-- "docs/apps/demo/processes/76-supplier-late.yaml"
```

Applied on 28 April, before the next day's export:

```
$ lm process apply -f docs/apps/demo/processes/76-supplier-late.yaml
Applied process "supplier-late" → metric supplier_promises, emits decision.supplier-late
$ lm process list
NAME           ON                        EMIT                    ENABLED  STATE
supplier-late  metric supplier_promises  decision.supplier-late  true     observing
$ lm inbox --process supplier-late
ID  WHEN  PROCESS  MESSAGE  ENTITY_KEY
```

Fournisseur B is at 50.0 %: not more than 50. On 29 April, after the run above:

```
$ lm inbox --process supplier-late
ID  WHEN      PROCESS        MESSAGE                                                        ENTITY_KEY
9   just now  supplier-late  Fournisseur B : 66.7 % des lignes à plus de 7 jours de retard  {"fournisseur":"Fournisseur B"}
$ lm inbox get 9
DECISION   9 · supplier-late · 2026-12-28 15:41 · open
MESSAGE    Fournisseur B : 66.7 % des lignes à plus de 7 jours de retard
METRIC     Promesses fournisseurs, saison · result 2 · as of 2026-04-29 18:00 (held by acme-buy-purchase-lines/default), covered to 2026-04-29 18:00
SUBJECT    fournisseur Fournisseur B
WHY        taux_retard > 50: 66.7 %, 16.7 inside  (formula(round((en_retard / lignes) * 100, 1)); en_retard = count(rows) filter (retard>7); lignes = count(retard); over: where commande_le>=2026-03-01 and commande_le<=2026-04-30 and delai_promis>=1 and delai_promis<=30, by fournisseur; delai_promis = days from commande_le to promis_le (Europe/Paris), an open line left empty; retard = days from promis_le to recu_le (Europe/Paris), an open line counted to the sources' coverage)
SINCE      not met at result 1
ENDS WHEN  taux_retard <= 50
DISPUTED   0
```

- B decided with no new line: its open lines crossed a day.
- `METRIC` ends with `covered to`: the coverage the open lines were counted to, in your time.
  16:00 UTC is 18:00 in Paris, 29 April. It is there when a value the decision cites reads a
  duration under `open: coverage`. The app's decision sheet shows it under « Résultat », as
  `couverture du …`.
- `WHY` unfolds the formula into its measures, then states each duration they read, with how an
  open line was counted.
- `result 2`: a result's number is the hub's, counted over every metric. `result 1` is the one of
  28 April; the run on the same day computed nothing new.

### What a decision cites

`-o json` writes the same coverage as an instant in UTC, under `metric.coverage_as_of`. The
evidence's `metric`, then its first value without its `parts`:

```
$ lm inbox get 9 -o json | jq '.evidence.metric'
{
  "by": [
    "fournisseur"
  ],
  "name": "supplier_promises",
  "as_of": "2026-04-29T16:00:00Z",
  "title": "Promesses fournisseurs, saison",
  "generation": 2,
  "computed_at": "2026-12-28T14:41:23.002502Z",
  "as_of_held_by": {
    "endpoint": "50d08e35-7e56-4589-a0ae-7de0d37220a6",
    "connector": "ac1ee158-6a8e-455c-aa35-9280fe0ef2cc"
  },
  "coverage_as_of": "2026-04-29T16:00:00Z",
  "definition_version": 1
}
$ lm inbox get 9 -o json | jq '.evidence.values[0] | del(.parts)'
{
  "unit": "%",
  "value": 66.7,
  "column": "taux_retard",
  "definition": "formula(round((en_retard / lignes) * 100, 1)); en_retard = count(rows) filter (retard>7); lignes = count(retard); over: where commande_le>=2026-03-01 and commande_le<=2026-04-30 and delai_promis>=1 and delai_promis<=30, by fournisseur; delai_promis = days from commande_le to promis_le (Europe/Paris), an open line left empty; retard = days from promis_le to recu_le (Europe/Paris), an open line counted to the sources' coverage"
}
```

- `definition` ends with `; <name> = <rule>` for each duration the value reads.
- `parts` (left out by `del(.parts)` above): the same definition as a list of [its parts](processes-metrics.md#what-a-decision-cites).
  Each `<name> = <rule>` is one of them.
- `coverage_as_of` is there when a cited value reads a duration under `open: coverage`. With it,
  the reader can count B-03's 33 days again: 27 March to 29 April.
- `as_of_held_by` is the source that held `as_of` when the decision was raised, by id, never by
  name. `lm inbox get` names it after `as of`, to a reader who may open that source
  ([Which source holds the date](metrics.md#which-source-holds-the-date)).

A decision cites measures, never a line's delay. The rest of the evidence reads as for any
[process on a metric](processes-metrics.md#what-a-decision-cites).

## Empty values

| When | The duration reads |
|---|---|
| `from` is empty | empty, under both `open` |
| `to` is empty, `open: empty` | empty |
| `to` is empty, `open: coverage` | the days from `from` to the coverage's day |
| `to` is empty, `open: coverage`, and no source has attested an instant yet | empty |

An empty duration fails every filter, as an empty number does: `retard>7` and `retard<=7` are both
false. `count: <duration>` leaves it out; `sum`, `avg`, `min` and `max` skip it.

The captures above show an empty `from` (C-01) and open lines under `open: coverage`. The other
rows are rules.

## Refusals

A duration the hub cannot honour is refused at apply. Nothing is created.

### `open: coverage` on a live metric

`84-refused-open-coverage-live.yaml` declares `retard` with `open: coverage`, without
`materialize: true`:

```
$ lm metric apply -f docs/apps/demo/metrics/84-refused-open-coverage-live.yaml
Error: API error 400: spec.durations.retard.open needs materialize: true: its open lines are cut at the sources' coverage, known when a result is built
```

Set `materialize: true`, or measure only the closed lines with `open: empty`.

### A duration as a key

`85-refused-duration-in-by.yaml` groups the lines by `delai_promis`:

```
$ lm metric apply -f docs/apps/demo/metrics/85-refused-duration-in-by.yaml
Error: API error 400: spec.by[0]: delai_promis is a duration, a number of days per row; a key reads a column of the entity
```

A duration is read by measures and filters. The same refusal names `a periods entry` for a
`periods` entry's `on`, and `an over_time period` for an `over_time` entry's date column. It names
`a key` for `within` and a time grain too.

### Other refusals

Each names its path, as other metric refusals do:

- `durations` that is not a mapping of name to entry, or declares none, or more than 16;
- an entry with a key other than `from`, `to` and `open`, or without one of them;
- `open` other than `coverage` or `empty`;
- `from` or `to` that is not a column of the entity, or not a date or a timestamp;
- `from` and `to` naming the same column;
- a name that is a column of the entity, its formulas and joined columns included, or already a measure, a key or
  another output name.

## Reference

| | |
|---|---|
| **Declares** | `spec.durations`: 1 to 16 entries, each `{ from, to, open }` |
| **Required** | `from`, `to` and `open`; no other key |
| **`from`, `to`** | two different date or timestamp columns of the entity; a timestamp is read as its day in the entity's `zone` (UTC without one) |
| **`open`** | `coverage`: an empty `to` is the coverage's day. `empty`: an empty `to` gives an empty duration |
| **Value** | `to` minus `from`, in whole calendar days, negative when `to` comes first; declare `unit: days` on a sum or an average of it |
| **Read by** | the metric's `where`, a measure's `where`, `count`, `sum`, `avg`, `min` and `max` |
| **Never** | a column of the result; a key of `by` or `within`, a time grain, a `periods` entry's `on`, an `over_time` entry's date |
| **Needs** | `materialize: true` with `open: coverage` |
| **Names** | lower-case letters, digits and `_`, from a letter, at most 63 characters; differs from the entity's columns and the metric's other names |
| **Words** | `<name> = days from <from> to <to> (<zone>), an open line counted to the sources' coverage`, or `…, an open line left empty` |
| **Commands** | those of any [metric](metrics.md#reference) |
| **Edition** | Open |

## See also

- [kind: Metric — count](metrics.md) — measures, `where`, and [Heavy metrics](metrics.md#heavy-metrics).
- [kind: Metric — a measure over time](metrics-over-time.md#the-coverage) — the coverage.
- [kind: Metric — a period that follows the calendar](metrics-periods.md) — windows cut at the same
  coverage.
- [kind: Process — react](processes-metrics.md#watch-a-metric) — a process on a metric.
- [Entities](../entities.md) — the `zone:` a date is read in.
- [A delay in days on an entity](../entities-delays.md#a-delay-in-days-durations) — the same days as a column of
  the row, which the chat reads.
