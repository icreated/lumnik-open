# Transformers — repair the data at the door

> Legacy exports arrive dirty: broken accents, `31/12/2019` dates, `1 234,56 €` amounts, a value
> written once for a whole block. Transformers repair them as the file is read. You declare them
> in the connector manifest; no code.

Every parameter, on one page: [Transformers — reference](transformers-reference.md).

## Where it applies

- **A `csv-file` connector** reads them in the manifest's `spec.mapping` block.
- **A REST, GraphQL or SOAP endpoint** reads them in its own `mapping`, over its promoted
  columns: [Run hooks over the promoted columns](rest.md#run-hooks-over-the-promoted-columns).
  One value alone takes [`transform:`](rest.md#transform-a-promoted-value).
- **Not `lm csv ingest`.** The one-shot load never transforms. Apply a `csv-file` connector.
- **A JDBC or Kafka connector** writes what it reads. A JDBC table can only rename a column:
  [JDBC: the hub table](jdbc.md#the-hub-table).
- **Dirty status values** (`fini`, `TERMINE `) are not repaired here. Declare them as
  [workflow aliases](../apps/workflows.md#alias-semantics).

Try a manifest on a sample file first, read the result, then point it at the real feed.
`lm validate` checks the manifest, not your data.

The full examples under `docs/connectors/csv/` read their file by name, in your tenant's folder of
the hub's [local root](csv.md#local-the-hubs-disk-not-yours). Copy it there first, from
`docs/connectors/csv/data/` into `<root>/1/` on the self-host stack.

## How a mapping reads

```yaml
spec:
  mapping:
    dataset:                    # 1 — the whole batch of rows
      - skip-empty-rows: {}
    row:                        # 2 — each row; may drop it or split it
      - map-columns: { rename: { CUST_NM: name } }
    cell:                       # 3 — each value, in place
      - fix-mojibake: { columns: [name] }
```

- The three tiers always run in this order: `dataset`, then `row`, then `cell`.
- Inside a tier, hooks run top to bottom. The order is yours, and it matters.
- One entry per hook: `- hook-name: { parameters }`.
- `lm validate` refuses a misspelt hook or parameter, and names the entry:
  `spec.mapping.cell[0].upper.colums` → `upper hook: unknown parameter 'colums' — accepted: columns`.
- It refuses a misspelt tier too: `spec.mapping.cel` → `mapping: unknown key 'cel' — accepted: dataset, row, cell, on-error`.

Nothing is dropped silently. A row leaves by one of three doors:

| The row | Hook | Counted in |
|---|---|---|
| excluded by a declared filter | `filter-where`, `skip-empty-rows` | `SKIPPED` |
| missing a mandatory field | `validate-row` | `SKIPPED` **and** the dead letters |
| written, one value emptied | a cell hook that cannot read the value | `cell_errors` |

## The file has the wrong shape

### `require-headers` — refuse a file with the wrong shape

```yaml
dataset:
  - require-headers: { columns: [c_bpartner_id, name], any-of: [created, isactive] }
```

| The file's header | Result |
|---|---|
| `c_bpartner_id,name,created,isactive` | passes |
| `c_bpartner_id,name,created` | passes: every `columns`, one of `any-of` |
| `c_bpartner_id,name` | **fails the run**: `its header row has none of the columns 'created', 'isactive', one of which the mapping reads` |
| `name,created` | **fails the run**: `its header row has no column 'c_bpartner_id', which the mapping reads` |

- **A column another hook or an entity reads is required without it**
  ([A column that goes missing](csv.md#a-column-that-goes-missing)). `require-headers` guards the others, and says in
  one line what the file must look like.
- A headerless file is checked against the `parser.columns` you declared.

### `skip-empty-rows` — blank lines in the export

```yaml
dataset:
  - skip-empty-rows: {}
```

| In | Out |
|---|---|
| `C1,Acme Corp` | kept |
| `,` | dropped, counted in `SKIPPED` |
| `C2,Globex` | kept |

### `filter-where` — keep only the rows you asked for

```yaml
dataset:
  - filter-where: { column: status, in: [ACTIVE, PENDING] }
```

| `status` | `in: [ACTIVE, PENDING]` | `equals: ACTIVE` | `regex: "[0-9]+"` |
|---|---|---|---|
| `ACTIVE` | kept | kept | dropped |
| `PENDING` | kept | dropped | dropped |
| `1042` | dropped | dropped | kept |
| `10a` | dropped | dropped | dropped: the pattern must match the whole value |
| *(empty)* | dropped | dropped | dropped |

- Several criteria combine: a row must match them all.
- A dropped row counts in `SKIPPED`. It is not a dead letter.

## Legacy column names

### `map-columns` — legacy column names (`CUST_NM`)

```yaml
row:
  - map-columns:
      rename: { CUST_NM: name, CUST_CITY: city }
      drop: [internal_flag]
```

| In | Out |
|---|---|
| `CUST_NM,CUST_CITY,internal_flag` | `name,city` |
| `Bénédict Martin,Montréal,X` | `Bénédict Martin,Montréal` |

- It renames first, then drops: `drop` uses the **new** names.
- Rename a column away from a name the hub keeps for itself (`id`, `tenant_id`). `lm validate`
  refuses the opposite:

    ```
      ERROR    spec.mapping.row[0].map-columns.rename.CUST_ID
              targets 'id', a hub system column (_ingested_at, _mapping_version, _row_hash, _run_id, _source, id, tenant_id) — renaming a source column AWAY from one of these is what the rename is for, renaming into one only recreates the collision
    ```

- Renaming onto a column the file already has overwrites it, and counts one `cell_errors` per row.

### `coalesce` — first non-blank of several columns

```yaml
row:
  - coalesce: { column: display_name, from: [trade_name, name] }
```

| `display_name` | `trade_name` | `name` | → `display_name` |
|---|---|---|---|
| *(absent)* | `Dupont` | `DUPONT SARL` | `Dupont` |
| *(absent)* | *(blank)* | `DUPONT SARL` | `DUPONT SARL` |
| `Kept` | `Dupont` | `DUPONT SARL` | `Kept`: a filled target is never touched |

It copies the value as it arrived, before the cell hooks change it.

### `defaults` — fill blanks in several columns

```yaml
row:
  - defaults: { is_active: "Y", country: FR }
```

| `is_active` | → |
|---|---|
| `N` | `N`: never overwritten |
| *(blank)* | `Y` |
| *(absent)* | `Y`: the column is created |

One column, later in the order: [`default`](#default-fill-one-blank-column).

## Rows that must not land incomplete

### `validate-row` — rows missing mandatory fields

```yaml
row:
  - validate-row: { required: [code, name] }
```

A file with `C1,Acme Corp` and `C2,` (no name):

```
$ lm run get 8b5abecd
ID        CONNECTOR      ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
8b5abecd  csv-customers  default   Completed  2   1    1        1             2026-12-28 16:15  2026-12-28 16:15  2026-12-28 16:15
⚠ 1 rows quarantined — see: lm dlq list --run 8b5abecd-37c0-4dd9-a61c-9a9288998201
```

- `C1` lands. `C2` goes to the dead letters, with the reason `required column 'name' is missing or blank`.
- Place `validate-row` **before** `split-row`. `lm validate` refuses the other order.
- Fix the source, run again, then close the dead letter:
  [Diagnosing a failed run](../recipes/diagnose-a-run.md#3-fix-re-run-close-the-loop).

### An unreadable amount is a wrong row: `on-error: dlq`

By default, a value a hook cannot read is emptied, and the row lands. For an invoice, an amount
written but unreadable, such as `n/a`, is wrong. Say so for that column. The file:

```csv
--8<-- "docs/connectors/csv/data/invoices.csv"
```

The manifest's mapping:

```yaml
  mapping:
    on-error:
      fields: { amount_eur: dlq }   # this column: set the row aside
      default: soft                 # every other column: write it, count the cell
    cell:
      - parse-number: { column: amount_eur, decimal-separator: "." }
```

The run sets `F-1002` aside, as it was read:

```
$ lm run get 27fed535
ID        CONNECTOR     ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
27fed535  invoices-dlq  default   Completed  3   2    1        1             2026-12-28 16:15  2026-12-28 16:15  2026-12-28 16:15
⚠ 1 rows quarantined — see: lm dlq list --run 27fed535-1045-40ae-b400-db3f43a2d8e8
$ lm dlq get 679a4378-a920-44e1-9c7c-74bc362f9488
ID:        679a4378-a920-44e1-9c7c-74bc362f9488
Connector: invoices-dlq (ff08d31e-fe8c-4641-8f6d-b53fca777bf2)
Run:       27fed535-1045-40ae-b400-db3f43a2d8e8
Reason:    MappingFailed
Attempts:  1
Message:   amount_eur: parse-number could not read the value
Detail:    {"field":"amount_eur","message":"parse-number could not read the value"}
Payload:   {"customer":"Globex","amount_eur":"n/a","invoice_no":"F-1002"}
Resolution: open
```

- Three modes: `soft` (the default) writes the row; `dlq` sets it aside; `fail` stops the run.
- For a `parse-*` hook, a blank cell (empty, spaces, tabs) is not unreadable. It stays empty, is not
  counted, and `on-error` does not see it.
- A row whose amount is missing is `validate-row`'s job: [rows missing mandatory fields](#validate-row-rows-missing-mandatory-fields).
- `fields` names the `column:` of a hook. Full example: `docs/connectors/csv/72-on-error-dlq.yaml`.

## Broken text

### `clean` — BOM, stray whitespace, control characters

```yaml
cell:
  - clean: { columns: [name, note], strip: true, remove-control-chars: true, normalize-unicode: NFC }
```

| In | Out |
|---|---|
| `﻿  hello\t` (a BOM, two spaces, a tab) | `hello` |
| `Café` written as `e` + a separate accent | `Café` with one `é` (`NFC`) |

- A BOM at the start is always removed. The three switches are off by default.
- Use `NFC` when two exports spell the same accent two ways and your keys stop matching.

### `fix-mojibake` — accents came out as `BÃ©nÃ©dict`

A Windows export often garbles accents. This hook repairs them, only when it recognizes the
pattern:

```yaml
cell:
  - fix-mojibake: { columns: [name, city] }
```

| In | Out |
|---|---|
| `BÃ©nÃ©dict Martin` | `Bénédict Martin` |
| `CAFÃ‰ DU PORT`, `lâ€™atelier`, `10 â‚¬` | `CAFÉ DU PORT`, `l’atelier`, `10 €` |
| `Bénédict Martin` | unchanged: a clean value is never touched |
| `BÃ©nÃ©dict €` | **unchanged**, +1 `cell_errors`: repairing it would garble the `€` |

A value it declines lands as it arrived. Re-export it from the source with the right encoding.

### `decode-html-entities` — `&amp;` in text

| In | Out |
|---|---|
| `Eau &amp; Soleil` | `Eau & Soleil` |
| `caf&eacute;` | `café` |

### `replace-smart-quotes` — curly quotes from Word and Excel

| In | Out |
|---|---|
| `“Eau & Soleil” – depuis 1998…` | `"Eau & Soleil" - depuis 1998...` |
| `l’été` | `l'été` |
| `«bonjour»` | `"bonjour"` |

### `strip-invisible` — a code that "looks equal" but never matches

| In | Out |
|---|---|
| `AB​CD` (an invisible space inside) | `ABCD` |
| `soft­hyphen` | `softhyphen` |

### `remove-diacritics` — ASCII-only identifiers

| In | Out |
|---|---|
| `Montréal` | `Montreal` |

### `upper` / `lower` / `titlecase` — case

| Hook | In | Out |
|---|---|---|
| `upper` | `sarl` | `SARL` |
| `lower` | `Montreal` | `montreal` |
| `titlecase` | `MARTIN  DUPONT` (two spaces) | `Martin Dupont` |

They change text cells only. `titlecase` also collapses repeated spaces.

### `truncate` — hard cut

`- truncate: { column: name, length: 60 }` keeps the first 60 characters.

All these hooks take `columns: [a, b]`, or every column when `columns` is left out:

```yaml
cell:
  - decode-html-entities: { columns: [slogan] }
  - replace-smart-quotes: { columns: [slogan] }
  - strip-invisible: { columns: [code] }
  - remove-diacritics: { columns: [city] }
  - titlecase: { columns: [name] }
```

## Dates, amounts and flags

### `parse-date` — dates are `31/12/2019`

```yaml
cell:
  - parse-date: { column: signup_date, formats: ["dd/MM/yyyy", "yyyy-MM-dd HH:mm:ss"] }
```

| In | Out |
|---|---|
| `31/12/2019` | `2019-12-31`: a **date** |
| `2004-10-18 23:42:39` | `2004-10-18 23:42:39+00`: a **timestamp** |
| `12/31/2019` | *(empty)*, +1 `cell_errors`: no format matched |
| `31/02/2026` | *(empty)*, +1 `cell_errors`: February has no 31st |

- **One column holds one type.** If some values have a time and others do not, the column is text.
- Formats are tried in order.
- `dd` is the day, `MM` the month, `yyyy` the year. **Lowercase `mm` means minutes**: the classic
  trap.
- A format with a time (`HH:mm`) gives a timestamp. Without, a date.
- **Do not mix dates and timestamps in one column.** The table shows each form alone in its column. Mixed from
  the first rows, the column is text. If the first rows hold dates only, a later row with a time stops the run, and the
  message names the column. Write each form to a column of its own.

#### Which time zone a time is in

An ERP writes `2026-08-02 23:30:00` without a time zone. Say which one it is:

```yaml
cell:
  - parse-date: { column: stamp, formats: ["yyyy-MM-dd HH:mm:ss"], zone: Europe/Paris }
```

| In | `zone` | Stored (shown in UTC) |
|---|---|---|
| `2026-08-02 23:30:00` | *(none)* | `2026-08-02 23:30:00+00`: read as UTC |
| `2026-08-02 23:30:00` | `Europe/Paris` | `2026-08-02 21:30:00+00`: Paris is UTC+2 in summer |
| `2026-01-15 23:30:00` | `Europe/Paris` | `2026-01-15 22:30:00+00`: UTC+1 in winter |
| `2026-08-02` | `Europe/Paris` | `2026-08-02`: a date has no time |

- An unknown zone is refused at `lm validate`.
- Fusing these dates with an ERP's in an entity: [Dates across sources](../entities-types.md).

#### A two-digit year

A year written `98` does not say its century. Say where the 100 years start with `century-from`:

```yaml
cell:
  - parse-date: { column: since, formats: ["MM/dd/yy"], century-from: 1950 }
```

| In | `century-from` | Stored |
|---|---|---|
| `12/03/98` | `1950` | `1998-12-03` |
| `01/15/05` | `1950` | `2005-01-15` |
| `01/01/49` | `1950` | `2049-01-01` |
| `01/01/50` | `1950` | `1950-01-01` |
| `12/03/98` | `1900` | `1998-12-03` |
| `01/15/05` | `1900` | `1905-01-15` |

- `century-from: 1950` reads `yy` as 1950 to 2049.
- A `yy` format without `century-from` is refused at `lm validate`: no default is right for every source.
- `century-from` with no `yy` format is refused too: it would do nothing.
- A four-digit year (`yyyy`) needs neither.

### `parse-number` — numbers are `1 234,56 €` or `(123)`

```yaml
cell:
  - parse-number: { column: balance, decimal-separator: ",", negatives-in-parens: true }
```

| In | Out |
|---|---|
| `1 234,56 €` | `1234.56` |
| `(123)` | `-123` |
| `(-5)` | *(empty)*, +1 `cell_errors`: it is marked negative twice |
| `$1,234.50` with `decimal-separator: "."` | `1234.50` |
| `1.234,56` | `1234.56`: the dot groups thousands |
| `12.5` | *(empty)*, +1 `cell_errors`: the comma is declared, and this dot does not group thousands |
| `n/a` | *(empty)*, +1 `cell_errors` |

It removes currency signs and spaces. A new column is a decimal column (`NUMERIC`): each value
keeps the decimals it was written with, `3250.00` stays `3250.00`.

#### Without `decimal-separator`

Without `decimal-separator`, the transformer reads a number only when it can mean one thing:

| In | Out |
|---|---|
| `1,234.56` · `1.234,56` | `1234.56`: the last separator is the decimal one |
| `1,234,567` · `1.234.567` | `1234567`: a repeated separator groups thousands |
| `12,5` · `0,125` · `1234,567` | `12.5` · `0.125` · `1234.567` |
| `1,234` · `1.234` | *(empty)*, +1 `cell_errors` |
| `1,23.5` · `1.23,5` | *(empty)*, +1 `cell_errors`: the first separator does not group thousands |

`1,234` is 1234 in a US export and 1.234 in a French one. The transformer does not guess. The dead
letter says why: `one separator before three digits reads two ways: declare decimal-separator`.
Say which separator the source writes, and `1,234` reads one way.

#### An integer column: `integer: true`

An identifier or a count is a whole number. Say so:

```yaml
cell:
  - parse-number: { column: m_product_id, integer: true }
```

| In | Out |
|---|---|
| `1024944` | `1024944`: an **integer** |
| `7.0000` | `7` |
| `7.1` | *(empty)*, +1 `cell_errors`: not a whole number |

### `parse-quantity` — a number and its unit in one cell, `12,5 kg`

A goods receipt typed by hand writes the quantity and its unit together. `parse-quantity` splits
them: the number into `value`, the unit into `unit`. The cell it reads, `column`, stays as typed.

```yaml
cell:
  - parse-quantity: { column: quantity, value: qty, unit: unit, decimal-separator: "," }
```

| `quantity` | `qty` | `unit` |
|---|---|---|
| `12,5 kg` · `12,5kg` | `12.5` | `kg` |
| `3 pce` | `3` | `pce`: a unit the hub does not know, written as typed |
| `12 €` · `20 degC` | `12` · `20` | `EUR` · `°C`: as [the hub writes them](../units.md#the-units-the-hub-knows) |
| `env. 4 kg` · `kg 4` · `4` | *(empty)* | *(empty)*, +1 `cell_errors` |
| `12 Kg` | *(empty)* | *(empty)*, +1 `cell_errors`: nearly `kg`, and the hub does not guess |
| `3 gal` | *(empty)* | *(empty)*, +1 `cell_errors`: US or UK gallon |
| `1 kg 500 g` · `4 kg env.` | *(empty)* | *(empty)*, +1 `cell_errors`: a word after the unit is no unit |

- The number follows [`parse-number`](#parse-number-numbers-are-1-23456-or-123)'s rules:
  `decimal-separator`, and without it, `1,234 kg` reads two ways and is refused. A space may be a
  no-break one, as a spreadsheet writes `12,50 €` in French.
- A unit of several words is one the hub knows (`US gal`). Any other word after the unit makes
  the cell unreadable.
- A number with no unit is refused: a quantity has one. For a column with no unit, use
  `parse-number`.
- `units: [kg, pce]` lists the units the source may write. Any other is refused. `value` may be
  `column` itself: the text is then replaced by its number.
- A unit the tenant defines in [its `kind: Units`](../units.md#a-tenants-own-units-specunits) reads
  as that unit: `12 tonneaux` is `12` and `tonneau`. `units:` reads it the same way.
- A name in `units:` that is nearly one of the tenant's units, such as `Tonneau`, is refused when
  the connector is applied. It is refused again before each run: the tenant may name `tonneau`
  after the connector was applied.
- A refused cell empties both `value` and `unit`, and counts once. With `on-error: dlq`, the row
  goes to the dead letters as it was read, and the message says why without quoting the value:
  `quantity: parse-quantity could not read the value: not a number followed by its unit`. An empty
  cell is not counted, and writes nothing over `value` or `unit`.
- `on-error.fields` names the `column` it reads, `quantity` here. Naming `qty` or `unit` decides
  nothing.

An Entity then converts each row's quantity into its column's unit, with
[`units: { qty: "{unit}" }`](../units.md#two-sources-two-units-units).

### `parse-boolean` — flags are `0/1`, `O/N` or `Oui/Non`

```yaml
cell:
  - parse-boolean: { column: actif }
```

| In | Out |
|---|---|
| `1`, `true`, `yes`, `y`, `oui`, `o`, `vrai`, `t` | `true` |
| `0`, `false`, `no`, `n`, `non`, `faux`, `f` | `false` |
| `2`, `peut-être` | *(empty)*, +1 `cell_errors` |

Case and spaces do not count. A new column is a **boolean**: `WHERE actif` filters it.

A source with its own words lists them. They replace the defaults, not add to them:

```yaml
cell:
  - parse-boolean: { column: statut, true: [A, Actif], false: [I, Inactif] }
```

A word in both lists is refused when the manifest is checked.

**A column is typed when the table is created.** Three consequences:

- If the first rows leave the column empty, it is created as text, and stays text.
- Adding `parse-date`, `parse-number`, `parse-boolean`, `parse-coordinates` or `parse-quantity` to a connector that already ran does not change its
  column. `lm apply` tells you, with a warning naming the column and its type. Create the table again:
  [the four steps](../entities-types.md#type-it-at-the-door-four-steps). The next run reads the files again.
- Removing one of them does not change the column either. The column stays a date, or a number, and the file sends text:
  every run ends `Failed`. `lm apply` tells you. Create the table again, by the same four steps.

!!! warning "Another connector writes the same table?"
    Deleting yours then removes your rows only. The table stays, with its types. `lm apply` and the failed run tell you.
    Give your connector a table of its own:

    - `csv-file`: another `metadata.name`;
    - `jdbc-generic`: a `target:` on the table;
    - `kafka`: another `name` in `spec`.

    Run it, then point your entities at the new table.

## Codes and labels

### `lookup` — translate codes with an inline table

```yaml
cell:
  - lookup: { column: is_active, table: { "Y": "true", "N": "false" }, on-missing: null }
```

| In | `on-missing: keep` *(default)* | `null` | `error` | `INACTIVE` (any value) |
|---|---|---|---|---|
| `Y` | `true` | `true` | `true` | `true` |
| `?` | `?` | *(empty)*, +1 `cell_errors` | **the run fails** | `INACTIVE` |

The translated values land as text.

### `default` — fill one blank column

```yaml
cell:
  - default: { column: legal_form, value: "NONE" }
```

| In | Out |
|---|---|
| `SARL` | `SARL`: never overwritten |
| *(empty)* | `NONE` |

## Emails and phones

### `parse-email` — trim, lowercase, validate

`- parse-email: { column: contact_email, lower: true }`

| In | Out |
|---|---|
| `  Contact@Example.COM ` | `contact@example.com` |
| `contact at example` | *(empty)*, +1 `cell_errors` |

### `parse-phone` — one format for every phone

`- parse-phone: { column: phone, default-region: FR }`

| In | Out |
|---|---|
| `06 12 34 56 78` | `+33612345678` |
| `+1 415 555 2671` | `+14155552671`: a full number ignores the region |
| `abc` | *(empty)*, +1 `cell_errors` |

Set `default-region` to the source's country. The default is `US`: French numbers would land wrong.

## GPS coordinates

### `parse-coordinates` — GPS points typed by several tools

A sites export carries its points as each tool wrote them: a decimal comma, degrees-minutes-seconds,
a hemisphere letter, a pair the wrong way round, a `0;0` left by a geocoder, metres:

```csv
--8<-- "docs/connectors/csv/data/delivery-sites.csv"
```

`parse-coordinates` reads the two columns together:

```yaml
  mapping:
    cell:
      - parse-coordinates:
          lat: latitude
          lon: longitude
          within: [41.0, -5.5, 51.5, 10.0]   # south, west, north, east: mainland France
          swapped: fix                        # exchange a swapped pair instead of emptying it
          reason: coord_issue                 # the column that says why
```

```
$ lm connector run delivery-sites
$ lm run get a9e2b3f1
ID        CONNECTOR       ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
a9e2b3f1  delivery-sites  default   Completed  9   9    0        0             2026-12-28 16:15  2026-12-28 16:15  2026-12-28 16:15
⚠ 2 cell(s) not delivered as declared (a hook, or a promoted value of the wrong type) — the rows were still written
```

```
lumnik=> select site, city, latitude, longitude, coord_issue from connector.t_delivery_sites order by site;
 site |     city     | latitude  | longitude |        coord_issue
------+--------------+-----------+-----------+---------------------------
 S01  | Lyon         |   45.7302 |    4.8309 |
 S02  | Villeurbanne |   45.7719 |    4.8902 |
 S03  | Paris        | 48.836667 |  2.382778 |
 S04  | Caen         |   49.1829 |   -0.3707 |
 S05  | Marseille    |   43.2965 |    5.3698 | swapped: exchanged
 S06  | Tours        |   47.3941 |    0.6848 | swapped: exchanged
 S07  | Lille        |           |           | outside the declared area
 S08  | Toulouse     |           |           | not degrees
 S09  | Bordeaux     |           |           |
(9 rows)
```

- Every site keeps its row.
- Six pairs are numbers now, in decimal degrees. `latitude > 48` compares numbers.
- Two pairs are emptied, and `coord_issue` says why. The run counts them: `2 cell(s)`.
- Bordeaux had no point: nothing is counted.
- To list the sites to fix at the source: `where coord_issue is not null`.

**What it reads.** A cell is one of these, and nothing else:

| Written as | Example | Read as |
|---|---|---|
| a decimal number, point or comma, with an optional sign | `45,7719`, `-1.5536` | `45.7719`, `-1.5536` |
| a number with a hemisphere letter, before or after | `49.1829 N`, `O 0.3707` | `49.1829`, `-0.3707` |
| degrees, minutes and optional seconds, with a hemisphere letter | `48°50'12"N`, `43°42'N`, `43 17 42 N` | `48.836667`, `43.7`, `43.295` |

- `S`, `W` and `O` (Ouest) give a negative number.
- A sign **and** a letter (`-49.1193 N`) is not read: nothing says which one is right.
- The typographic marks a spreadsheet leaves (`′`, `″`) read like `'` and `"`.
- Minutes without degrees (`30'N`) are not read.
- A number lands with six decimals at most, about ten centimetres.

**`within` says where your points are.** A pair outside it is emptied. This is what catches `0;0`:
it is a real place, in the Gulf of Guinea, so only the rectangle can refuse it. Write it as south,
west, north, east. A rectangle across the 180° meridian is refused.

**A swapped pair.** Marseille arrived as `5.3698;43.2965`. Both numbers pass as a latitude and as a
longitude, so only `within` shows the pair is the wrong way round. A letter shows it too: Tours has
`0.6848 E` under `latitude`.

- With `swapped: fix`, the two values are exchanged, and `coord_issue` reads `swapped: exchanged`.
- Without it, the pair is emptied, and `coord_issue` reads `swapped`.
- A letter is never contradicted. `6.1844 N;48.6921 E` is not exchanged: the export says north,
  then east. It is `outside the declared area`.
- Without `within`, a swapped pair with no letter is seen only when a number is out of range for
  its column (`100.5;45.2`). `2.35;48.85` is left as it is, and `0;0` lands as a point.

**The reasons `reason:` writes.** Leave `reason:` out and no column is added.

A file with two points per row (pick-up and delivery) takes two `parse-coordinates` entries. Give
each one its own reason column. With one shared column, a row shows only one of its two reasons.

| Reason | When |
|---|---|
| `half a point` | one cell is blank, the other is not |
| `not a coordinate` | a cell is none of the spellings above, or the two letters contradict each other |
| `not degrees` | a latitude beyond ±90 or a longitude beyond ±180: metres, for example |
| `outside the declared area` | real degrees, outside `within` |
| `swapped` | a swapped pair, without `swapped: fix` |
| `swapped: exchanged` | a swapped pair, exchanged; the point is kept |

**To set a row aside instead of emptying its pair**, write `default: dlq` under
[`on-error`](transformers-reference.md#when-a-hook-cannot-deliver-cell_errors-and-on-error):

```yaml
  mapping:
    on-error:
      default: dlq
    cell:
      - parse-coordinates:        # the same entry as above
```

The two sites go to the dead letters, as they were read:

```
$ lm run get e2252be5
ID        CONNECTOR           ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
e2252be5  delivery-sites-dlq  default   Completed  9   7    2        2             2026-12-28 16:15  2026-12-28 16:15  2026-12-28 16:15
⚠ 2 rows quarantined — see: lm dlq list --run e2252be5-a767-4aad-95eb-a953920da49d
```

Each dead letter says why its pair was refused, with the reasons of the table above:

```
$ lm dlq get 487a1413-c2bf-4594-a365-7985cb17e142
ID:        487a1413-c2bf-4594-a365-7985cb17e142
Connector: delivery-sites-dlq (2d5095fe-e6d7-4bf9-8bf2-ca31a3917d16)
Run:       e2252be5-a767-4aad-95eb-a953920da49d
Reason:    MappingFailed
Attempts:  1
Message:   parse-coordinates: parse-coordinates could not read the value: outside the declared area
Detail:    {"field":"parse-coordinates","message":"parse-coordinates could not read the value: outside the declared area"}
Payload:   {"city":"Lille","site":"S07","latitude":"0","longitude":"0"}
Resolution: open
```

- Write `default`, not `fields`. `fields: { latitude: dlq }` does nothing here: a pair is not one column.
- `default` applies to every other transformer of the mapping too.
- The message ends with the reason. The payload is the row as it was read, before the pair was emptied.
- `default: fail` stops the run with the same reason.

**A malformed `within` is refused before any row**, by name:

```
$ lm validate -f 74-parse-coordinates.yaml
✗ 74-parse-coordinates.yaml — 1 error(s), 0 warning(s)

  ERROR    spec.mapping.cell[0].parse-coordinates
          parse-coordinates hook: 'within': south must be below north
          → The Transformers page lists parse-coordinates's parameters

Fix errors above before running 'lm apply -f 74-parse-coordinates.yaml'.
Error: validation failed: 1 error(s)
```

- It runs on a `csv-file` connector and on a REST endpoint, like every transformer. On a REST
  endpoint, add the reason column to `promote`, without `path`:
  `{ name: coord_issue, type: text }`.
- It does not convert a projection: Lambert 93 metres are `not degrees`.
- It does not find the coordinates of an address.

Full example: `docs/connectors/csv/74-parse-coordinates.yaml`.

## Patterns

### `regex-replace` — normalise with a pattern

```yaml
cell:
  - regex-replace: { column: name, pattern: "\\s+", replacement: " " }
```

| In | Out |
|---|---|
| `DUPONT   SARL` | `DUPONT SARL` |

- Every match is replaced. Without `replacement`, the match is deleted.
- In `replacement`, `$1` is the first group. Write a literal `$` as `\\$`.

### `regex-extract` — pull a piece into its own column

```yaml
cell:
  - regex-extract:
      column: name
      pattern: "\\b(SARL|SAS|EURL|SCI)\\b"
      groups: { 1: legal_form }
```

| `name` | → `legal_form` |
|---|---|
| `DUPONT SARL` | `SARL` |
| `Standard` | *(empty)*: no match |

- Each group writes into a **new** column. A column the row already holds is refused: by
  `lm validate` when the file's columns are known before it is read, otherwise by the run,
  which fails with `regex-extract: column '…' is already in the row`. To rewrite a value in
  place, use `regex-replace`.
- A miss is not counted: an optional field misses on many rows. A column that is empty on every
  row means the pattern never matched.
- Every row must match? Add `required: true`: a miss then counts one `cell_errors`.
- Follow it with [`default`](#default-fill-one-blank-column) to give the misses a value.

## Several values in one cell

### `split` — parts into new columns

```yaml
cell:
  - split: { column: tags, by: ";", into: [tag1, tag2, tag3] }
```

| `tags` | `tag1` | `tag2` | `tag3` | `cell_errors` |
|---|---|---|---|---|
| `retail;online;b2b` | `retail` | `online` | `b2b` | — |
| `retail;online` | `retail` | `online` | *(empty)* | **+1**: fewer parts |
| `a;b;c;d` | `a` | `b` | `c` | **+1**: `d` has nowhere to go |

The row stays one row. `into-array: true` writes one array instead.

### `split-row` — one row per value of `a;b;c`

An order line lists its items in one cell:

```csv
order_no,items
ORD-1,TSH-BLEU-M|TSH-BLEU-M|CAP-NOIR
```

`split-row` makes one row per item. Two identical items would land as one row. Add `position`:
each row then carries its place, and both land.

```yaml
row:
  - split-row: { by: items, sep: "|", position: item_no }
```

| Without `position` | | With `position` | | |
|---|---|---|---|---|
| `order_no` | `items` | `order_no` | `items` | `item_no` |
| `ORD-1` | `TSH-BLEU-M` | `ORD-1` | `TSH-BLEU-M` | `1` |
| `ORD-1` | `CAP-NOIR` | `ORD-1` | `TSH-BLEU-M` | `2` |
| | | `ORD-1` | `CAP-NOIR` | `3` |

- The other columns are copied onto each row. `IN` and `OUT` still count one source row.
- `position` names a new column.
- A separator written inside a value, such as EDIFACT's `?'`: add `escape: "?"`.

## A value written once, for the rows below

### `fill-down` — a value written once, for the rows that follow

A bank statement writes the account number once, on the first row of its block:

```csv
--8<-- "docs/connectors/csv/data/bank-statement.csv"
```

`fill-down` copies it onto the rows below, until the next account:

```yaml
  mapping:
    cell:
      - fill-down: { columns: [account] }
```

```
$ lm connector run bank-statement
$ lm run get ebd5d3dd
ID        CONNECTOR       ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
ebd5d3dd  bank-statement  default   Completed  5   5    0        0             2026-12-28 16:15  2026-12-28 16:15  2026-12-28 16:15
```

```
lumnik=> select account, booked_on, label, amount from connector.t_bank_statement order by account, booked_on;
    account     | booked_on  |        label         | amount
----------------+------------+----------------------+---------
 FR76-3000-0001 | 2026-10-01 | Solde initial        | 1200.00
 FR76-3000-0001 | 2026-10-03 | Virement client ACME | 450.00
 FR76-3000-0001 | 2026-10-05 | Prélèvement URSSAF   | -320.00
 FR76-3000-0002 | 2026-10-01 | Solde initial        | 800.00
 FR76-3000-0002 | 2026-10-04 | Carte bancaire       | -42.50
(5 rows)
```

Every movement now carries its account. Full example: `docs/connectors/csv/70-fill-down.yaml`.

**Start again at each block: `reset-when`.** An order export writes an `H` row (the order), then
its `L` rows (the lines). The second order has no customer:

```csv
--8<-- "docs/connectors/csv/data/order-lines.csv"
```

Without care, `SO-2` would inherit `ACME`. `reset-when` forgets what is carried at each `H` row:

```yaml
      - fill-down: { columns: [order_no, customer], reset-when: { column: type, in: [H] } }
```

```
lumnik=> select type, order_no, customer, sku, qty from connector.t_order_lines_reset order by order_no, type, sku;
 type | order_no | customer |   sku   | qty
------+----------+----------+---------+-----
 H    | SO-1     | ACME     |         |
 L    | SO-1     | ACME     | PMP-100 | 2
 L    | SO-1     | ACME     | VAN-200 | 1
 H    | SO-2     |          |         |
 L    | SO-2     |          | FLT-300 | 5
(5 rows)
```

- Each file starts with nothing carried.
- A `filter-where` runs before: a row it drops is never carried from. Filter the `H` rows out
  later, in a view, not here.
- `fill-down` follows the file's order. `lm validate` refuses it beside `sort-by`.

Full example: `docs/connectors/csv/71-fill-down-reset.yaml`.

## Identifiers

### `to-uuid` — an id column holds junk like `N/A` or `0`

Two knobs: `generate` decides an **empty** cell, `on-invalid` a cell holding junk.

```yaml
cell:
  - to-uuid:
      column: customer_id
      generate: true          # an EMPTY cell gets a new id
      on-invalid: keep        # a cell holding "N/A" is left alone for you to look at
```

| The cell holds | `generate` | `on-invalid` | Result | `cell_errors` |
|---|---|---|---|---|
| a valid UUID | any | any | unchanged | — |
| nothing | `false` *(default)* | any | stays empty | — |
| nothing | `true` | any | a new id | — |
| `N/A` | any | `null` *(default)* | emptied | **+1** |
| `N/A` | any | `generate` | a new id **in place of** `N/A` | **+1** |
| `N/A` | any | `keep` | `N/A`, untouched | — |

**A generated id changes at every run.** To keep one id per row, derive it from a column:

```yaml
cell:
  - to-uuid: { column: ext_id, generate-from: code }   # F0004 gets the same id every night
```

!!! warning "`on-invalid: generate` invents an identifier"
    The new id replaces a value your source sent, and joins to nothing elsewhere. Only a few rows
    dirty? Run once with `keep` and look at them first.

## Sensitive data

### `mask` — a column holds card/PII data

```yaml
cell:
  - mask: { column: card_number, keep-last: 4 }
```

| In | Out |
|---|---|
| `4556123498761234` | `************1234` |
| `contact@example.com` with `keep-first: 2, keep-last: 4` | `co*************.com` |
| `1234` | `1234`: **not masked**, too short |

!!! warning "Two things to know before trusting `mask`"
    - A value not longer than `keep-first + keep-last` lands unmasked.
    - **A dead letter keeps the raw value.** A row set aside before the cell tier is shown unmasked
      by `lm dlq get`.

## Provenance and order

### `enrich-context` — stamp provenance on every row

```yaml
dataset:
  - enrich-context: { source_system: siebel, site: lyon }
```

Every row gains `source_system = siebel` and `site = lyon`. An existing value is never overwritten.

The table already says when each row was written: in `_ingested_at`, or in `indexed_at` for a REST endpoint. Do not
stamp it yourself with `"${now}"`: the value changes at each read, so an unchanged row read again counts as a changed one. In a drop folder it
lands a second time. `lm validate` warns about it.

### `sort-by` — order within the chunk

`- sort-by: { columns: [c_bpartner_id] }` sorts each block of 500 rows, as text, empty values
first. It never sorts the whole file.

## Order matters

!!! tip "Three placements to get right"
    - `validate-row` **before** `split-row`. `lm validate` refuses the other order.
    - `regex-extract` **before** `mask`: after `mask`, the value is stars.
    - `default` **after** the `regex-extract` whose misses it fills.

## Troubleshooting

| You see | Do this |
|---|---|
| Rows missing, and no dead letter | A `filter-where` or `skip-empty-rows` dropped them. Read `SKIPPED` in `lm run get`. |
| `DEAD-LETTERS` > 0, reason `MalformedSource` | The file itself is broken: wrong column count, unclosed quote. `lm dlq get <id>` shows the line. Fix the export. |
| A column is empty on some rows, the rows landed | A hook could not read those values. `lm run get` warns with `⚠ N cell(s) not delivered as declared`. |
| A `regex-extract` column is empty on every row | The pattern never matched. Test it on a real value. |
| The mapping seems to do nothing | You loaded with `lm csv ingest`, which never transforms. |
| `lm validate`: `unknown cell hook: …` | A typo, or the hook is under the wrong tier. The refusal lists the tier's hooks. |
| A run fails and says `run lm endpoint reset-cursor <connector>/<endpoint>` | The file or the mapping changed while a `fill-down` run had stopped halfway. Run the command: the next run reads the file again from its start. |
| `aggregator is not supported on csv-file connector runs` | Group the rows in the source export instead. |
| `lm validate` refuses `spec.mapping.cell[N].kotlin` | [Kotlin hooks](kotlin-hooks.md#check-what-the-hub-holds) |

## See also

- [Transformers — reference](transformers-reference.md): every hook and parameter.
- [Kotlin hooks](kotlin-hooks.md): your own code, when no transformer fits.
- [CSV & files](csv.md): the connector these hooks run in.
- `docs/connectors/csv/` in the repository: the runnable manifests.
