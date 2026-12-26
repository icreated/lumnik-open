# Vitals and Lux — trust a figure

> Before anyone trusts a figure, one question comes first: is this morning's number built on this
> morning's data? A `kind: Vital` declares a rule over one figure. `lm status` answers twice for it,
> side by side: what your rule says about the figure, and whether the data under it came as
> expected.

The morning the accounting export did not come, `lm status` reads as below. The captures were
played at night, with the deadline moved to 02:20 ([the example](#the-example)):

```text
$ lm status
RULE           BUSINESS  TRUST  CONFIRMED  DATA AS OF        REASON
overdue-share  healthy   late   no         2026-12-11 02:05  accounting/default: expected by 02:20, not delivered
```

The share of overdue receivables is `healthy`, but on yesterday's data: the file expected by 02:20
did not come. So the answer is not confirmed.

## Two answers, never one

`lm status` shows one line per vital:

- **BUSINESS** is what your rule says about the figure: `healthy`, `watch`, `critical`, or
  `unknown` with its reason.
- **TRUST** is whether the data under the figure came as declared. From worst to best: `failed`,
  `late`, `unknown`, `unwatched`, `attested`. `attested` means every source delivered as declared,
  and the figure is computed on what they delivered.
- **CONFIRMED** is `yes` when the business answer is known and the trust is `attested`. The figure
  is then computed on every row the sources sent, except those your mapping skips on purpose and
  [those the entity leaves out](#what-lux-does-not-see).

The two answers read together:

| BUSINESS | TRUST | CONFIRMED | Read it as |
|---|---|---|---|
| `healthy` | `attested` | yes | healthy |
| `healthy` | anything else | no | healthy, not confirmed: read the reason |
| `watch` or `critical` | `attested` | yes | watch, or critical |
| `watch` or `critical` | anything else | no | watch, or critical, not confirmed: read the reason |
| `unknown` | anything | no | unknown: read the reason |

- **A late file does not change the business answer.** `critical` on late data stays `critical`.
  It is just not confirmed.
- **Lux decides nothing by itself.** The business answer is the rule you declare. `late` means a
  declared delivery did not come. Nothing else is late.
- **Reading Lux changes nothing.** `lm status` opens no decision and computes no metric.

## What Lux does not see { #what-lux-does-not-see }

A figure can be confirmed without two things the entity leaves out of it:

| Left out | Where to look | What to do |
|---|---|---|
| a row whose match key is empty: an invoice without its number | nowhere: the run counts the row as loaded | add [`validate-row`](../connectors/transformers-reference.md#row-hooks) to the mapping, `required: [invoice_no]`: the row becomes a dead letter, and the trust falls until it is dealt with |
| a value whose unit the hub does not know: `90 000` in `KGS.` | `_units`, in `lm entity get` | name the unit in your [`kind: Units`](../units.md#a-tenants-own-units-specunits): the value then counts |

Do the first before you rely on a vital: an empty key is ordinary in some exports, and nothing else
says it.

## The example

An accounting system exports its open receivables every morning. The file is expected by 07:00,
Paris time. A metric computes the share of the receivables more than 30 days overdue. A vital
watches that share: `watch` past 5 %, `critical` past 10 %.

The source declares when its file is due, with `expects`
([an expected delivery](../connectors/csv.md#a-file-that-did-not-come-an-expected-delivery)):

```yaml
--8<-- "docs/apps/demo/sources/93-accounting-open-items.yaml"
```

The entity reads the file's rows, one per invoice:

```yaml
--8<-- "docs/apps/demo/entities/99-open-item.yaml"
```

The metric computes the share. A vital reads a metric with `materialize: true` and one row of
result:

```yaml
--8<-- "docs/apps/demo/metrics/86-overdue-share.yaml"
```

The captures on this page were played at night. So the deadline was moved to 02:20, a few minutes
after the apply, and the first file was dated the day before, at 02:05. `$DROP` is your tenant's
folder on the hub ([Local](../connectors/csv.md#local-the-hubs-disk-not-yours)). Land the file, then
apply the source, the entity and the metric:

```text
$ mkdir -p "$DROP/accounting"
$ cp docs/apps/demo/data/accounting-open-items.csv "$DROP/accounting/open-items.csv"
$ touch -t 202612110205 "$DROP/accounting/open-items.csv"
$ sed 's/"07:00"/"02:20"/' docs/apps/demo/sources/93-accounting-open-items.yaml | lm apply -f -
Applied connector "accounting" — 1 endpoint
$ lm connector run accounting
run scheduled: b217a0b0-a589-4c11-9b83-8a0a621524fb
$ sleep 3; lm run list --connector accounting
ID        CONNECTOR   ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
b217a0b0  accounting  default   Completed  10  10   0        0             2026-12-12 02:11  2026-12-12 02:11  2026-12-11 02:05
$ lm entity apply -f docs/apps/demo/entities/99-open-item.yaml
Applied entity "OpenItem" → connector."v_openitem"
$ lm metric apply -f docs/apps/demo/metrics/86-overdue-share.yaml
Applied metric "overdue_share" (definition version 1)
```

## Declare a vital

A vital names a metric, one of its measures, and two thresholds:

```yaml
--8<-- "docs/apps/demo/vitals/10-overdue-share.yaml"
```

- `metadata.name` is lower case: letters, digits and `-`, starting with a letter.
- `metric` names a metric with `materialize: true` and no `by`: its result is one row. A metric
  with `periods`, `over_time` or `across` is refused. So is an invalid metric: `lm metric list`
  shows its status and why.
- A metric with [`durations`](metrics-durations.md) is read when each duration has `open: empty`.
  Two dates of a row then give a share, such as the orders delivered late. A metric with a
  duration `open: coverage` is refused, even when no measure reads that duration: a vital does not
  read a result cut at the sources' coverage.
- `measure` is one of its measures.
- `above` says the figure gets worse as it grows; `below`, as it falls. Declare one of them.
- `watch` and `critical` are two numbers, written without quotes, with at most 64 digits on each
  side of the decimal point. The hub keeps them exactly as written. With `above`: `critical` past
  `critical`, else `watch` past `watch`, else `healthy`. A figure equal to a threshold stays in the
  better state. With `below`, the same, downwards.
- `owner` is optional: the role that owns the thresholds, never a person.
- `unit` is optional: the unit `watch` and `critical` are written in. The hub compares the
  thresholds with the measure's number and converts none. A known unit the measure does not hold
  is refused; a unit the hub cannot judge is warned about
  ([Units](../units.md#two-units-the-hub-knows-that-differ)).
- With `unit` or without, a vital keeps the unit its measure held when it was applied: its
  thresholds were written in it. When the metric later declares its measure in another unit, the
  vital no longer fits (`policy.invalid`) until it is applied again, its thresholds read in the new
  unit.
- A vital has no scope of its own. Whoever may read its metric may read it.

Apply it, then list the vitals:

```text
$ lm vital apply -f docs/apps/demo/vitals/10-overdue-share.yaml
Applied vital "overdue-share" (revision 1)
$ lm vital list
NAME           METRIC         MEASURE  DIRECTION  WATCH  CRITICAL  OWNER              REVISION
overdue-share  overdue_share  share    above      5      10        Credit management  1
```

`lm vital get` shows one vital. `-o yaml` adds when it was applied:

```text
$ lm vital get overdue-share
NAME           METRIC         MEASURE  DIRECTION  WATCH  CRITICAL  OWNER              REVISION
overdue-share  overdue_share  share    above      5      10        Credit management  1
$ lm vital get overdue-share -o yaml
name: overdue-share
metric: overdue_share
measure: share
direction: above
watch: 5
critical: 10
owner: Credit management
revision: 1
appliedAt: "2026-12-13T11:48:07.966599Z"
```

Each apply gives the vital a new revision. Changing a threshold does not compute the metric again.

The hub computes the metric in the background. Until then, the vital reads `not computed yet`:
wait, it clears on its own.

```text
$ lm status
RULE           BUSINESS  TRUST    CONFIRMED  DATA AS OF  REASON
overdue-share  unknown   unknown  no         -           not computed yet
$ lm status --check; echo "exit $?"
LUX UNKNOWN - 1 rule unknown (overdue-share: not computed yet)
exit 3
```

### Refused at apply

The apply checks the vital against its metric. Nothing is stored when it refuses. Three files,
each with one mistake:

```text
$ lm vital apply -f swapped.yaml
Error: API error 400: spec.above: critical must be past watch
$ lm vital apply -f quoted.yaml
Error: API error 400: spec.above.watch must be a finite number, unquoted
$ lm vital apply -f amount.yaml
Error: API error 400: spec.measure: not a measure of the metric
```

- `swapped.yaml` declares `watch: 10` and `critical: 5`: `watch` could never be reached.
- `quoted.yaml` declares `watch: "5"`, a text.
- `amount.yaml` names a measure the metric does not have.

## Read `lm status`

### The export came

Once the metric is computed, the vital is healthy and confirmed. `lm status NAME` shows one vital:

```text
$ lm status
RULE           BUSINESS  TRUST     CONFIRMED  DATA AS OF        REASON
overdue-share  healthy   attested  yes        2026-12-11 02:05
$ lm status overdue-share
RULE           BUSINESS  TRUST     CONFIRMED  DATA AS OF        REASON
overdue-share  healthy   attested  yes        2026-12-11 02:05

overdue-share
  no trust reason: every source attests this result
$ lm status --check; echo "exit $?"
LUX OK - 1 rule healthy and confirmed
exit 0
```

`DATA AS OF` is the time of the data the figure is built on, in your time: here, the time the
export was written. It is the `data as of` of `lm metric get`
([three dates](metrics.md#three-dates-data-as-of-computed-coverage)).

### The export did not come

The deadline passes. No run has looked for the file yet, so the hub cannot say whether it came:

```text
$ lm status
RULE           BUSINESS  TRUST    CONFIRMED  DATA AS OF        REASON
overdue-share  healthy   unknown  no         2026-12-11 02:05  accounting/default: deadline passed, not judged yet
$ lm status --check; echo "exit $?"
LUX WARNING - 1 rule not confirmed (overdue-share: unknown)
exit 1
```

The connector runs after the deadline, as a schedule would run it. It finds yesterday's file only,
so the delivery is missed:

```text
$ lm connector run accounting
run scheduled: c889e437-3f78-4390-aad8-a5897bce1876
$ sleep 3; lm run list --connector accounting
ID        CONNECTOR   ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
c889e437  accounting  default   Completed  0   0    0        0             2026-12-12 02:20  2026-12-12 02:20  
b217a0b0  accounting  default   Completed  10  10   0        0             2026-12-12 02:11  2026-12-12 02:11  2026-12-11 02:05
$ lm connector get accounting >/dev/null
• delivery default: MISSED since 2026-12-12 02:20 · last file 2026-12-11 02:05 · next deadline 2026-12-13 02:20
$ lm status overdue-share
RULE           BUSINESS  TRUST  CONFIRMED  DATA AS OF        REASON
overdue-share  healthy   late   no         2026-12-11 02:05  accounting/default: expected by 02:20, not delivered

overdue-share
  accounting/default: expected by 02:20, not delivered
    path: vital:overdue-share > metric:overdue_share > entity:OpenItem > table:connector.t_accounting > endpoint:accounting/default
$ lm status --check; echo "exit $?"
LUX WARNING - 1 rule not confirmed (overdue-share: late)
exit 1
```

- The share is still `healthy`, on yesterday's data. It is not confirmed.
- `accounting/default` is the connector and its endpoint.
- `path` is what the vital depends on, from the vital down to that source: its metric, the
  metric's entity, the table the entity reads, the endpoint that writes it. It is not a cause.

The inbox already holds the missed delivery, so Lux does not alert a second time:

```text
$ lm inbox
ID  WHEN      PROCESS               MESSAGE                                                                                            ENTITY_KEY
6   just now  connector:accounting  the file expected by 02:20 (Europe/Paris) on 2026-12-12 did not come; last file: 2026-12-11 02:05  default
```

### The export comes late

The file comes at 02:21. Its run ends the missed delivery. Until the metric is computed on it, the
figure is not confirmed:

```text
$ cp docs/apps/demo/data/accounting-open-items-next.csv "$DROP/accounting/open-items.csv"
$ lm connector run accounting
run scheduled: d530f4df-651d-46d4-ba00-0de3e947e70e
$ sleep 3; lm run list --connector accounting
ID        CONNECTOR   ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
d530f4df  accounting  default   Completed  10  10   0        0             2026-12-12 02:21  2026-12-12 02:21  2026-12-12 02:21
c889e437  accounting  default   Completed  0   0    0        0             2026-12-12 02:20  2026-12-12 02:20  
b217a0b0  accounting  default   Completed  10  10   0        0             2026-12-12 02:11  2026-12-12 02:11  2026-12-11 02:05
$ lm connector get accounting >/dev/null
• delivery default: HEALTHY · last file 2026-12-12 02:21 · next deadline 2026-12-13 02:20
$ lm status overdue-share
RULE           BUSINESS  TRUST    CONFIRMED  DATA AS OF        REASON
overdue-share  healthy   unknown  no         2026-12-11 02:05  connector.t_accounting: result needs recomputing

overdue-share
  connector.t_accounting: result needs recomputing
    path: vital:overdue-share > metric:overdue_share > entity:OpenItem > table:connector.t_accounting
$ lm status --check; echo "exit $?"
LUX WARNING - 1 rule not confirmed (overdue-share: unknown)
exit 1
```

The delivery is healthy again, but the figure was computed before the new file. The reason names
the table the run changed.

A moment later, the metric is computed on the new file, and the vital is confirmed again:

```text
$ lm status
RULE           BUSINESS  TRUST     CONFIRMED  DATA AS OF        REASON
overdue-share  healthy   attested  yes        2026-12-12 02:21
$ lm status --check; echo "exit $?"
LUX OK - 1 rule healthy and confirmed
exit 0
$ lm metric get overdue_share
Overdue share

OPEN_AMOUNT  OVERDUE_AMOUNT  SHARE  _DISPUTED
52000        1500            2.9    0

  open_amount: EUR
  overdue_amount: EUR
  share: %
  open_amount = sum(amount)
  overdue_amount = sum(amount) filter (days_overdue>30)
  share = formula(round((overdue_amount / open_amount) * 100, 1))
  data as of: 2026-12-12T01:21:23.066385Z (held by accounting/default)
  computed 2026-12-12T01:22:19.013514Z
```

These captures were taken with `lumnik.metric.materialize.drain-every=1m` (env
`LUMNIK_METRIC_MATERIALIZE_DRAIN_EVERY`), so that the state between the run and the new result
stays long enough to show. The hub then computes a due metric once a minute. The default is every
5 seconds ([scheduled background work](../operations/observability.md#scheduled-background-work)).

### The export renames a column

One morning the export writes `days_late` where it wrote `days_overdue`. The file came on time, but the share can no
longer be computed from it. Its run is refused and names the column:

```text
$ lm connector run accounting
run scheduled: 39f7c63e-f7e1-4527-a8b3-80596752c33c
$ sleep 3; lm run get 39f7c63e
ID        CONNECTOR   ENDPOINT  STATUS  IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
39f7c63e  accounting  default   Failed  0   0    0        0             2026-12-26 14:21  2026-12-26 14:21  
✖ run failed: csv-file: accounting/open-items.csv: its header row has no column 'days_overdue', which the mapping reads — no row of the file was loaded. Put the column back in the file, or, if the file may come without it, name it in parser.optional_columns
$ lm status overdue-share
RULE           BUSINESS  TRUST   CONFIRMED  DATA AS OF        REASON
overdue-share  healthy   failed  no         2026-12-26 13:21  accounting/default: last run failed

overdue-share
  accounting/default: last run failed
    path: vital:overdue-share > metric:overdue_share > entity:OpenItem > table:connector.t_accounting > endpoint:accounting/default
```

The figure is still the one of the last good file, and it is not confirmed. Once the corrected file comes and the
connector runs, it is confirmed again:

```text
$ lm status
RULE           BUSINESS  TRUST     CONFIRMED  DATA AS OF        REASON
overdue-share  healthy   attested  yes        2026-12-26 14:21
```

The source names the columns its file must bring, with
[`require-headers`](../connectors/transformers.md#require-headers-refuse-a-file-with-the-wrong-shape). Those that the
`mapping:` or the entity reads are required without it. A column the file may come without, or one renamed for good:
[A column that goes missing](../connectors/csv.md#a-column-that-goes-missing).

### A paused connector

A paused connector expects nothing. Nothing then says whether its file came, so the trust is
`unwatched`:

```text
$ lm connector pause accounting
paused: accounting
$ lm status
RULE           BUSINESS  TRUST      CONFIRMED  DATA AS OF        REASON
overdue-share  healthy   unwatched  no         2026-12-12 02:21  accounting/default: expected delivery suspended
$ lm status --check; echo "exit $?"
LUX WARNING - 1 rule not confirmed (overdue-share: unwatched)
exit 1
$ lm connector resume accounting
resumed: accounting
$ lm status
RULE           BUSINESS  TRUST     CONFIRMED  DATA AS OF        REASON
overdue-share  healthy   attested  yes        2026-12-12 02:21
```

A resume does not deliver a file. If a miss was judged before the pause, the trust is `late` again
after the resume, and the inbox keeps the same decision. It stays `late` until a new file comes.
Deadlines that pass while the connector is paused are not judged.

### An export that did not leave

Under the vitals, `lm status` lists the exports that need a hand. Here the figure is confirmed, and
the file for the bank did not leave:

```text
$ lm status
RULE           BUSINESS  TRUST     CONFIRMED  DATA AS OF        REASON
overdue-share  healthy   attested  yes        2026-12-26 00:13

EXPORT           SOURCE    STATE
overdue-to-bank  OpenItem  last run failed 2026-12-26 00:13 (publication) — lm export status overdue-to-bank
$ lm status --check; echo "exit $?"
LUX OK - 1 rule healthy and confirmed
exit 0
```

- An export is listed when its queue is [held](exports.md), when its subscription cannot fire, or
  when its last run failed. When every export is fine, there is no second table.
- A wait that ends on its own is not listed: a connector run still writing, or a metric's first
  result still to come. `lm export list` shows it.
- **An export changes no verdict.** It sends a figure out, it does not make it. `--check` and
  `-o json` say nothing of the exports: a script reads them with `lm export list -o json`.
- You see the exports of your scopes, whatever they send: not only those of the vitals above.
- Only the last ended run counts. An export that delivers one file per document may have an older
  failed one: `lm export runs NAME` lists them.

## Every reason, and what to do

`REASON` shows the business reason when the business answer is `unknown`, else the first trust
reason. `lm status NAME` shows every trust reason, ten at most, then how many more there are. A
reason names its source as `connector/endpoint`, a table, or a metric.

The last column is the code a tool reads in `lm status -o json`: `business.reason` for the
business answer, `trust.reasons[].code` for the trust.

### The business answer

| `lm status` says | What it means | What to do | Code |
|---|---|---|---|
| `healthy` | The figure is not past `watch`. | Nothing. | `rule.healthy` |
| `watch` | The figure is past `watch`, not past `critical`. | The owner of the thresholds looks at it. | `rule.watch` |
| `critical` | The figure is past `critical`. | Act on it. | `rule.critical` |
| `unknown` — `not computed yet` | The metric has no result yet: right after its apply, its entity's apply, or `lm endpoint purge` on a table it reads. | Wait. The hub computes it in the background. | `result.none` |
| `unknown` — `no value` | The result holds no value for this measure: no row, or a division by 0. | Read the figure with `lm metric get`. | `value.unknown` |
| `unknown` — `the rule no longer fits its metric` | The metric was deleted, lost the measure, is invalid, or was applied again in a form a vital refuses ([Declare a vital](#declare-a-vital)). Or this hub no longer reads the vital itself: `lm vital list` says `no longer valid on this hub`. | Fix the metric, or apply the vital on another one. `lm metric list` shows why a metric is invalid. A vital no longer valid: apply it again, or remove it. | `policy.invalid` |
| `unknown` — `could not be evaluated` | The hub could not read the figure. | The hub's log has a `lux:` line naming the vital or the part that failed. | `evaluation.error` |

### The trust

| `lm status` says | TRUST | What it means | What to do | Code |
|---|---|---|---|---|
| no reason | `attested` | Every source delivered as declared, its last run read it to the end, no row it lost waits in the dead letters, no cell a run did not deliver as declared is unaccepted, and the figure is computed on what it delivered. | Nothing. | none: `reasons` is empty |
| `no expected delivery declared` | `unwatched` | The source declares no delivery. A database, REST or Kafka source cannot declare one. | On a file source, declare `expects`. | `expectation.none` |
| `expected delivery suspended` | `unwatched` | The connector or the endpoint is paused. | `lm connector resume`, or `lm endpoint enable`. | `delivery.suspended` |
| `deadline passed, not judged yet` | `unknown` | The deadline passed, and no completed run has looked for the file since. | Schedule the connector after its deadline, or run it. | `delivery.unchecked` |
| `<metric>: no date for its data` | `unknown` | The figure has no `DATA AS OF`. The metric has no result yet, the vital no longer fits it, or no source beneath it has ever attested its data. | Read the business answer first. Then the other reasons: they name the source to run. | `attestation.none` |
| `<connector>/<endpoint>: never attested` | `unknown` | No run of this source has read its data to the end yet. | Run the connector. Check `lm run list`. | `attestation.none` |
| `<table>: never attested` | `unknown` | No connector of yours writes this table. | Check which connector should feed it, and run it. | `attestation.none` |
| `result needs recomputing` | `unknown` | Something beneath the figure changed after it was computed. A run changed the data. A metric it joins was computed again, or has a new definition. Or a metric it joins is cut at its sources' coverage (`periods`, `over_time`, `open: coverage`), and that coverage moved into a new period, or the connectors and endpoints that write those sources changed. | Wait: usually seconds. If it stays, `lm metric get` shows a `last error:` line. | `result.behind` |
| `computed by an older hub: what it holds cannot be proven yet — wait for the next computation` | `unknown` | The figure was computed by an older version of the hub. | Wait: the hub computes it again on its own. | `result.unproven` |
| `joined too deep to follow` | `unknown` | The metric reads a chain of more than three metrics, each joining the next. Lux stops there. | Shorten the chain. | `attestation.depth` |
| `last run incomplete` | `unknown` | The source's last run ended `Partial`: it stopped before the end of its source, the source removed rows it had not read yet, or it read a file under an encoding it guessed. | `lm run list --connector <name>`, then `lm run get <id>`: its `run partial:` line says why. Fix it and run again. | `run.partial` |
| `last run cancelled` | `unknown` | The source's last run was cancelled while it read. A run skipped because another one was running does not count. | Run the connector again. | `run.cancelled` |
| `rows in the dead letters, not replayed or discarded` | `unknown` | Some rows of the source wait in the dead letters. The figure is computed without them. | [Rows in the dead letters](#rows-in-the-dead-letters). | `content.rows-lost` |
| `encoding guessed, not read again under a declared one` | `unknown` | A run read a file of the source under an encoding it guessed. Its rows may hold wrong letters. | [Rows read under a guessed encoding](#rows-read-under-a-guessed-encoding). | `content.encoding-unproven` |
| `cells not delivered as declared, not read again whole or accepted lost` | `unknown` | A run did not deliver cells of the source as declared: most often a value a hook could not read, emptied. The figure is computed without those values. | [Values a run emptied](#values-a-run-emptied). | `content.cells-lost` |
| `could not be evaluated` | `unknown` | The hub could not read the sources of the figure. | The hub's log has a `lux:` line naming the part that failed. | `evaluation.error` |
| `expected by HH:MM, not delivered` | `late` | The declared delivery did not come. The time is in the zone the source declares. The inbox has its decision. | Get the file sent. The next run reads it. | `delivery.missed` |
| `last run failed` | `failed` | The source's last run failed. | `lm run list --connector <name>`, then `lm run get <id>`. Fix it and run again. | `run.failed` |
| `last computation failed` | `failed` | The metric's last computation failed. The figure is an older result, or there is none yet: then the business answer is `not computed yet`. | `lm metric get` shows the `last error:` line. The hub tries again on its own. | `metric.computation-failed` |

The worst reason sets the trust: `failed`, then `late`, `unknown`, `unwatched`. A source whose last
run failed and whose file did not come shows both reasons.

### Rows in the dead letters

The 06:45 export holds a row with five values for four columns. That row goes to the dead letters,
and the run fails: a full refresh removes nothing while a row of its file waits there.

```text
$ sed -n 4p "$DROP/accounting/open-items.csv"
F-24003,C-103,4 200,00,0
$ lm connector run accounting
run scheduled: 3bb9c0eb-2644-434f-afb1-0bfaa8e8f6ef
$ lm run list --connector accounting
ID        CONNECTOR   ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
3bb9c0eb  accounting  default   Failed     10  9    1        1             2026-12-13 12:48  2026-12-13 12:48  
08c20f04  accounting  default   Completed  10  10   0        0             2026-12-13 12:48  2026-12-13 12:48  2026-12-13 06:40
$ lm status overdue-share
RULE           BUSINESS  TRUST   CONFIRMED  DATA AS OF        REASON
overdue-share  healthy   failed  no         2026-12-13 06:40  accounting/default: last run failed

overdue-share
  accounting/default: last run failed
    path: vital:overdue-share > metric:overdue_share > entity:OpenItem > table:connector.t_accounting > endpoint:accounting/default
  accounting/default: rows in the dead letters, not replayed or discarded
    path: vital:overdue-share > metric:overdue_share > entity:OpenItem > table:connector.t_accounting > endpoint:accounting/default
```

The 06:50 export is right again. Its run ends `Completed`. The row the failed run lost still waits:

```text
$ lm connector run accounting
run scheduled: 79f8e125-befb-436d-92cf-50c63829cbc8
$ lm run list --connector accounting
ID        CONNECTOR   ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
79f8e125  accounting  default   Completed  10  10   0        0             2026-12-13 12:48  2026-12-13 12:48  2026-12-13 06:50
3bb9c0eb  accounting  default   Failed     10  9    1        1             2026-12-13 12:48  2026-12-13 12:48  
08c20f04  accounting  default   Completed  10  10   0        0             2026-12-13 12:48  2026-12-13 12:48  2026-12-13 06:40
$ lm status overdue-share
RULE           BUSINESS  TRUST    CONFIRMED  DATA AS OF        REASON
overdue-share  healthy   unknown  no         2026-12-13 06:50  accounting/default: rows in the dead letters, not replayed or discarded

overdue-share
  accounting/default: rows in the dead letters, not replayed or discarded
    path: vital:overdue-share > metric:overdue_share > entity:OpenItem > table:connector.t_accounting > endpoint:accounting/default
```

`lm dlq list --connector accounting --endpoint default` shows each row and why
([read the quarantine](../recipes/diagnose-a-run.md#2-read-the-quarantine)). Here, run `79f8e125`
read the row again. Say so, and the vital is confirmed:

```text
$ lm dlq replayed --connector accounting --endpoint default --new-run-id 79f8e125
marked replayed: 1 dead letter(s)
$ lm status overdue-share
RULE           BUSINESS  TRUST     CONFIRMED  DATA AS OF        REASON
overdue-share  healthy   attested  yes        2026-12-13 06:50

overdue-share
  no trust reason: every source attests this result
```

- Or accept that the rows are missing: `lm dlq discard --connector <name> --endpoint <endpoint>`.
  The figure is then still computed without them. `lm dlq get <id>` shows who accepted the
  row: its `Resolution:` line ends with `by user` and that person's id.
- One row at a time: `lm dlq replayed <id>`, `lm dlq discard <id>`.
- Rows your mapping skips on purpose (`filter-where`, `skip-empty-rows`) and duplicates do not
  count.

### Rows read under a guessed encoding

The 06:55 export comes from a DOS program, in IBM850. The source declares no encoding, so the run
guesses one. The guess is doubtful, and the run ends `Partial`:

```text
$ sed 's/C-101/Huré/' docs/apps/demo/data/accounting-open-items.csv | iconv -f UTF-8 -t IBM850 > "$DROP/accounting/open-items.csv"
$ touch -t 202612130655 "$DROP/accounting/open-items.csv"
$ lm connector run accounting
run scheduled: 5e65a466-3fc5-45c1-acf0-c133451b0693
$ lm run list --connector accounting
ID        CONNECTOR   ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
5e65a466  accounting  default   Partial    10  10   0        0             2026-12-13 12:48  2026-12-13 12:48  2026-12-13 06:55
79f8e125  accounting  default   Completed  10  10   0        0             2026-12-13 12:48  2026-12-13 12:48  2026-12-13 06:50
3bb9c0eb  accounting  default   Failed     10  9    1        1             2026-12-13 12:48  2026-12-13 12:48  
08c20f04  accounting  default   Completed  10  10   0        0             2026-12-13 12:48  2026-12-13 12:48  2026-12-13 06:40
$ lm status overdue-share
RULE           BUSINESS  TRUST    CONFIRMED  DATA AS OF        REASON
overdue-share  healthy   unknown  no         2026-12-13 06:55  accounting/default: encoding guessed, not read again under a declared one

overdue-share
  accounting/default: encoding guessed, not read again under a declared one
    path: vital:overdue-share > metric:overdue_share > entity:OpenItem > table:connector.t_accounting > endpoint:accounting/default
  accounting/default: last run incomplete
    path: vital:overdue-share > metric:overdue_share > entity:OpenItem > table:connector.t_accounting > endpoint:accounting/default
```

The rows stay as read until the file is read again whole under a declared encoding. A run that
finds the file unchanged reads nothing again.

**One file** (a local `path` with no `*`, or an sftp file with `refresh.snapshot: true`). Declare
the encoding under `parser`, in your copy of the manifest:

```yaml
  parser:
    encoding: IBM850
    has_header: true
```

Apply it, clear the cursor so the next run reads the file again, and run:

```text
$ lm apply -f accounting.yaml
Applied connector "accounting" — 1 endpoint
$ lm endpoint reset-cursor accounting/default
$ lm connector run accounting
run scheduled: 24fa6aa6-2075-4a30-b9ec-185e8a6ae564
$ lm run list --connector accounting
ID        CONNECTOR   ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
24fa6aa6  accounting  default   Completed  10  10   0        0             2026-12-13 12:49  2026-12-13 12:49  2026-12-13 06:55
5e65a466  accounting  default   Partial    10  10   0        0             2026-12-13 12:48  2026-12-13 12:48  2026-12-13 06:55
79f8e125  accounting  default   Completed  10  10   0        0             2026-12-13 12:48  2026-12-13 12:48  2026-12-13 06:50
3bb9c0eb  accounting  default   Failed     10  9    1        1             2026-12-13 12:48  2026-12-13 12:48  
08c20f04  accounting  default   Completed  10  10   0        0             2026-12-13 12:48  2026-12-13 12:48  2026-12-13 06:40
$ lm status overdue-share
RULE           BUSINESS  TRUST     CONFIRMED  DATA AS OF        REASON
overdue-share  healthy   attested  yes        2026-12-13 06:55

overdue-share
  no trust reason: every source attests this result
```

**A folder of files** (a `path` with `*`). Its runs only add rows: reading its files again adds the
right rows beside the wrong ones. Start the connector over:

1. Delete each entity that reads its table. The connector's delete names them one at a time, and
   deletes nothing while one remains:

    ```text
    $ lm connector delete accounting --dry-run
    Error: API error 409: table connector.t_accounting feeds entity openitem — remove the entity first (lm entity delete openitem)
    ```

    `lm entity delete` removes the entity's view, its manifest and every search index over it
    ([remove an entity](../entities.md#remove)). Until it is applied again, the
    metric over it is `invalid` (`entity deleted`), and the vital reads
    `the rule no longer fits its metric`.

2. `lm connector delete` removes the connector's rows, and its run history
   ([target table](../connectors/csv.md#target-table)).
3. Apply the connector again with `parser.encoding`, and run it over the files still in the folder.
4. Apply the entities again. The metric is computed again, and the vital follows.

### Values a run emptied

The 06:57 export carries an amount the hub cannot read, `4200.OO`. The source reads `amount` with
`parse-number` and declares no `on-error`. The run writes the row and empties the cell
([`on-error`](../connectors/transformers-reference.md#when-a-hook-cannot-deliver-cell_errors-and-on-error)).
The figure is computed without that amount, and Lux does not confirm it:

```text
$ sed 's/F-24003,C-103,4200.00/F-24003,C-103,4200.OO/' docs/apps/demo/data/accounting-open-items.csv > "$DROP/accounting/open-items.csv"
$ touch -t 202612130657 "$DROP/accounting/open-items.csv"
$ sed -n 4p "$DROP/accounting/open-items.csv"
F-24003,C-103,4200.OO,0
$ lm connector run accounting
run scheduled: 817cfe67-05af-47fc-a7c0-8eaf19229c6e
$ lm status overdue-share
RULE           BUSINESS  TRUST    CONFIRMED  DATA AS OF        REASON
overdue-share  healthy   unknown  no         2026-12-13 06:57  accounting/default: cells not delivered as declared, not read again whole or accepted lost

overdue-share
  accounting/default: cells not delivered as declared, not read again whole or accepted lost
    path: vital:overdue-share > metric:overdue_share > entity:OpenItem > table:connector.t_accounting > endpoint:accounting/default
$ lm run get 817cfe67
ID        CONNECTOR   ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
817cfe67  accounting  default   Completed  10  10   0        0             2026-12-13 20:04  2026-12-13 20:04  2026-12-13 06:57
⚠ 1 cell(s) not delivered as declared (a hook, or a promoted value of the wrong type) — the rows were still written
```

The same holds for every cell `lm run get` counts as not delivered as declared: emptied, left as it
arrived, replaced or overwritten
([`cell_errors`](../connectors/transformers-reference.md#when-a-hook-cannot-deliver-cell_errors-and-on-error)).
The value stays missing until one of two things happens.

**The source is read again whole,** from its first row, with every cell delivered. For one file, the
next export with the right amount is enough (here at 06:58):

```text
$ lm connector run accounting
run scheduled: 09060588-83a6-44f8-bd92-41ffae6f2b54
$ lm status overdue-share
RULE           BUSINESS  TRUST     CONFIRMED  DATA AS OF        REASON
overdue-share  healthy   attested  yes        2026-12-13 06:58

overdue-share
  no trust reason: every source attests this result
```

A run that reads only new rows does not replace the value: a folder of files, or a database or REST
source read incrementally.

**You accept the value as lost.** The 06:59 export carries `4200.OO` again. `lm run accept-loss`
records who accepted the loss, and when. It does not deliver or correct the value, and the run keeps
its count. A run still going is refused: accept it once it ends.

```text
$ lm connector run accounting
run scheduled: ec81c55c-ab96-4990-b14c-e994df1b3db2
$ lm status overdue-share
RULE           BUSINESS  TRUST    CONFIRMED  DATA AS OF        REASON
overdue-share  healthy   unknown  no         2026-12-13 06:59  accounting/default: cells not delivered as declared, not read again whole or accepted lost

overdue-share
  accounting/default: cells not delivered as declared, not read again whole or accepted lost
    path: vital:overdue-share > metric:overdue_share > entity:OpenItem > table:connector.t_accounting > endpoint:accounting/default
$ lm run accept-loss ec81c55c
accepted: 1 run(s) with emptied cells
$ lm status overdue-share
RULE           BUSINESS  TRUST     CONFIRMED  DATA AS OF        REASON
overdue-share  healthy   attested  yes        2026-12-13 06:59

overdue-share
  no trust reason: every source attests this result
$ lm run get ec81c55c
ID        CONNECTOR   ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
ec81c55c  accounting  default   Completed  10  10   0        0             2026-12-13 20:04  2026-12-13 20:04  2026-12-13 06:59
⚠ 1 cell(s) not delivered as declared (a hook, or a promoted value of the wrong type) — the rows were still written
• loss accepted 2026-12-13 20:04 by user 1 — the cells stay as written
```

Without an ID, `--connector` (and `--endpoint`) accepts every ended run of the source that still owes
values. A run accepted already, or whose source was read again whole since, counts none:

```text
$ lm run accept-loss --connector accounting
accepted: 0 run(s) with emptied cells
```

## In a monitoring tool

`lm status --check` prints one line and exits with the code monitoring tools read: Nagios,
Icinga, Zabbix, Checkmk. Each code means:

| Exit | Line | When |
|---|---|---|
| `0` | `LUX OK` | every vital is `healthy` and confirmed |
| `1` | `LUX WARNING` | a vital is `watch`, or not confirmed |
| `2` | `LUX CRITICAL` | a vital is `critical`, confirmed or not |
| `3` | `LUX UNKNOWN` | a vital is `unknown`; no vital is declared; or the hub could not be asked |

With several vitals, the most severe code wins, in this order: `2`, then `3`, then `1`, then `0`.
A critical vital is never hidden by an unknown one. Nothing declared is not "everything is fine",
and neither is a hub that does not answer:

```text
$ lm status --check; echo "exit $?"
LUX UNKNOWN - no rule declared
exit 3
$ lm --context stopped status --check; echo "exit $?"
LUX UNKNOWN - no answer from the hub
exit 3
```

`lm status overdue-share --check` checks one vital. Without `--check`, `lm status` exits `0` once
it has answered, as every `lm` command.

A Nagios command and service for it. Icinga, Naemon and the other Nagios-compatible tools run the
same command line:

```text
define command {
    command_name    check_lumnik_lux
    command_line    /usr/local/bin/lm status --check
}

define service {
    use                  generic-service
    host_name            lumnik-hub
    service_description  Lux
    check_command        check_lumnik_lux
    check_interval       5
}
```

The check runs `lm` as the monitoring tool's user. Give that user its own `lm` context, logged in
as an integrator (`lm login`). There is no machine account. When that session ends, the
check exits `3` with `LUX UNKNOWN - the session ended, run lm login`: log in again as that user.

## Remove a vital

`lm vital rm` removes the rule only. Its metric stays, and is still computed:

```text
$ lm vital rm overdue-share
vital overdue-share removed
$ lm vital list
NAME  METRIC  MEASURE  DIRECTION  WATCH  CRITICAL  OWNER  REVISION
$ lm metric list
NAME           TITLE          ENTITY    SCOPE    STATUS  MATERIALIZED  REASON
overdue_share  Overdue share  OpenItem  finance  valid   yes
$ lm status --check; echo "exit $?"
LUX UNKNOWN - no rule declared
exit 3
```

Removing the last vital turns the check to `LUX UNKNOWN`, exit `3`: a monitoring tool that runs
it raises an alert. Remove the check from the tool first, or declare another vital.

## Who sees what

- `lm status` needs the integrator role. `lm vital list` and `lm vital get` need a user's.
- The business user reads the same two answers in the app's
  [État tab](pwa.md#etat-can-i-trust-the-figure), in words and dates, for the app's scope. No source
  is named there, to anyone. Over HTTP: `GET /api/lux`, with `?scope=` to keep one scope.
- A vital follows its metric's scope. A user bound to scopes sees the vitals whose metric is in
  them. Another scope's vital, by name, is refused: `scope not granted`.
- A source the reader may not see still lowers the trust. It is never named: its reason says
  `a source`, and its `path` stops at the last part the reader may know. Its zone is not told
  either, so a missed delivery reads in UTC, and says so.

Here the `accounting` connector is tagged `[finance, ledger]`, and its deadline is 13:05, Paris
time. The `finance` context is an integrator who holds `scope:finance` only: it reads the vital,
not the connector. The morning the file did not come, an unscoped integrator reads:

```text
$ lm status overdue-share
RULE           BUSINESS  TRUST  CONFIRMED  DATA AS OF        REASON
overdue-share  healthy   late   no         2026-12-12 12:05  accounting/default: expected by 13:05, not delivered

overdue-share
  accounting/default: expected by 13:05, not delivered
    path: vital:overdue-share > metric:overdue_share > entity:OpenItem > table:connector.t_accounting > endpoint:accounting/default
```

The bound integrator reads the same answer, with the source unnamed:

```text
$ lm --context finance status overdue-share
RULE           BUSINESS  TRUST  CONFIRMED  DATA AS OF        REASON
overdue-share  healthy   late   no         2026-12-12 12:05  a source: expected by 12:05 UTC, not delivered

overdue-share
  a source: expected by 12:05 UTC, not delivered
    path: vital:overdue-share > metric:overdue_share > entity:OpenItem
```

## The hub's three "health"

The hub answers three different questions. A vital answers what a declared rule says about one
business figure, and whether its data came as declared: `lm vital`, `/api/vitals`, `lm status` and
`GET /api/platform/lux`. `GET /api/platform/health`, or `lm module list`, answers which modules
this hub carries and whether they run. `/q/health`, on the management port, answers whether the
hub process is up and ready ([Observability](../operations/observability.md)).

## For a tool: the JSON

`lm status -o json` prints the answer of `GET /api/platform/lux`; `lm status NAME -o json`, of
`GET /api/platform/lux/NAME`. A script reads its codes, here with `jq`, on the morning the export
did not come:

```text
$ lm status -o json | jq '.rules[] | {id, confirmed, codes: [.trust.reasons[].code]}'
{
  "id": "vital:overdue-share",
  "confirmed": false,
  "codes": [
    "delivery.missed"
  ]
}
```

Each reason also carries its `component`, its `path`, and, for a delivery, `since`, `zone` and
`judgedAt`.

- Times are UTC. A rule's `trust.attestedUntil` is its `DATA AS OF`.
- Reasons are codes, never sentences: `delivery.missed`, `result.behind`… The words of
  `lm status` are the CLI's. The answer carries no figure: no amount, no customer.
- **A tool accepts fields and codes it does not know.** New ones may be added under `"lux": "1"`.
  Removing or renaming one, or changing its meaning, is `"lux": "2"`.
- **The schema** of the answer, JSON Schema draft-07, is served at its `$id`:
  <https://lumnik.io/schemas/lux-v1.schema.json>. A tool validates against it.

## What Lux does not claim

- **A company's health.** A vital judges one figure under one declared rule. Nothing more.
- **That the ERP is right.** `attested` says the sources delivered as declared, up to `DATA AS OF`.
  It says nothing about whether the accounting system's numbers are true.
- **That a discarded row came back.** `lm dlq discard` says that a person accepted the row is
  missing. The trust is `attested` again, and the figure is still computed without it.
- **A cause.** A `path` shows what a vital depends on. A late source lowers the trust in a figure;
  it did not make the figure.
- **That every source is watched.** A database, REST or Kafka source cannot declare a delivery: it
  is `unwatched`. A connector counts for a vital once one of its runs has written a table the
  metric reads. Before that, its missed first file opens a decision in the inbox, but does not
  lower the vital's trust.

## Reference

| | |
|---|---|
| **Kind** | `Vital` — `apps.lumnik.io/v1` |
| **Over** | one measure of a metric with `materialize: true` and one row of result |
| **Declares** | `metric`, `measure`, `above` or `below` with `watch` and `critical`, an optional `owner`, an optional `unit` |
| **Commands** | `lm vital apply -f` · `lm vital rm` · `lm status` — `lm_integrator`. `lm vital list` · `lm vital get` — `lm_user`, the vitals of the metrics you may read. The app's État tab — `lm_user` |
| **HTTP** | `POST /api/vitals/apply`, `GET /api/vitals`, `GET` and `DELETE /api/vitals/{name}`; `GET /api/platform/lux` and `/api/platform/lux/{name}` |
| **Edition** | Open |

## See also

- [kind: Metric](metrics.md) — what a vital reads, and its `data as of`.
- [An expected delivery](../connectors/csv.md#a-file-that-did-not-come-an-expected-delivery) — what
  makes a file source `late`, and the decision it opens.
- [Inbox](inbox.md) — where a missed delivery is decided.
- [Observability](../operations/observability.md) — the hub's health probes and metrics.
