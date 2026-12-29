# Transformers — reference

> Every hook, its parameters and their defaults, on one page. The guide, by business problem:
> [Transformers](transformers.md).

## How `lm validate` checks a mapping

- A misspelt hook or parameter is refused, with the entry's path and the accepted names:
  `spec.mapping.cell[0].upper.colums` → `upper hook: unknown parameter 'colums' — accepted: columns`.
- A parameter of the wrong shape is refused the same way: a list where one name is expected,
  `"yes"` where `true` or `false` is expected, an empty list.
- A column that does not exist is refused **when the file's columns are known before it is
  read**: `parser.lines: true`, or a headerless file with `columns:` declared. With a header read
  from the file, the run names the missing column instead.
- A header that is a number, such as a year, needs no quotes: `columns: [2024]`. Quote the
  numbers YAML rewrites: `"007"` (else `7`), `"2024.10"` (else `2024.1`).
- A misspelt key under `mapping` is refused, naming the four it accepts:
  `spec.mapping.cel` → `mapping: unknown key 'cel' — accepted: dataset, row, cell, on-error`.

## Cell hooks

| Hook | Parameters (default) | What it does |
|---|---|---|
| `clean` | `columns`; `strip` (false); `remove-control-chars` (false); `normalize-unicode` (off; `NFC`/`NFD`/`NFKC`/`NFKD`) | always strips a leading BOM; then optional trim, control-character removal, Unicode normalization |
| `fix-mojibake` | `columns` | `BÃ©nÃ©dict` → `Bénédict`; leaves a value it cannot repair safely as it is, +1 `cell_errors` |
| `decode-html-entities` | `columns` | `&amp;` → `&` |
| `replace-smart-quotes` | `columns` | curly double quotes and guillemets → `"`, curly single quotes → `'`, dashes → `-`, ellipsis → `...`, non-breaking space → space |
| `strip-invisible` | `columns` | removes invisible characters: zero-width space, soft hyphen, BOM |
| `remove-diacritics` | `columns` | `Café` → `Cafe` |
| `upper` / `lower` | `columns` | case; text cells only |
| `titlecase` | `columns` | `DUPONT SARL` → `Dupont Sarl`; also collapses repeated spaces |
| `fill-down` | `columns`; `reset-when: { column, in }` (none) | an empty cell takes the last value above it, one file at a time; `reset-when` forgets it first |
| `truncate` | `column`; `length` (unlimited) | keeps the first `length` characters |
| `regex-replace` | `column`; `pattern`; `replacement` (`""`) | replaces every match; `$1` in `replacement` is a group |
| `regex-extract` | `column`; `pattern`; `groups` (group number → new column); `required` (false) | writes capture groups into new columns; a miss writes `null`, counted only with `required: true` |
| `default` | `column`; `value` | fills an empty cell; never overwrites |
| `lookup` | `column`; `table` (map); `on-missing` (`keep`; or `null` / `error` / any value) | translates a code with the map |
| `parse-date` | `column`; `formats` (list of date patterns); `zone` (UTC); `century-from` (a year, required with `yy`) | first matching format wins; a pattern with a time gives a timestamp, otherwise a date; `yy` is read in the 100 years from `century-from` |
| `parse-number` | `column`; `decimal-separator` (`auto`; or `","` / `"."`); `negatives-in-parens` (false); `integer` (false) | `1 234,56 €` → `1234.56`; with `integer`, a whole number; under `auto`, `1,234` reads two ways and is refused |
| `parse-quantity` | `column`; `value`, `unit` (the two columns it writes); `decimal-separator` (as `parse-number`); `units` (a list; none: any unit) | `12,5 kg` → `12.5` and `kg`; `12 €` → `12` and `EUR`; a unit the hub does not know is written as typed — [every case](transformers.md#parse-quantity-a-number-and-its-unit-in-one-cell-125-kg) |
| `parse-boolean` | `column`; `true` (`1, true, yes, y, oui, o, vrai, t`); `false` (`0, false, no, n, non, faux, f`) | `O`/`N`, `0`/`1` → a boolean, case and spaces ignored; declared lists replace the defaults |
| `parse-email` | `column`; `lower` (false) | trims, optionally lowercases, checks the shape |
| `parse-phone` | `column`; `default-region` (`US`) | `06 12 34 56 78` → `+33612345678` with `FR` |
| `parse-coordinates` | `lat`, `lon` (the two columns); `within` (`[south, west, north, east]`); `swapped` (absent; or `fix`); `reason` (a column) | `48°50'12"N` and `2°22'58"E` → `48.836667` and `2.382778`; a swapped pair is exchanged with `swapped: fix` — [every case](transformers.md#parse-coordinates-gps-points-typed-by-several-tools) |
| `mask` | `column`; `keep-first` (0); `keep-last` (0); `mask-char` (`*`) | masks the middle of the value |
| `split` | `column`; `by` (`,`); `into` (list) or `into-array` (false) | parts into new columns, or an array |
| `to-uuid` | `column`; `generate` (false); `generate-from` (column); `on-invalid` (`null`; or `keep` / `generate`) | makes the column a UUID — [every case](transformers.md#to-uuid-an-id-column-holds-junk-like-na-or-0) |
| `kotlin` | `script` (`hooks:<name>.kts` or `classpath:<path>`); `context` (map) | your own code — [Kotlin hooks](kotlin-hooks.md) |

- `columns` left out applies the hook to every column of the row.
- A single-column hook takes `column:`, never `columns:`.

## Row hooks

| Hook | Parameters (default) | What it does |
|---|---|---|
| `map-columns` | `rename` (map old → new); `drop` (list) | renames, then drops — `drop` uses the new names |
| `coalesce` | `column`; `from` (list) | an empty target takes the first non-empty column of `from` |
| `defaults` | a map `column: value` | fills each listed column when empty |
| `validate-row` | `required` (list) | a row with an empty required column goes to the dead letters (`ValidationFailed`); place it before `split-row` |
| `split-row` | `by` (column) and `sep` (`,`); `escape` (one character); `position` (new column) — or `explode` (a column holding an array, from `split: { into-array: true }`) | one row per part, the other columns copied; `position` numbers the parts |

## Dataset hooks

| Hook | Parameters (default) | What it does |
|---|---|---|
| `require-headers` | `columns` (all must exist); `any-of` (one must) | fails the run when the file has the wrong header |
| `skip-empty-rows` | — | drops blank rows; counted in `SKIPPED` |
| `filter-where` | `column`; `equals`; `in` (list); `regex` (whole value) | keeps the rows matching every criterion; the others count in `SKIPPED` |
| `sort-by` | `columns` (list) | sorts each block of 500 rows, never the whole file |
| `enrich-context` | a map `column: value`; `${now}` = the moment of ingestion, a new value at each read: prefer the table's own `_ingested_at`, or `indexed_at` for a REST endpoint | adds a constant column; never overwrites |

## When a hook cannot deliver: `cell_errors` and `on-error`

`cell_errors` counts the cells not delivered as declared — one per cell. Almost all come from a hook:

| The cell is | Hooks |
|---|---|
| **emptied** | `parse-date`, `parse-number`, `parse-boolean`, `parse-email`, `parse-phone`, `lookup` with `on-missing: null`, `to-uuid` with `on-invalid: null`, `regex-extract` with `required: true` |
| **emptied**, both cells of the pair, counted once | `parse-coordinates`; `parse-quantity`, its `value` and `unit` |
| **left as it arrived** | `fix-mojibake` declined; `split` found more or fewer parts than `into` |
| **replaced** by a value the source never sent | `to-uuid` with `on-invalid: generate` |
| **overwritten** | `map-columns` renamed onto a column the row already had |
| **declared unreadable** | `kotlin`, by the script |

A `promote` entry on a `rest-generic` or `kafka` connector counts too, with no hook involved. A value
that does not read as its declared type (`"sensor-fault"` where a `decimal` was declared) is written as
an empty cell, and counted.

A blank cell — empty, or only spaces and tabs — stays empty. A `parse-*` hook does not count it.

`lm run get` prints the alert when the count is above zero:

```
⚠ 1 cell(s) not delivered as declared (a hook, or a promoted value of the wrong type) — the rows were still written
```

`lm run get <id> -o json` (or `-o yaml`) carries the count as `cellErrors`. What happens to the row, per column:

| `on-error` mode | The row |
|---|---|
| `soft` (default) | is written, the cell emptied; `cell_errors` counts it |
| `dlq` | goes to the dead letters as it was read (`MappingFailed`) — [example](transformers.md#an-unreadable-amount-is-a-wrong-row-on-error-dlq) |
| `fail` | stops the run |

A cell `cell_errors` counts is a value the source carried and the hub does not hold as declared. Lux
does not confirm the metrics over the source until it is read again whole, or `lm run accept-loss`
accepts the value as lost: [Values a run emptied](../apps/lux-repairs.md#values-a-run-emptied).

- `fields` names the `column:` of a single-column hook. Every other hook follows `default`:
  `parse-coordinates` reads a pair, so `default` decides its row. `parse-quantity` is decided by
  the `column` it reads, never by `value` or `unit`.
- `dlq` is refused beside `split-row`: it would set aside parts, not source rows.

**The dead letter says why**, when the transformer knows. A contact `Paris,Martin,Durand` split
`into: [city, name]` has one part too many:

```
$ lm dlq get 6409bdfd-fea4-4cea-be7f-1554206c0493
ID:        6409bdfd-fea4-4cea-be7f-1554206c0493
Connector: site-contacts (6e17e049-5cf8-407b-8a88-0cb1063e12b5)
Run:       909ff75e-52c2-41ac-821e-9d6db105feb5
Reason:    MappingFailed
Attempts:  1
Message:   contact: split could not read the value: 3 parts for 2 names
Detail:    {"field":"contact","message":"split could not read the value: 3 parts for 2 names"}
Payload:   {"site":"S02","contact":"Paris,Martin,Durand"}
Resolution: open
```

| Transformer | What the message adds |
|---|---|
| `split` | `3 parts for 2 names`: the parts found, the names in `into` |
| `parse-date` | `none of the declared formats`, also for a day its month does not have (`31/02`) |
| `parse-number` | `one separator before three digits reads two ways: declare decimal-separator`, `a thousands separator stands elsewhere than between groups of three digits`, or `a separator other than decimal-separator stands elsewhere than between groups of three digits` |
| `regex-extract` (`required: true`) | `the pattern did not match` |
| `to-uuid` | `not a UUID`, or `nothing to derive it from` (the `generate-from` column is empty) |
| `fix-mojibake` | `not Windows-1252 text in <column>`, or `not valid UTF-8 once repaired in <column>` |
| `parse-coordinates` | one of [its reasons](transformers.md#parse-coordinates-gps-points-typed-by-several-tools) |
| `parse-quantity` | `not a number followed by its unit`; a unit nearly one the hub knows, or one that reads several ways; `a unit not in units`; or `parse-number`'s separator reason |

- A transformer that refuses several columns of one row names the first.
- The message never quotes the value. The payload shows it.
- The other transformers do not say why. Their message stays `<transformer> could not read the value`.
- `on-error: fail` stops the run with the same reason.
