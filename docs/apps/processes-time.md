# Processes — time

> Decide because time passes: a detector that went silent, a room above its limit for half an hour, a reading too old to judge.

Start with [Processes](processes.md) for the manifest.

**After each run, wait for its decisions** before you read the inbox: `lm run get ID --wait-evaluated`
([why](processes.md#wait-for-a-runs-decisions)). The screens leave it out.

!!! note "Write the files with your own times"
    These examples read the clock, so their files do not ship. Each one is printed below: save it in
    [your tenant's folder](demo-desk.md#landing-the-sources), under the name its connector reads, with times a few minutes old.

| The question | The gesture |
|---|---|
| has it been silent for too long? | [compare a date with `now`](#a-condition-that-reads-the-clock) |
| has it lasted long enough to matter? | [`hold`](#held-for-a-duration) |
| is the last reading still worth judging? | [`valid_for`, on the entity](#a-reading-too-old-to-judge) |

## A condition that reads the clock

A reading can grow old without changing. A detector that stops beating sends nothing: no new value
says it went silent. A condition can compare a date or a timestamp with the clock: `now`, moved by a
duration. The process then decides when the clock crosses the line, with no source run.

The warehouse's fire detectors land from a CSV, `acme-desk/detectors.csv`: each one's last heartbeat
and how often it must beat. The fire panel stays the authority on alarms: the file only says when each
detector last spoke.

```yaml
--8<-- "docs/apps/demo/sources/93-detectors.yaml"
```

```yaml
--8<-- "docs/apps/demo/processes/80-detector-silent.yaml"
```

`{heartbeat_minutes}` is each detector's own period, read from its row. The file is written at 20:03,
UTC:

```text
detector,zone,last_seen,heartbeat_minutes
DET-01,Z-14,2026-12-11 20:02:04,2
DET-02,Z-14,2026-12-11 20:02:04,60
DET-03,Z-15,2026-12-11 17:03:04,60
```

```
$ lm apply -f docs/apps/demo/sources/93-detectors.yaml
Applied connector "acme-desk-detectors" — 1 endpoint
$ lm connector run acme-desk-detectors
run scheduled: 0a7da691-65ab-43a5-bb09-ab17f1bc2511
```

Once the run reads `Completed` in `lm run list`:

```
$ lm process apply -f docs/apps/demo/processes/80-detector-silent.yaml
Applied process "detector-silent" → table connector.t_acme_desk_detectors, emits decision.detector-silent
warning: This table has no declared key. Each changed version is observed as a new row and may decide again. Watch an Entity matched on the document's key, or declare pk_columns on a jdbc-generic connector, for stable entry semantics.
$ lm inbox --process detector-silent
ID  WHEN  PROCESS  MESSAGE  ENTITY_KEY
```

DET-03 has been silent for three hours: it is the starting point, and decides nothing. DET-01 must
beat every 2 minutes. At 20:04:04 its last heartbeat is 2 minutes old. No file comes. Less than a
minute later:

```
$ lm inbox --process detector-silent
ID  WHEN      PROCESS          MESSAGE                                                                                             ENTITY_KEY
3   just now  detector-silent  Détecteur DET-01 (zone Z-14) muet depuis 2026-12-11T20:02:04Z — couverture de la zone non attestée  DET-01
```

A minute later, DET-01 is still silent: nothing more.

```
$ lm inbox --process detector-silent
ID  WHEN  PROCESS          MESSAGE                                                                                             ENTITY_KEY
3   1min  detector-silent  Détecteur DET-01 (zone Z-14) muet depuis 2026-12-11T20:02:04Z — couverture de la zone non attestée  DET-01
$ lm process list
NAME             ON                               EMIT                      ENABLED  STATE
detector-silent  connector.t_acme_desk_detectors  decision.detector-silent  true     observing
```

At 20:06, DET-01 beats again: the file says `DET-01,Z-14,2026-12-11 20:06:12,2`. The run lands it, and
nothing decides: a fresh heartbeat is outside, and re-arms the detector.

At 20:08:12, its heartbeat is 2 minutes old again. Less than a minute later, it decides once more:

```
$ lm inbox --process detector-silent
ID  WHEN      PROCESS          MESSAGE                                                                                             ENTITY_KEY
7   just now  detector-silent  Détecteur DET-01 (zone Z-14) muet depuis 2026-12-11T20:06:12Z — couverture de la zone non attestée  DET-01
3   4min      detector-silent  Détecteur DET-01 (zone Z-14) muet depuis 2026-12-11T20:02:04Z — couverture de la zone non attestée  DET-01
```

DET-02 beats every hour: it is not late yet. One decision when the detector goes silent, none while
it stays so.

- **The forms.** `now`, `now-12h`, `now+3d`, `now-{column}h`. Units: `m` minutes, `h` hours, `d`
  days of 24 hours. A written number is whole: write `90m`, not `1.5h`. A `{column}` holds any
  number, `1.5` included, and must be a number column of the table.
- **Operators.** `<`, `<=`, `>`, `>=`. `=` and `~` read `now` as the text `now`. On a date or a
  timestamp, `=now` is refused: an instant is never equal to now.
- **The left column** is a date or a timestamp. A date is read as midnight UTC.
- **Empty values.** An empty timestamp, or an empty `{column}`, says nothing: the subject keeps
  where it was, as for any [empty value](processes.md#decided-on-entry). A detector that never beat does not enter.
- **Which time.** The time the row carries, never the time it landed: a heartbeat measured at 20:02
  and loaded at 20:05 is 3 minutes old at 20:05. The hub's own clock reads it. A source whose clock
  is wrong moves every judgement.
- **When it decides.** A decision lands within about a minute after the clock crosses the line. On
  a large table, set `lumnik.process.clock-sweep.every` longer
  ([Scheduled jobs](../operations/observability.md)).
- **No incident at apply.** A row already past the line when you apply the process is its starting
  point, as for any condition.
- **In a table of bands,** a clock line is a line like the others.
- **A reading too old to judge** is not a band: the Entity says how long it stays valid, and past
  that no line reads its last value. [A reading too old to judge](#a-reading-too-old-to-judge).

- **On a metric,** the clock is refused: a process on a metric decides when a result is published,
  not as time passes. Watch the rows of an Entity instead.
- **Refused at apply:** a clock against a column that is not a date or a timestamp.

  ```
  $ lm process apply -f docs/apps/demo/processes/81-refused-clock-on-text.yaml
  Error: API error 400: when: 'zone<now-1h' reads the clock, and zone is a text column — the clock compares a date or a timestamp
  ```

## Held for a duration

`hold` makes a process wait: its `when` must hold **continuously** for the duration before it
decides. A room whose CO₂ stays above 1000 ppm decides; a short peak owes nothing. The rooms are
`DeskRoom`'s, with their latest reading ([A stream of readings](../entities-readings.md#a-stream-of-readings-latest_by)):

```yaml
--8<-- "docs/apps/demo/processes/86-room-stale-air-held.yaml"
```

The process is applied on the first three readings. R-101 and R-102 then go above 1000 ppm; R-102
is back under it a minute later. Each run lands the file as it is then. The first run:

```text
room,co2_ppm,measured_at
R-101,800,2026-12-09 09:00:00
R-101,950,2026-12-09 09:05:00
R-102,600,2026-12-09 09:04:00
R-101,1010,2026-12-09 09:10:00
R-102,1040,2026-12-09 09:11:00
```

The second run, one more line:

```text
R-102,900,2026-12-09 09:12:00
```

Right after the runs, nothing; three minutes later, R-101 only:

```console
$ lm process apply -f docs/apps/demo/processes/86-room-stale-air-held.yaml
Applied process "room-stale-air-held" → table connector.v_deskroom, emits decision.room-stale-air-held
warning: managed index on connector.t_acme_desk_room_co2 is pending; Entity Process reads may be slower until it is ready
$ lm connector run acme-desk-room-co2
run scheduled: 3d842b78-2981-4fa2-9d0b-23b37b8dd954
$ lm inbox --process room-stale-air-held
ID  WHEN  PROCESS  MESSAGE  ENTITY_KEY
$ lm connector run acme-desk-room-co2
run scheduled: 2cac7ff8-a832-47ef-a18f-6bb80703f2dd
$ lm inbox --process room-stale-air-held
ID  WHEN  PROCESS  MESSAGE  ENTITY_KEY
$ lm inbox --process room-stale-air-held
ID  WHEN      PROCESS              MESSAGE                                                                                                ENTITY_KEY
18  just now  room-stale-air-held  R-101: CO₂ above 1000 ppm since 2026-12-13T11:52:44.115519Z — 1010 ppm, measured 2026-12-09T09:10:00Z  R-101
```

- **The duration:** `30m`, `2h`, `1d`, or a number column of the row, `"{hold_minutes}m"`: each
  subject its own. A row whose column is empty, or holds zero or less, cannot count it: the row is
  unknown for the process, and the hold breaks.
- **Since when:** the instant **the hub** first saw the subject inside — a run's evaluation, on the
  hub's clock — not the time the reading was taken. Above, `since 2026-12-13T11:52:44.115519Z` is when the
  first run read the 09:10 reading. `{held_since}` names it in the message.
- **When it decides:** at the first evaluation once the duration is spent: a run that changes the
  row, or the clock's pass, about once a minute. With no new reading, it decides at the clock's pass.
- **Leaving, or an unknown value,** before the duration owes nothing, and the next entry counts
  from zero. A value [too old to judge](#a-reading-too-old-to-judge) is unknown: it breaks the hold.
- **The starting point:** a subject already inside when the process is applied stays silent, as
  [on entry](processes.md#decided-on-entry), whatever the duration.
- **Once decided:** silence while it stays inside; leaving re-arms.
- **Applied again:** with another duration, a subject holding keeps its start and is judged by the new
  duration. Adding or removing `hold` reads every subject again, silently: the
  [starting point](processes.md#decided-on-entry) of the new rule.
- **`{held_since}`** is the process's word: a column of the row with that name is not read by the message.
- **Not with** `spec.bands` (a table decides on each rise), nor on a metric.
- **Refused:** anything else than minutes, hours or days, zero, or a column that is not a number:

  ```console
  $ lm process apply -f docs/apps/demo/processes/87-refused-hold-seconds.yaml
  Error: API error 400: spec.hold must be a duration: 30m, 2h, 1d or {column}m — minutes, hours or days
  ```

## A reading too old to judge

A probe that stops reporting leaves its last value behind. Judged on it, a basin can look fine
when nobody knows, or look unsafe on yesterday's figure. The Entity says how long a reading stays
valid, counted from when it was measured — `valid_for` in
[the basin's Entity](processes.md#what-a-decision-on-a-row-cites):

```yaml
free_chlorine: { label: "Chlore libre", unit: mg/L, observed_at: measured_at, valid_for: 12h }
```

Past 12 hours, no process line reads B-1's free chlorine: the line says nothing, and the basin
keeps where it was, as for an [empty value](processes.md#decided-on-entry). « Not attested » is said by a
process of its own, which reads the clock:

```yaml
--8<-- "docs/apps/demo/processes/83-basin-not-attested.yaml"
```

The technician enters a reading taken this morning with a test kit: B-1 at 0.4 mg/L, measured 13
hours ago, below its minimum of 1.

```text
basin,free_chlorine,free_chlorine_unit,measured_at,chlorine_min
B-1,0.4,mg/L,2026-12-11 09:36:03,1.0
B-2,0.3,mg/L,2026-12-11 22:32:03,0.5
```

```
$ lm connector run acme-desk-basins
run scheduled: 7576f152-8f80-4ae2-b79e-a13b3e35727d
$ lm inbox --process basin-low-chlorine
ID  WHEN      PROCESS             MESSAGE                                                  ENTITY_KEY
7   just now  basin-low-chlorine  Bassin B-2 : chlore libre 0.3 mg/L, sous le minimum 0.5  B-2
$ lm inbox --process basin-not-attested
ID  WHEN      PROCESS             MESSAGE                                                                       ENTITY_KEY
12  just now  basin-not-attested  Bassin B-1 : chlore libre non attesté — dernière mesure 2026-12-11T09:36:03Z  B-1
```

B-1's low chlorine is not judged on a reading that old: `basin-low-chlorine` stays silent, and
`basin-not-attested` speaks. Then the probe reports again, still 0.4 mg/L:

```text
basin,free_chlorine,free_chlorine_unit,measured_at,chlorine_min
B-1,0.4,mg/L,2026-12-11 22:35:07,1.0
B-2,0.3,mg/L,2026-12-11 22:32:07,0.5
```

```
$ lm connector run acme-desk-basins
run scheduled: 04b8c2ff-77da-403a-91af-d3c560505b9d
$ lm inbox --process basin-low-chlorine
ID  WHEN      PROCESS             MESSAGE                                                  ENTITY_KEY
17  just now  basin-low-chlorine  Bassin B-1 : chlore libre 0.4 mg/L, sous le minimum 1    B-1
7   just now  basin-low-chlorine  Bassin B-2 : chlore libre 0.3 mg/L, sous le minimum 0.5  B-2
$ lm process list
NAME                ON                     EMIT                         ENABLED  STATE
basin-low-chlorine  connector.v_deskbasin  decision.basin-low-chlorine  true     observing
basin-not-attested  connector.v_deskbasin  decision.basin-not-attested  true     observing
```

B-1 was outside before its reading went stale. Its first fresh reading is judged from there: it
enters, and decides.

- **Which band.** While a reading is too old, the subject keeps its band, whatever the last value
  says. A basin inside stays inside, silent, through its silence and its return. One outside that
  comes back inside decides.
- **At apply.** A reading already too old when the process is applied: the basin starts unknown,
  and its first fresh reading is where it starts, silently, as for an
  [empty value](processes.md#decided-on-entry).
- **The forms.** `12h`, `90m`, `2d`, or `{column}h`: each subject's own number of units, a number
  column of the Entity. Units: `m`, `h`, `d`. A written number is whole, and never 0.
- **No instant, or no duration** in the row: the reading is not attested either. A `{column}`
  that holds no number leaves every reading of the column unattested.
- **A formula** of the Entity computed from a reading too old is unknown too.
- **Only the lines.** A band's lines in the decision say what was judged: the stale value is
  empty there. The message, the fields and the [evidence](processes.md#what-a-decision-on-a-row-cites) read
  the value as it is.
- **Period closes** tier a subject the same way: a reading too old gives no tier by its last
  value ([Periods](periods.md)).
- **The same duration twice.** `valid_for` and the « not attested » process's line both say 12
  hours: change them together.
- **No new decision as time passes.** A reading going stale decides nothing by itself. "Not
  attested" is the [clock process](#a-condition-that-reads-the-clock)'s.
- `valid_for` needs `observed_at` on the same column. Refused at apply: another form, or a
  `{column}` that is not a column of the Entity.

## See also

- [Time in a condition](../entities-readings.md#time-in-a-condition-spans) — count the minutes a reading spent above a limit
- [Workflows](workflows.md#dormancy-the-memory-of-the-breathing) — a document that no longer moves
