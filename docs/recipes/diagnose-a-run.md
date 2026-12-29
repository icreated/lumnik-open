# Diagnosing a failed run

> A run went wrong: read the ledger first, not the logs. `lm run get` and `lm dlq` say which
> rows fell out, and why.

A run reports a failure, or fewer rows arrived than you expected. Follow this walk:

```mermaid
flowchart TB
  s["a run went wrong"] --> g["lm run get RUN_ID"]
  g -->|"the run itself failed —<br/>no ledger to read"| logs["the hub logs"]
  g -->|"dead-letters > 0"| dlq["lm dlq list --run RUN_ID"]
  g -->|"arithmetic clean, but<br/>expected rows absent"| cursor["the cursor"]
  dlq --> why["lm dlq get ID —<br/>the reason and the exact row"]
  why --> fix["fix by reason<br/>(table below)"]
  fix --> rerun["lm connector run NAME —<br/>then mark the entries handled"]
```

## 1. Read the run

```bash
lm run list --connector orders    # newest first — find yours
lm run get <RUN_ID>               # IN, OUT, SKIPPED, DEAD-LETTERS
```

The 8-character id from the table is enough. A run that failed outright:

```
$ lm run get 260c1e76
ID        CONNECTOR  ENDPOINT  STATUS  IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
260c1e76  products   default   Failed  0   0    0        0             2026-12-28 21:28  2026-12-28 21:28
✖ run failed: SFTP connect failed: host not resolved
```

It never read a row: the SFTP host name does not resolve. Fix the network or the manifest.

A run that completed but set rows aside:

```
$ lm run get 4c682b97
ID        CONNECTOR  ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
4c682b97  orders     default   Completed  10  8    2        2             2026-12-24 16:16  2026-12-24 16:16  2026-12-24 16:16
⚠ 2 rows quarantined — see: lm dlq list --run 4c682b97-d5d9-48ba-a62d-3ecd73e2dcc7
```

What `lm run get` tells you, and where to go next:

