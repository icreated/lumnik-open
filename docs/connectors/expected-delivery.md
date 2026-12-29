# A file that did not come

> An export was due at 7:00 and never arrived. Say when each file is expected: a missed one opens a decision in the inbox.

For a [CSV connector](csv.md), whatever its transport.

## Say when the file is expected { #a-file-that-did-not-come-an-expected-delivery }

A legacy export that stops is silent. The run is `Completed`, the table keeps yesterday's rows, and nothing says
the file never came. Declare when it is expected, and a missed delivery opens a decision in the inbox. A Workflow
decision over the table says it too ([when a source did not deliver](../apps/workflows.md#when-a-source-did-not-deliver)).

```yaml
spec:
  transport:
    kind: local
    path: erp/open-items.csv
  expects:
    every: day       # the only value for now
    by: "17:57"      # the deadline, HH:MM, in UTC here
```

- `zone: Europe/Paris` reads `by` in that zone, summer and winter time included. UTC by default.
- `on: [mon, tue, wed, thu, fri]` expects a file on those days only. Every day by default. Friday's deadline is then
  followed by Monday's.
- `zone:` or `on:` with no value takes its default, as if left out.
- `message` is the decision's sentence, in your business's language. English by default:
  [the decision's sentence](#the-decisions-sentence).

**What counts as a delivery.** A file the run read to its end, whose modification time is after the previous
deadline and at or before this one. A file written at 06:55 meets a 07:00 deadline, even if lumnik reads it at
07:10. The row count does not matter: a file with no rows is a delivery.

**When a deadline is judged.** At the end of the first `Completed` run that starts after it. Lumnik says a file did
not come only once it looked after the deadline. Schedule the connector after the deadline: `schedule: "15 7 * * 1-5"`
for `by: "07:00"` on weekdays (UTC).

- Between the deadline and the end of that run, `lm connector get` says `UNCHECKED` since the deadline. It says the
  same after you declare or change `expects`, when the file of the last deadline was not read.
- No file came: when that run ends, the decision is in the inbox and `lm connector get` says `MISSED`.
- A failed or cancelled run judges nothing. The next `Completed` run does.
- A `Partial` run that guessed the file's encoding still read the file to its end. That file counts: it meets
  the deadlines it was written before. Such a run never says a file did not come; the next `Completed` run judges
  that. Declare `parser.encoding` all the same, so the runs stop being `Partial`.
- If the hub cannot judge at the end of the run, the next sweep judges again: every 15 minutes by default,
  `LUMNIK_DELIVERY_SWEEP_EVERY` to change it ([Scheduled background work](../operations/observability.md#scheduled-background-work)).

Each run shows the time of the newest file it read to its end, in `COVERAGE`. `lm run list` and `lm connector get`
print times in your terminal's time zone: the 17:57 UTC deadline reads 18:57 in Paris. A decision speaks in the
expectation's zone, UTC here, and says so. The file in the folder was written two days before:

```text
$ lm run list --connector erp-open-items
ID        CONNECTOR       ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
a56d340a  erp-open-items  default   Completed  2   2    0        0             2026-12-03 18:57  2026-12-03 18:57  2026-12-01 18:54
```

Nothing new came by 17:57. One decision opens. Its last file is the newest file a run read to its end before the
deadline:

```text
$ lm inbox
ID  WHEN      PROCESS                   MESSAGE                                                                                   ENTITY_KEY
3   just now  connector:erp-open-items  the file expected by 17:57 (UTC) on 2026-12-03 did not come; last file: 2026-12-01 17:54  default
$ lm inbox get 3
DECISION   3 · connector:erp-open-items · 2026-12-03 18:57 · open
MESSAGE    the file expected by 17:57 (UTC) on 2026-12-03 did not come; last file: 2026-12-01 17:54
KEY        default
EXPECTED   by 17:57 (UTC) · every day
DEADLINE   2026-12-03 17:57 UTC
LAST FILE  2026-12-01 17:54 UTC
LOOKED     run a56d340a started 2026-12-03 17:57 UTC · 0 file(s) unchanged
```

`LOOKED` is the run that judged the deadline. `1 file(s) unchanged` there means that run found the file it had
already read, not rewritten since: the source wrote no new version. It counts a local file and an sftp snapshot, not
the files of a remote drop folder.

`lm connector get` says where each endpoint stands, on stderr, under the YAML. After the deadline, until that run
ended:

```text
• delivery default: UNCHECKED since 2026-12-03 18:57 (no completed run has judged it yet) · last file none read
```

Once it ended:

```text
• delivery default: MISSED since 2026-12-03 18:57 · last file 2026-12-01 18:54 · next deadline 2026-12-04 18:57
```

The file comes late. The next run reads it, and the observation is healthy again:

```text
$ lm run list --connector erp-open-items
ID        CONNECTOR       ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
98401b2d  erp-open-items  default   Completed  2   2    0        0             2026-12-03 18:57  2026-12-03 18:57  2026-12-03 18:57
a56d340a  erp-open-items  default   Completed  2   2    0        0             2026-12-03 18:57  2026-12-03 18:57  2026-12-01 18:54
$ lm connector get erp-open-items
...
• delivery default: HEALTHY · last file 2026-12-03 18:57 · next deadline 2026-12-04 18:57
```

- **One decision per streak.** A source that stays dead for a week opens one decision, not seven. A new file ends
  the streak; a later miss opens a new decision.
- **A file counts once.** A late file ends the streak, but it never meets the next deadline too: lumnik cannot tell
  Tuesday's late file from Wednesday's early one. Wednesday needs a newer file.
- **A file seen late still counts.** If the file was written before the deadline but the run that judged it did not
  see it yet (a listing not up to date, a copy still in progress), the next run that reads it ends the streak.
- **A file read again is not a delivery.** A re-run that reads an old file again changes nothing.
- **The decision stays in the inbox** until it is treated (`lm inbox ack`). The next delivery does not remove it.
- **A disabled connector or endpoint expects nothing.** `lm connector pause` suspends the expectation; `resume`
  starts it again from now. Deadlines in between are not judged: if one passed and its file did not come, the endpoint
  is `UNCHECKED` until a new file comes or the next deadline is judged. A miss judged before the pause is kept. After
  `resume`, the endpoint is `MISSED` again until a new file ends the streak. The inbox keeps the same decision.
- **A new or changed expectation starts from now.** It delivers nothing by itself. If the file of the last deadline
  was read, the endpoint is `HEALTHY`. If not, it is `UNCHECKED` until a new file comes or the next deadline is judged.
  A deadline already missed stays `UNCHECKED` the same way, even when you move it to later in the day.
  An old file already in the folder is not a delivery. A file that met Monday's deadline does not meet Tuesday's, also
  when you change the days in `on`. Applying the same expectation again keeps an open streak.
  Removing `expects` forgets the streak: declared again later, it starts as a new one.
- **Files only.** `lm validate` refuses `expects` on a database, REST or Kafka connector: their runs say when lumnik
  asked, not when the source produced its data.

The decision is `decision.freshness.<connector>`. Its `entity_key` is the endpoint. It is in the inbox of a user who
holds every scope of the connector. In the app, the Décisions tab shows what was expected, the deadline, the last
file and the run that looked.

### The decision's sentence

The sentence is English unless the expectation declares its own. `message` writes it in the words of the people who
read the inbox. It can use four names, each in the expectation's zone:

| Name | What it says |
|---|---|
| `{by}` | the deadline, as `by` declares it: `07:00` |
| `{zone}` | the zone of `by`: `Europe/Paris`, or `UTC` when none is declared |
| `{day}` | the day of the missed deadline: `2026-12-03` |
| `{last_file}` | the newest file read at or before the deadline: `2026-12-02 06:58`. Empty when none was read |

```yaml
  expects:
    every: day
    by: "07:00"
    zone: Europe/Paris
    on: [mon, tue, wed, thu, fri]
    message: "Export des encours attendu à {by} le {day} : non reçu. Dernier fichier lu : {last_file}"
```

The inbox, `lm inbox` and the app's Décisions tab then show the sentence. Played here with
`by: "23:43"`, a few minutes after the apply, on a file written the day before at 06:58:

```text
$ lm connector run erp-open-items
run scheduled: 7b868dd2-7853-4bbe-a425-b1051dcaf0a7
$ lm inbox --process connector:erp-open-items
ID  WHEN      PROCESS                   MESSAGE                                                                                             ENTITY_KEY
22  just now  connector:erp-open-items  Export des encours attendu à 23:43 le 2026-12-10 : non reçu. Dernier fichier lu : 2026-12-09 06:58  default
$ lm inbox get 22
DECISION   22 · connector:erp-open-items · 2026-12-10 23:44 · open
MESSAGE    Export des encours attendu à 23:43 le 2026-12-10 : non reçu. Dernier fichier lu : 2026-12-09 06:58
KEY        default
EXPECTED   by 23:43 (Europe/Paris) · every day
DEADLINE   2026-12-10 23:43 Europe/Paris
LAST FILE  2026-12-09 06:58 Europe/Paris
LOOKED     run 7b868dd2 started 2026-12-10 23:44 Europe/Paris · 1 file(s) unchanged
```

`EXPECTED`, `DEADLINE`, `LAST FILE` and `LOOKED` speak in the expectation's zone, as the sentence does.

- The default is `the file expected by {by} ({zone}) on {day} did not come; last file: {last_file}`, where
  `{last_file}` reads `none read` when no file was read.
- Any other name is refused at apply, and so is a blank `message`: leave the key out for the English sentence.
  Spaces around the sentence are dropped. `{montant}` in the sentence, then `message: "   "`:

  ```text
  $ lm apply -f unknown.yaml
  ✗ unknown.yaml — 1 error(s), 0 warning(s)

    ERROR    spec.expects.message
            message: {montant} is not one of {by}, {zone}, {day}, {last_file}

  Fix errors above before running 'lm apply -f unknown.yaml'.
  Error: validation failed: 1 error(s)
  $ lm apply -f blank.yaml
  ✗ blank.yaml — 1 error(s), 0 warning(s)

    ERROR    spec.expects.message
            message: a sentence, not blank — leave it out for the English one

  Fix errors above before running 'lm apply -f blank.yaml'.
  Error: validation failed: 1 error(s)
  ```

- The grammar is a [Process message](../apps/processes.md#message-templating)'s: a brace that does not frame a name
  stays as written.
- Rewording the message does not start the expectation again: an open streak stays open. The next decision says the
  new sentence. A decision already in the inbox keeps its words.

## See also

- [Vitals and Lux](../apps/lux.md) — how a missed delivery lowers the trust of a figure
- [Inbox](../apps/inbox.md) — where the decision lands
