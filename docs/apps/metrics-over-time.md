# kind: Metric — a measure over time

> `over_time` follows one measure of a metric period by period, for each group, and publishes the
> mean and the spread of that series. A period with no row counts 0 only once the sources attest it.

## What it gives

A product ordered twice in August and never since has a total of 1 890 EUR. The total says nothing
of its rhythm. `over_time` cuts the same orders into weeks and keeps every week, the empty ones
included: 1 250, 640, then 16 weeks at 0. The mean is 105 EUR a week. The spread is 313.90 EUR, three
times the mean: this product is ordered in bursts.

An empty week is a 0 only when the hub knows the week is over and its sources were read. Until then,
it is not in the series.

## The manifest

```yaml
--8<-- "docs/apps/demo/metrics/70-orders-over-time.yaml"
```

- `materialize: true` is required. The series is cut when a result is computed, at what the sources
  attest then. See [Heavy metrics](metrics.md#heavy-metrics).
- `by: [code]` gives one row per product. Each product has its own series.
- `order_value` is the measure both entries follow. An entry follows a `sum` or a `count` measure of
  the metric: a value that adds up period by period.
- `weekly` cuts it in weeks of `ordered_on`, `daily` in days. `period` takes `day`, `week`, `month`
  or `year`, over a date or timestamp column of the entity.
- `horizon` is the number of complete periods the series spans, from 1 to 104.
- `weekly` and `daily` are names you choose. Each one names the columns it adds.

### Set it up yourself

Land the typed orders and apply the entity, as in
[kind: Metric — count](metrics.md#land-the-typed-orders). Start from the demo file's twelve orders.

A file attests the time it was written (see [The coverage](#the-coverage)). `docker compose cp`
keeps the date the file has on your disk. Give it the time of its export instead, here 23:00 UTC on
1 December:

```bash
docker compose -f docker-compose.selfhost.yml exec hub \
  touch -d '2026-12-01 23:00 UTC' /tmp/drop/1/acme-desk/acme-orders.csv
```

Then run the connector and apply the metric:

```
$ lm apply -f docs/apps/demo/sources/31-orders-typed.yaml
Applied connector "acme-desk-orders-typed" — 1 endpoint
$ lm connector run acme-desk-orders-typed
run scheduled: fcb577b1-73c3-4573-9ca2-54f3c053f172
$ lm run get fcb577b1
ID        CONNECTOR               ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED
fcb577b1  acme-desk-orders-typed  default   Completed  12  12   0        0             2026-12-02 06:14  2026-12-02 06:14
$ lm entity apply -f docs/apps/demo/entities/56-order.yaml
Applied entity "DeskOrder" → connector."v_deskorder"
$ lm metric apply -f docs/apps/demo/metrics/70-orders-over-time.yaml
Applied metric "demand_over_time" (definition version 1)
$ lm metric list
NAME              TITLE                              ENTITY     SCOPE  STATUS  MATERIALIZED  REASON
demand_over_time  Demande par produit dans le temps  DeskOrder  desk   valid   yes
```

## Reading it

```
$ lm metric get demand_over_time
Demande par produit dans le temps

CODE    ORDER_VALUE  WEEKLY_MEAN             WEEKLY_STDDEV        WEEKLY_PERIOD_START  WEEKLY_PERIOD_END  WEEKLY_PERIOD_COUNT  WEEKLY_COVERAGE_AS_OF          DAILY_MEAN  DAILY_STDDEV  DAILY_PERIOD_START  DAILY_PERIOD_END  DAILY_PERIOD_COUNT  DAILY_COVERAGE_AS_OF           _DISPUTED
P-1000  1890         105.0000000000000000    313.904621041346     2026-07-27           2026-11-23         18                   2026-12-01T23:00:00.000+00:00  0           0             2026-08-19          2026-11-30        104                 2026-12-01T23:00:00.000+00:00  0
P-1001  380.5        22.3823529411764706     89.5294117647058824  2026-08-03           2026-11-23         17                   2026-12-01T23:00:00.000+00:00  0           0             2026-08-19          2026-11-30        104                 2026-12-01T23:00:00.000+00:00  0
P-1002  2200         129.4117647058823529    517.647058823529     2026-08-03           2026-11-23         17                   2026-12-01T23:00:00.000+00:00  0           0             2026-08-19          2026-11-30        104                 2026-12-01T23:00:00.000+00:00  0
P-1003  90           5.2941176470588235      21.1764705882352941  2026-08-03           2026-11-23         17                   2026-12-01T23:00:00.000+00:00  0           0             2026-08-19          2026-11-30        104                 2026-12-01T23:00:00.000+00:00  0
P-1004  77           4.8125000000000000      18.6387323536231938  2026-08-10           2026-11-23         16                   2026-12-01T23:00:00.000+00:00  0           0             2026-08-19          2026-11-30        104                 2026-12-01T23:00:00.000+00:00  0
P-1005  15.75        0.92647058823529411765  3.7058823529411765   2026-08-03           2026-11-23         17                   2026-12-01T23:00:00.000+00:00  0           0             2026-08-19          2026-11-30        104                 2026-12-01T23:00:00.000+00:00  0
P-1006  3000         187.5000000000000000    726.184377413891     2026-08-10           2026-11-23         16                   2026-12-01T23:00:00.000+00:00  0           0             2026-08-19          2026-11-30        104                 2026-12-01T23:00:00.000+00:00  0
P-1008  4100         241.1764705882352941    964.705882352941     2026-08-03           2026-11-23         17                   2026-12-01T23:00:00.000+00:00  0           0             2026-08-19          2026-11-30        104                 2026-12-01T23:00:00.000+00:00  0
P-1009  999.99       62.4993750000000000     242.059038523372     2026-08-10           2026-11-23         16                   2026-12-01T23:00:00.000+00:00  0           0             2026-08-19          2026-11-30        104                 2026-12-01T23:00:00.000+00:00  0
P-1010  120          7.5000000000000000      29.0473750965556266  2026-08-10           2026-11-23         16                   2026-12-01T23:00:00.000+00:00  0           0             2026-08-19          2026-11-30        104                 2026-12-01T23:00:00.000+00:00  0
P-1011  55           3.4375000000000000      13.3133802525879955  2026-08-10           2026-11-23         16                   2026-12-01T23:00:00.000+00:00  0           0             2026-08-19          2026-11-30        104                 2026-12-01T23:00:00.000+00:00  0

  order_value: EUR
  weekly_mean: EUR
  weekly_stddev: EUR
  daily_mean: EUR
  daily_stddev: EUR
  order_value = sum(amount), by code
  weekly = series of order_value by week of ordered_on (UTC): the 20 complete weeks before the sources' coverage, from the group's first week, a week with no row counting 0
  daily = series of order_value by day of ordered_on (UTC): the 104 complete days before the sources' coverage, from the group's first day, a day with no row counting 0
  data as of: 2026-12-02T05:14:24.466687Z (last completed run)
  computed 2026-12-02T05:14:28.064283Z
  coverage 2026-12-01T23:00:00Z
```

- The file was written at 23:00 UTC on Tuesday 1 December: the run attests that instant, the
  `coverage` line. 1 December is not complete: the last complete day is 30 November,
  `daily_period_end`. That week is not over either: the last complete week is the one of
  23 November, `weekly_period_end`.
- A series starts at the group's first period. P-1000's first order is on Sunday 2 August, in the
  week of 27 July: 18 weeks to 23 November. P-1004's first order is on 12 August: 16 weeks.
- A series never starts before its window. `daily` spans the 104 days before 1 December, from
  19 August. Every order is older: each product reads 0 on every day, a mean of 0 and a spread of 0.
  A product with a past and nothing in the window has no demand. It is not an unknown.
- A row with no date is in no period. A product with no dated row has no series: its statistics
  are empty and `_period_count` is 0, whatever its total.
- Periods are read in the entity's zone, `zone:` in the [entity](../entities.md). The demo entity
  has none: UTC. A week starts on Monday. A period is written as its first day.

Each entry adds six columns, named after it:

| Column | Holds |
|---|---|
| `<entry>_mean` | the mean per period over the series, in the measure's unit |
| `<entry>_stddev` | the population standard deviation per period over the series, in the measure's unit |
| `<entry>_period_start` | the first day of the group's first period in the series |
| `<entry>_period_end` | the first day of the last complete period the sources' coverage attests |
| `<entry>_period_count` | the periods in the group's series |
| `<entry>_coverage_as_of` | the end of the sources' coverage the series was cut at |

`_mean` and `_stddev` are the statistics. The four others prove what they were computed over.

## The coverage

A period goes into a series when the hub knows its rows have all arrived. It reads that from the
runs that write the entity's sources:

- **The sources.** Each table under the entity's `sources`. When a source is another entity, its own
  tables count. A `joins` table only adds columns to rows: it never holds a series back.
- **The writers.** Each connector that writes a source table, and each enabled endpoint of it. Every
  enabled endpoint counts, even one that writes another table: one stuck endpoint holds every series
  over that connector's tables.
- **What each run attests.** A run that ends `Completed` says up to when it saw its source:
    - a database, an API or a topic: the run's start, whatever it returned. A run started on Sunday
      at 23:59 and ended on Monday has not seen Monday;
    - a file: when the newest file it read to its end was written (its modification time), never
      after the run's start. A new file of a drop folder with only its header counts: no order is
      an answer too. A connector that reads one fixed file replaces its rows at each run. It refuses
      an empty file: that run fails and attests nothing.
- **What attests nothing.** A file already read: it only says the last delivery is still there. A
  run that finds no file. A `Partial`, `Failed` or `Cancelled` run. Each endpoint keeps what its
  earlier runs attested.
- **The oldest one.** Each endpoint keeps the newest instant its runs attested. The coverage is the
  oldest of those. One stuck feed holds it.

A source with no such run has no coverage: every `over_time` column is empty.

A file copied with its old date (`cp -p`, `rsync -t`, `docker compose cp`) attests that old date:
the series waits for a newer file.

`coverage` is the coverage the result was cut at. It also sits on every row, `<entry>_coverage_as_of`.
`data as of` is the last completed run, whatever it read.

### A run with nothing new

The file has not changed since the last run: the run reads nothing, and attests nothing new. The
coverage stays at 23:00 on 1 December, and the result is kept. Only `data as of` moves, once the
next check of the metric has passed, within a minute:

```
$ lm connector run acme-desk-orders-typed
run scheduled: 066733f2-736e-4b42-90fa-86a10bac7a65
$ lm run get 066733f2
ID        CONNECTOR               ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED
066733f2  acme-desk-orders-typed  default   Completed  0   0    0        0             2026-12-02 06:14  2026-12-02 06:14
• 1 file(s) unchanged since they were last read — not read again
$ lm metric get demand_over_time | tail -3
  data as of: 2026-12-02T05:14:29.074817Z (last completed run)
  computed 2026-12-02T05:14:28.064283Z
  coverage 2026-12-01T23:00:00Z
```

### A run that finds no file

Take the file out of the drop folder:

```bash
docker compose -f docker-compose.selfhost.yml exec hub sh -c \
  "mv /tmp/drop/1/acme-desk/acme-orders.csv /tmp/acme-orders.csv"
```

The run ends `Completed` with nothing read:

```
$ lm connector run acme-desk-orders-typed
run scheduled: 36cc6545-f60c-4b5c-97ee-2fce76452dfe
$ lm run get 36cc6545
ID        CONNECTOR               ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED
36cc6545  acme-desk-orders-typed  default   Completed  0   0    0        0             2026-12-02 06:15  2026-12-02 06:15
$ lm metric get demand_over_time | tail -3
  data as of: 2026-12-02T05:15:23.408990Z (last completed run)
  computed 2026-12-02T05:14:28.064283Z
  coverage 2026-12-01T23:00:00Z
```

`data as of` moves: the run completed. The coverage does not: the run read no file. However long the
feed stays silent, no day after 30 November becomes a 0.

### A new complete period

The ERP exports again on 2 December, at 05:16 UTC, with one more order, dated that day. Here, the
file comes back with that order appended:

```bash
docker compose -f docker-compose.selfhost.yml exec hub sh -c \
  "printf 'SO-000013,P-1000,En cours,10.00,2026-12-02\n' >> /tmp/acme-orders.csv \
   && mv /tmp/acme-orders.csv /tmp/drop/1/acme-desk/acme-orders.csv"
```

The run reads the new file to its end. It attests when the file was written:

```
$ lm connector run acme-desk-orders-typed
run scheduled: 3b0fa78a-8d6c-41d4-8254-2ab578f4c9ce
$ lm run get 3b0fa78a
ID        CONNECTOR               ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED
3b0fa78a  acme-desk-orders-typed  default   Completed  13  13   0        0             2026-12-02 06:16  2026-12-02 06:16
$ lm metric get demand_over_time
Demande par produit dans le temps

CODE    ORDER_VALUE  WEEKLY_MEAN             WEEKLY_STDDEV        WEEKLY_PERIOD_START  WEEKLY_PERIOD_END  WEEKLY_PERIOD_COUNT  WEEKLY_COVERAGE_AS_OF          DAILY_MEAN  DAILY_STDDEV  DAILY_PERIOD_START  DAILY_PERIOD_END  DAILY_PERIOD_COUNT  DAILY_COVERAGE_AS_OF           _DISPUTED
P-1000  1900         105.0000000000000000    313.904621041346     2026-07-27           2026-11-23         18                   2026-12-02T05:16:23.883+00:00  0           0             2026-08-20          2026-12-01        104                 2026-12-02T05:16:23.883+00:00  0
P-1001  380.5        22.3823529411764706     89.5294117647058824  2026-08-03           2026-11-23         17                   2026-12-02T05:16:23.883+00:00  0           0             2026-08-20          2026-12-01        104                 2026-12-02T05:16:23.883+00:00  0
P-1002  2200         129.4117647058823529    517.647058823529     2026-08-03           2026-11-23         17                   2026-12-02T05:16:23.883+00:00  0           0             2026-08-20          2026-12-01        104                 2026-12-02T05:16:23.883+00:00  0
P-1003  90           5.2941176470588235      21.1764705882352941  2026-08-03           2026-11-23         17                   2026-12-02T05:16:23.883+00:00  0           0             2026-08-20          2026-12-01        104                 2026-12-02T05:16:23.883+00:00  0
P-1004  77           4.8125000000000000      18.6387323536231938  2026-08-10           2026-11-23         16                   2026-12-02T05:16:23.883+00:00  0           0             2026-08-20          2026-12-01        104                 2026-12-02T05:16:23.883+00:00  0
P-1005  15.75        0.92647058823529411765  3.7058823529411765   2026-08-03           2026-11-23         17                   2026-12-02T05:16:23.883+00:00  0           0             2026-08-20          2026-12-01        104                 2026-12-02T05:16:23.883+00:00  0
P-1006  3000         187.5000000000000000    726.184377413891     2026-08-10           2026-11-23         16                   2026-12-02T05:16:23.883+00:00  0           0             2026-08-20          2026-12-01        104                 2026-12-02T05:16:23.883+00:00  0
P-1008  4100         241.1764705882352941    964.705882352941     2026-08-03           2026-11-23         17                   2026-12-02T05:16:23.883+00:00  0           0             2026-08-20          2026-12-01        104                 2026-12-02T05:16:23.883+00:00  0
P-1009  999.99       62.4993750000000000     242.059038523372     2026-08-10           2026-11-23         16                   2026-12-02T05:16:23.883+00:00  0           0             2026-08-20          2026-12-01        104                 2026-12-02T05:16:23.883+00:00  0
P-1010  120          7.5000000000000000      29.0473750965556266  2026-08-10           2026-11-23         16                   2026-12-02T05:16:23.883+00:00  0           0             2026-08-20          2026-12-01        104                 2026-12-02T05:16:23.883+00:00  0
P-1011  55           3.4375000000000000      13.3133802525879955  2026-08-10           2026-11-23         16                   2026-12-02T05:16:23.883+00:00  0           0             2026-08-20          2026-12-01        104                 2026-12-02T05:16:23.883+00:00  0

  order_value: EUR
  weekly_mean: EUR
  weekly_stddev: EUR
  daily_mean: EUR
  daily_stddev: EUR
  order_value = sum(amount), by code
  weekly = series of order_value by week of ordered_on (UTC): the 20 complete weeks before the sources' coverage, from the group's first week, a week with no row counting 0
  daily = series of order_value by day of ordered_on (UTC): the 104 complete days before the sources' coverage, from the group's first day, a day with no row counting 0
  data as of: 2026-12-02T05:16:23.963582Z (last completed run)
  computed 2026-12-02T05:16:28.012636Z
  coverage 2026-12-02T05:16:23.883777Z
```

- `daily` gains 1 December, a day with no order: a 0. Its window slides to start on 20 August.
- The new order is dated 2 December, a day that is not complete yet. P-1000's total counts it,
  1 900; its series does not yet.
- `weekly` waits for its week to end. Its last complete week is still the one of 23 November, and
  its numbers do not move.
- A metric is computed again when any of its entries completes a period.

### When the connectors change

The coverage remembers who attested it: each source table, each writer and each endpoint, by its id.

- The same connectors and endpoints, their run history purged: the coverage never goes back.
- These changes compute the result again from the new coverage:
    - a writer or an endpoint added or removed;
    - a connector deleted and created again under the same name;
    - a source added to the entity.

  The result never inherits the old coverage, even when the new one is the same, earlier, or absent.

## Regularity: the XYZ class

`preset: xyz` on an entry reads its series and says how regular the demand is. The cv (coefficient of
variation) is the spread divided by the mean. It gives the class: X under 0.5, Y under 1, Z from 1.

```yaml
--8<-- "docs/apps/demo/metrics/71-orders-xyz.yaml"
```

- The entry's name names its columns: `xyz` is the class, `xyz_cv` its cv, then the series'
  statistics and proofs as above.
- `bounds: [0.4, 1.2]` on the entry moves X's and Y's bounds. The labels stay X, Y and Z.
- `horizon` is at least 8: a class needs 8 periods.

Start again from [Set it up yourself](#set-it-up-yourself): the twelve orders, exported at 23:00 UTC on
1 December. Then apply the entity and the metric:

```
$ lm entity apply -f docs/apps/demo/entities/56-order.yaml
Applied entity "DeskOrder" → connector."v_deskorder"
$ lm metric apply -f docs/apps/demo/metrics/71-orders-xyz.yaml
Applied metric "demand_xyz" (definition version 1)
$ lm metric get demand_xyz
Régularité de la demande par produit

CODE    ORDER_VALUE  XYZ  XYZ_CV  XYZ_MEAN                XYZ_STDDEV           XYZ_NEGATIVE_PERIODS  XYZ_PERIOD_START  XYZ_PERIOD_END  XYZ_PERIOD_COUNT  XYZ_COVERAGE_AS_OF             XYZ_DAILY  XYZ_DAILY_CV  XYZ_DAILY_MEAN  XYZ_DAILY_STDDEV  XYZ_DAILY_NEGATIVE_PERIODS  XYZ_DAILY_PERIOD_START  XYZ_DAILY_PERIOD_END  XYZ_DAILY_PERIOD_COUNT  XYZ_DAILY_COVERAGE_AS_OF       _DISPUTED
P-1000  1890         Z    2.9896  105.0000000000000000    313.904621041346     0                     2026-07-27        2026-11-23      18                2026-12-01T23:00:00.000+00:00                           0               0                 0                           2026-08-19              2026-11-30            104                     2026-12-01T23:00:00.000+00:00  0
P-1001  380.5        Z    4.0000  22.3823529411764706     89.5294117647058824  0                     2026-08-03        2026-11-23      17                2026-12-01T23:00:00.000+00:00                           0               0                 0                           2026-08-19              2026-11-30            104                     2026-12-01T23:00:00.000+00:00  0
P-1002  2200         Z    4.0000  129.4117647058823529    517.647058823529     0                     2026-08-03        2026-11-23      17                2026-12-01T23:00:00.000+00:00                           0               0                 0                           2026-08-19              2026-11-30            104                     2026-12-01T23:00:00.000+00:00  0
P-1003  90           Z    4.0000  5.2941176470588235      21.1764705882352941  0                     2026-08-03        2026-11-23      17                2026-12-01T23:00:00.000+00:00                           0               0                 0                           2026-08-19              2026-11-30            104                     2026-12-01T23:00:00.000+00:00  0
P-1004  77           Z    3.8730  4.8125000000000000      18.6387323536231938  0                     2026-08-10        2026-11-23      16                2026-12-01T23:00:00.000+00:00                           0               0                 0                           2026-08-19              2026-11-30            104                     2026-12-01T23:00:00.000+00:00  0
P-1005  15.75        Z    4.0000  0.92647058823529411765  3.7058823529411765   0                     2026-08-03        2026-11-23      17                2026-12-01T23:00:00.000+00:00                           0               0                 0                           2026-08-19              2026-11-30            104                     2026-12-01T23:00:00.000+00:00  0
P-1006  3000         Z    3.8730  187.5000000000000000    726.184377413891     0                     2026-08-10        2026-11-23      16                2026-12-01T23:00:00.000+00:00                           0               0                 0                           2026-08-19              2026-11-30            104                     2026-12-01T23:00:00.000+00:00  0
P-1008  4100         Z    4.0000  241.1764705882352941    964.705882352941     0                     2026-08-03        2026-11-23      17                2026-12-01T23:00:00.000+00:00                           0               0                 0                           2026-08-19              2026-11-30            104                     2026-12-01T23:00:00.000+00:00  0
P-1009  999.99       Z    3.8730  62.4993750000000000     242.059038523372     0                     2026-08-10        2026-11-23      16                2026-12-01T23:00:00.000+00:00                           0               0                 0                           2026-08-19              2026-11-30            104                     2026-12-01T23:00:00.000+00:00  0
P-1010  120          Z    3.8730  7.5000000000000000      29.0473750965556266  0                     2026-08-10        2026-11-23      16                2026-12-01T23:00:00.000+00:00                           0               0                 0                           2026-08-19              2026-11-30            104                     2026-12-01T23:00:00.000+00:00  0
P-1011  55           Z    3.8730  3.4375000000000000      13.3133802525879955  0                     2026-08-10        2026-11-23      16                2026-12-01T23:00:00.000+00:00                           0               0                 0                           2026-08-19              2026-11-30            104                     2026-12-01T23:00:00.000+00:00  0

  order_value: EUR
  xyz_mean: EUR
  xyz_stddev: EUR
  xyz_daily_mean: EUR
  xyz_daily_stddev: EUR
  order_value = sum(amount), by code
  xyz = series of order_value by week of ordered_on (UTC): the 20 complete weeks before the sources' coverage, from the group's first week, a week with no row counting 0; class X when its cv (stddev / mean, to 4 decimals) is under 0.5, Y under 1, Z from 1; no class under 8 periods, with a mean of 0 or less, or a negative period
  xyz_daily = series of order_value by day of ordered_on (UTC): the 104 complete days before the sources' coverage, from the group's first day, a day with no row counting 0; class X when its cv (stddev / mean, to 4 decimals) is under 0.5, Y under 1, Z from 1; no class under 8 periods, with a mean of 0 or less, or a negative period
  data as of: 2026-12-02T06:45:05.773727Z (last completed run)
  computed 2026-12-02T06:45:09.069092Z
  coverage 2026-12-01T23:00:00Z
```

Every product is Z. P-1000 sold 1 250 and 640 in 2 of its 18 weeks, then nothing: a mean of 105 EUR a
week and a spread of 313.90, so a cv of 2.99. A product ordered every week, about the same amount,
would read X.

`xyz_daily` gives no class, and says why: over its 104 days every product's mean is 0. The class and
the cv stay empty; every other column is there.

| Column | Holds |
|---|---|
| `xyz` | X, Y or Z; empty when the series allows no class |
| `xyz_cv` | the spread over the mean, `xyz_stddev / xyz_mean`, to 4 decimals: the value the class reads; empty when the mean is 0 or less |
| `xyz_mean`, `xyz_stddev` | the series' mean and spread, in the measure's unit |
| `xyz_negative_periods` | the periods of the series below 0 |
| `xyz_period_start` … `xyz_coverage_as_of` | the proofs of [Reading it](#reading-it) |

The class stays empty when:

- **the series has fewer than 8 periods.** A product first sold three weeks ago would be X with a
  spread of 0. Its cv is shown, its class is not;
- **the mean is 0 or less.** There is no demand to be regular;
- **a period is negative** (a return larger than the orders of its week). The cv of a net demand can
  be computed; its letter would claim more than the data says.

The class comes with its numbers wherever you read it:

- `lm metric get` prints it with its rule, as above.
- Over HTTP, `definition.overTime` gives the class column `role: class`, and the entry its `labels`:
  X, Y and Z.
- In the chat (Pro), an answer cites the class with the same numbers. A letter other than X, Y or Z
  is refused as a class.

In the app, the Metrics tab lists the metric by its classes: `xyz · xyz_daily`.

- Open it. Each class reads its groups and its share of the demand:
  `11 · 100 % du nombre → 100 % de la valeur` for Z.
- Each entry's window reads above them: `xyz : 20 semaines complètes avant la couverture du 01/12/2026`.
- The share is of the demand inside the window: each product's mean times its periods. It is never
  the share of `order_value`, which counts every order.
- Open Z. Each product reads its letter beside its numbers: `xyz Z`, `xyz_cv 3,873`.

The products with no class open too. On `xyz_daily`, `11 non classés` opens to each product with
the proofs that decide it: `xyz_daily non classé`, `xyz_daily_negative_periods 0`,
`xyz_daily_period_count 104`, `xyz_daily_mean 0,00 EUR`: a mean of 0. A product seen three weeks ago
would read `_period_count 3`. The class reads the same way inside an ABC class of a metric that has
both.

## ABC × XYZ: two letters on one row

One metric carries both classes. `across` gives each product's ABC class among the others
([position among peers](metrics-across.md)); `over_time` gives its XYZ class. Both are columns of the
same row, computed in the same result:

```yaml
--8<-- "docs/apps/demo/metrics/72-orders-abc-xyz.yaml"
```

The demo orders carry no quantity: here XYZ follows the ordered value. A file of sales lines with a
quantity column would follow `sum: qty` instead.

Start again from [Set it up yourself](#set-it-up-yourself): the twelve orders, exported at 23:00 UTC on
1 December. Then apply the metric:

```
$ lm metric apply -f docs/apps/demo/metrics/72-orders-abc-xyz.yaml
Applied metric "product_abc_xyz" (definition version 1)
$ lm metric get product_abc_xyz
ABC × XYZ par produit

CODE    ORDER_VALUE  ABC_CLASS  ABC_CLASS_BEFORE     ABC_CLASS_COUNT  ABC_CLASS_COUNT_SHARE  ABC_CLASS_SHARE      ABC_CLASS_POPULATION  ABC_CLASS_UNCLASSIFIED  XYZ  XYZ_CV  XYZ_MEAN                XYZ_STDDEV           XYZ_NEGATIVE_PERIODS  XYZ_PERIOD_START  XYZ_PERIOD_END  XYZ_PERIOD_COUNT  XYZ_COVERAGE_AS_OF             _DISPUTED
P-1000  1890         A          71.9355457510070976  4                36.3636363636363636    86.5547050487924110  11                    0                       Z    2.9896  105.0000000000000000    313.904621041346     0                     2026-07-27        2026-11-23      18                2026-12-01T23:00:00.000+00:00  0
P-1001  380.5        B          94.2896326182063452  2                18.1818181818181818    10.6780969412696546  11                    0                       Z    4.0000  22.3823529411764706     89.5294117647058824  0                     2026-08-03        2026-11-23      17                2026-12-01T23:00:00.000+00:00  0
P-1002  2200         A          54.9185349281882143  4                36.3636363636363636    86.5547050487924110  11                    0                       Z    4.0000  129.4117647058823529    517.647058823529     0                     2026-08-03        2026-11-23      17                2026-12-01T23:00:00.000+00:00  0
P-1003  90           C          98.1610025803976411  5                45.4545454545454545    2.7671980099379343   11                    0                       Z    4.0000  5.2941176470588235      21.1764705882352941  0                     2026-08-03        2026-11-23      17                2026-12-01T23:00:00.000+00:00  0
P-1004  77           C          98.8571530231493227  5                45.4545454545454545    2.7671980099379343   11                    0                       Z    3.8730  4.8125000000000000      18.6387323536231938  0                     2026-08-10        2026-11-23      16                2026-12-01T23:00:00.000+00:00  0
P-1005  15.75        C          99.8781736725184557  5                45.4545454545454545    2.7671980099379343   11                    0                       Z    4.0000  0.92647058823529411765  3.7058823529411765   0                     2026-08-03        2026-11-23      17                2026-12-01T23:00:00.000+00:00  0
P-1006  3000         A          31.7135201697988280  4                36.3636363636363636    86.5547050487924110  11                    0                       Z    3.8730  187.5000000000000000    726.184377413891     0                     2026-08-10        2026-11-23      16                2026-12-01T23:00:00.000+00:00  0
P-1008  4100         A          0                    4                36.3636363636363636    86.5547050487924110  11                    0                       Z    4.0000  241.1764705882352941    964.705882352941     0                     2026-08-03        2026-11-23      17                2026-12-01T23:00:00.000+00:00  0
P-1009  999.99       B          86.5547050487924110  2                18.1818181818181818    10.6780969412696546  11                    0                       Z    3.8730  62.4993750000000000     242.059038523372     0                     2026-08-10        2026-11-23      16                2026-12-01T23:00:00.000+00:00  0
P-1010  120          C          97.2328019900620657  5                45.4545454545454545    2.7671980099379343   11                    0                       Z    3.8730  7.5000000000000000      29.0473750965556266  0                     2026-08-10        2026-11-23      16                2026-12-01T23:00:00.000+00:00  0
P-1011  55           C          99.4527484019479836  5                45.4545454545454545    2.7671980099379343   11                    0                       Z    3.8730  3.4375000000000000      13.3133802525879955  0                     2026-08-10        2026-11-23      16                2026-12-01T23:00:00.000+00:00  0

  order_value: EUR
  abc_class_before: %
  abc_class_count_share: %
  abc_class_share: %
  xyz_mean: EUR
  xyz_stddev: EUR
  order_value = sum(amount), by code
  abc_class = pareto(order_value, bounds [80, 95], labels [A, B, C]) over every group, prior mass, null and ≤ 0 unclassified
  xyz = series of order_value by week of ordered_on (UTC): the 20 complete weeks before the sources' coverage, from the group's first week, a week with no row counting 0; class X when its cv (stddev / mean, to 4 decimals) is under 0.5, Y under 1, Z from 1; no class under 8 periods, with a mean of 0 or less, or a negative period
  data as of: 2026-12-02T10:34:54.814513Z (last completed run)
  computed 2026-12-02T10:35:08.026021Z
  coverage 2026-12-01T23:00:00Z
```

Counted from those rows:

| | X | Y | Z |
|---|---|---|---|
| **A** | 0 | 0 | 4 |
| **B** | 0 | 0 | 2 |
| **C** | 0 | 0 | 5 |

Every product is Z: each was ordered once or twice in its 16 to 18 weeks. Weekly sales with a rhythm
fill the other cells.

- `GET /api/metrics` lists both classes as cuts: `"cuts": ["abc_class", "xyz"]`.
- The Metrics tab shows each class with its count: A 4, B 2, C 5; Z 11.

The table gives common replenishment practice for each cell. lumnik applies none of it and sets no
stock.

| | X — steady | Y — variable | Z — irregular |
|---|---|---|---|
| **A** — most of the value | frequent replenishment, low safety stock | frequent replenishment, a safety stock sized on the spread | watched order by order, bought on demand |
| **B** | an automatic reorder point | a reorder point with a safety stock | bought on demand, or a buffer if lead times allow |
| **C** — little of the value | larger, rarer batches | larger batches with a buffer | bought on demand, or no longer stocked |

The two letters go where they are used like any other column of the result:

- an [Export on each publication](exports.md#on-each-publication) of `[code, abc_class, xyz]` sends
  them to an ERP's import folder only when the exported classification changes;
- a [Process](processes.md#watch-a-metric) with `when: [xyz=Z]` decides when a product enters Z,
  never while it stays there.

The scenario [ABC × XYZ back to the legacy ERP](https://lumnik.io/scenarios/abc-xyz-back-to-the-erp/)
plays both over twelve weeks of sales, one product per cell. When one product turns irregular, the
Export sends one file and the Process raises one decision. When the ERP stops exporting, the letters do
not move: a week the hub has not seen never counts as a week without demand.

## Refusals

An `over_time` the hub cannot compute is refused at apply. Nothing is created. Each file below is the
manifest of [The manifest](#the-manifest), with one line changed.

### A horizon past 104 periods

```yaml
    daily: { of: order_value, period: { day: ordered_on }, horizon: 120 }
```

```
$ lm metric apply -f horizon.yaml
Error: API error 400: spec.over_time.daily.horizon must be a whole number of periods from 1 to 104
```

### A metric computed at each read

`materialize: true` removed:

```
$ lm metric apply -f live.yaml
Error: API error 400: spec.over_time.weekly needs materialize: true: its series is cut at the sources' coverage, known when a result is built
```

### A series of a distinct count

```yaml
  measures:
    order_value: { sum: amount, unit: EUR }
    products: { count_distinct: code }
  over_time:
    weekly: { of: products, period: { week: ordered_on }, horizon: 20 }
```

```
$ lm metric apply -f distinct.yaml
Error: API error 400: spec.over_time.weekly: 'products' is not a sum or a count; over_time reads a sum or a count, a value that adds up period by period
```

Two weeks' distinct products do not add up to the fortnight's. An average does not either.

### A time grain in `by`

```yaml
  by:
    - code
    - month: ordered_on
```

```
$ lm metric apply -f grain.yaml
Error: API error 400: spec.over_time: a metric with over_time has no time grain in spec.by; the period is the entry's own
```


### A preset horizon under 8 periods

The manifest of [Regularity](#regularity-the-xyz-class), `horizon: 6` on `xyz`:

```
$ lm metric apply -f horizon.yaml
Error: API error 400: spec.over_time.xyz.horizon: preset xyz classes a series of at least 8 periods; a horizon of 6 never gives a class
```

### A preset the hub does not have

`preset: abc` on `xyz`: ABC is a cut of [`across`](metrics-across.md), not a reading of a series.

```
$ lm metric apply -f preset.yaml
Error: API error 400: spec.over_time.xyz.preset: 'abc' is not a preset of over_time (xyz)
```

### Bounds out of order

`bounds: [1, 0.5]` on `xyz`:

```
$ lm metric apply -f bounds.yaml
Error: API error 400: spec.over_time.xyz.bounds[1] must be greater than the one before: strictly increasing
```

Two bounds, X's then Y's, each between 0 and 100 with at most 4 decimals.

## Limits

- **A sum or a count.** An entry follows a measure that adds up period by period.
- **At most 4 entries**, each with its own period and horizon.
- **The rule, not the instant.** The definition and the chat say how the series is cut. The
  instant it was cut at is each result's: the `coverage` line, `materialization.coverageAsOf` over
  HTTP, and `<entry>_coverage_as_of` on every row.
- **One preset, `xyz`.** Its labels are X, Y and Z and its minimum 8 periods; only its bounds change.

## Reference

| | |
|---|---|
| **Declares** | `spec.over_time`: 1 to 4 entries, each `{ of: <measure>, period: { <unit>: <column> }, horizon: <n> }` |
| **`preset`** | `xyz`, with optional `bounds: [<x>, <y>]` (default `[0.5, 1]`) and a horizon of at least 8 |
| **`of`** | a `sum` or `count` measure of the metric |
| **`period`** | `day`, `week`, `month` or `year` of a date or timestamp column of the entity, in the entity's zone; a week starts on Monday |
| **`horizon`** | 1 to 104 complete periods |
| **Needs** | `materialize: true`, and no time grain in `by` |
| **Adds** | `<entry>_mean`, `_stddev`, `_period_start`, `_period_end`, `_period_count`, `_coverage_as_of` |
| **`xyz` adds** | `<entry>` (the class) and `<entry>_cv` first, `<entry>_negative_periods` after the statistics |
| **Names** | each column of an entry differs from the measures, the keys, the other entries' columns and `_disputed`, and fits in 63 bytes |
| **Commands** | those of any [metric](metrics.md#reference) |
| **Edition** | Open. The chat (`lm ask`) needs Pro |

## See also

- [kind: Metric — count](metrics.md) — measures, `by`, and [Heavy metrics](metrics.md#heavy-metrics).
- [kind: Metric — position among peers](metrics-across.md) — each group's share, rank and ABC class.
- [Entities](../entities.md) — the `zone:` a period is read in.
- [HTTP API](../rag/http-api.md#metric-get-apimetricsname) — `overTime` in the definition,
  `coverageAsOf` in `materialization`.
