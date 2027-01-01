# Vitals and Lux — trust a figure

> Is this morning's number built on this morning's data? A `kind: Vital` declares a rule over one figure. `lm status`
> then answers two questions about it: is the figure good, and can you believe it this morning?

The morning the accounting export did not come:

```text
$ lm status
RULE           BUSINESS  TRUST  CONFIRMED  DATA AS OF        REASON
overdue-share  healthy   late   no         2026-12-27 18:48  accounting/default: expected by 18:53, not delivered
```

The share of overdue receivables is `healthy`, but on yesterday's data. So the answer is not confirmed.

## Two questions, two answers { #two-answers-never-one }

| Column | Your question | Who answers |
|---|---|---|
| `BUSINESS` | Is the figure good? | your rule: `healthy`, `watch`, `critical`, or `unknown` with its reason |
| `TRUST` | Can I believe it this morning? | the hub: did every file come, and was it read whole? |
| `CONFIRMED` | May I use it as it is? | `yes`: the rule judged the figure, and the trust is `attested` |

- `critical` and `yes` is a real problem.
- `healthy` and `no` is not good news yet: read `REASON`, then [do this](#what-to-do).
- From worst to best, `TRUST` is `failed`, `late`, `unknown`, `unwatched` or `attested`.
- A late file does not change the business answer. `critical` on late data stays `critical`: it is just not confirmed.

!!! warning "Only file sources can be confirmed today"
    A database, REST or Kafka source cannot say when its data is due. A figure on one stays `unwatched`, never confirmed.

Reading Lux changes nothing: `lm status` opens no decision and computes no metric.

## What to do

| You read | Do this |
|---|---|
| `expected by …, not delivered` | Ask for the file. The next run reads it: [the export comes late](#the-export-comes-late). |
| `deadline passed, not judged yet` | Run the connector. Schedule it a few minutes after the deadline. |
| `last run failed`, `last run incomplete` | `lm run list --connector NAME`, then `lm run get ID`: it says why. Fix it, run again: [an example](lux-repairs.md#the-export-renames-a-column). |
| `rows in the dead letters — …` | Fix the file and run. Then [say the rows are back](lux-repairs.md#rows-in-the-dead-letters), or accept that they are missing. |
| `encoding guessed — …` | [Declare the encoding](lux-repairs.md#rows-read-under-a-guessed-encoding), then read the file again. |
| `values lost in a run — …` | Send a right file, or [accept the loss](lux-repairs.md#values-a-run-emptied). |
| `N rows without a key, left out` | Correct the source and run, or [accept them](lux-repairs.md#what-lux-does-not-see). |
| `N rows with a unit the hub does not know …` | [Name the unit](lux-repairs.md#what-lux-does-not-see), or correct the source. |
| `no expected delivery declared` | Add [`expects`](../connectors/expected-delivery.md#a-file-that-did-not-come-an-expected-delivery) to the file source. |
| `expected delivery suspended` | `lm connector resume NAME`, or `lm endpoint enable NAME/default`: [a paused connector](lux-repairs.md#a-paused-connector). |
| `never attested` | Run the connector once. |
| `result needs recomputing`, `not computed yet`, `computed by an older hub` | Wait a few seconds. |

Another message: [every reason, with its code](lux-repairs.md#every-reason-and-what-to-do).

## The example

An accounting system exports its open receivables every morning. The file is expected by 07:00,
Paris time. A metric computes the share of the receivables more than 30 days overdue. A vital
watches that share: `watch` past 5 %, `critical` past 10 %.

The source declares when its file is due, with `expects`
([an expected delivery](../connectors/expected-delivery.md#a-file-that-did-not-come-an-expected-delivery)):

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

### Play it yourself

You can play this page in order, on a hub with nothing in it. Run the commands from the root of the repository. `$DROP` is your
tenant's folder on the hub ([Local](../connectors/csv.md#local-the-hubs-disk-not-yours)).

The first file is yesterday's, and the next deadline comes in five minutes. A file written now would count for that deadline:
you would see no miss. On macOS:

```bash
BY=$(TZ=Europe/Paris date -v+5M +%H:%M)     # the next deadline, in Paris time
YESTERDAY=$(date -v-1d +%Y%m%d%H%M)         # the time of the first file, in yours
```

On Linux:

```bash
BY=$(TZ=Europe/Paris date -d '+5 min' +%H:%M)
YESTERDAY=$(date -d yesterday +%Y%m%d%H%M)
```

Land yesterday's file. Then apply the source with that deadline, the entity and the metric. `accounting.yaml` is your copy of the
source:

```text
$ mkdir -p "$DROP/accounting"
$ cp docs/apps/demo/data/accounting-open-items.csv "$DROP/accounting/open-items.csv"
$ touch -t "$YESTERDAY" "$DROP/accounting/open-items.csv"
$ sed "s/07:00/$BY/" docs/apps/demo/sources/93-accounting-open-items.yaml > accounting.yaml
$ lm apply -f accounting.yaml
Applied connector "accounting" — 1 endpoint
$ lm connector run accounting
run scheduled: 88ac5bed-e045-4419-9199-fd32d6cabe59
$ lm run list --connector accounting
ID        CONNECTOR   ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
88ac5bed  accounting  default   Completed  10  10   0        0             2026-12-28 18:48  2026-12-28 18:48  2026-12-27 18:48
$ lm entity apply -f docs/apps/demo/entities/99-open-item.yaml
Applied entity "OpenItem" → connector."v_openitem"
$ lm metric apply -f docs/apps/demo/metrics/86-overdue-share.yaml
Applied metric "overdue_share" (definition version 1)
```

In these captures the deadline is 18:53, on 28 December 2026. Yours is `$BY`, and your runs have ids of their own: put
them in the commands. You have five minutes to reach [The export did not come](#the-export-did-not-come).

!!! note "A hub in Docker Desktop"
    It may see a file you copy a second late. Wait two seconds between a copy and the run that reads it.

## Declare a vital

A vital names a metric, one of its measures, and two thresholds:

```yaml
--8<-- "docs/apps/demo/vitals/10-overdue-share.yaml"
```

- `metric` names a metric with `materialize: true` and one row of result. `measure` is one of its measures.
- `above` says the figure gets worse as it grows; `below`, as it falls. Declare one of them.
- With `above`, the figure is `critical` past `critical`, else `watch` past `watch`, else `healthy`. Equal to a threshold, it
  stays in the better state. With `below`, the same, downwards.
- `owner` is optional: the role that owns the thresholds, never a person.
- `unit` is optional: the unit the thresholds are written in.
- Whoever may read the metric may read its vital.

??? note "The rules in detail"

    - `metadata.name` is lower case: letters, digits and `-`, starting with a letter.
    - A metric with `by`, `periods`, `over_time` or `across` is refused. So is an invalid metric: `lm metric list` shows its
      status and why.
    - A metric with [`durations`](metrics-durations.md) is read when each duration has `open: empty`. Two dates of a row then
      give a share, such as the orders delivered late. A metric with a duration `open: coverage` is refused, even when no
      measure reads that duration.
    - `watch` and `critical` are two numbers, written without quotes, with at most 64 digits on each side of the decimal
      point. The hub keeps them exactly as written.
    - The hub compares the thresholds with the measure's number and converts none. A known unit the measure does not hold is
      refused; a unit the hub cannot judge is warned about ([Units](../units.md#two-units-the-hub-knows-that-differ)).
    - A vital keeps the unit its measure held when it was applied. When the metric later declares its measure in another unit,
      the vital no longer fits (`policy.invalid`) until it is applied again, its thresholds read in the new unit.

Apply it, then list the vitals:

```text
$ lm vital apply -f docs/apps/demo/vitals/10-overdue-share.yaml
Applied vital "overdue-share" (revision 1)
$ lm vital list
NAME           METRIC         MEASURE  DIRECTION  WATCH  CRITICAL  OWNER              REVISION
overdue-share  overdue_share  share    above      5      10        Credit management  1
```

`lm vital get NAME -o yaml` adds when it was applied.

Each apply gives the vital a new revision. Changing a threshold does not compute the metric again.

The hub computes the metric in the background. Until then, the vital reads `not computed yet`. This lasts a few
seconds: you may not see it.

```text
$ lm status
RULE           BUSINESS  TRUST    CONFIRMED  DATA AS OF  REASON
overdue-share  unknown   unknown  no         -           not computed yet
$ lm status --check; echo "exit $?"
LUX UNKNOWN - 1 rule unknown (overdue-share: not computed yet)
exit 3
```

??? note "Refused at apply"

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
$ lm status overdue-share
RULE           BUSINESS  TRUST     CONFIRMED  DATA AS OF        REASON
overdue-share  healthy   attested  yes        2026-12-27 18:48

overdue-share
  no trust reason: every source attests this result
$ lm status --check; echo "exit $?"
LUX OK - 1 rule healthy and confirmed
exit 0
```

`DATA AS OF` is the time of the data the figure is built on, in your time: here, the time the
export was written. It is the `data as of` of `lm metric get`
([three dates](metrics.md#three-dates-data-as-of-computed-coverage)).

### An older export was put back

A source of one file holds what its last file holds. When someone puts yesterday's export back, the figure is
yesterday's again, and so is its date. Until the figure is computed again, `CONFIRMED` is `no`: `result needs
recomputing`. Then the figure matches its source, and the row says what happened:

```text
$ lm status
RULE           BUSINESS  TRUST     CONFIRMED  DATA AS OF        REASON
overdue-share  healthy   attested  yes        2026-12-28 06:30  accounting/default: an older export is back, of 2026-12-28 06:30 — it held one of 2026-12-29 06:30
```

The figure is right for the file in place. Put today's export again, and the reason goes.

### The export did not come

Send nothing, and wait until the deadline has passed. No run has looked for the file yet, so the hub cannot say whether it
came:

```text
$ lm status
RULE           BUSINESS  TRUST    CONFIRMED  DATA AS OF        REASON
overdue-share  healthy   unknown  no         2026-12-27 18:48  accounting/default: deadline passed, not judged yet
$ lm status --check; echo "exit $?"
LUX WARNING - 1 rule not confirmed (overdue-share: unknown)
exit 1
```

The connector runs after the deadline, as a schedule would run it. It finds yesterday's file only,
so the delivery is missed:

```text
$ lm connector run accounting
run scheduled: fd148613-bb2e-4b0e-b79c-6545fe88defa
$ lm run list --connector accounting
ID        CONNECTOR   ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
fd148613  accounting  default   Completed  0   0    0        0             2026-12-28 18:53  2026-12-28 18:53  
88ac5bed  accounting  default   Completed  10  10   0        0             2026-12-28 18:48  2026-12-28 18:48  2026-12-27 18:48
$ lm status overdue-share
RULE           BUSINESS  TRUST  CONFIRMED  DATA AS OF        REASON
overdue-share  healthy   late   no         2026-12-27 18:48  accounting/default: expected by 18:53, not delivered

overdue-share
  accounting/default: expected by 18:53, not delivered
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
6   just now  connector:accounting  the file expected by 18:53 (Europe/Paris) on 2026-12-28 did not come; last file: 2026-12-27 18:48  default
```

### The export comes late

The file comes after its deadline. Its run ends the missed delivery. Until the metric is computed on it, the figure is not
confirmed:

```text
$ cp docs/apps/demo/data/accounting-open-items-next.csv "$DROP/accounting/open-items.csv"
$ lm connector run accounting
run scheduled: f9c2383c-7cb7-46cc-b686-077260c0027d
$ lm connector get accounting >/dev/null
• delivery default: HEALTHY · last file 2026-12-28 18:53 · next deadline 2026-12-29 18:53
$ lm status overdue-share
RULE           BUSINESS  TRUST    CONFIRMED  DATA AS OF        REASON
overdue-share  healthy   unknown  no         2026-12-27 18:48  connector.t_accounting: result needs recomputing

overdue-share
  connector.t_accounting: result needs recomputing
    path: vital:overdue-share > metric:overdue_share > entity:OpenItem > table:connector.t_accounting
```

The delivery is healthy again, but the figure was computed before the new file. The reason names
the table the run changed. This state lasts a few seconds.

A moment later, the metric is computed on the new file, and the vital is confirmed again:

```text
$ lm status
RULE           BUSINESS  TRUST     CONFIRMED  DATA AS OF        REASON
overdue-share  healthy   attested  yes        2026-12-28 18:53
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
  data as of: 2026-12-28T17:53:04.176799Z (held by accounting/default)
  computed 2026-12-28T17:53:11.008686Z
```

### An export that did not leave

Under the vitals, `lm status` lists the exports that need a hand. This one is not part of the example. The figure is
confirmed, and the file for the bank did not leave:

```text
$ lm status
RULE           BUSINESS  TRUST     CONFIRMED  DATA AS OF        REASON
overdue-share  healthy   attested  yes        2026-12-28 18:53

EXPORT           SOURCE    STATE
overdue-to-bank  OpenItem  last run failed 2026-12-28 18:53 (definition) — lm export status overdue-to-bank
$ lm status --check; echo "exit $?"
LUX OK - 1 rule healthy and confirmed
exit 0
```

- An export is listed when its queue is [held](exports.md), when its subscription cannot fire,
  when its last run failed, or when a document failed and was not delivered since. When every export is fine, there is no second table.
- A wait that ends on its own is not listed: a connector run still writing, or a metric's first
  result still to come. `lm export list` shows it.
- **An export changes no verdict.** It sends a figure out, it does not make it. `--check` and
  `-o json` say nothing of the exports: a script reads them with `lm export list -o json`.
- You see the exports of your scopes, whatever they send: not only those of the vitals above.
- Only the last ended run counts. An export that delivers one file per document may have an older
  failed one: `lm export runs NAME` lists them.

**A suspended process** is listed too, under the exports. It decides nothing, because a metric it reads is invalid or its
table left its scope. The `STATE` column says why. You need the `lm_admin` role to see this table.

```text
$ lm status
RULE  BUSINESS  TRUST  CONFIRMED  DATA AS OF  REASON

PROCESS     ON                    STATE
over-limit  connector.v_customer  suspended: metric open_by_customer, joined by its entity, is invalid: spec.measures.open.sum: Order has no column 'amt'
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

??? note "A Nagios command and service"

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

!!! tip "Avoid an alert every morning"
    From the deadline to the end of the next run, the check exits `1`: nobody has looked for the file yet. Run the connector
    right after its deadline. Then let the tool retry longer than that gap, with `max_check_attempts` in Nagios.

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

??? note "The same morning, read by two integrators"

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
- [An expected delivery](../connectors/expected-delivery.md#a-file-that-did-not-come-an-expected-delivery) — what
  makes a file source `late`, and the decision it opens.
- [The figure is not confirmed](lux-repairs.md) — each message and its gesture, every reason with its code, the JSON.
- [Inbox](inbox.md) — where a missed delivery is decided.
- [Observability](../operations/observability.md) — the hub's health probes and metrics.