| You see | Meaning | Next |
|---|---|---|
| `✖ run failed: …` (or `• run cancelled: …`) | the run itself failed: connection, credentials, source gone | read the message; if it is not enough, [the hub logs](logs.md) |
| `⚠ N rows quarantined` | rows were dead-lettered, each with a reason | [step 2](#2-read-the-quarantine) |
| `⚠ N cell(s) not delivered as declared (a hook, or a promoted value of the wrong type) — the rows were still written` | a [transformer](../connectors/transformers.md) left a value blank or changed, or a `promote` value did not read as its type; the row is there | the table below |
| `• N row(s) removed — the source no longer holds them` | the source no longer holds those rows; the table shrank | the source |
| `• N file(s) unchanged since they were last read — not read again` | the file did not change: `IN 0` is normal | to read it again: `lm endpoint reset-cursor <connector>/<endpoint>` |
| `• run partial: …` | the run stopped before the end of its source; the reason says why | read it; the next run continues |
| `• N file(s) read but not archived …` | the rows are in; moving the file failed | the archive folder's rights |
| clean arithmetic, rows still missing | an incremental connector only fetches past its cursor | `lm endpoint reset-cursor <connector>/<endpoint>` — the next run reads everything again |

A cell warning, as it appears:

```
$ lm run get d72c0320
ID        CONNECTOR  ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
d72c0320  invoices   default   Completed  4   4    0        0             2026-12-28 21:28  2026-12-28 21:28  2026-12-28 21:28
⚠ 1 cell(s) not delivered as declared (a hook, or a promoted value of the wrong type) — the rows were still written
```

Here `parse-date` with format `yyyy-MM-dd` met `03/09/2026` and wrote the cell empty.
The same count is `cellErrors` in `lm run get -o json` and `cell_errors:` in the TUI describe panel.

What each hook does with a value it cannot read: [the reference](../connectors/transformers-reference.md#when-a-hook-cannot-deliver-cell_errors-and-on-error).

To send such a row to the dead letters instead of writing it, declare
[`on-error: dlq`](../connectors/transformers.md#an-unreadable-amount-is-a-wrong-row-on-error-dlq) on its column.

## 2. Read the quarantine

```bash
lm dlq list --run <RUN_ID>    # every quarantined row: reason, attempts, resolution, message
lm dlq get <ID>               # the full detail — including the offending payload
```

Both take the 8-character ids from the tables.

```
$ lm dlq list --run 4c682b97
ID        CONNECTOR  RUN       REASON           ATTEMPTS  RESOLUTION  MESSAGE
091b4f02  orders     4c682b97  MalformedSource  1                     orders.csv:9 — Record has 2 values but 5 columns are declare…
4de5aa39  orders     4c682b97  MalformedSource  1                     orders.csv:8 — Record has 6 values but only 5 columns are de…

$ lm dlq get 091b4f02
ID:        091b4f02-0e15-4fa8-8a99-a57c73d6553a
Connector: orders (001e3182-da08-4090-ac5b-9da2c02030a1)
Run:       4c682b97-d5d9-48ba-a62d-3ecd73e2dcc7
Reason:    MalformedSource
Attempts:  1
Message:   orders.csv:9 — Record has 2 values but 5 columns are declared
Detail:    {"file":"orders.csv","line":9,"message":"Record has 2 values but 5 columns are declared"}
Payload:   {"raw":["ORD-1008","C-006"],"file":"orders.csv","line":9}
Resolution: open
```

Line 9 stopped after two values. The payload is the row as the source sent it: the fix is in the export.

| Reason | What it means | Where to look |
|---|---|---|
| `MalformedSource` | the source row itself is broken — encoding, truncated line | the file or export; a [transformer](../connectors/transformers.md) can often repair it at the door |
| `MappingFailed` | a hook could not read a value, on a column declared [`on-error: dlq`](../connectors/transformers.md#an-unreadable-amount-is-a-wrong-row-on-error-dlq) | the column the message names, in the row `lm dlq get` shows; several transformers add why, such as `3 parts for 2 names` |
| `ValidationFailed` | the row broke a declared expectation | the manifest's declaration against the data |
| `WriteFailed` | the database write failed | the target table — types, drift; the [hub logs](logs.md) have the SQL error |

A hook that throws does not land here: it fails the run.
Declared skips (`Duplicate`, `PolicyExcluded`) are counted in SKIPPED but never dead-lettered
([Reading a run](../transparency/ingestion-honesty.md)).

## 3. Fix, re-run, close the loop

Fix the source, then run the connector again. A jdbc or CSV run resumes on its cursor
([how jdbc cursors resume](../connectors/jdbc.md#resume-restart-reset)); a REST run upserts
on its key, so a re-run does not duplicate rows ([REST storage](../connectors/rest.md#storage-layout)).

```
$ lm connector run orders
run scheduled: 4f7de794-9266-4bc8-a14a-e284ba6f1542

$ lm run list --connector orders
ID        CONNECTOR  ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
4f7de794  orders     default   Completed  10  10   0        0             2026-12-24 16:16  2026-12-24 16:16  2026-12-24 16:16
4c682b97  orders     default   Completed  10  8    2        2             2026-12-24 16:16  2026-12-24 16:16  2026-12-24 16:16
```

Then mark each entry handled — replayed by the new run, or not wanted:

```
$ lm dlq replayed 091b4f02 --new-run-id 4f7de794
marked replayed: 091b4f02-0e15-4fa8-8a99-a57c73d6553a

$ lm dlq discard 4de5aa39
discarded: 4de5aa39-693d-4042-bc84-28dbabd4fe4e
```

- `--new-run-id` names the run that carried the row again. It must be a `Completed` run of the same
  connector and endpoint, started after the row was set aside. Another run is refused, and the
  message says why.
- A row no run carried again is closed with `discard`.
- An entry is closed once. `lm dlq get ID` shows how, when and by whom, on its `Resolution:` line.
  For example, an entry user 1 discarded:

```text
Resolution: DISCARDED, 2026-12-24 16:17 by user 1
```

**Many rows at once.** A broken mapping sets aside every row of a run. Leave out the ID, and name
the rows instead: a run's, a connector's, or one endpoint's.

- `lm dlq discard --run RUN` discards every pending entry of that run.
- `lm dlq discard --connector NAME` discards every pending entry of all the connector's endpoints,
  from every run.
- `lm dlq discard --connector NAME --endpoint NAME` discards every pending entry of that endpoint.
- `lm dlq replayed --run RUN --new-run-id NEW` marks them replayed. It closes only the entries the
  new run could have carried: of its endpoint, set aside before it started. The others stay
  pending.

Each command prints how many entries it closed:

```
$ lm run list --connector orders
ID        CONNECTOR  ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
52b6b97b  orders     default   Completed  10  10   0        0             2026-12-13 12:44  2026-12-13 12:44  2026-12-13 12:44
1d8879dd  orders     default   Completed  10  3    7        7             2026-12-13 12:43  2026-12-13 12:43  2026-12-13 12:43

$ lm dlq replayed --run 1d8879dd --new-run-id 52b6b97b
marked replayed: 7 dead letter(s)
```

Later, another run of `orders` sets two rows aside. The connector's close takes them, whatever the run:

```
$ lm dlq discard --connector orders
discarded: 2 dead letter(s)
```

Name an ID, `--run` or `--connector`. With none of them, or with both `--run` and `--connector`,
nothing is closed:

```
$ lm dlq discard
Error: name the entries to close: an ID, --run RUN, or --connector NAME (and --endpoint NAME)

$ lm dlq discard --run 1d8879dd --connector orders
Error: name --run or --connector, not both: a close never guesses which you meant
```

Handled entries stay in `lm dlq list --run`, their RESOLUTION filled in; `lm dlq list --connector`
shows only the ones still pending:

```
$ lm dlq list --run 4c682b97
ID        CONNECTOR  RUN       REASON           ATTEMPTS  RESOLUTION  MESSAGE
091b4f02  orders     4c682b97  MalformedSource  1         REPLAYED    orders.csv:9 — Record has 2 values but 5 columns are declare…
4de5aa39  orders     4c682b97  MalformedSource  1         DISCARDED   orders.csv:8 — Record has 6 values but only 5 columns are de…
```

In the TUI: `:runs` and `:dlq` update live; on `:dlq`, `^R` marks replayed and `^D` discards.
Opened with `D` from a run, a connector or an endpoint, `R` and `Del` close all its pending
entries, after asking.
