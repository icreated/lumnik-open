# Lux — the figure is not confirmed

> `lm status` says `CONFIRMED no`. Here is what each message means, and the gesture that ends it.

The example is the one of [Vitals and Lux](lux.md#the-example): its source, its entity, its metric and its vital are applied,
and its last file came on time. Play this page after that one. If you removed the vital, apply it again.

Your message is not below? [Every reason, and what to do](#every-reason-and-what-to-do).

## The export renames a column

One morning the export writes `days_late` where it wrote `days_overdue`. The file came on time, but the share can no
longer be computed from it. Its run is refused and names the column:

```text
$ sed 's/days_overdue/days_late/' docs/apps/demo/data/accounting-open-items.csv > "$DROP/accounting/open-items.csv"
$ lm connector run accounting
run scheduled: 0409ff8e-eafc-42e6-b204-08045c613bc3
$ lm run get 0409ff8e
ID        CONNECTOR   ENDPOINT  STATUS  IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
0409ff8e  accounting  default   Failed  0   0    0        0             2026-12-28 18:53  2026-12-28 18:53  
✖ run failed: csv-file: accounting/open-items.csv: its header row has no column 'days_overdue', which the mapping reads — no row of the file was loaded. Put the column back in the file, or, if the file may come without it, name it in parser.optional_columns
$ lm status overdue-share
RULE           BUSINESS  TRUST   CONFIRMED  DATA AS OF        REASON
overdue-share  healthy   failed  no         2026-12-28 18:53  accounting/default: last run failed

overdue-share
  accounting/default: last run failed
    path: vital:overdue-share > metric:overdue_share > entity:OpenItem > table:connector.t_accounting > endpoint:accounting/default
```

The figure is still the one of the last good file, and it is not confirmed. Once the corrected file comes and the
connector runs, it is confirmed again:

```text
$ cp docs/apps/demo/data/accounting-open-items.csv "$DROP/accounting/open-items.csv"
$ lm connector run accounting
run scheduled: da8426d9-5e5c-4fd8-b5b9-de08e2576ad2
$ lm status
RULE           BUSINESS  TRUST     CONFIRMED  DATA AS OF        REASON
overdue-share  healthy   attested  yes        2026-12-28 18:54
```

The source names the columns its file must bring, with
[`require-headers`](../connectors/transformers.md#require-headers-refuse-a-file-with-the-wrong-shape). Those that the
`mapping:` or the entity reads are required without it. A column the file may come without, or one renamed for good:
[A column that goes missing](../connectors/csv.md#a-column-that-goes-missing).

## A paused connector

A paused connector expects nothing. Nothing then says whether its file came, so the trust is
`unwatched`:

```text
$ lm connector pause accounting
paused: accounting
$ lm status
RULE           BUSINESS  TRUST      CONFIRMED  DATA AS OF        REASON
overdue-share  healthy   unwatched  no         2026-12-28 18:54  accounting/default: expected delivery suspended
$ lm connector resume accounting
resumed: accounting
$ lm status
RULE           BUSINESS  TRUST     CONFIRMED  DATA AS OF        REASON
overdue-share  healthy   attested  yes        2026-12-28 18:54
```

A resume does not deliver a file. If a miss was judged before the pause, the trust is `late` again
after the resume, and the inbox keeps the same decision. It stays `late` until a new file comes.
Deadlines that pass while the connector is paused are not judged. If the file of the last one did not
come, the trust is `unknown` after the resume, with the reason `deadline passed, not judged yet`.

## A changed `expects`

Applying a new or changed [`expects`](../connectors/expected-delivery.md#a-file-that-did-not-come-an-expected-delivery) does not deliver
a file. If the file of the last deadline did not come, the trust is `unknown`, not `attested`, with the
reason `deadline passed, not judged yet`. A new file confirms the figure again. Without one, the next
deadline is judged as usual, and the trust is `late`.

## Rows in the dead letters

One export holds a row with five values for four columns. That row goes to the dead letters,
and the run fails: a full refresh removes nothing while a row of its file waits there.

```text
$ sed 's/4200.00/4 200,00/' docs/apps/demo/data/accounting-open-items.csv > "$DROP/accounting/open-items.csv"
$ sed -n 4p "$DROP/accounting/open-items.csv"
F-24003,C-103,4 200,00,0
$ lm connector run accounting
run scheduled: ce23f4fe-de4d-4b50-9cbf-02fb24c74d4b
$ lm status overdue-share
RULE           BUSINESS  TRUST   CONFIRMED  DATA AS OF        REASON
overdue-share  healthy   failed  no         2026-12-28 18:54  accounting/default: last run failed

overdue-share
  accounting/default: last run failed
    path: vital:overdue-share > metric:overdue_share > entity:OpenItem > table:connector.t_accounting > endpoint:accounting/default
  accounting/default: rows in the dead letters — recover them before marking them replayed, or accept the loss and discard them
    path: vital:overdue-share > metric:overdue_share > entity:OpenItem > table:connector.t_accounting > endpoint:accounting/default
```

The next export is right again. Its run, `3195993b`, ends `Completed`. The row the failed run lost still waits:

```text
$ cp docs/apps/demo/data/accounting-open-items.csv "$DROP/accounting/open-items.csv"
$ lm connector run accounting
run scheduled: 3195993b-9543-4d1d-808a-ea06e56ed26a
$ lm status overdue-share
RULE           BUSINESS  TRUST    CONFIRMED  DATA AS OF        REASON
overdue-share  healthy   unknown  no         2026-12-28 18:54  accounting/default: rows in the dead letters — recover them before marking them replayed, or accept the loss and discard them

overdue-share
  accounting/default: rows in the dead letters — recover them before marking them replayed, or accept the loss and discard them
    path: vital:overdue-share > metric:overdue_share > entity:OpenItem > table:connector.t_accounting > endpoint:accounting/default
```

`lm dlq list --connector accounting --endpoint default` shows each row and why
([read the quarantine](../recipes/diagnose-a-run.md#2-read-the-quarantine)). Here, the second run
read the row again. Say so, and the vital is confirmed:

```text
$ lm dlq replayed --connector accounting --endpoint default --new-run-id 3195993b
marked replayed: 1 dead letter(s)
$ lm status overdue-share
RULE           BUSINESS  TRUST     CONFIRMED  DATA AS OF        REASON
overdue-share  healthy   attested  yes        2026-12-28 18:54

overdue-share
  no trust reason: every source attests this result
```

- Or accept that the rows are missing: `lm dlq discard --connector <name> --endpoint <endpoint>`.
  The figure is then still computed without them. `lm dlq get <id>` shows who accepted the
  row: its `Resolution:` line ends with `by user` and that person's id.
- One row at a time: `lm dlq replayed <id>`, `lm dlq discard <id>`.
- Rows your mapping skips on purpose (`filter-where`, `skip-empty-rows`) and duplicates do not
  count.

## Rows read under a guessed encoding

One export comes from a DOS program, in IBM850. The source declares no encoding, so the run
guesses one. The guess is doubtful, and the run ends `Partial`:

```text
$ sed 's/C-101/Huré/' docs/apps/demo/data/accounting-open-items.csv | iconv -f UTF-8 -t IBM850 > "$DROP/accounting/open-items.csv"
$ lm connector run accounting
run scheduled: ee716001-e87e-44de-955f-4d70c1b77e79
$ lm status overdue-share
RULE           BUSINESS  TRUST    CONFIRMED  DATA AS OF        REASON
overdue-share  healthy   unknown  no         2026-12-28 18:54  accounting/default: encoding guessed — declare it, then read the file again

overdue-share
  accounting/default: encoding guessed — declare it, then read the file again
    path: vital:overdue-share > metric:overdue_share > entity:OpenItem > table:connector.t_accounting > endpoint:accounting/default
  accounting/default: last run incomplete
    path: vital:overdue-share > metric:overdue_share > entity:OpenItem > table:connector.t_accounting > endpoint:accounting/default
```

The rows stay as read until the file is read again whole under a declared encoding. A run that
finds the file unchanged reads nothing again.

**One file** (a local `path` with no `*`, or an sftp file with `refresh.snapshot: true`). Declare
the encoding under `parser`, in `accounting.yaml`:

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
run scheduled: 66e824e2-0728-4b5c-a899-f7b42110298e
$ lm status overdue-share
RULE           BUSINESS  TRUST     CONFIRMED  DATA AS OF        REASON
overdue-share  healthy   attested  yes        2026-12-28 18:54

overdue-share
  no trust reason: every source attests this result
```

??? note "A folder of files: start the connector over"

    The runs of a folder (a `path` with `*`) only add rows: reading its files again adds the
    right rows beside the wrong ones. Start the connector over:

    1. Check that you have every file, the archived ones too. The table will hold only those you give it again.
    2. Delete each entity that reads its table. The connector's delete names them one at a time, and
       deletes nothing while one remains:

        ```text
        $ lm connector delete accounting --dry-run
        Error: API error 409: table connector.t_accounting feeds entity openitem — remove the entity first (lm entity delete openitem)
        ```

        `lm entity delete` removes the entity's view, its manifest and every search index over it
        ([remove an entity](../entities.md#remove)). Until it is applied again, the
        metric over it is `invalid` (`entity deleted`), and the vital reads
        `the rule no longer fits its metric`.

    3. `lm connector delete` removes the connector's rows, and its run history
       ([target table](../connectors/csv.md#target-table)).
    4. Put all the files back in the folder, apply the connector again with `spec.parser.encoding`, and run it.
    5. Apply the entities again. The metric is computed again, and the vital follows.

## Values a run emptied

One export carries an amount the hub cannot read, `4200.OO`. The source reads `amount` with
`parse-number` and declares no `on-error`. The run writes the row and empties the cell
([`on-error`](../connectors/transformers-reference.md#when-a-hook-cannot-deliver-cell_errors-and-on-error)).
The figure is computed without that amount, and Lux does not confirm it:

```text
$ sed 's/4200.00/4200.OO/' docs/apps/demo/data/accounting-open-items.csv > "$DROP/accounting/open-items.csv"
$ sed -n 4p "$DROP/accounting/open-items.csv"
F-24003,C-103,4200.OO,0
$ lm connector run accounting
run scheduled: d0fc597b-c4f7-4e0f-b306-31bad98331f2
$ lm status overdue-share
RULE           BUSINESS  TRUST    CONFIRMED  DATA AS OF        REASON
overdue-share  healthy   unknown  no         2026-12-28 18:54  accounting/default: values lost in a run — read the source again whole, or accept the loss

overdue-share
  accounting/default: values lost in a run — read the source again whole, or accept the loss
    path: vital:overdue-share > metric:overdue_share > entity:OpenItem > table:connector.t_accounting > endpoint:accounting/default
$ lm run get d0fc597b
ID        CONNECTOR   ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
d0fc597b  accounting  default   Completed  10  10   0        0             2026-12-28 18:54  2026-12-28 18:54  2026-12-28 18:54
⚠ 1 cell(s) not delivered as declared (a hook, or a promoted value of the wrong type) — the rows were still written
```

The same holds for every cell `lm run get` counts as not delivered as declared: emptied, left as it
arrived, replaced or overwritten
([`cell_errors`](../connectors/transformers-reference.md#when-a-hook-cannot-deliver-cell_errors-and-on-error)).
The value stays missing until one of two things happens.

**The source is read again whole,** from its first row, with every cell delivered. For one file, the
next export with the right amount is enough:

```text
$ cp docs/apps/demo/data/accounting-open-items.csv "$DROP/accounting/open-items.csv"
$ lm connector run accounting
run scheduled: aa642475-a5a0-4e75-aa1f-adacf736c23c
$ lm status overdue-share
RULE           BUSINESS  TRUST     CONFIRMED  DATA AS OF        REASON
overdue-share  healthy   attested  yes        2026-12-28 18:54

overdue-share
  no trust reason: every source attests this result
```

A run that reads only new rows does not replace the value: a folder of files, or a database or REST
source read incrementally.

**You accept the value as lost.** The next export carries `4200.OO` again. `lm run accept-loss`
records who accepted the loss, and when. It does not deliver or correct the value, and the run keeps
its count. A run still going is refused: accept it once it ends.

```text
$ sed 's/4200.00/4200.OO/' docs/apps/demo/data/accounting-open-items.csv > "$DROP/accounting/open-items.csv"
$ lm connector run accounting
run scheduled: def57215-3887-4081-bea0-1b878e9995bd
$ lm status overdue-share
RULE           BUSINESS  TRUST    CONFIRMED  DATA AS OF        REASON
overdue-share  healthy   unknown  no         2026-12-28 18:54  accounting/default: values lost in a run — read the source again whole, or accept the loss

overdue-share
  accounting/default: values lost in a run — read the source again whole, or accept the loss
    path: vital:overdue-share > metric:overdue_share > entity:OpenItem > table:connector.t_accounting > endpoint:accounting/default
$ lm run accept-loss def57215
accepted: 1 run(s) with emptied cells
$ lm status overdue-share
RULE           BUSINESS  TRUST     CONFIRMED  DATA AS OF        REASON
overdue-share  healthy   attested  yes        2026-12-28 18:54

overdue-share
  no trust reason: every source attests this result
$ lm run get def57215
ID        CONNECTOR   ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
def57215  accounting  default   Completed  10  10   0        0             2026-12-28 18:54  2026-12-28 18:54  2026-12-28 18:54
⚠ 1 cell(s) not delivered as declared (a hook, or a promoted value of the wrong type) — the rows were still written
• loss accepted 2026-12-28 18:54 by user 1 — the cells stay as written
```

For a source of one file, accepting the last run is enough: it replaced every row of the runs before it, so they owe
nothing any more. For any other source, each run keeps its own values: name the connector instead. Name it too when
`lm status` still says that values are lost.

Without an ID, `--connector` (and `--endpoint`) accepts every ended run of the source that still owes
values. A run accepted already, or whose source was read again whole since, counts none:

```text
$ lm run accept-loss --connector accounting
accepted: 0 run(s) with emptied cells
```

## What the entity leaves out { #what-lux-does-not-see }

An entity leaves two things out of a figure. Lux counts both, and the figure is not confirmed:

| Left out | `lm status` says | What to do |
|---|---|---|
| a row whose match key is empty, or only spaces: an invoice without its number | `connector.t_open_items: 1 row without a key, left out` | correct the source and run it again |
| a value whose unit the hub does not know: `90 000` in `KGS.` | `openitem: 1 row with a unit the hub does not know in weight` | name the unit in your [`kind: Units`](../units.md#a-tenants-own-units-specunits), or correct the source |

The trust is `unknown` until the next computation finds none. The figure itself does not change.

**Only what touches the figure counts:**

- A row outside the metric's filters does not count: an invoice of 2020, when the metric reads 2026.
- A metric with no filter on dates reads the whole history. An old row counts until it is corrected or accepted.
- A unit counts only in a column the metric reads, or filters on. An unknown weight does not touch an amount.
- A join that finds nothing is not a loss.
- A value another source of the entity gives, in a unit the hub knows, is not missing.

**A row without a key is ordinary in some exports.** Say so on that source of the entity:

```yaml
sources:
  - table: t_open_items
    map: { invoice_no: invoice_no, amount: amount }
    rows_without_key: accepted
```

These rows no longer lower the trust. They are still left out of the figure, and still counted. `lm status` says it:

```text
connector.t_open_items: 3 rows without a key, accepted
```

`lm metric get` has the same count on its `left out:` line, and the app on its
[État card](pwa.md#etat-can-i-trust-the-figure).

- The other sources of the entity are not concerned: each one says it for itself.
- **A folder of files keeps the old row** beside the corrected one: every file adds its rows. The trust stays `unknown`
  until you accept the rows without a key of that source.
- To stop these rows at the door, add [`validate-row`](../connectors/transformers-reference.md#row-hooks) to the
  mapping, `required: [invoice_no]`: each becomes a dead letter you can correct and replay.

## Every reason, and what to do

`REASON` shows the business reason when the business answer is `unknown`, else the first trust
reason. `lm status NAME` shows every trust reason, ten at most, then how many more there are. A
reason names its source as `connector/endpoint`, a table, or a metric.

The last column is the code a tool reads in `lm status -o json`: `business.reason` for the
business answer, `trust.reasons[].code` for the trust.

??? note "The business answer: healthy, watch, critical, unknown"

    | `lm status` says | What it means | What to do | Code |
    |---|---|---|---|
    | `healthy` | The figure is not past `watch`. | Nothing. | `rule.healthy` |
    | `watch` | The figure is past `watch`, not past `critical`. | The owner of the thresholds looks at it. | `rule.watch` |
    | `critical` | The figure is past `critical`. | Act on it. | `rule.critical` |
    | `unknown` — `not computed yet` | The metric has no result yet: right after its apply, its entity's apply, or `lm endpoint purge` on a table it reads. | Wait. The hub computes it in the background. | `result.none` |
    | `unknown` — `no value` | The result holds no value for this measure: no row, or a division by 0. | Read the figure with `lm metric get`. | `value.unknown` |
    | `unknown` — `the rule no longer fits its metric` | The metric was deleted, lost the measure, is invalid, or was applied again in a form a vital refuses ([Declare a vital](lux.md#declare-a-vital)). Or this hub no longer reads the vital itself: `lm vital list` says `no longer valid on this hub`. | Fix the metric, or apply the vital on another one. `lm metric list` shows why a metric is invalid. A vital no longer valid: apply it again, or remove it. | `policy.invalid` |
    | `unknown` — `could not be evaluated` | The hub could not read the figure. | The hub's log has a `lux:` line naming the vital or the part that failed. | `evaluation.error` |

??? note "The trust: attested, unwatched, unknown, late, failed"

    | `lm status` says | TRUST | What it means | What to do | Code |
    |---|---|---|---|---|
    | no reason | `attested` | Every file came on time and was read whole. No row and no value is missing, except those you accepted. The figure is computed on that data. | Nothing. | none: `reasons` is empty |
    | `no expected delivery declared` | `unwatched` | The source declares no delivery. A database, REST or Kafka source cannot declare one. | On a file source, declare `expects`. | `expectation.none` |
    | `expected delivery suspended` | `unwatched` | The connector or the endpoint is paused. | `lm connector resume`, or `lm endpoint enable`. | `delivery.suspended` |
    | `deadline passed, not judged yet` | `unknown` | The deadline passed, and no completed run has looked for the file since. Or `expects` was declared or changed, or the connector resumed, and the file of the last deadline did not come. | Schedule the connector after its deadline, or run it. If the file did not come, ask for it. | `delivery.unchecked` |
    | `<metric>: no date for its data` | `unknown` | The figure has no `DATA AS OF`. The metric has no result yet, the vital no longer fits it, or no source beneath it has ever attested its data. | Read the business answer first. Then the other reasons: they name the source to run. | `attestation.none` |
    | `<connector>/<endpoint>: never attested` | `unknown` | No run of this source has read its data to the end yet. | Run the connector. Check `lm run list`. | `attestation.none` |
    | `<table>: never attested` | `unknown` | No connector of yours writes this table. | Check which connector should feed it, and run it. | `attestation.none` |
    | `result needs recomputing` | `unknown` | The figure must be computed again, to reflect the current data, coverage or definition: new rows came, the sources cover a new period, or a metric it joins has a new result or a new definition. | Wait: usually seconds. If it stays, `lm metric get` shows a `last error:` line. | `result.behind` |
    | `computed by an older hub — wait for the next computation` | `unknown` | The figure was computed by an older version of the hub. | Wait: the hub computes it again on its own. | `result.unproven` |
    | `joined too deep to follow` | `unknown` | The metric reads a chain of more than three metrics, each joining the next. Lux stops there. | Shorten the chain. | `attestation.depth` |
    | `last run incomplete` | `unknown` | The source's last run ended `Partial`: it stopped before the end of its source, the source removed rows it had not read yet, or it read a file under an encoding it guessed. | `lm run list --connector <name>`, then `lm run get <id>`: its `run partial:` line says why. Fix it and run again. | `run.partial` |
    | `last run cancelled` | `unknown` | The source's last run was cancelled while it read. A run skipped because another one was running does not count. | Run the connector again. | `run.cancelled` |
    | `rows in the dead letters — recover them before marking them replayed, or accept the loss and discard them` | `unknown` | Some rows of the source wait in the dead letters. The figure is computed without them. | [Rows in the dead letters](#rows-in-the-dead-letters). | `content.rows-lost` |
    | `encoding guessed — declare it, then read the file again` | `unknown` | A run read a file of the source under an encoding it guessed. Its rows may hold wrong letters. | [Rows read under a guessed encoding](#rows-read-under-a-guessed-encoding). | `content.encoding-unproven` |
    | `values lost in a run — read the source again whole, or accept the loss` | `unknown` | A run did not deliver cells of the source as declared: most often a value a hook could not read, emptied. The figure is computed without those values. | [Values a run emptied](#values-a-run-emptied). | `content.cells-lost` |
    | `an older export is back, of <date> — it held one of <date>` | `attested` | A source of one file was given an older export: the figure and its date are that export's. The dates are not shown for a source outside your scopes. | If it is a mistake, put the newer export again and run the connector. | `delivery.stepped-back` |
    | `N rows without a key, left out` | `unknown` | Rows of the source have no match key. The figure is computed without them. | [What the entity leaves out](#what-lux-does-not-see). | `content.rows-without-key` |
    | `N rows with a unit the hub does not know in <column>` | `unknown` | The figure reads this column, and these values are in a unit the hub does not know. It is computed without them. | [What the entity leaves out](#what-lux-does-not-see). | `content.units-unknown` |
    | `could not be evaluated` | `unknown` | The hub could not read the sources of the figure. | The hub's log has a `lux:` line naming the part that failed. | `evaluation.error` |
    | `expected by HH:MM, not delivered` | `late` | The declared delivery did not come. The time is in the zone the source declares. The inbox has its decision. | Get the file sent. The next run reads it. | `delivery.missed` |
    | `last run failed` | `failed` | The source's last run failed. | `lm run list --connector <name>`, then `lm run get <id>`. Fix it and run again. | `run.failed` |
    | `last computation failed` | `failed` | The metric's last computation failed. The figure is an older result, or there is none yet: then the business answer is `not computed yet`. | `lm metric get` shows the `last error:` line. The hub tries again on its own, and at once after a run that changes the rows. | `metric.computation-failed` |

The worst reason sets the trust: `failed`, then `late`, `unknown`, `unwatched`. A source whose last
run failed and whose file did not come shows both reasons.

## For a tool: the JSON

??? note "`lm status -o json`, its codes and its schema"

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
    `judgedAt`. What the entity left out has a `count`, and the `column` for a unit.
    Rows a source accepts are in `trust.accepted`, not in `trust.reasons`: they lower nothing.

    - Times are UTC. A rule's `trust.attestedUntil` is its `DATA AS OF`.
    - Reasons are codes, never sentences: `delivery.missed`, `result.behind`… The words of
      `lm status` are the CLI's. The answer carries no figure: no amount, no customer.
    - **A tool accepts fields and codes it does not know.** New ones may be added under `"lux": "1"`.
      Removing or renaming one, or changing its meaning, is `"lux": "2"`.
    - **The schema** of the answer, JSON Schema draft-07, is served at its `$id`:
      <https://lumnik.io/schemas/lux-v1.schema.json>. A tool validates against it.

## See also

- [Vitals and Lux](lux.md) — declare a vital, and read `lm status`.
- [Diagnosing a failed run](../recipes/diagnose-a-run.md) — from a count to the row.
