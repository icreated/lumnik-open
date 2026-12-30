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

By hand, for P-1000, over 18 weeks: 1 250, 640, then sixteen 0:

- **mean:** (1 250 + 640) / 18 = 105 EUR a week.
- **spread** (standard deviation): √((1 250² + 640²) / 18 − 105²) = 313.90 EUR. This is how far a week usually is from
  the mean.
- **cv:** 313.90 / 105 = 2.99. Under 0.5 is X, regular. Under 1 is Y. From 1 is Z, irregular. Here: Z.
- **adi:** 18 weeks / 2 weeks with a sale = 9. One sale every 9 weeks.
- **cv2,** over the two weeks with a sale only: mean 945, spread 305, (305 / 945)² = 0.1042. About the same size each time.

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

**Start from a clean table.** lumnik never goes back in time: a table that has already seen December keeps December.
If you played another page, remove its entity and its connector. A metric already applied comes back by itself, once the
entity is applied again:

```bash
lm entity delete DeskOrder --force
lm connector delete acme-desk-orders-typed --force
```

**Start from the original file.** The other pages add orders to it. Copy it again.

**Give it a date.** A file attests the time it was written (see [The coverage](#the-coverage)). `docker compose cp`
keeps the date the file has on your disk. Give it the time of its export instead, here 23:00 UTC on
1 December:

```bash
docker compose -f docker-compose.selfhost.yml cp docs/apps/demo/data/acme-orders.csv \
  hub:/tmp/drop/1/acme-desk/acme-orders.csv
docker compose -f docker-compose.selfhost.yml exec -u root hub \
  touch -d '2026-12-01 23:00 UTC' /tmp/drop/1/acme-desk/acme-orders.csv
```

The file then carries the ERP's date; the run itself may come later. So in the captures, `STARTED`
and `computed` show when the hub ran, and `COVERAGE` and `data as of` show the export it read.

`-u root` is needed: a file you copied into the container does not belong to the hub's user.

Then apply the connector, run it, and apply the entity and the metric:

```
$ lm apply -f docs/apps/demo/sources/31-orders-typed.yaml
Applied connector "acme-desk-orders-typed" — 1 endpoint
$ lm connector run acme-desk-orders-typed
run scheduled: 8b88df48-54d0-4caa-8969-cbdf6f332e47
$ lm run get 8b88df48
ID        CONNECTOR               ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
8b88df48  acme-desk-orders-typed  default   Completed  12  12   0        0             2026-12-28 15:39  2026-12-28 15:39  2026-12-02 00:00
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

CODE    ORDER_VALUE  WEEKLY_MEAN             WEEKLY_STDDEV        WEEKLY_PERIOD_START  WEEKLY_PERIOD_END  WEEKLY_PERIOD_COUNT  WEEKLY_COVERAGE_AS_OF  DAILY_MEAN  DAILY_STDDEV  DAILY_PERIOD_START  DAILY_PERIOD_END  DAILY_PERIOD_COUNT  DAILY_COVERAGE_AS_OF  _DISPUTED
P-1000  1890         105.0000000000000000    313.904621041346     2026-07-27           2026-11-23         18                   2026-12-01T23:00:00Z   0           0             2026-08-19          2026-11-30        104                 2026-12-01T23:00:00Z  0
P-1001  380.5        22.3823529411764706     89.5294117647058824  2026-08-03           2026-11-23         17                   2026-12-01T23:00:00Z   0           0             2026-08-19          2026-11-30        104                 2026-12-01T23:00:00Z  0
P-1002  2200         129.4117647058823529    517.647058823529     2026-08-03           2026-11-23         17                   2026-12-01T23:00:00Z   0           0             2026-08-19          2026-11-30        104                 2026-12-01T23:00:00Z  0
P-1003  90           5.2941176470588235      21.1764705882352941  2026-08-03           2026-11-23         17                   2026-12-01T23:00:00Z   0           0             2026-08-19          2026-11-30        104                 2026-12-01T23:00:00Z  0
P-1004  77           4.8125000000000000      18.6387323536231938  2026-08-10           2026-11-23         16                   2026-12-01T23:00:00Z   0           0             2026-08-19          2026-11-30        104                 2026-12-01T23:00:00Z  0
P-1005  15.75        0.92647058823529411765  3.7058823529411765   2026-08-03           2026-11-23         17                   2026-12-01T23:00:00Z   0           0             2026-08-19          2026-11-30        104                 2026-12-01T23:00:00Z  0
P-1006  3000         187.5000000000000000    726.184377413891     2026-08-10           2026-11-23         16                   2026-12-01T23:00:00Z   0           0             2026-08-19          2026-11-30        104                 2026-12-01T23:00:00Z  0
P-1008  4100         241.1764705882352941    964.705882352941     2026-08-03           2026-11-23         17                   2026-12-01T23:00:00Z   0           0             2026-08-19          2026-11-30        104                 2026-12-01T23:00:00Z  0
P-1009  999.99       62.4993750000000000     242.059038523372     2026-08-10           2026-11-23         16                   2026-12-01T23:00:00Z   0           0             2026-08-19          2026-11-30        104                 2026-12-01T23:00:00Z  0
P-1010  120          7.5000000000000000      29.0473750965556266  2026-08-10           2026-11-23         16                   2026-12-01T23:00:00Z   0           0             2026-08-19          2026-11-30        104                 2026-12-01T23:00:00Z  0
P-1011  55           3.4375000000000000      13.3133802525879955  2026-08-10           2026-11-23         16                   2026-12-01T23:00:00Z   0           0             2026-08-19          2026-11-30        104                 2026-12-01T23:00:00Z  0

  order_value: EUR
  weekly_mean: EUR
  weekly_stddev: EUR
  daily_mean: EUR
  daily_stddev: EUR
  order_value = sum(amount), by code
  weekly = series of order_value by week of ordered_on (UTC): the 20 complete weeks before the sources' coverage, from the group's first week, a week with no row counting 0
  daily = series of order_value by day of ordered_on (UTC): the 104 complete days before the sources' coverage, from the group's first day, a day with no row counting 0
  data as of: 2026-12-01T23:00:00Z (held by acme-desk-orders-typed/default)
  computed 2026-12-28T14:39:53.052257Z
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
- A week with no row is a 0: nothing was ordered. A week whose orders have no amount at all is not:
  something was ordered, and nobody knows for how much. The mean, the spread and the class are then
  empty for that product, and `_period_count` still counts the week. A mean empty beside a count
  above 0 says this, and nothing else. Correct the amount at the source.
- A week where some orders have an amount and others do not adds up those it has, as
  [every sum does](metrics.md).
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
- **The writers.** Each connector that writes a source table, and each endpoint of it whose runs
  wrote that table, the same as for [`data as of`](metrics.md#what-data-as-of-tells-you). A stuck
  endpoint holds the series over its own table only.
- **An older export put back.** A source of one file holds what its last file holds. When that file is older than the
  one before, the series stops at its date: a day it does not hold is absent, never a zero.
- **What each run attests.** A run that ends `Completed` says up to when it saw its source:
    - a database, an API or a topic: the run's start, whatever it returned. A run started on Sunday
      at 23:59 and ended on Monday has not seen Monday;
    - a file: when the newest file it read to its end was written (its modification time), never
      after the run's start. A new file of a drop folder with only its header counts: no order is
      an answer too. A connector that reads one fixed file replaces its rows at each run. It refuses
      an empty file: that run fails and attests nothing.
- **What attests nothing.** A file already read: it only says the last delivery is still there. A
  run that finds no file. A `Partial`, `Failed` or `Cancelled` run. Each endpoint keeps what its
  earlier runs attested. One exception, for a source of one file: a `Partial` run that puts an older export back takes the
  coverage back too, since its rows are the table's.
- **The oldest one.** Each endpoint keeps the newest instant its runs attested. The coverage is the
  oldest of those. One stuck feed holds it.

A source with no such run has no coverage: every `over_time` column is empty.

A file copied with its old date (`cp -p`, `rsync -t`, `docker compose cp`) attests that old date:
the series waits for a newer file.

`coverage` is the coverage the result was cut at. It also sits on every row, `<entry>_coverage_as_of`.
It is not `data as of`, nor `computed`: [Three dates](metrics.md#three-dates-data-as-of-computed-coverage) sets the three side by side.
`data as of` reads the same runs over every table the metric reads, and a `Partial` run too
([What `data as of` tells you](metrics.md#what-data-as-of-tells-you)). Here, one file feeds the
metric: both say 23:00 on 1 December.

### A run with nothing new

The file has not changed since the last run: the run reads nothing, and attests nothing new. The
coverage stays at 23:00 on 1 December, `data as of` too, and the result is kept:

```
$ lm connector run acme-desk-orders-typed
run scheduled: 7660c01e-f049-4729-8e83-be32e43416b6
$ lm run get 7660c01e
ID        CONNECTOR               ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
7660c01e  acme-desk-orders-typed  default   Completed  0   0    0        0             2026-12-28 15:39  2026-12-28 15:39  
• 1 file(s) unchanged since they were last read — not read again
$ lm metric get demand_over_time | tail -3
  data as of: 2026-12-01T23:00:00Z (held by acme-desk-orders-typed/default)
  computed 2026-12-28T14:39:53.052257Z
  coverage 2026-12-01T23:00:00Z
```

### A run that finds no file

Take the file out of the drop folder:

```bash
docker compose -f docker-compose.selfhost.yml exec -u root hub sh -c \
  "mv /tmp/drop/1/acme-desk/acme-orders.csv /tmp/acme-orders.csv"
```

The run ends `Completed` with nothing read:

```
$ lm connector run acme-desk-orders-typed
run scheduled: 9f689a16-ad29-42ee-8d61-f649e1a3c9f9
$ lm run get 9f689a16
ID        CONNECTOR               ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
9f689a16  acme-desk-orders-typed  default   Completed  0   0    0        0             2026-12-28 15:39  2026-12-28 15:39  
$ lm metric get demand_over_time | tail -3
  data as of: 2026-12-01T23:00:00Z (held by acme-desk-orders-typed/default)
  computed 2026-12-28T14:39:53.052257Z
  coverage 2026-12-01T23:00:00Z
```

The run completed, and read no file: it attests nothing. Neither `data as of` nor the coverage
moves. However long the feed stays silent, the date says the data is from 1 December, and no day
after 30 November becomes a 0.

### A new complete period

The ERP exports again on 2 December, at 05:16 UTC, with one more order, dated that day. Here, the
file comes back with that order appended:

```bash
docker compose -f docker-compose.selfhost.yml exec -u root hub sh -c \
  "printf 'SO-000013,P-1000,En cours,10.00,2026-12-02\n' >> /tmp/acme-orders.csv \
   && mv /tmp/acme-orders.csv /tmp/drop/1/acme-desk/acme-orders.csv \
   && touch -d '2026-12-02 05:16:23.883777 UTC' /tmp/drop/1/acme-desk/acme-orders.csv"
```

The run reads the new file to its end. It attests when the file was written, to the microsecond: the
`touch` above gives it that time, and the coverage below shows it.

```
$ lm connector run acme-desk-orders-typed
run scheduled: 4782f940-a755-47d6-8d7c-64a41a357c89
$ lm run get 4782f940
ID        CONNECTOR               ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
4782f940  acme-desk-orders-typed  default   Completed  13  13   0        0             2026-12-28 15:39  2026-12-28 15:39  2026-12-02 06:16
$ lm metric get demand_over_time
Demande par produit dans le temps

CODE    ORDER_VALUE  WEEKLY_MEAN             WEEKLY_STDDEV        WEEKLY_PERIOD_START  WEEKLY_PERIOD_END  WEEKLY_PERIOD_COUNT  WEEKLY_COVERAGE_AS_OF        DAILY_MEAN  DAILY_STDDEV  DAILY_PERIOD_START  DAILY_PERIOD_END  DAILY_PERIOD_COUNT  DAILY_COVERAGE_AS_OF         _DISPUTED
P-1000  1900         105.0000000000000000    313.904621041346     2026-07-27           2026-11-23         18                   2026-12-02T05:16:23.883777Z  0           0             2026-08-20          2026-12-01        104                 2026-12-02T05:16:23.883777Z  0
P-1001  380.5        22.3823529411764706     89.5294117647058824  2026-08-03           2026-11-23         17                   2026-12-02T05:16:23.883777Z  0           0             2026-08-20          2026-12-01        104                 2026-12-02T05:16:23.883777Z  0
P-1002  2200         129.4117647058823529    517.647058823529     2026-08-03           2026-11-23         17                   2026-12-02T05:16:23.883777Z  0           0             2026-08-20          2026-12-01        104                 2026-12-02T05:16:23.883777Z  0
P-1003  90           5.2941176470588235      21.1764705882352941  2026-08-03           2026-11-23         17                   2026-12-02T05:16:23.883777Z  0           0             2026-08-20          2026-12-01        104                 2026-12-02T05:16:23.883777Z  0
P-1004  77           4.8125000000000000      18.6387323536231938  2026-08-10           2026-11-23         16                   2026-12-02T05:16:23.883777Z  0           0             2026-08-20          2026-12-01        104                 2026-12-02T05:16:23.883777Z  0
P-1005  15.75        0.92647058823529411765  3.7058823529411765   2026-08-03           2026-11-23         17                   2026-12-02T05:16:23.883777Z  0           0             2026-08-20          2026-12-01        104                 2026-12-02T05:16:23.883777Z  0
P-1006  3000         187.5000000000000000    726.184377413891     2026-08-10           2026-11-23         16                   2026-12-02T05:16:23.883777Z  0           0             2026-08-20          2026-12-01        104                 2026-12-02T05:16:23.883777Z  0
P-1008  4100         241.1764705882352941    964.705882352941     2026-08-03           2026-11-23         17                   2026-12-02T05:16:23.883777Z  0           0             2026-08-20          2026-12-01        104                 2026-12-02T05:16:23.883777Z  0
P-1009  999.99       62.4993750000000000     242.059038523372     2026-08-10           2026-11-23         16                   2026-12-02T05:16:23.883777Z  0           0             2026-08-20          2026-12-01        104                 2026-12-02T05:16:23.883777Z  0
P-1010  120          7.5000000000000000      29.0473750965556266  2026-08-10           2026-11-23         16                   2026-12-02T05:16:23.883777Z  0           0             2026-08-20          2026-12-01        104                 2026-12-02T05:16:23.883777Z  0
P-1011  55           3.4375000000000000      13.3133802525879955  2026-08-10           2026-11-23         16                   2026-12-02T05:16:23.883777Z  0           0             2026-08-20          2026-12-01        104                 2026-12-02T05:16:23.883777Z  0

  order_value: EUR
  weekly_mean: EUR
  weekly_stddev: EUR
  daily_mean: EUR
  daily_stddev: EUR
  order_value = sum(amount), by code
  weekly = series of order_value by week of ordered_on (UTC): the 20 complete weeks before the sources' coverage, from the group's first week, a week with no row counting 0
  daily = series of order_value by day of ordered_on (UTC): the 104 complete days before the sources' coverage, from the group's first day, a day with no row counting 0
  data as of: 2026-12-02T05:16:23.883777Z (held by acme-desk-orders-typed/default)
  computed 2026-12-28T14:39:58.005635Z
  coverage 2026-12-02T05:16:23.883777Z
```

- `daily` gains 1 December, a day with no order: a 0. Its window slides to start on 20 August.
- The new order is dated 2 December, a day that is not complete yet. P-1000's total counts it,
  1 900; its series does not yet.
- `weekly` waits for its week to end. Its last complete week is still the one of 23 November, and
  its numbers do not move.
- A metric is computed again when any of its entries completes a period.

### When the connectors change

The coverage belongs to the connectors and endpoints that attested it.

- The same connectors and endpoints, their run history purged: the coverage never goes back.
- These changes compute the result again from the new coverage:
    - a writer added or removed;
    - an endpoint's first run that writes a source table;
    - an endpoint that wrote a source table removed;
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

Start again from a clean table and the original file, as in [Set it up yourself](#set-it-up-yourself), exported at 23:00 UTC on
1 December. Apply the connector and run it. Then apply the entity and the metric:

```
$ lm entity apply -f docs/apps/demo/entities/56-order.yaml
Applied entity "DeskOrder" → connector."v_deskorder"
$ lm metric apply -f docs/apps/demo/metrics/71-orders-xyz.yaml
Applied metric "demand_xyz" (definition version 1)
$ lm metric get demand_xyz
Régularité de la demande par produit

CODE    ORDER_VALUE  XYZ  XYZ_CV  XYZ_MEAN                XYZ_STDDEV           XYZ_NEGATIVE_PERIODS  XYZ_PERIOD_START  XYZ_PERIOD_END  XYZ_PERIOD_COUNT  XYZ_COVERAGE_AS_OF    XYZ_DAILY  XYZ_DAILY_CV  XYZ_DAILY_MEAN  XYZ_DAILY_STDDEV  XYZ_DAILY_NEGATIVE_PERIODS  XYZ_DAILY_PERIOD_START  XYZ_DAILY_PERIOD_END  XYZ_DAILY_PERIOD_COUNT  XYZ_DAILY_COVERAGE_AS_OF  _DISPUTED
P-1000  1890         Z    2.9896  105.0000000000000000    313.904621041346     0                     2026-07-27        2026-11-23      18                2026-12-01T23:00:00Z                           0               0                 0                           2026-08-19              2026-11-30            104                     2026-12-01T23:00:00Z      0
P-1001  380.5        Z    4.0000  22.3823529411764706     89.5294117647058824  0                     2026-08-03        2026-11-23      17                2026-12-01T23:00:00Z                           0               0                 0                           2026-08-19              2026-11-30            104                     2026-12-01T23:00:00Z      0
P-1002  2200         Z    4.0000  129.4117647058823529    517.647058823529     0                     2026-08-03        2026-11-23      17                2026-12-01T23:00:00Z                           0               0                 0                           2026-08-19              2026-11-30            104                     2026-12-01T23:00:00Z      0
P-1003  90           Z    4.0000  5.2941176470588235      21.1764705882352941  0                     2026-08-03        2026-11-23      17                2026-12-01T23:00:00Z                           0               0                 0                           2026-08-19              2026-11-30            104                     2026-12-01T23:00:00Z      0
P-1004  77           Z    3.8730  4.8125000000000000      18.6387323536231938  0                     2026-08-10        2026-11-23      16                2026-12-01T23:00:00Z                           0               0                 0                           2026-08-19              2026-11-30            104                     2026-12-01T23:00:00Z      0
P-1005  15.75        Z    4.0000  0.92647058823529411765  3.7058823529411765   0                     2026-08-03        2026-11-23      17                2026-12-01T23:00:00Z                           0               0                 0                           2026-08-19              2026-11-30            104                     2026-12-01T23:00:00Z      0
P-1006  3000         Z    3.8730  187.5000000000000000    726.184377413891     0                     2026-08-10        2026-11-23      16                2026-12-01T23:00:00Z                           0               0                 0                           2026-08-19              2026-11-30            104                     2026-12-01T23:00:00Z      0
P-1008  4100         Z    4.0000  241.1764705882352941    964.705882352941     0                     2026-08-03        2026-11-23      17                2026-12-01T23:00:00Z                           0               0                 0                           2026-08-19              2026-11-30            104                     2026-12-01T23:00:00Z      0
P-1009  999.99       Z    3.8730  62.4993750000000000     242.059038523372     0                     2026-08-10        2026-11-23      16                2026-12-01T23:00:00Z                           0               0                 0                           2026-08-19              2026-11-30            104                     2026-12-01T23:00:00Z      0
P-1010  120          Z    3.8730  7.5000000000000000      29.0473750965556266  0                     2026-08-10        2026-11-23      16                2026-12-01T23:00:00Z                           0               0                 0                           2026-08-19              2026-11-30            104                     2026-12-01T23:00:00Z      0
P-1011  55           Z    3.8730  3.4375000000000000      13.3133802525879955  0                     2026-08-10        2026-11-23      16                2026-12-01T23:00:00Z                           0               0                 0                           2026-08-19              2026-11-30            104                     2026-12-01T23:00:00Z      0

  order_value: EUR
  xyz_mean: EUR
  xyz_stddev: EUR
  xyz_daily_mean: EUR
  xyz_daily_stddev: EUR
  order_value = sum(amount), by code
  xyz = series of order_value by week of ordered_on (UTC): the 20 complete weeks before the sources' coverage, from the group's first week, a week with no row counting 0; class X when its cv (stddev / mean, to 4 decimals) is under 0.5, Y under 1, Z from 1; no class under 8 periods, with a mean of 0 or less, or a negative period
  xyz_daily = series of order_value by day of ordered_on (UTC): the 104 complete days before the sources' coverage, from the group's first day, a day with no row counting 0; class X when its cv (stddev / mean, to 4 decimals) is under 0.5, Y under 1, Z from 1; no class under 8 periods, with a mean of 0 or less, or a negative period
  data as of: 2026-12-01T23:00:00Z (held by acme-desk-orders-typed/default)
  computed 2026-12-28T14:40:03.114725Z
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
  be computed; its letter would claim more than the data says;
- **a period has rows and no value** (every amount of a week empty). The mean, the spread, the cv and
  `xyz_negative_periods` are empty too: see [Reading it](#reading-it).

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

## Rare demand: the Syntetos–Boylan class

XYZ puts every rare product in Z. Yet a product that sells one unit every month and a product that
sells 1 or 40 at random call for two different stocks: keep one or two of the first, order the second
when a customer asks. `preset: sb` (Syntetos–Boylan) tells them apart. It reads two numbers from the
series:

- **how often** the product sells: the adi (average demand interval), the periods of the series over
  its active periods, those above 0. 1 is every period; 4 is one period in four;
- **how much what it sells varies**: the cv2, `(stddev / mean)²` over the active periods only. The
  empty periods do not count here: they are in the adi.

| Class | adi | cv2 | What it calls for |
|---|---|---|---|
| `smooth` | under 1.32 | under 0.49 | classic replenishment |
| `erratic` | under 1.32 | from 0.49 | a larger safety stock |
| `intermittent` | from 1.32 | under 0.49 | rare, always about the same size: keep one or two |
| `lumpy` | from 1.32 | from 0.49 | rare and unpredictable: order on demand |

The bounds 1.32 and 0.49 are the published cut-offs (Syntetos, Boylan and Croston, 2005).

```yaml
--8<-- "docs/apps/demo/metrics/73-orders-sb.yaml"
```

- The entry's name names its columns: `sb` is the class. `sb_adi` and `sb_cv2` are the two numbers
  it is read from. Then come the series' statistics and proofs.
- `bounds: [1.25, 0.5]` on the entry moves the adi's bound, then the cv2's. The labels stay.
- `horizon` is at least 8: a class needs 8 periods.

Start again from a clean table and the original file, as in [Set it up yourself](#set-it-up-yourself), exported at 23:00 UTC on
1 December. Apply the connector and run it. Then apply the entity and the metric:

```
$ lm entity apply -f docs/apps/demo/entities/56-order.yaml
Applied entity "DeskOrder" → connector."v_deskorder"
$ lm metric apply -f docs/apps/demo/metrics/73-orders-sb.yaml
Applied metric "demand_sb" (definition version 1)
$ lm metric get demand_sb
Intermittence de la demande par produit

CODE    ORDER_VALUE  SB            SB_ADI   SB_CV2  SB_MEAN                 SB_STDDEV            SB_NEGATIVE_PERIODS  SB_ACTIVE_PERIODS  SB_ACTIVE_MEAN         SB_ACTIVE_STDDEV  SB_PERIOD_START  SB_PERIOD_END  SB_PERIOD_COUNT  SB_COVERAGE_AS_OF     _DISPUTED
P-1000  1890         intermittent  9.0000   0.1042  105.0000000000000000    313.904621041346     0                    2                  945.0000000000000000   305.000000000000  2026-07-27       2026-11-23     18               2026-12-01T23:00:00Z  0
P-1001  380.5                      17.0000  0.0000  22.3823529411764706     89.5294117647058824  0                    1                  380.5000000000000000   0                 2026-08-03       2026-11-23     17               2026-12-01T23:00:00Z  0
P-1002  2200                       17.0000  0.0000  129.4117647058823529    517.647058823529     0                    1                  2200.0000000000000000  0                 2026-08-03       2026-11-23     17               2026-12-01T23:00:00Z  0
P-1003  90                         17.0000  0.0000  5.2941176470588235      21.1764705882352941  0                    1                  90.0000000000000000    0                 2026-08-03       2026-11-23     17               2026-12-01T23:00:00Z  0
P-1004  77                         16.0000  0.0000  4.8125000000000000      18.6387323536231938  0                    1                  77.0000000000000000    0                 2026-08-10       2026-11-23     16               2026-12-01T23:00:00Z  0
P-1005  15.75                      17.0000  0.0000  0.92647058823529411765  3.7058823529411765   0                    1                  15.7500000000000000    0                 2026-08-03       2026-11-23     17               2026-12-01T23:00:00Z  0
P-1006  3000                       16.0000  0.0000  187.5000000000000000    726.184377413891     0                    1                  3000.0000000000000000  0                 2026-08-10       2026-11-23     16               2026-12-01T23:00:00Z  0
P-1008  4100                       17.0000  0.0000  241.1764705882352941    964.705882352941     0                    1                  4100.0000000000000000  0                 2026-08-03       2026-11-23     17               2026-12-01T23:00:00Z  0
P-1009  999.99                     16.0000  0.0000  62.4993750000000000     242.059038523372     0                    1                  999.9900000000000000   0                 2026-08-10       2026-11-23     16               2026-12-01T23:00:00Z  0
P-1010  120                        16.0000  0.0000  7.5000000000000000      29.0473750965556266  0                    1                  120.0000000000000000   0                 2026-08-10       2026-11-23     16               2026-12-01T23:00:00Z  0
P-1011  55                         16.0000  0.0000  3.4375000000000000      13.3133802525879955  0                    1                  55.0000000000000000    0                 2026-08-10       2026-11-23     16               2026-12-01T23:00:00Z  0

  order_value: EUR
  sb_mean: EUR
  sb_stddev: EUR
  sb_active_mean: EUR
  sb_active_stddev: EUR
  order_value = sum(amount), by code
  sb = series of order_value by week of ordered_on (UTC): the 20 complete weeks before the sources' coverage, from the group's first week, a week with no row counting 0; class by its adi (periods / active periods) and the cv2 of its active periods ((stddev / mean)²), each to 4 decimals: smooth with an adi under 1.32 and a cv2 under 0.49, erratic with an adi under 1.32 and a cv2 from 0.49, intermittent with an adi from 1.32 and a cv2 under 0.49, lumpy with an adi from 1.32 and a cv2 from 0.49; no class under 8 periods, under 2 active periods, or with a negative period
  data as of: 2026-12-01T23:00:00Z (held by acme-desk-orders-typed/default)
  computed 2026-12-28T14:40:09.083257Z
  coverage 2026-12-01T23:00:00Z
```

P-1000 is ordered in 2 of its 18 weeks: an adi of 9. Its two orders, 1 250 and 640, spread by 305
around their mean of 945: a cv2 of 0.1042. Rare, and of about the same size each time: `intermittent`.
XYZ gives it Z, as it gives every other product.

The other products have no class, and say why: `sb_active_periods` is 1. One order has no spread,
so the cv2 of 0 says nothing yet. The class waits for a second order.

| Column | Holds |
|---|---|
| `sb` | smooth, erratic, intermittent or lumpy; empty when the series allows no class |
| `sb_adi` | the periods of the series over its active periods, to 4 decimals; empty with no active period |
| `sb_cv2` | `(sb_active_stddev / sb_active_mean)²`, to 4 decimals: the value the class reads; empty with no active period |
| `sb_mean`, `sb_stddev` | the series' mean and spread, every period counted, in the measure's unit |
| `sb_negative_periods` | the periods of the series below 0 |
| `sb_active_periods` | the periods of the series above 0 |
| `sb_active_mean`, `sb_active_stddev` | the mean and spread of the active periods only, in the measure's unit |
| `sb_period_start` … `sb_coverage_as_of` | the proofs of [Reading it](#reading-it) |

The class stays empty when:

- **the series has fewer than 8 periods**, as XYZ's;
- **fewer than 2 periods are active.** One size has no spread;
- **a period is negative.** A return is not a demand;
- **a period has rows and no value**, as XYZ's. Every other statistic is empty too.

The adi and the cv2 are rounded to 4 decimals before they are compared to a bound, so a class always
matches the numbers it shows.

The class reads wherever XYZ's does: `lm metric get` with its rule; over HTTP, `definition.overTime`
with its four `labels`, and `distributions` with the count of each class, here 1 `intermittent` and 10
unclassified. An unclassified product is shown with `sb_negative_periods`, `sb_active_periods` and
`sb_period_count`. A [Process](processes-metrics.md#watch-a-metric) with `when: [sb=lumpy]` decides when a
product becomes lumpy.

The class describes how the demand came over the window, not that it goes on. A product that sold the
same size for 4 weeks, then nothing for 8, reads an adi of 3: `intermittent`. The class cannot tell a
product that stopped from one that sells rarely.

The window is the last `horizon` complete periods. On a seasonal business, the class read in December
reads the off-season, unless the entry declares its season: see [Over its season](#over-its-season).

## Over its season

An entry reads the last `horizon` complete periods before the coverage. On a seasonal business, the
class read in December then reads the autumn: the summer's sales are diluted by empty weeks, and a
product changes class with no new order. `season` keeps the months of each year the entry reads:

```yaml
--8<-- "docs/apps/demo/metrics/74-orders-season.yaml"
```

- `season: { from: 7, to: 9 }` keeps July, August and September, both months included.
  `{ from: 11, to: 2 }` runs from November to February, across the new year.
- A week belongs to the month of its Thursday, the month that holds most of its days. A day belongs to
  its month, a month to itself. A year is never inside a season.
- `horizon` counts the periods in season: here the last 9 complete weeks of July to September. Read
  in the middle of a season, the series holds the season's first weeks, then the last weeks of the
  season before, as far back as the group's first week: never before it.

Start again from a clean table and the original file, as in [Set it up yourself](#set-it-up-yourself), exported at 23:00 UTC on
1 October instead of 1 December:

```bash
docker compose -f docker-compose.selfhost.yml exec -u root hub \
  touch -d '2026-10-01 23:00 UTC' /tmp/drop/1/acme-desk/acme-orders.csv
```

Apply the connector and run it. Then apply the entity and the metric:

```
$ lm entity apply -f docs/apps/demo/entities/56-order.yaml
Applied entity "DeskOrder" → connector."v_deskorder"
$ lm metric apply -f docs/apps/demo/metrics/74-orders-season.yaml
Applied metric "demand_season" (definition version 1)
$ lm metric get demand_season
Régularité de la demande sur la saison

CODE    ORDER_VALUE  XYZ  XYZ_CV  XYZ_MEAN              XYZ_STDDEV           XYZ_NEGATIVE_PERIODS  XYZ_PERIOD_START  XYZ_PERIOD_END  XYZ_PERIOD_COUNT  XYZ_COVERAGE_AS_OF    _DISPUTED
P-1000  1890         Z    1.9922  210.0000000000000000  418.356573059660     0                     2026-07-27        2026-09-21      9                 2026-10-01T23:00:00Z  0
P-1001  380.5        Z    2.6458  47.5625000000000000   125.838546732510     0                     2026-08-03        2026-09-21      8                 2026-10-01T23:00:00Z  0
P-1002  2200         Z    2.6458  275.0000000000000000  727.581610542762     0                     2026-08-03        2026-09-21      8                 2026-10-01T23:00:00Z  0
P-1003  90           Z    2.6458  11.2500000000000000   29.7647022494766441  0                     2026-08-03        2026-09-21      8                 2026-10-01T23:00:00Z  0
P-1004  77                2.4495  11.0000000000000000   26.9443871706149591  0                     2026-08-10        2026-09-21      7                 2026-10-01T23:00:00Z  0
P-1005  15.75        Z    2.6458  1.9687500000000000    5.2088228936584127   0                     2026-08-03        2026-09-21      8                 2026-10-01T23:00:00Z  0
P-1006  3000              2.4495  428.5714285714285714  1049.781318335648    0                     2026-08-10        2026-09-21      7                 2026-10-01T23:00:00Z  0
P-1008  4100         Z    2.6458  512.5000000000000000  1355.947546920603    0                     2026-08-03        2026-09-21      8                 2026-10-01T23:00:00Z  0
P-1009  999.99            2.4495  142.8557142857142857  349.923606840821     0                     2026-08-10        2026-09-21      7                 2026-10-01T23:00:00Z  0
P-1010  120               2.4495  17.1428571428571429   41.9912527334259103  0                     2026-08-10        2026-09-21      7                 2026-10-01T23:00:00Z  0
P-1011  55                2.4495  7.8571428571428571    19.2459908361535422  0                     2026-08-10        2026-09-21      7                 2026-10-01T23:00:00Z  0

  order_value: EUR
  xyz_mean: EUR
  xyz_stddev: EUR
  order_value = sum(amount), by code
  xyz = series of order_value by week of ordered_on (UTC): the 9 complete weeks of July to September before the sources' coverage (a week in the month of its Thursday), from the group's first week, a week with no row counting 0; class X when its cv (stddev / mean, to 4 decimals) is under 0.5, Y under 1, Z from 1; no class under 8 periods, with a mean of 0 or less, or a negative period
  data as of: 2026-10-01T23:00:00Z (held by acme-desk-orders-typed/default)
  computed 2026-12-28T14:40:14.113307Z
  coverage 2026-10-01T23:00:00Z
```

- `xyz_period_start` and `xyz_period_end` are the first and the last week in season the class read.
  `xyz_period_count` is how many.
- P-1000 was ordered on Sunday 2 August. Its week starts on Monday 27 July, and its Thursday, 30 July,
  is in July: in season.
- The week of Monday 28 September has its Thursday on 1 October: it is out. So the season's last
  week here is the week of 21 September.
- P-1004 was first ordered on 12 August: 7 weeks in season, under the 8 the class needs. Its cv is
  shown, its class is not.

Export the same file again on 1 December and run the connector:

```bash
docker compose -f docker-compose.selfhost.yml exec -u root hub \
  touch -d '2026-12-01 23:00 UTC' /tmp/drop/1/acme-desk/acme-orders.csv
lm connector run acme-desk-orders-typed
```

```
$ lm metric get demand_season
Régularité de la demande sur la saison

CODE    ORDER_VALUE  XYZ  XYZ_CV  XYZ_MEAN              XYZ_STDDEV           XYZ_NEGATIVE_PERIODS  XYZ_PERIOD_START  XYZ_PERIOD_END  XYZ_PERIOD_COUNT  XYZ_COVERAGE_AS_OF    _DISPUTED
P-1000  1890         Z    1.9922  210.0000000000000000  418.356573059660     0                     2026-07-27        2026-09-21      9                 2026-12-01T23:00:00Z  0
P-1001  380.5        Z    2.6458  47.5625000000000000   125.838546732510     0                     2026-08-03        2026-09-21      8                 2026-12-01T23:00:00Z  0
P-1002  2200         Z    2.6458  275.0000000000000000  727.581610542762     0                     2026-08-03        2026-09-21      8                 2026-12-01T23:00:00Z  0
P-1003  90           Z    2.6458  11.2500000000000000   29.7647022494766441  0                     2026-08-03        2026-09-21      8                 2026-12-01T23:00:00Z  0
P-1004  77                2.4495  11.0000000000000000   26.9443871706149591  0                     2026-08-10        2026-09-21      7                 2026-12-01T23:00:00Z  0
P-1005  15.75        Z    2.6458  1.9687500000000000    5.2088228936584127   0                     2026-08-03        2026-09-21      8                 2026-12-01T23:00:00Z  0
P-1006  3000              2.4495  428.5714285714285714  1049.781318335648    0                     2026-08-10        2026-09-21      7                 2026-12-01T23:00:00Z  0
P-1008  4100         Z    2.6458  512.5000000000000000  1355.947546920603    0                     2026-08-03        2026-09-21      8                 2026-12-01T23:00:00Z  0
P-1009  999.99            2.4495  142.8557142857142857  349.923606840821     0                     2026-08-10        2026-09-21      7                 2026-12-01T23:00:00Z  0
P-1010  120               2.4495  17.1428571428571429   41.9912527334259103  0                     2026-08-10        2026-09-21      7                 2026-12-01T23:00:00Z  0
P-1011  55                2.4495  7.8571428571428571    19.2459908361535422  0                     2026-08-10        2026-09-21      7                 2026-12-01T23:00:00Z  0

  order_value: EUR
  xyz_mean: EUR
  xyz_stddev: EUR
  order_value = sum(amount), by code
  xyz = series of order_value by week of ordered_on (UTC): the 9 complete weeks of July to September before the sources' coverage (a week in the month of its Thursday), from the group's first week, a week with no row counting 0; class X when its cv (stddev / mean, to 4 decimals) is under 0.5, Y under 1, Z from 1; no class under 8 periods, with a mean of 0 or less, or a negative period
  data as of: 2026-12-01T23:00:00Z (held by acme-desk-orders-typed/default)
  computed 2026-12-28T14:40:18.103381Z
  coverage 2026-12-01T23:00:00Z
```

Every column reads the same, except `xyz_coverage_as_of`. Below the table, `data as of`,
`computed` and `coverage` move. October and November are out of season: they are in no series.

Off-season, each new complete week can still give a new result. Its classes, figures and bounds are
the same; only `xyz_coverage_as_of` and the lines below the table move. A
[Process](processes-metrics.md#watch-a-metric) watching the class decides nothing: the class it reads did not
change.

A season can cross the new year. `season: { from: 11, to: 2 }` reads November to February, here over
the last 12 weeks in season:

```
$ lm metric apply -f winter.yaml
Applied metric "demand_season" (definition version 2)
$ lm metric get demand_season -o json | jq -r '.definition.overTime[0].definition'
series of order_value by week of ordered_on (UTC): the 12 complete weeks of November to February before the sources' coverage (a week in the month of its Thursday), from the group's first week, a week with no row counting 0; class X when its cv (stddev / mean, to 4 decimals) is under 0.5, Y under 1, Z from 1; no class under 8 periods, with a mean of 0 or less, or a negative period
$ lm metric get demand_season
Régularité de la demande sur la saison

CODE    ORDER_VALUE  XYZ  XYZ_CV  XYZ_MEAN  XYZ_STDDEV  XYZ_NEGATIVE_PERIODS  XYZ_PERIOD_START  XYZ_PERIOD_END  XYZ_PERIOD_COUNT  XYZ_COVERAGE_AS_OF    _DISPUTED
P-1000  1890                      0         0           0                     2026-11-02        2026-11-23      4                 2026-12-01T23:00:00Z  0
P-1001  380.5                     0         0           0                     2026-11-02        2026-11-23      4                 2026-12-01T23:00:00Z  0
P-1002  2200                      0         0           0                     2026-11-02        2026-11-23      4                 2026-12-01T23:00:00Z  0
P-1003  90                        0         0           0                     2026-11-02        2026-11-23      4                 2026-12-01T23:00:00Z  0
P-1004  77                        0         0           0                     2026-11-02        2026-11-23      4                 2026-12-01T23:00:00Z  0
P-1005  15.75                     0         0           0                     2026-11-02        2026-11-23      4                 2026-12-01T23:00:00Z  0
P-1006  3000                      0         0           0                     2026-11-02        2026-11-23      4                 2026-12-01T23:00:00Z  0
P-1008  4100                      0         0           0                     2026-11-02        2026-11-23      4                 2026-12-01T23:00:00Z  0
P-1009  999.99                    0         0           0                     2026-11-02        2026-11-23      4                 2026-12-01T23:00:00Z  0
P-1010  120                       0         0           0                     2026-11-02        2026-11-23      4                 2026-12-01T23:00:00Z  0
P-1011  55                        0         0           0                     2026-11-02        2026-11-23      4                 2026-12-01T23:00:00Z  0

  order_value: EUR
  xyz_mean: EUR
  xyz_stddev: EUR
  order_value = sum(amount), by code
  xyz = series of order_value by week of ordered_on (UTC): the 12 complete weeks of November to February before the sources' coverage (a week in the month of its Thursday), from the group's first week, a week with no row counting 0; class X when its cv (stddev / mean, to 4 decimals) is under 0.5, Y under 1, Z from 1; no class under 8 periods, with a mean of 0 or less, or a negative period
  data as of: 2026-12-01T23:00:00Z (held by acme-desk-orders-typed/default)
  computed 2026-12-28T14:40:23.006903Z
  coverage 2026-12-01T23:00:00Z
```

On 1 December, the winter has begun with November's 4 weeks. The products were first sold in
August, so the series stops there: it never reads a winter before a product's first week.

## ABC × XYZ: two letters on one row

One metric carries both classes. `across` gives each product's ABC class among the others
([position among peers](metrics-across.md)); `over_time` gives its XYZ class. Both are columns of the
same row, computed in the same result:

```yaml
--8<-- "docs/apps/demo/metrics/72-orders-abc-xyz.yaml"
```

The demo orders carry no quantity: here XYZ follows the ordered value. A file of sales lines with a
quantity column would follow `sum: qty` instead.

Start again from a clean table and the original file, as in [Set it up yourself](#set-it-up-yourself), exported at 23:00 UTC on
1 December. Apply the connector, run it, and apply the entity. Then apply the metric:

```
$ lm metric apply -f docs/apps/demo/metrics/72-orders-abc-xyz.yaml
Applied metric "product_abc_xyz" (definition version 1)
$ lm metric get product_abc_xyz
ABC × XYZ par produit

CODE    ORDER_VALUE  ABC_CLASS  ABC_CLASS_BEFORE     ABC_CLASS_COUNT  ABC_CLASS_COUNT_SHARE  ABC_CLASS_SHARE      ABC_CLASS_POPULATION  ABC_CLASS_UNCLASSIFIED  XYZ  XYZ_CV  XYZ_MEAN                XYZ_STDDEV           XYZ_NEGATIVE_PERIODS  XYZ_PERIOD_START  XYZ_PERIOD_END  XYZ_PERIOD_COUNT  XYZ_COVERAGE_AS_OF    _DISPUTED
P-1000  1890         A          71.9355457510070976  4                36.3636363636363636    86.5547050487924110  11                    0                       Z    2.9896  105.0000000000000000    313.904621041346     0                     2026-07-27        2026-11-23      18                2026-12-01T23:00:00Z  0
P-1001  380.5        B          94.2896326182063452  2                18.1818181818181818    10.6780969412696546  11                    0                       Z    4.0000  22.3823529411764706     89.5294117647058824  0                     2026-08-03        2026-11-23      17                2026-12-01T23:00:00Z  0
P-1002  2200         A          54.9185349281882143  4                36.3636363636363636    86.5547050487924110  11                    0                       Z    4.0000  129.4117647058823529    517.647058823529     0                     2026-08-03        2026-11-23      17                2026-12-01T23:00:00Z  0
P-1003  90           C          98.1610025803976411  5                45.4545454545454545    2.7671980099379343   11                    0                       Z    4.0000  5.2941176470588235      21.1764705882352941  0                     2026-08-03        2026-11-23      17                2026-12-01T23:00:00Z  0
P-1004  77           C          98.8571530231493227  5                45.4545454545454545    2.7671980099379343   11                    0                       Z    3.8730  4.8125000000000000      18.6387323536231938  0                     2026-08-10        2026-11-23      16                2026-12-01T23:00:00Z  0
P-1005  15.75        C          99.8781736725184557  5                45.4545454545454545    2.7671980099379343   11                    0                       Z    4.0000  0.92647058823529411765  3.7058823529411765   0                     2026-08-03        2026-11-23      17                2026-12-01T23:00:00Z  0
P-1006  3000         A          31.7135201697988280  4                36.3636363636363636    86.5547050487924110  11                    0                       Z    3.8730  187.5000000000000000    726.184377413891     0                     2026-08-10        2026-11-23      16                2026-12-01T23:00:00Z  0
P-1008  4100         A          0                    4                36.3636363636363636    86.5547050487924110  11                    0                       Z    4.0000  241.1764705882352941    964.705882352941     0                     2026-08-03        2026-11-23      17                2026-12-01T23:00:00Z  0
P-1009  999.99       B          86.5547050487924110  2                18.1818181818181818    10.6780969412696546  11                    0                       Z    3.8730  62.4993750000000000     242.059038523372     0                     2026-08-10        2026-11-23      16                2026-12-01T23:00:00Z  0
P-1010  120          C          97.2328019900620657  5                45.4545454545454545    2.7671980099379343   11                    0                       Z    3.8730  7.5000000000000000      29.0473750965556266  0                     2026-08-10        2026-11-23      16                2026-12-01T23:00:00Z  0
P-1011  55           C          99.4527484019479836  5                45.4545454545454545    2.7671980099379343   11                    0                       Z    3.8730  3.4375000000000000      13.3133802525879955  0                     2026-08-10        2026-11-23      16                2026-12-01T23:00:00Z  0

  order_value: EUR
  abc_class_before: %
  abc_class_count_share: %
  abc_class_share: %
  xyz_mean: EUR
  xyz_stddev: EUR
  order_value = sum(amount), by code
  abc_class = pareto(order_value, bounds [80, 95], labels [A, B, C]) over every group, prior mass, null and ≤ 0 unclassified
  xyz = series of order_value by week of ordered_on (UTC): the 20 complete weeks before the sources' coverage, from the group's first week, a week with no row counting 0; class X when its cv (stddev / mean, to 4 decimals) is under 0.5, Y under 1, Z from 1; no class under 8 periods, with a mean of 0 or less, or a negative period
  data as of: 2026-12-01T23:00:00Z (held by acme-desk-orders-typed/default)
  computed 2026-12-28T14:40:28.139702Z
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

- an [Export on each publication](exports-metric.md#on-each-publication) of `[code, abc_class, xyz]` sends
  them to an ERP's import folder only when the exported classification changes;
- a [Process](processes-metrics.md#watch-a-metric) with `when: [xyz=Z]` decides when a product enters Z,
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
Error: API error 400: spec.over_time.xyz.preset: 'abc' is not a preset of over_time (xyz, sb)
```

### Bounds out of order

`bounds: [1, 0.5]` on `xyz`:

```
$ lm metric apply -f bounds.yaml
Error: API error 400: spec.over_time.xyz.bounds[1] must be greater than the one before: strictly increasing
```

Two bounds, X's then Y's, each between 0 and 100 with at most 4 decimals.

### An sb bound the adi never reaches

`bounds: [1, 0.49]` on `sb`: every adi is at least 1, so nothing would be smooth or erratic.

```
$ lm metric apply -f bounds.yaml
Error: API error 400: spec.over_time.sb.bounds[0] is an adi, at least 1 for every series: it must lie between 1 and 100, both excluded
```

Two bounds, the adi's then the cv2's, each with at most 4 decimals: the adi's between 1 and 100, the
cv2's between 0 and 100. They measure two things, so neither has to be above the other. A cv2 bound of
100, then a horizon of 6:

```
$ lm metric apply -f cv2.yaml
Error: API error 400: spec.over_time.sb.bounds[1] must lie between 0 and 100, both excluded
$ lm metric apply -f horizon.yaml
Error: API error 400: spec.over_time.sb.horizon: preset sb classes a series of at least 8 periods; a horizon of 6 never gives a class
```

### A season on a year

The manifest of [Over its season](#over-its-season), `period: { year: ordered_on }`:

```
$ lm metric apply -f year.yaml
Error: API error 400: spec.over_time.xyz.season: a year is never inside a season
```

### A season's months

`from` and `to` are whole months, 1 to 12, both given:

```
$ lm metric apply -f zero.yaml
Error: API error 400: spec.over_time.xyz.season.from must be a month, a whole number from 1 to 12
$ lm metric apply -f thirteen.yaml
Error: API error 400: spec.over_time.xyz.season.to must be a month, a whole number from 1 to 12
$ lm metric apply -f noto.yaml
Error: API error 400: spec.over_time.xyz.season.to is required
$ lm metric apply -f quoted.yaml
Error: API error 400: spec.over_time.xyz.season.from must be a month, a whole number from 1 to 12
```

`zero.yaml` declares `season: { from: 0, to: 9 }`, `thirteen.yaml` `{ from: 7, to: 13 }`, `noto.yaml`
`{ from: 7 }` and `quoted.yaml` `{ from: "7", to: 9 }`: a month in quotes is text, not a month.

### A season of twelve months

`season: { from: 1, to: 12 }`: every month is in it, so it is no season. Declare none.

```
$ lm metric apply -f twelve.yaml
Error: API error 400: spec.over_time.xyz.season covers the twelve months: that is no season, declare none
```

## Limits

- **A sum or a count.** An entry follows a measure that adds up period by period.
- **At most 4 entries**, each with its own period and horizon.
- **The rule, not the instant.** The definition and the chat say how the series is cut. The
  instant it was cut at is each result's: the `coverage` line, `materialization.coverageAsOf` over
  HTTP, and `<entry>_coverage_as_of` on every row. In the chat, the `metric:` line of a series
  column follows its rule with `; coverage <instant>`, the coverage of the generation the answer was read
  from, before the unit `lm` appends in brackets: `metric: X — <rule>; coverage <instant> (EUR)`.
- **Two presets, `xyz` and `sb`.** Their labels are fixed (X, Y, Z; smooth, erratic, intermittent,
  lumpy) and their minimum is 8 periods; only their bounds change.
- **The window is the last `horizon` periods,** or with a `season` the last `horizon` periods in season.
  A season is declared, in whole months: the hub does not tell whether a product is seasonal, and does
  not follow a moving date such as Easter.

## Reference

| | |
|---|---|
| **Declares** | `spec.over_time`: 1 to 4 entries, each `{ of: <measure>, period: { <unit>: <column> }, horizon: <n> }` |
| **`preset`** | `xyz`, with optional `bounds: [<x>, <y>]` (default `[0.5, 1]`); `sb`, with optional `bounds: [<adi>, <cv2>]` (default `[1.32, 0.49]`); either with a horizon of at least 8 |
| **`of`** | a `sum` or `count` measure of the metric |
| **`period`** | `day`, `week`, `month` or `year` of a date or timestamp column of the entity, in the entity's zone; a week starts on Monday |
| **`horizon`** | 1 to 104 complete periods; with a `season`, periods in season |
| **`season`** | optional `{ from: <1–12>, to: <1–12> }`, both months included, `from > to` across the new year; a week in the month of its Thursday; not on `year`, never the twelve months |
| **Needs** | `materialize: true`, and no time grain in `by` |
| **Adds** | `<entry>_mean`, `_stddev`, `_period_start`, `_period_end`, `_period_count`, `_coverage_as_of` |
| **`xyz` adds** | `<entry>` (the class) and `<entry>_cv` first, `<entry>_negative_periods` after the statistics |
| **`sb` adds** | `<entry>` (the class), `<entry>_adi` and `<entry>_cv2` first, `<entry>_negative_periods`, `_active_periods`, `_active_mean` and `_active_stddev` after the statistics |
| **Names** | each column of an entry differs from the measures, the keys, the other entries' columns and `_disputed`, and fits in 63 bytes |
| **`_disputed`** | also counts a group's rows whose `period` column the sources dispute: such a row may belong to another period |
| **Commands** | those of any [metric](metrics.md#reference) |
| **Edition** | Open. The chat (`lm ask`) needs Pro |

## See also

- [kind: Metric — count](metrics.md) — measures, `by`, and [Heavy metrics](metrics.md#heavy-metrics).
- [kind: Metric — position among peers](metrics-across.md) — each group's share, rank and ABC class.
- [Entities](../entities.md) — the `zone:` a period is read in.
- [HTTP API](../rag/http-api.md#metric-get-apimetricsname) — `overTime` in the definition,
  `coverageAsOf` in `materialization`.
