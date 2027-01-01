# Entities — readings

> A sensor writes one line per reading. Read its latest value, how much it moved, or how long it stayed above a limit.

| The question | The key |
|---|---|
| what does the room read? | [`latest_by`](#a-stream-of-readings-latest_by) |
| how much did it move in ten minutes? | [`previous`](#the-reading-before-previous) |
| how long was this lot too warm? | [`spans`](#time-in-a-condition-spans) |

Start with [Entities](entities.md) for the manifest. The files are the [demo desk](apps/demo-desk.md#landing-the-sources)'s.

## A stream of readings — `latest_by`

A sensor's gateway exports one line per reading: several lines per room, in the order they reached
it, not the order they were measured. The room has one CO₂ level: its latest reading by the time
the sensor took it. `latest_by` says which column that is:

```yaml
--8<-- "docs/apps/demo/sources/91-room-co2.yaml"
```

```yaml
--8<-- "docs/apps/demo/entities/85-room.yaml"
```

The first file:

```text
--8<-- "docs/apps/demo/data/room-co2.csv"
```

Put it in your tenant's folder ([where that is](apps/demo-desk.md#landing-the-sources)):

```bash
docker compose -f docker-compose.selfhost.yml cp docs/apps/demo/data/room-co2.csv hub:/tmp/drop/1/acme-desk/room-co2.csv
```

```
$ lm apply -f docs/apps/demo/sources/91-room-co2.yaml
Applied connector "acme-desk-room-co2" — 1 endpoint
$ lm connector run acme-desk-room-co2
run scheduled: bfe11182-c673-4562-8d05-5b4fb8ab3cb2
```

`lm connector run` does not wait for the run to end. **Here and in the examples below, wait until `lm run list` reads
`Completed`** before the next command:

```
$ lm entity apply -f docs/apps/demo/entities/85-room.yaml
Applied entity "DeskRoom" → connector."v_deskroom"
$ lm entity get DeskRoom
ROOM   CO2_PPM  MEASURED_AT           _CONFLICTS
R-101  950      2026-12-09T09:05:00Z  {}
R-102  600      2026-12-09T09:04:00Z  {}
```

A reading taken at 09:02 reaches the gateway late, after the 09:05 one:

```text
--8<-- "docs/apps/demo/data/room-co2-late.csv"
```

```bash
docker compose -f docker-compose.selfhost.yml cp docs/apps/demo/data/room-co2-late.csv hub:/tmp/drop/1/acme-desk/room-co2.csv
```

```
$ lm connector run acme-desk-room-co2
run scheduled: 0f14a3ac-08b5-474b-be2b-f6ca0722f297
$ lm entity get DeskRoom
ROOM   CO2_PPM  MEASURED_AT           _CONFLICTS
R-101  950      2026-12-09T09:05:00Z  {}
R-102  600      2026-12-09T09:04:00Z  {}
```

R-101 still reads 950: the 09:02 reading is older. The next one, 09:10, is newer:

```text
--8<-- "docs/apps/demo/data/room-co2-next.csv"
```

```bash
docker compose -f docker-compose.selfhost.yml cp docs/apps/demo/data/room-co2-next.csv hub:/tmp/drop/1/acme-desk/room-co2.csv
```

```
$ lm connector run acme-desk-room-co2
run scheduled: 842e8a8a-6311-4a22-af4e-e5521c2efd68
$ lm entity get DeskRoom
ROOM   CO2_PPM  MEASURED_AT           _CONFLICTS
R-101  1010     2026-12-09T09:10:00Z  {}
R-102  600      2026-12-09T09:04:00Z  {}
```

- **Per match key**, the source keeps its one row of the greatest `latest_by`. Its other columns
  come from that row, never from an older one: a reading without a value is a reading without a
  value.
- **Whatever run brought it.** A re-run that brings only the late line does not make it the
  latest: every line the source holds is an observation.
- **A tie** (two readings of one instant) keeps one of them, the same at every read.
- **One stream, one source.** A room fusing its CO₂ readings and its occupancy events takes one
  source for each, each with its own `latest_by`.
- **A Process on the Entity** reads the latest reading: a late, older one landing changes nothing.
- **A wrong instant stays the latest.** A reading dated 19:05 by mistake stays the room's until a
  reading after 19:05 comes: the source keeps every line it read. Correct it at the source with a
  reading of its own, or on a source kept by its key (a REST `unique_key`), whose line is replaced.
- **Every line is ranked.** A stream that grows without end makes `lm entity get` of the whole
  Entity slower; a read of one room stays fast.
- **A date, a timestamp or a number.** A text would order `9:05` after `10:00`; it is refused at
  apply. So is `latest_by` on another Entity's view `v_…`, with a `resolution:`, or on a column
  the source does not map.

```
$ lm entity apply -f docs/apps/demo/entities/86-refused-latest-by-text.yaml
Error: API error 400: source 't_acme_desk_room_co2' keeps its latest row by 'room', which is neither a date, a timestamp nor a number: latest_by orders as time does — type it at the door (parse-date, parse-number)
```

## The reading before — `previous`

A latest reading says where a value is, not how it moved. A compressor's maintenance rule reads a
change: over 10 minutes, the pressure rose by 0.5 bar while the flow fell by 20 m³/h — a filter
clogging downstream. `previous` keeps, beside the latest packet, the one taken a window before it:

```yaml
--8<-- "docs/apps/demo/sources/88-compressors.yaml"
```

```yaml
--8<-- "docs/apps/demo/sources/89-compressor-telemetry.yaml"
```

```yaml
--8<-- "docs/apps/demo/entities/89-compressor.yaml"
```

The register holds one line, `C-2,10,0.5,20`. The telemetry, one packet every five minutes:

```text
--8<-- "docs/apps/demo/data/telemetry.csv"
```

```bash
docker compose -f docker-compose.selfhost.yml exec hub mkdir -p /tmp/drop/1/acme-plant
docker compose -f docker-compose.selfhost.yml cp docs/apps/demo/data/compressors.csv hub:/tmp/drop/1/acme-plant/compressors.csv
docker compose -f docker-compose.selfhost.yml cp docs/apps/demo/data/telemetry.csv hub:/tmp/drop/1/acme-plant/telemetry.csv
for n in 88-compressors 89-compressor-telemetry; do lm apply -f docs/apps/demo/sources/$n.yaml; done
for n in compressors telemetry; do lm connector run acme-plant-$n; done
```

Once both runs read `Completed` in `lm run list`:

```console
$ lm entity apply -f docs/apps/demo/entities/89-compressor.yaml
Applied entity "PlantCompressor" → connector."v_plantcompressor"
$ lm entity get PlantCompressor
ASSET  WINDOW_MINUTES  RISE_BAR  FLOW_DROP  PRESSURE_BAR  FLOW_M3H  MEASURED_AT           PRESSURE_BAR_BEFORE  FLOW_M3H_BEFORE  MEASURED_AT_BEFORE    PRESSURE_RISE  FLOW_FALL  _CONFLICTS
C-2    10              0.5       20         5.9           140       2026-12-09T14:33:00Z  5.5                  151              2026-12-09T14:23:00Z  0.4            11         {}
```

The latest packet, 14:33, against the one of 14:23. The next packet lands:

```text
C-2,6.2,128,2026-12-09 14:38:00
```

```bash
docker compose -f docker-compose.selfhost.yml cp docs/apps/demo/data/telemetry-next.csv hub:/tmp/drop/1/acme-plant/telemetry.csv
```

```console
$ lm connector run acme-plant-telemetry
run scheduled: a46c3e2f-1d44-48e9-9c0a-861a1064a82d
$ lm entity get PlantCompressor
ASSET  WINDOW_MINUTES  RISE_BAR  FLOW_DROP  PRESSURE_BAR  FLOW_M3H  MEASURED_AT           PRESSURE_BAR_BEFORE  FLOW_M3H_BEFORE  MEASURED_AT_BEFORE    PRESSURE_RISE  FLOW_FALL  _CONFLICTS
C-2    10              0.5       20         6.2           128       2026-12-09T14:38:00Z  5.6                  150              2026-12-09T14:28:00Z  0.6            22         {}
```

- **The reading before** is the source's row of the greatest `latest_by` at or before the latest
  minus the window — by event time, as the latest is. A packet landing late, older than the one
  before, changes nothing.
- **Each column the source maps**, but the match key, comes again as `<column>_before`, from that
  one row. The name must be free among the Entity's columns, and at most 63 characters long (an
  accented letter counts as two).
- **A column's unit and its `observed_at`** carry over: `pressure_bar_before` is in bar, measured
  at `measured_at_before`. A `columns.<column>_before` of its own replaces them.
- **None is unknown, never zero:** no reading that old, a row with no window, or a window of zero
  or less, or longer than a century, leaves every `_before` column empty, and a formula over it
  empty. With its first packet only, `C-2,5.5,152,2026-12-09 14:18:00`, the compressor reads:

```console
$ lm entity get PlantCompressor
ASSET  WINDOW_MINUTES  RISE_BAR  FLOW_DROP  PRESSURE_BAR  FLOW_M3H  MEASURED_AT           PRESSURE_BAR_BEFORE  FLOW_M3H_BEFORE  MEASURED_AT_BEFORE  PRESSURE_RISE  FLOW_FALL  _CONFLICTS
C-2    10              0.5       20         5.5           152       2026-12-09T14:18:00Z                                                                                      {}
```

- **The window** is written (`10m`, `2h`, `1d`: days of 24 hours) or read from a number column of
  the row: fused, joined, or a metric's value — never a formula.
- **A Process** reads the change as any column. The clogging rule, one line per limit:

```yaml
--8<-- "docs/apps/demo/processes/88-compressor-clogging.yaml"
```

```console
$ lm inbox --process compressor-clogging
ID  WHEN      PROCESS              MESSAGE                                                ENTITY_KEY
8   just now  compressor-clogging  C-2: +0.6 bar and -22 m3/h since 2026-12-09T14:28:00Z  C-2
$ lm inbox get 8
DECISION   8 · compressor-clogging · 2026-12-12 18:43 · open
MESSAGE    C-2: +0.6 bar and -22 m3/h since 2026-12-09T14:28:00Z
KEY        C-2
READ       rise_bar: 0.5 bar
           flow_drop: 20 m3/h
           asset: C-2
           measured_at_before: 2026-12-09T14:28:00Z
           pressure_bar: 6.2 bar · observed 2026-12-09 15:38
           pressure_bar_before: 5.6 bar · observed 2026-12-09 15:28
           flow_m3h: 128 m3/h · observed 2026-12-09 15:38
           flow_m3h_before: 150 m3/h · observed 2026-12-09 15:28
DATA AS OF 2026-12-12 18:43 (held by acme-plant-compressors/default)
COMPOSED   pressure_rise: 0.6 bar  (formula(pressure_bar - pressure_bar_before); pressure_bar ← the row; pressure_bar_before ← the row)
           flow_fall: 22 m3/h  (formula(flow_m3h_before - flow_m3h); flow_m3h_before ← the row; flow_m3h ← the row)
```

  It decides at 14:38, when both moved past their limits; at 14:33, +0.4 bar and −11 m³/h, it
  stays silent. The decision reads both packets, each with its unit and when it was measured
  (`lm` shows the instant in its own time zone).

- **Each subject's rows are read by its key.** A read of one compressor reads its own packets; a
  read of the whole Entity reads each compressor's. The Process's apply names the index the hub
  builds for it:

```console
$ lm process apply -f docs/apps/demo/processes/88-compressor-clogging.yaml
Applied process "compressor-clogging" → table connector.v_plantcompressor, emits decision.compressor-clogging
warning: managed index on connector.t_acme_plant_compressors is pending; Entity Process reads may be slower until it is ready
warning: managed index on connector.t_acme_plant_telemetry is pending; Entity Process reads may be slower until it is ready
```

- **Refused at apply:** `previous` without `latest_by` (there is no latest to count back from),
  with `previous`, a `latest_by` that is a number, a duration out of its grammar or written longer
  than a century, a window column that is text or not a column of the row, and a `_before` name
  already taken.

```console
$ lm entity apply -f docs/apps/demo/entities/84-refused-previous-without-latest-by.yaml
Error: API error 400: source 't_acme_plant_telemetry' keeps a previous reading without latest_by: the reading before is counted back from the latest by event time
```

## Time in a condition: `spans`

A cold room's door stays open: the room climbs above 6 °C from 10:16 to 10:41. The quality team
owes a review to each lot that was inside while it was above its product's maximum, for longer
than the product tolerates — not to the whole room. A span reads, for each lot, the room's
readings from the lot's `loaded_at` to its `unloaded_at`:

```yaml
--8<-- "docs/apps/demo/sources/86-cold-lots.yaml"
```

```yaml
--8<-- "docs/apps/demo/sources/87-cold-room-readings.yaml"
```

```yaml
--8<-- "docs/apps/demo/entities/83-cold-lot.yaml"
```

The lots, and the room's readings up to 10:31, in the file the platform exported at 10:32. The hub
dates a `csv-file` source by the time its file was written: the readings are "data as of" 10:32.

```text
--8<-- "docs/apps/demo/data/lots.csv"
```

```text
--8<-- "docs/apps/demo/data/room-temp.csv"
```

Copy both, and date the readings' file: without the `touch`, the hub takes the time of your copy, and the
minutes below differ.

```bash
docker compose -f docker-compose.selfhost.yml exec hub mkdir -p /tmp/drop/1/acme-cold
docker compose -f docker-compose.selfhost.yml cp docs/apps/demo/data/lots.csv hub:/tmp/drop/1/acme-cold/lots.csv
docker compose -f docker-compose.selfhost.yml cp docs/apps/demo/data/room-temp.csv hub:/tmp/drop/1/acme-cold/room-temp.csv
docker compose -f docker-compose.selfhost.yml exec -u root hub env TZ=UTC touch -t 202612091032 /tmp/drop/1/acme-cold/room-temp.csv
for n in 86-cold-lots 87-cold-room-readings; do lm apply -f docs/apps/demo/sources/$n.yaml; done
for n in lots room-temp; do lm connector run acme-cold-$n; done
```

Once both runs read `Completed` in `lm run list`:

```console
$ lm entity apply -f docs/apps/demo/entities/83-cold-lot.yaml
Applied entity "ColdLot" → connector."v_coldlot"
$ lm entity get ColdLot
LOT    ASSET  PRODUCT      LOADED_AT             UNLOADED_AT           MAX_C  TOLERANCE_MINUTES  EXPOSED_MINUTES  EXPOSED_FROM          EXPOSED_TO            EXPOSED_GAP_MINUTES  _CONFLICTS
L-101  CR-1   yoghurts     2026-12-09T09:00:00Z                        6      15                 16               2026-12-09T10:16:00Z  2026-12-09T10:31:00Z  60                   {}
L-102  CR-1   minced meat  2026-12-09T09:58:00Z  2026-12-09T10:18:00Z  4      0                  2                2026-12-09T10:16:00Z  2026-12-09T10:16:00Z  2                    {}
L-103  CR-1   apples       2026-12-09T09:00:00Z                        12     120                0                                                            60                   {}
L-104  CR-1   minced meat  2026-12-09T10:48:00Z                        4      0                                                                                                    {}
L-105  CR-1   minced meat  2026-12-09T09:40:00Z  2026-12-09T10:05:00Z  4      0                  0                                                            20                   {}
```

Four columns per span, named after it:

- **`exposed_minutes`**: the time a reading in `when` held within the lot's interval. L-102 left at
  10:18: the 10:16 reading held 2 of its minutes. L-101 counts 16: 10:16 to 10:32, the 10:31 reading
  holding until what the export attests.
- **`exposed_from`, `exposed_to`**: the first and the last reading counted.
- **`exposed_gap_minutes`**: the time no reading with a value covers. L-101 was in from 09:00,
  the room's first reading is 10:00: 60 minutes nobody measured. A gap is never in the condition:
  `exposed_minutes` counts only what a reading covers.
- **L-104 is empty, not 0:** it came in at 10:48, and the readings are known up to 10:32 only.
  Nothing was observed while it was inside: it is unknown, not cleared. Once the later readings
  land, it reads 0 below.

The rest of the readings land, in the platform's export of 10:57:

```text
CR-1,9.0,2026-12-09 10:36:00
CR-1,5.0,2026-12-09 10:41:00
CR-1,3.9,2026-12-09 10:46:00
CR-1,3.6,2026-12-09 10:51:00
CR-1,3.6,2026-12-09 10:56:00
```

```bash
docker compose -f docker-compose.selfhost.yml cp docs/apps/demo/data/room-temp-1057.csv hub:/tmp/drop/1/acme-cold/room-temp.csv
docker compose -f docker-compose.selfhost.yml exec -u root hub env TZ=UTC touch -t 202612091057 /tmp/drop/1/acme-cold/room-temp.csv
lm connector run acme-cold-room-temp
```

Once the run reads `Completed`:

```console
$ lm entity get ColdLot
LOT    ASSET  PRODUCT      LOADED_AT             UNLOADED_AT           MAX_C  TOLERANCE_MINUTES  EXPOSED_MINUTES  EXPOSED_FROM          EXPOSED_TO            EXPOSED_GAP_MINUTES  _CONFLICTS
L-101  CR-1   yoghurts     2026-12-09T09:00:00Z                        6      15                 25               2026-12-09T10:16:00Z  2026-12-09T10:36:00Z  60                   {}
L-102  CR-1   minced meat  2026-12-09T09:58:00Z  2026-12-09T10:18:00Z  4      0                  2                2026-12-09T10:16:00Z  2026-12-09T10:16:00Z  2                    {}
L-103  CR-1   apples       2026-12-09T09:00:00Z                        12     120                0                                                            60                   {}
L-104  CR-1   minced meat  2026-12-09T10:48:00Z                        4      0                  0                                                            0                    {}
L-105  CR-1   minced meat  2026-12-09T09:40:00Z  2026-12-09T10:05:00Z  4      0                  0                                                            20                   {}
```

- **A reading holds until the next one**, at most `at_most`. Past it, the time is a gap.
- **The latest reading holds until the readings' ["data as of"](apps/metrics.md#what-data-as-of-tells-you)**:
  what the last run of their connector attests. A `csv-file` source attests its file's write time; a
  REST or database source, its run's start. That is why L-101 read 16 at 10:32, and 25 once the
  later readings came. A reading dated after it holds nothing yet.
- **Before the readings' first run**, the latest reading holds nothing. Its minutes count once a
  later reading makes them sure.
- **A second connector filling the same readings table:** until its first run, the latest reading
  counts no minutes. A lot just past its tolerance can drop below it and rise again.
- **The interval** runs from `from` to `to`, two timestamps of the row.
    - Without a `to` (a lot still in), it runs as far as the latest reading holds.
    - A `to` still to come: the time not read yet counts as gap.
    - No span at all — unknown, never a zero nor a gap — for a row with no `from`, a `to` before
      its `from`, no value in the column `when` reads (`{max_c}`), or no `to` and no reading
      holding past its `from` yet.
- **`when`** compares one column of a reading with a number (`temperature_c>8`) or with a column of
  the row in braces (`{max_c}`), with `>`, `>=`, `<`, `<=` or `=`. A reading without a value is
  neither in nor out of the condition: its time is a gap.
- **The readings of a row** are those whose `on` column equals the row's: two texts or two numbers
  as they are. Their `at` is a timestamp; a timestamp without a time zone reads as UTC. A date is
  refused: a span counts minutes, a date is a day — that is [`durations`](entities-delays.md#a-delay-in-days-durations).
- **When they change:** a reading lands, a run of the readings ends, or the row changes.

A reading taken at 10:33 reaches the platform late. It lands in the export of 11:02, after the
10:57 one:

```text
CR-1,5.5,2026-12-09 10:33:00
```

```bash
docker compose -f docker-compose.selfhost.yml cp docs/apps/demo/data/room-temp-1102.csv hub:/tmp/drop/1/acme-cold/room-temp.csv
docker compose -f docker-compose.selfhost.yml exec -u root hub env TZ=UTC touch -t 202612091102 /tmp/drop/1/acme-cold/room-temp.csv
```

```console
$ lm connector run acme-cold-room-temp
run scheduled: d1e30794-00df-4c6a-982c-f1274487c02d
```

Once the run reads `Completed`:

```console
$ lm entity get ColdLot
LOT    ASSET  PRODUCT      LOADED_AT             UNLOADED_AT           MAX_C  TOLERANCE_MINUTES  EXPOSED_MINUTES  EXPOSED_FROM          EXPOSED_TO            EXPOSED_GAP_MINUTES  _CONFLICTS
L-101  CR-1   yoghurts     2026-12-09T09:00:00Z                        6      15                 22               2026-12-09T10:16:00Z  2026-12-09T10:36:00Z  60                   {}
L-102  CR-1   minced meat  2026-12-09T09:58:00Z  2026-12-09T10:18:00Z  4      0                  2                2026-12-09T10:16:00Z  2026-12-09T10:16:00Z  2                    {}
L-103  CR-1   apples       2026-12-09T09:00:00Z                        12     120                0                                                            60                   {}
L-104  CR-1   minced meat  2026-12-09T10:48:00Z                        4      0                  0                                                            0                    {}
L-105  CR-1   minced meat  2026-12-09T09:40:00Z  2026-12-09T10:05:00Z  4      0                  0                                                            20                   {}
```

- **A late reading corrects the minutes.** 5.5 °C is not above L-101's 6 °C. The 10:31 reading
  now holds until 10:33, not 10:36: L-101 reads 22, not 25.

### Watch it with a process

```yaml
--8<-- "docs/apps/demo/processes/89-cold-lot-exposed.yaml"
```

Applied before the door opened:

```console
$ lm process apply -f docs/apps/demo/processes/89-cold-lot-exposed.yaml
Applied process "cold-lot-exposed" → table connector.v_coldlot, emits decision.cold-lot-exposed
warning: managed index on connector.t_acme_cold_lots is pending; Entity Process reads may be slower until it is ready
```

It decides once for each lot exposed beyond its own tolerance, here after the run of 10:32:

```console
$ lm inbox --process cold-lot-exposed
ID  WHEN  PROCESS           MESSAGE                                                                                                             ENTITY_KEY
12  1min  cold-lot-exposed  L-101 (yoghurts): 16 min above 6 °C, from the reading of 2026-12-09T10:16:00Z to the one of 2026-12-09T10:31:00Z    L-101
11  1min  cold-lot-exposed  L-102 (minced meat): 2 min above 4 °C, from the reading of 2026-12-09T10:16:00Z to the one of 2026-12-09T10:16:00Z  L-102
```

- **Both were decided at the 10:32 run**: L-102 had left, and L-101 had passed its 15 minutes —
  16, by what the export attests. A decision says what was sure when it was made: the later
  readings bring L-101 to 25, and decide nothing again. L-103 (apples, 12 °C), L-104 (put in at
  10:48) and L-105 (gone at 10:05) owe nothing.
- **A lot is decided within about a minute** of the run that made its exposure sure, even when
  that run brought no new reading.
- **A new reading re-evaluates every row of its room**, as a change in a joined table does.
- **Another span** (one added, removed or changed) raises no decision itself. The processes on the
  entity decide from the next change of a row.

### Its refusals

Each names the span and its key. Nothing is applied.

```console
$ lm entity apply -f docs/apps/demo/entities/82-refused-span-when.yaml
Error: API error 400: spans.exposed.when: 'temperature_c > max_c' is not a condition on a reading — write column>number or column>{column of the row} (>, >=, <, <=, =)
```

The others:

- `sources[0] maps 'exposed_minutes', a span of ColdLot, …: an Entity does not read another's spans yet`:
  declare the span on the entity that needs the minutes. A join on `v_coldlot` is refused the same way.
- `spans.<name>.readings: '…' is another Entity's view — a span reads a table a connector writes`.
- `spans.<name>.on: one column of the row, equal to one of the readings`, or `'…' is not a column
  the sources fuse`.
- `spans.<name>.at_most: '…' — write a duration such as 15m, 2h or 1d`.
- `spans.<name>.from: '…' is not a column of the entity`, `spans.<name>: from and to are the same
  column`.
- `spans.<name>.when: '…' is not a column of the row`; at apply, `… is a text column of <table> — a
  reading is compared as a number`, `spans.<name>.at: … is not a timestamp of <table>`, and
  `spans.<name>: … is a date, not an instant of the row — a span counts minutes between two
  timestamps`.
- `spans.<name>: '<name>_minutes' collides (case-insensitively) with another column of the
  entity`; `spans: '…' is not a span name (…)`: at most 51 characters.
- `spans.<name> is required to carry readings, on, at, at_most, from and when — … is missing`;
  `spans.<name>.<key> is not a key of a span (…)`; `spans: at most 8 spans`.

## See also

- [Processes — time](apps/processes-time.md) — decide when a sensor goes silent, or once a limit has been passed for a while
