# Processes — a table of bands

> Decide once for the level reached, not once per level: a bonus tier, a stock alert that rises, a customer's exposure.

Start with [Processes](processes.md): this page puts bands in place of one condition. Every screen reads the
[demo desk](demo-desk.md#landing-the-sources).

**After each run, wait for its decisions** before you read the inbox: `lm run get ID --wait-evaluated`
([why](processes.md#wait-for-a-runs-decisions)). The screens leave it out.

## A bonus with levels { #a-table-of-bands }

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
| `spec.bands[].when` | yes (≥ 1) | the band's lines, ANDed, in the [same grammar](views.md#filter-grammar) as `spec.when`, [`{column}`](processes.md#compare-two-columns-of-the-same-row) included |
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
  as for [one condition](processes.md#decided-on-entry).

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
```

Once the run reads `Completed` in `lm run list`:

```console
$ lm entity apply -f docs/apps/demo/entities/96-salesperson.yaml
Applied entity "DeskSalesperson" → connector."v_desksalesperson"
$ lm process apply -f docs/apps/demo/processes/35-bonus-bands.yaml
Applied process "bonus-commercial" → table connector.v_desksalesperson, emits decision.bonus-commercial
warning: managed index on connector.t_acme_desk_salespeople is pending; Entity Process reads may be slower until it is ready
$ lm inbox --process bonus-commercial
ID  WHEN  PROCESS  MESSAGE  ENTITY_KEY
```

The apply is the starting point: nothing decides. The index warning clears by itself once the index
is ready ([Watch an Entity](processes.md#watch-an-entity)). The next evening, V-01 reaches `palier-2` and V-03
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

The payload carries the same, under `band`: [What a decision cites](processes-metrics.md#what-a-decision-cites). The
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

Over [the products' ordered value](processes-metrics.md#watch-a-metric), with `descent: decide`:

```yaml
--8<-- "docs/apps/demo/processes/52-product-value-bands.yaml"
```

Applied on the orders of [day 2](processes.md#decided-on-entry), every product starts where it is, silently.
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
and the app show it, and the model can explain it: [A descent's explanation](processes-metrics.md#a-descents-explanation).
A rise is explained as an entry.

Rename a band or the default, reorder the bands, or change a band's lines, and the watch starts
again from the next result, silently: no decision for the change. A change to a message, `fields`
or `descent` keeps what was seen.

## See also

- [Periods](periods.md#close-by-a-table-of-bands) — close a period with the bands of one table
- [Watch a metric](processes-metrics.md) — what a decision on a metric cites, and its detail
