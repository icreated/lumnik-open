# kind: Metric — a period that follows the calendar

> `periods` reads measures of a metric over two windows that follow the calendar: the quarter to date
> against the same days of the quarter before, or the last complete month against the one before. Both
> windows sit on each group's own row, cut at what the sources attest. A Process that reads them says
> what a new period does to it: `roll`.

Not to be confused with [Periods — close](periods.md): a close writes down, once, where each subject
stood on the day you closed it. `periods` here is a moving window of a metric, computed again as the
calendar moves.

## What it gives

On 10 August, the Roulements family has invoiced 1 970 EUR since 1 July. Over the same 40 days of the
quarter before, 1 April to 10 May, it had invoiced 2 100 EUR: 6.2 % behind. The next day, both windows
take one more day. 11 May held an invoice of 600 EUR: the family is now 27 % behind, without a new
invoice.

A Process can be told when a family falls 10 % behind. When the quarter turns, it starts again: a
family still behind in October is news for October.

## The manifest

```yaml
--8<-- "docs/apps/demo/metrics/80-family-quarter.yaml"
```

- `materialize: true` is required. Both windows are cut when a result is computed, at what the
  sources attest then. See [Heavy metrics](metrics.md#heavy-metrics).
- `by: [famille]` gives one row per product family. `periods` adds columns to that row, never a row.
- `ca` and `marge` are the metric's measures, over every invoice line whatever its date.
- `trimestre` is an entry: a name you choose. It names the columns it adds.
- `on: date_piece` is the date the windows are cut on: a date or timestamp column of the entity, read
  in the entity's `zone` (here `Europe/Paris`).
- `period` is `week`, `month`, `quarter` or `year`. A week starts on Monday.
- `compare: to_date` reads the period so far against the same days of the period before.
  `complete` reads whole periods: see [Complete periods, and `span`](#complete-periods-and-span).
- `measures` are the measures the entry reads over both windows: `sum` or `count` measures of the
  metric, a filtered one included.
- `formulas` compute on the entry's own columns: `ca_current`, `ca_previous`, `marge_current`,
  `marge_previous`, and the formulas declared before. Each has a `unit`.

### Set it up yourself

The ERP exports its invoice lines every evening into one file. A run reads the file again whenever it
has changed. The connector types the amounts and the date:

```yaml
--8<-- "docs/apps/demo/sources/97-invoice-lines.yaml"
```

A file attests the time it was written ([The coverage](metrics-over-time.md#the-coverage)), never
later than the run's start: a file dated in the future attests the run's start. Copy the first export,
the one of 1 July, and give it the time the ERP wrote it, 18:00 UTC:

```bash
docker compose -f docker-compose.selfhost.yml cp docs/apps/demo/data/acme-invoice-lines-jul01.csv \
  hub:/tmp/drop/1/acme-desk/acme-invoice-lines.csv
docker compose -f docker-compose.selfhost.yml exec -u root hub \
  touch -d '2026-07-01 18:00 UTC' /tmp/drop/1/acme-desk/acme-invoice-lines.csv
```

Each export on this page is dated this way, to replay the ERP's calendar. So in the captures,
`STARTED` and `computed` show when the runs actually ran, and `COVERAGE` and `data as of` show the
export they read.

`-u root` is needed: a file you copied into the container does not belong to the hub's user.

Then apply the connector, run it, and apply the entity and the metric:

```
$ lm apply -f docs/apps/demo/sources/97-invoice-lines.yaml
Applied connector "acme-desk-invoice-lines" — 1 endpoint
$ lm connector run acme-desk-invoice-lines
run scheduled: c8f98d7e-69d9-4e46-8394-0f4b27e362db
$ lm run get c8f98d7e
ID        CONNECTOR                ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
c8f98d7e  acme-desk-invoice-lines  default   Completed  8   8    0        0             2026-12-28 15:39  2026-12-28 15:39  2026-07-01 20:00
$ lm entity apply -f docs/apps/demo/entities/91-invoice-line.yaml
Applied entity "DeskInvoiceLine" → connector."v_deskinvoiceline"
$ lm metric apply -f docs/apps/demo/metrics/80-family-quarter.yaml
Applied metric "family_quarter" (definition version 1)
$ lm metric list
NAME            TITLE                         ENTITY           SCOPE  STATUS  MATERIALIZED  REASON
family_quarter  Trimestre à date par famille  DeskInvoiceLine  desk   valid   yes
```

`COVERAGE` is the instant the run attests, in your time: 18:00 UTC is 20:00 in Paris
([Three dates](metrics.md#three-dates-data-as-of-computed-coverage)).

### The quarter's first day

A moment later, once it is computed:

```
$ lm metric get family_quarter
Trimestre à date par famille

FAMILLE      CA    MARGE  TRIMESTRE_CA_CURRENT  TRIMESTRE_CA_PREVIOUS  TRIMESTRE_MARGE_CURRENT  TRIMESTRE_MARGE_PREVIOUS  TRIMESTRE_CROISSANCE_CA  TRIMESTRE_MARGE_PERDUE  TRIMESTRE_CURRENT_START  TRIMESTRE_CURRENT_END  TRIMESTRE_PREVIOUS_START  TRIMESTRE_PREVIOUS_END  TRIMESTRE_DAYS  TRIMESTRE_COVERAGE_AS_OF  _DISPUTED
Filtration   1500  650                                                                                                                                                     2026-07-01               2026-07-01             2026-04-01                2026-04-01              0               2026-07-01T18:00:00Z      0
Hydraulique  5700  1950                                                                                                                                                    2026-07-01               2026-07-01             2026-04-01                2026-04-01              0               2026-07-01T18:00:00Z      0
Roulements   2700  770                                                                                                                                                     2026-07-01               2026-07-01             2026-04-01                2026-04-01              0               2026-07-01T18:00:00Z      0

  ca: EUR
  marge: EUR
  trimestre_ca_current: EUR
  trimestre_ca_previous: EUR
  trimestre_marge_current: EUR
  trimestre_marge_previous: EUR
  trimestre_croissance_ca: %
  trimestre_marge_perdue: EUR
  trimestre_days: days
  ca = sum(greatest(montant_ht, 0)), by famille
  marge = sum(montant_ht - cout_ht), by famille
  trimestre = over date_piece, the quarter to date against the previous quarter to the same day (Europe/Paris)
  trimestre: current [2026-07-01, 2026-07-01), previous [2026-04-01, 2026-04-01), 0 complete days
  data as of: 2026-07-01T18:00:00Z (held by acme-desk-invoice-lines/default)
  computed 2026-12-28T14:39:53.039632Z
  coverage 2026-07-01T18:00:00Z
```

1 July is not over: the third quarter has no complete day yet. The windows are written, and empty:
`trimestre_days` is 0, and no measure or formula is compared. An empty value is not a 0.

## Reading it

The ERP exports again on 10 August, at 18:00 UTC, with the invoices of July and early August:

```bash
docker compose -f docker-compose.selfhost.yml cp docs/apps/demo/data/acme-invoice-lines.csv \
  hub:/tmp/drop/1/acme-desk/acme-invoice-lines.csv
docker compose -f docker-compose.selfhost.yml exec -u root hub \
  touch -d '2026-08-10 18:00 UTC' /tmp/drop/1/acme-desk/acme-invoice-lines.csv
```

```
$ lm connector run acme-desk-invoice-lines
run scheduled: 5810541d-dad4-47e0-a975-e0cacc5a441b
$ lm run get 5810541d
ID        CONNECTOR                ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
5810541d  acme-desk-invoice-lines  default   Completed  16  16   0        0             2026-12-28 15:39  2026-12-28 15:39  2026-08-10 20:00
$ lm metric get family_quarter
Trimestre à date par famille

FAMILLE      CA     MARGE  TRIMESTRE_CA_CURRENT  TRIMESTRE_CA_PREVIOUS  TRIMESTRE_MARGE_CURRENT  TRIMESTRE_MARGE_PREVIOUS  TRIMESTRE_CROISSANCE_CA  TRIMESTRE_MARGE_PERDUE  TRIMESTRE_CURRENT_START  TRIMESTRE_CURRENT_END  TRIMESTRE_PREVIOUS_START  TRIMESTRE_PREVIOUS_END  TRIMESTRE_DAYS  TRIMESTRE_COVERAGE_AS_OF  _DISPUTED
Filtration   2750   1040   1250                  1500                   390                      650                       -16.7                    260                     2026-07-01               2026-08-10             2026-04-01                2026-05-11              40              2026-08-10T18:00:00Z      0
Hydraulique  10450  3550   4750                  3200                   1600                     1100                      48.4                     -500                    2026-07-01               2026-08-10             2026-04-01                2026-05-11              40              2026-08-10T18:00:00Z      0
Roulements   4670   1320   1970                  2100                   550                      590                       -6.2                     40                      2026-07-01               2026-08-10             2026-04-01                2026-05-11              40              2026-08-10T18:00:00Z      0

  ca: EUR
  marge: EUR
  trimestre_ca_current: EUR
  trimestre_ca_previous: EUR
  trimestre_marge_current: EUR
  trimestre_marge_previous: EUR
  trimestre_croissance_ca: %
  trimestre_marge_perdue: EUR
  trimestre_days: days
  ca = sum(greatest(montant_ht, 0)), by famille
  marge = sum(montant_ht - cout_ht), by famille
  trimestre = over date_piece, the quarter to date against the previous quarter to the same day (Europe/Paris)
  trimestre: current [2026-07-01, 2026-08-10), previous [2026-04-01, 2026-05-11), 40 complete days
  data as of: 2026-08-10T18:00:00Z (held by acme-desk-invoice-lines/default)
  computed 2026-12-28T14:39:58.034076Z
  coverage 2026-08-10T18:00:00Z
```

### The cut

- **The coverage.** The run attests 18:00 UTC on 10 August: the `coverage` line. In Paris, the
  entity's zone, it is 20:00, still 10 August.
- **The cut.** The start of that day: 10 August, 00:00 in Paris. The day in progress never counts.
- **The days.** From the quarter's start to the cut: 31 days of July, 9 of August. 40 complete days,
  `trimestre_days`.
- **The current window.** `[2026-07-01, 2026-08-10)`: 1 July to 9 August.
- **The previous window.** The same 40 days of the quarter before: `[2026-04-01, 2026-05-11)`, 1 April
  to 10 May.
- **The ends are exclusive.** `[start, end)` stops the day before `end`. 10 August is in neither
  window.
- **A shorter period before.** Both sides stop where the shorter one ends. On 31 March, this month has 30 complete days
  and February has 28: 28 days are compared on both sides.

The figures, family by family:

- **Roulements.** 1 970 EUR since 1 July, against 2 100 EUR over the same days of the second quarter:
  -6.2 %.
- **Filtration.** 1 250 EUR against 1 500: -16.7 %. Its credit note of 31 July (-120 EUR) is not in
  `ca`: `greatest(montant_ht, 0)` reads it as 0. It is in `marge`: 390 EUR against 650, so 260 EUR
  of margin lost, `trimestre_marge_perdue`.
- **Hydraulique.** 4 750 EUR against 3 200: +48.4 %. Its margin grew by 500 EUR: `marge_perdue` reads
  -500.
- `ca` and `marge` stay the whole history. Hydraulique's 10 450 EUR includes 15 June, in neither
  window.

### The columns of an entry

Each entry adds these columns, named after it, in this order:

| Column | Holds |
|---|---|
| `<entry>_<measure>_current` | the measure over the current window, in its unit |
| `<entry>_<measure>_previous` | the measure over the previous window, in its unit |
| `<entry>_<formula>` | each formula of the entry, in its declared unit |
| `<entry>_current_start`, `<entry>_current_end` | the current window, its end exclusive |
| `<entry>_previous_start`, `<entry>_previous_end` | the previous window, its end exclusive |
| `<entry>_days` | the complete days in the current window, in the unit `days` |
| `<entry>_coverage_as_of` | the coverage both windows were cut at |

The two sides come per measure, in the order of `measures`. The four bounds say what the values
were computed over. `_days` is there for a rule to read (`trimestre_days>=20`, below): the bounds
stay the authority.

In the chat (Pro), an answer that reads a column of an entry cites it on its `metric:` line: the
entry's rule, then the window the figure was cut at, then the unit in brackets. For example:
`current [2026-10-01, 2026-11-25), previous [2026-07-01, 2026-08-25), 55 complete days, coverage
2026-11-25T10:00:00Z`. The window is the one of the result the answer read, never a newer one.

Over HTTP, `GET /api/metrics/family_quarter` gives each entry in `definition.periods`: its rule, and
each column with its `unit`, its `role` (`current`, `previous`, `formula`, `bound`, `days`,
`coverage`) and its meaning.

## Complete periods, and `span`

`compare: complete` reads whole periods. `span` counts several of them:

```yaml
--8<-- "docs/apps/demo/metrics/81-family-months.yaml"
```

Applied on 10 August, at the same coverage:

```
$ lm metric apply -f docs/apps/demo/metrics/81-family-months.yaml
Applied metric "family_months" (definition version 1)
$ lm metric get family_months
Mois complets par famille

FAMILLE      CA     MOIS_CA_CURRENT  MOIS_CA_PREVIOUS  MOIS_CURRENT_START  MOIS_CURRENT_END  MOIS_PREVIOUS_START  MOIS_PREVIOUS_END  MOIS_DAYS  MOIS_COVERAGE_AS_OF   TROIS_MOIS_CA_CURRENT  TROIS_MOIS_CA_PREVIOUS  TROIS_MOIS_CURRENT_START  TROIS_MOIS_CURRENT_END  TROIS_MOIS_PREVIOUS_START  TROIS_MOIS_PREVIOUS_END  TROIS_MOIS_DAYS  TROIS_MOIS_COVERAGE_AS_OF  _DISPUTED
Filtration   2750   1250             0                 2026-07-01          2026-08-01        2026-06-01           2026-07-01         31         2026-08-10T18:00:00Z  1850                   900                     2026-05-01                2026-08-01              2026-02-01                 2026-05-01               92               2026-08-10T18:00:00Z       0
Hydraulique  10450  3800             2500              2026-07-01          2026-08-01        2026-06-01           2026-07-01         31         2026-08-10T18:00:00Z  7700                   1800                    2026-05-01                2026-08-01              2026-02-01                 2026-05-01               92               2026-08-10T18:00:00Z       0
Roulements   4670   1150             0                 2026-07-01          2026-08-01        2026-06-01           2026-07-01         31         2026-08-10T18:00:00Z  2550                   1300                    2026-05-01                2026-08-01              2026-02-01                 2026-05-01               92               2026-08-10T18:00:00Z       0

  ca: EUR
  mois_ca_current: EUR
  mois_ca_previous: EUR
  mois_days: days
  trois_mois_ca_current: EUR
  trois_mois_ca_previous: EUR
  trois_mois_days: days
  ca = sum(greatest(montant_ht, 0)), by famille
  mois = over date_piece, the last complete month against the complete month before (Europe/Paris)
  mois: current [2026-07-01, 2026-08-01), previous [2026-06-01, 2026-07-01), 31 complete days
  trois_mois = over date_piece, the last 3 complete months against the 3 complete months before (Europe/Paris)
  trois_mois: current [2026-05-01, 2026-08-01), previous [2026-02-01, 2026-05-01), 92 complete days
  data as of: 2026-08-10T18:00:00Z (held by acme-desk-invoice-lines/default)
  computed 2026-12-28T14:40:03.007500Z
  coverage 2026-08-10T18:00:00Z
```

- **`complete`.** The current window is the last period that ended before the cut: July. The
  previous one is the period before it: June. Each side has its own length, 31 days and 30.
- **A month with no invoice.** Filtration and Roulements invoiced nothing in June. The window is
  attested: they read 0.
- **`span: 3`.** The last 3 complete months, May to July, against the 3 before, February to April.
  92 complete days. « The last 12 months against the 12 before » is `period: month, span: 12`.
- **When it moves.** A `complete` entry moves only when a period completes. On 11 August,
  `family_months` is not computed again: its windows stay. From 1 September, `mois` reads August
  against July. That last one is a rule: this page has no export in September.
- **`to_date` against `complete`.** `to_date` compares a period in progress with the same days of
  the one before. `complete` compares finished periods. `span` goes with `complete` only, from 1 to
  104.

## Watch it with a Process

**Be told when a family's quarter falls 10 % behind.** A Process on the metric reads the entry's
columns like any other ([Watch a metric](processes-metrics.md#watch-a-metric)):

```yaml
--8<-- "docs/apps/demo/processes/70-quarter-decline.yaml"
```

- `trimestre_croissance_ca<-10`: more than 10 % behind the same days of the quarter before.
- `trimestre_days>=20`: below 20 complete days, the rule is false. A few invoices weigh too much
  on a quarter's first days.
- `roll: rearm`: what a new quarter does. See [`rearm` or `continue`](#rearm-or-continue).

A process on an entity's rows reads a window too, once the entity joins it: one row per family, with
the team that follows it. See [Join a period's window](../entities-metric-joins.md#join-a-periods-window).

Apply it on 10 August:

```
$ lm process apply -f docs/apps/demo/processes/70-quarter-decline.yaml
Applied process "quarter-decline" → metric family_quarter, emits decision.quarter-decline
$ lm process list
NAME             ON                     EMIT                      ENABLED  STATE
quarter-decline  metric family_quarter  decision.quarter-decline  true     observing
$ lm inbox
ID  WHEN  PROCESS  MESSAGE  ENTITY_KEY
```

Filtration is already 16.7 % behind. Nothing decides: what is true when a process is applied is its
starting point, not news.

### The next day

The ERP exports again on 11 August, at 18:00 UTC. No invoice was added:

```bash
docker compose -f docker-compose.selfhost.yml exec -u root hub \
  touch -d '2026-08-11 18:00 UTC' /tmp/drop/1/acme-desk/acme-invoice-lines.csv
```

```
$ lm connector run acme-desk-invoice-lines
run scheduled: b2de88e6-20db-41c9-b295-0b3791c57fe7
$ lm run get b2de88e6
ID        CONNECTOR                ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
b2de88e6  acme-desk-invoice-lines  default   Completed  16  16   0        0             2026-12-28 15:40  2026-12-28 15:40  2026-08-11 20:00
$ lm metric get family_quarter
Trimestre à date par famille

FAMILLE      CA     MARGE  TRIMESTRE_CA_CURRENT  TRIMESTRE_CA_PREVIOUS  TRIMESTRE_MARGE_CURRENT  TRIMESTRE_MARGE_PREVIOUS  TRIMESTRE_CROISSANCE_CA  TRIMESTRE_MARGE_PERDUE  TRIMESTRE_CURRENT_START  TRIMESTRE_CURRENT_END  TRIMESTRE_PREVIOUS_START  TRIMESTRE_PREVIOUS_END  TRIMESTRE_DAYS  TRIMESTRE_COVERAGE_AS_OF  _DISPUTED
Filtration   2750   1040   1250                  1500                   390                      650                       -16.7                    260                     2026-07-01               2026-08-11             2026-04-01                2026-05-12              41              2026-08-11T18:00:00Z      0
Hydraulique  10450  3550   4750                  3200                   1600                     1100                      48.4                     -500                    2026-07-01               2026-08-11             2026-04-01                2026-05-12              41              2026-08-11T18:00:00Z      0
Roulements   4670   1320   1970                  2700                   550                      770                       -27.0                    220                     2026-07-01               2026-08-11             2026-04-01                2026-05-12              41              2026-08-11T18:00:00Z      0

  ca: EUR
  marge: EUR
  trimestre_ca_current: EUR
  trimestre_ca_previous: EUR
  trimestre_marge_current: EUR
  trimestre_marge_previous: EUR
  trimestre_croissance_ca: %
  trimestre_marge_perdue: EUR
  trimestre_days: days
  ca = sum(greatest(montant_ht, 0)), by famille
  marge = sum(montant_ht - cout_ht), by famille
  trimestre = over date_piece, the quarter to date against the previous quarter to the same day (Europe/Paris)
  trimestre: current [2026-07-01, 2026-08-11), previous [2026-04-01, 2026-05-12), 41 complete days
  data as of: 2026-08-11T18:00:00Z (held by acme-desk-invoice-lines/default)
  computed 2026-12-28T14:40:08.023460Z
  coverage 2026-08-11T18:00:00Z
$ lm inbox
ID  WHEN      PROCESS          MESSAGE                                                     ENTITY_KEY
11  just now  quarter-decline  Roulements : trimestre à date -27 % — 1970 € contre 2700 €  {"famille":"Roulements"}
```

- The file's time changed: the run reads it again and attests 11 August.
- The cut moves a day. Both windows take one more day: 41 complete days.
- Roulements' previous window now holds its invoice of 11 May, 600 EUR: 2 700 EUR, and -27.0 %. No
  invoice was added: the calendar moved.
- Roulements enters the rule: one decision. Filtration stays inside: nothing new.

### A new quarter

The ERP exports on 25 October, at 18:00 UTC, with the invoices since August:

```bash
docker compose -f docker-compose.selfhost.yml cp docs/apps/demo/data/acme-invoice-lines-oct25.csv \
  hub:/tmp/drop/1/acme-desk/acme-invoice-lines.csv
docker compose -f docker-compose.selfhost.yml exec -u root hub \
  touch -d '2026-10-25 18:00 UTC' /tmp/drop/1/acme-desk/acme-invoice-lines.csv
```

```
$ lm connector run acme-desk-invoice-lines
run scheduled: 8adb9bbc-ff66-4d1d-960a-886a29221d2a
$ lm run get 8adb9bbc
ID        CONNECTOR                ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
8adb9bbc  acme-desk-invoice-lines  default   Completed  24  24   0        0             2026-12-28 15:40  2026-12-28 15:40  2026-10-25 19:00
$ lm inbox
ID  WHEN      PROCESS          MESSAGE                                                      ENTITY_KEY
17  just now  quarter-decline  Roulements : trimestre à date -39.1 % — 700 € contre 1150 €  {"famille":"Roulements"}
16  just now  quarter-decline  Filtration : trimestre à date -13.8 % — 690 € contre 800 €   {"famille":"Filtration"}
11  just now  quarter-decline  Roulements : trimestre à date -27 % — 1970 € contre 2700 €   {"famille":"Roulements"}
```

The current window now starts on 1 October: a new quarter. With `roll: rearm`, every family starts
again outside the rule, without a decision. This result is the quarter's first:

- **Roulements** is 39.1 % behind the same 24 days of the third quarter. It decides again, for this
  quarter. Decision 11, taken in August, stays open: a roll closes and acks nothing. The inbox is
  human work.
- **Filtration** has been behind since the process was applied, and never decided: that was its
  starting point. In the new quarter it is news: it decides.
- **Hydraulique** is 47.6 % ahead. Nothing.

The detail says when the period started:

```
$ lm inbox get 17
DECISION   17 · quarter-decline · 2026-12-28 15:40 · open
MESSAGE    Roulements : trimestre à date -39.1 % — 700 € contre 1150 €
METRIC     Trimestre à date par famille · result 6 · as of 2026-10-25 19:00 (held by acme-desk-invoice-lines/default)
SUBJECT    famille Roulements
WHY        trimestre_croissance_ca < -10: -39.1 %  (formula(round(((trimestre_ca_current - trimestre_ca_previous) / trimestre_ca_previous) * 100, 1)); trimestre_ca_current = ca over the current window; trimestre_ca_previous = ca over the previous window; ca = sum(greatest(montant_ht, 0)); over: by famille; over date_piece, the quarter to date against the previous quarter to the same day (Europe/Paris); current [2026-10-01, 2026-10-25), previous [2026-07-01, 2026-07-25), 24 complete days, coverage 2026-10-25T18:00:00Z)
           trimestre_days >= 20: 24 days  (over date_piece, the quarter to date against the previous quarter to the same day (Europe/Paris): the complete days in the current window; current [2026-10-01, 2026-10-25), previous [2026-07-01, 2026-07-25), 24 complete days, coverage 2026-10-25T18:00:00Z)
CITED      trimestre_ca_current: 700 EUR  (sum(greatest(montant_ht, 0)), by famille; over date_piece, the quarter to date (Europe/Paris): ca over the current window; current [2026-10-01, 2026-10-25), previous [2026-07-01, 2026-07-25), 24 complete days, coverage 2026-10-25T18:00:00Z)
           trimestre_ca_previous: 1150 EUR  (sum(greatest(montant_ht, 0)), by famille; over date_piece, the previous quarter to the same day (Europe/Paris): ca over the previous window; current [2026-10-01, 2026-10-25), previous [2026-07-01, 2026-07-25), 24 complete days, coverage 2026-10-25T18:00:00Z)
SINCE      a new period: trimestre from 2026-10-01
ENDS WHEN  trimestre_croissance_ca >= -10 or trimestre_days < 20
DISPUTED   0
```

- `WHY` and `CITED`: each value with its definition, then its windows, its complete days and the
  coverage they were cut at. Decision 11 cites `[2026-07-01, 2026-08-11)`; this one
  `[2026-10-01, 2026-10-25)`. The two quarters never merge.
- `SINCE`: the decision was taken at the new period's first result. Decision 16 reads the same.

In the app, a decision's sheet says when its period started:
`nouvelle période : trimestre depuis le 2026-10-01`.

The Métriques tab lists a metric that classes its groups: one with an `across` cut or an `over_time`
class. `family_quarter` classes nothing, so the tab does not list it. A metric that classes and also
declares `periods` shows its windows beside its classes, as
`trimestre : en cours [2026-10-01, 2026-10-25), précédente [2026-07-01, 2026-07-25), 24 jours complets`.

### The quarter's first days

What if the ERP also exports on 5 October? lumnik never goes back in time: to see it, do this export **before** the one of
25 October, on a new hub.

```bash
docker compose -f docker-compose.selfhost.yml cp docs/apps/demo/data/acme-invoice-lines-oct05.csv \
  hub:/tmp/drop/1/acme-desk/acme-invoice-lines.csv
docker compose -f docker-compose.selfhost.yml exec -u root hub \
  touch -d '2026-10-05 18:00 UTC' /tmp/drop/1/acme-desk/acme-invoice-lines.csv
lm connector run acme-desk-invoice-lines
```

This capture comes from such a hub. Its decision ids and result numbers differ from the ones above.

```
$ lm metric get family_quarter
Trimestre à date par famille

FAMILLE      CA     MARGE  TRIMESTRE_CA_CURRENT  TRIMESTRE_CA_PREVIOUS  TRIMESTRE_MARGE_CURRENT  TRIMESTRE_MARGE_PREVIOUS  TRIMESTRE_CROISSANCE_CA  TRIMESTRE_MARGE_PERDUE  TRIMESTRE_CURRENT_START  TRIMESTRE_CURRENT_END  TRIMESTRE_PREVIOUS_START  TRIMESTRE_PREVIOUS_END  TRIMESTRE_DAYS  TRIMESTRE_COVERAGE_AS_OF  _DISPUTED
Filtration   3250   1210   0                     0                      0                        0                                                  0                       2026-10-01               2026-10-05             2026-07-01                2026-07-05              4               2026-10-05T18:00:00Z      0
Hydraulique  12450  4240   400                   0                      140                      0                                                  -140                    2026-10-01               2026-10-05             2026-07-01                2026-07-05              4               2026-10-05T18:00:00Z      0
Roulements   5570   1580   0                     0                      0                        0                                                  0                       2026-10-01               2026-10-05             2026-07-01                2026-07-05              4               2026-10-05T18:00:00Z      0

  ca: EUR
  marge: EUR
  trimestre_ca_current: EUR
  trimestre_ca_previous: EUR
  trimestre_marge_current: EUR
  trimestre_marge_previous: EUR
  trimestre_croissance_ca: %
  trimestre_marge_perdue: EUR
  trimestre_days: days
  ca = sum(greatest(montant_ht, 0)), by famille
  marge = sum(montant_ht - cout_ht), by famille
  trimestre = over date_piece, the quarter to date against the previous quarter to the same day (Europe/Paris)
  trimestre: current [2026-10-01, 2026-10-05), previous [2026-07-01, 2026-07-05), 4 complete days
  data as of: 2026-10-05T18:00:00Z (held by acme-desk-invoice-lines/default)
  computed 2026-12-28T14:43:37.013433Z
  coverage 2026-10-05T18:00:00Z
$ lm inbox
ID  WHEN      PROCESS          MESSAGE                                                     ENTITY_KEY
12  just now  quarter-decline  Roulements : trimestre à date -27 % — 1970 € contre 2700 €  {"famille":"Roulements"}
```

- The quarter rolls here, on 5 October: every family starts again outside.
- 4 complete days: `trimestre_days>=20` is false, nothing decides.
- No family invoiced from 1 to 4 July: every previous side reads 0, and `croissance_ca` is empty.
  A figure divided by 0 has no value.

On 25 October, Roulements and Filtration decide as above. Their `SINCE` reads
`not met at result 4`, the result of 5 October: the rule was false there.

### `rearm` or `continue`

`roll` is required on a Process that reads a column of a `periods` entry: in `when`, in the message
or in `emit.fields`. On an entity's rows, a column joined from an entry counts, and so does a formula
over one. It has no default: each choice is a business intention.

| `roll` | At the first result of a new period |
|---|---|
| `rearm` | every group starts again outside, without a decision. The first result of the period where the rule holds decides, once |
| `continue` | the state crosses the period. A group inside at the end of the third quarter, and still inside at the first result of the fourth, decides nothing |

- `rearm` suits periodic steering: growth, margin, a bonus, a target.
- `continue` suits a state the calendar does not change: an excess exposure, a critical stock.
- With this page's rule, a result on a quarter's first 19 days finds every family outside
  (`trimestre_days>=20` is false): under `continue` too, a family still behind then decides again
  once the quarter counts 20 days.
- A Process that reads two entries (a month and a quarter) rolls when either one starts a new
  period. With `rearm`, it starts again each time.
- Changing `roll`, as changing the message, keeps what the process has seen.
- Changing an entry's `period`, `compare` or `span` changes its definition. The process starts again
  silently, never as a new period, whether its condition reads the entry or only its message.

### When the period moves back

A period's start only moves forward with the calendar. It can move back when the coverage is
computed again from other connectors ([When the connectors change](metrics-over-time.md#when-the-connectors-change)):
a connector added that has only attested up to September brings the current window back from the
fourth quarter to the third. That is no new period. The process starts again silently, as after a
change of definition: nothing decides on that result. This is a rule: no capture on this page moves
a period back.

## What a decision cites

`-o json` shows each periodic value with its `window`. Here the first value without its `parts`,
then `entered_since`:

```
$ lm inbox get 17 -o json | jq '.evidence.values[0] | del(.parts)'
{
  "unit": "%",
  "value": -39.1,
  "column": "trimestre_croissance_ca",
  "window": {
    "days": 24,
    "entry": "trimestre",
    "current_end": "2026-10-25",
    "previous_end": "2026-07-25",
    "current_start": "2026-10-01",
    "coverage_as_of": "2026-10-25T18:00:00Z",
    "previous_start": "2026-07-01"
  },
  "definition": "formula(round(((trimestre_ca_current - trimestre_ca_previous) / trimestre_ca_previous) * 100, 1)); trimestre_ca_current = ca over the current window; trimestre_ca_previous = ca over the previous window; ca = sum(greatest(montant_ht, 0)); over: by famille; over date_piece, the quarter to date against the previous quarter to the same day (Europe/Paris); current [2026-10-01, 2026-10-25), previous [2026-07-01, 2026-07-25), 24 complete days, coverage 2026-10-25T18:00:00Z"
}
$ lm inbox get 17 -o json | jq '.evidence.entered_since'
{
  "period_started": [
    {
      "entry": "trimestre",
      "start": "2026-10-01"
    }
  ]
}
```

| Field | Says |
|---|---|
| `window` | the entry, its four bounds (ends exclusive), its complete days and the coverage, as the result held them |
| `definition` | the rule first, the same in every result; then the window this value was read over |
| `parts` | a formula's definition as a list of [its parts](processes-metrics.md#what-a-decision-cites) (left out by `del(.parts)` above). Its last part is the entry's rule, followed by the window |
| `entered_since.period_started` | under `rearm`, when no result of the new period found the group outside: an ordered list of the entries that rolled, each with its new first day. Every entry that rolled is cited, even one the Process no longer reads. Otherwise, and always under `continue`: `last_outside_generation`, the number of the last result where the group was outside the rule |

The rule never holds a date: a new period is not a change of definition. The `reading` beside the
evidence carries the same `window` on each condition and each cited value. The rest of the evidence
reads as for any [process on a metric](processes-metrics.md#what-a-decision-cites).

## Empty values

| When | The entry's columns read |
|---|---|
| No coverage yet: a source has no run that attested an instant | every column empty, the bounds included |
| The period's first day: 0 complete days | the bounds, `_days` 0; every measure and formula empty |
| An attested window, no row for the group | `sum` and `count`: 0 |
| A `sum` over rows whose values are all empty | empty |
| A formula divided by 0 | empty |

The captures above show the first day (1 July), a window with no row (June, and 1 to 4 July) and a
division by 0 (5 October).

A condition on an empty value is neither true nor false. When another condition is false, the rule
is false and the group is outside: on 5 October, `croissance_ca` is empty and `trimestre_days>=20`
is false. Otherwise the group keeps what it was.

## When a new result is computed

- **A run that changes a row** of a source, as for any [heavy metric](metrics.md#heavy-metrics).
- **`to_date`: a new complete day.** A coverage that crosses a day computes the result again, as on
  11 August.
- **`complete`: a new complete period.** A coverage that completes a period computes it again.
- **A late correction.** An invoice of July corrected in September republishes the result, even
  when the bounds do not move.

The captures show the first two, on 10 and 11 August. The last two are rules.

The coverage is the one `over_time` reads: the oldest instant the sources' writers attest. See
[The coverage](metrics-over-time.md#the-coverage).

## Refusals

A `periods` entry, or a `roll`, the hub cannot honour is refused at apply. Nothing is created.

### A Process with no `roll`

`71-refused-no-roll.yaml` is the process above without `roll:`:

```
$ lm process apply -f docs/apps/demo/processes/71-refused-no-roll.yaml
Error: API error 400: spec.roll is required: the Process reads trimestre_croissance_ca, a column of the periods entry trimestre; declare roll: rearm (a new period starts every subject outside) or roll: continue (the state crosses the period)
```

### `roll` on a Process that reads no period

`72-refused-roll-without-period.yaml` watches `ca>10000`, the whole history:

```
$ lm process apply -f docs/apps/demo/processes/72-refused-roll-without-period.yaml
Error: API error 400: spec.roll: the Process reads no column of a periods entry; roll would do nothing
```

### A growth written as a quotient

`82-refused-quotient.yaml` writes the growth `round((ca_current / ca_previous - 1) * 100, 1)`:

```
$ lm metric apply -f docs/apps/demo/metrics/82-refused-quotient.yaml
Error: API error 400: spec.periods.trimestre.formulas.croissance_ca.formula: '-' needs operands of a known unit: a quotient has none; put the difference first, then divide: (a - b) / b
```

`ca_current / ca_previous` has no unit; `- 1` would take a plain number from it. Write the
difference first: `round((ca_current - ca_previous) / ca_previous * 100, 1)`. EUR over EUR, times
100, gives the `%` declared.

### Other refusals

Each names its path, as other metric refusals do:

- an entry name colliding with a measure, a key or another column of the metric;
- a measure of the entry that is not a `sum` or a `count`;
- a `period` or a `compare` the hub does not have;
- `span` with `to_date`, or outside 1 to 104;
- an `on` column that is not a date or a timestamp;
- a formula operand outside the entry, or a formula read before it is declared;
- a formula without `unit`, or whose units do not hold;
- `materialize` not `true`, or a time grain in `by`.

## Reference

| | |
|---|---|
| **Declares** | `spec.periods`: 1 to 4 entries, each `{ on, period, compare, measures, span, formulas }` |
| **Required** | `on`, `period`, `compare` and `measures` |
| **`on`** | a date or timestamp column of the entity, read in the entity's `zone` (UTC without one) |
| **`period`** | `week` (from Monday), `month`, `quarter` or `year` |
| **`compare`** | `to_date`: the period so far against the same days of the one before. `complete`: the last complete period against the one before |
| **`span`** | `complete` only: the last `N` complete periods against the `N` before, 1 to 104 (default 1) |
| **`measures`** | `sum` or `count` measures of the metric, a filtered one included |
| **`formulas`** | at most 16 per entry, each `{ formula, unit }`; operands `<measure>_current`, `<measure>_previous` and the formulas declared before |
| **Needs** | `materialize: true`, and no time grain in `by` |
| **Adds** | per measure `_current` and `_previous`, each formula, `_current_start`, `_current_end`, `_previous_start`, `_previous_end`, `_days`, `_coverage_as_of` |
| **Names** | an entry: lower-case letters, digits and `_`, from a letter, at most 63 characters; each column it adds differs from the metric's other columns and fits in 63 bytes |
| **`_disputed`** | also counts a group's rows whose `on` date the sources dispute: such a row may belong to the other window, or to none |
| **`roll`** (Process) | `rearm` or `continue`; required when the Process reads a column of an entry, on the metric or [joined to an entity](../entities-metric-joins.md#join-a-periods-window), refused otherwise |
| **Joined** | an entity's `joins:` may map an entry's columns: [Join a period's window](../entities-metric-joins.md#join-a-periods-window) |
| **Commands** | those of any [metric](metrics.md#reference) and [process](processes.md) |
| **Edition** | Open |

## See also

- [kind: Metric — count](metrics.md) — measures, `by`, and [Heavy metrics](metrics.md#heavy-metrics).
- [kind: Metric — a measure over time](metrics-over-time.md) — a series of periods, and the coverage.
- [kind: Process — react](processes-metrics.md#watch-a-metric) — a process on a metric.
- [Entities — join a metric](../entities-metric-joins.md#join-a-periods-window) — a period's window on
  each row of an entity, and a process on those rows.
- [Periods — close](periods.md) — where each subject stood on the day a period was closed.
- [Entities](../entities.md) — the `zone:` a period is read in.
