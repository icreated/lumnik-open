# Reading a run — what was ingested, skipped, quarantined

> A run cannot look clean while it lost rows. Every row read is written, skipped, or set aside
> with its reason: `IN = OUT + SKIPPED`.

## The counters

```
$ lm run get 791a8309
ID        CONNECTOR  ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
791a8309  orders     default   Completed  10  8    2        2             2026-12-28 16:14  2026-12-28 16:14  2026-12-28 16:14
⚠ 2 rows quarantined — see: lm dlq list --run 791a8309-4726-4b34-9f64-dd49f625ee2b
```

`10 = 8 + 2`, and both skipped rows are dead letters.

| Counter | Counts |
|---|---|
| `IN` | the rows read from the source |
| `OUT` | the source rows delivered to the table. A row already there, unchanged, counts too. A row `split-row` cut in three still counts one |
| `SKIPPED` | the rows not written: filtered out on purpose, or set aside |
| `DEAD-LETTERS` | the part of `SKIPPED` set aside with its reason, for you to look at. `lm` also says « quarantined »: the same thing |

Two more columns follow them:

| Column | Says |
|---|---|
| `COVERAGE` | how fresh the data is: when the newest file read was written, or the start of the run for a database or an API. Empty when no new file was read |
| `EVALUATED` | shown once a [Process](../apps/processes.md) listens to the table: `yes` when it has judged the rows of this run |

| Not written | Reasons | A dead letter? |
|---|---|---|
| on purpose | a `filter-where` or `skip-empty-rows` dropped it; `parser.short_rows: skip-leading` skipped a line before the table | no |
| set aside | `MalformedSource` (the file is broken), `MappingFailed` (a hook could not read a value), `ValidationFailed` (`validate-row`), `WriteFailed` | yes |

## The lines under the table

`lm run get` adds a line for each of these, on stderr:

| Line | Means | Do this |
|---|---|---|
| `⚠ N rows quarantined — see: lm dlq list --run …` | rows set aside | [Diagnosing a failed run](../recipes/diagnose-a-run.md) |
| `⚠ N cell(s) not delivered as declared (a hook, or a promoted value of the wrong type) — the rows were still written` | a value a hook could not read was emptied, or left as it was; or a promoted value did not read as its type and was emptied | [cell_errors](../connectors/transformers-reference.md#when-a-hook-cannot-deliver-cell_errors-and-on-error) |
| `• N row(s) removed — the source no longer holds them` | a one-file `csv-file` connector followed its file | [Full refresh](../connectors/csv.md#one-file-is-the-table-full-refresh) |
| `• N file(s) unchanged since they were last read — not read again` | the file did not change: `IN 0` is normal | to read it again: `lm endpoint reset-cursor <connector>/<endpoint>` |
| `• N file(s) read but not archived — still in the source folder …` | the archive step failed; the rows are in | correct the archive folder's rights: the next run moves them |
| `• script hooks:… sha256 …` | the Kotlin script version the run used | [Kotlin hooks](../connectors/kotlin-hooks.md#which-version-a-run-used) |
| `✖ run failed: …`, `• run partial: …`, `• run cancelled: …` | why the run ended so | read the reason; it names the gesture |

A full refresh that would remove too much fails, and removes nothing:

```
$ lm run get 2d5d42be
ID        CONNECTOR  ENDPOINT  STATUS  IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
2d5d42be  orders     default   Failed  5   5    0        0             2026-12-28 16:14  2026-12-28 16:14
✖ run failed: 3 of 8 rows would be removed: the file holds 5 where the table held 8, more than refresh.max_removed (30%) allows — nothing was removed. If the file really lost them, raise refresh.max_removed (or set it to off) and run again.
```

## From a count to the row

`lm dlq list --run <id>` lists the dead letters; `lm dlq get <id>` shows one, with the row exactly
as it was read. Fix the source, run again, then close the entry. The walk, step by step:
[Diagnosing a failed run](../recipes/diagnose-a-run.md).

## In your monitoring

`/q/metrics` counts runs by status and dead letters by reason:
[Observability](../operations/observability.md).
