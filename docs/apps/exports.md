# kind: Export — deliver data as CSV

> A `kind: Export` delivers **one source as one CSV file, to one destination** (SFTP or S3), on
> demand or on a schedule. The source is an entity, a metric's newest result, or a scope's open
> decisions. You pick the columns, and can rename and format them for the partner.
> Each run leaves a receipt. A delivered file is **never overwritten**.

| | |
|---|---|
| **Kind** | `Export` (`apiVersion: apps.lumnik.io/v1`, strictly checked) |
| **Source** | one [entity](../entities.md), the newest result of one materialised [metric](metrics.md) ([A metric's result](exports-metric.md#deliver-a-metrics-newest-result)), or the open decisions of a scope ([The open decisions](exports-decisions.md#the-open-decisions-of-a-scope)) |
| **Format** | CSV, UTF-8 |
| **Shaping** | header names, per-column formatters, a row filter ([below](#shape-the-file-for-a-partner)) |
| **Destinations** | `sftp`, `s3` |
| **Schedulable** | cron, UTC |
| **Role** | `lm_integrator` for everything, reads included |

## Quickstart — apply, run, read the receipt

The export reads the `AcmeCustomer` entity. Without it, the apply is refused: `no entity named 'AcmeCustomer'`. Land the
[demo desk's sources](demo-desk.md#landing-the-sources), wait until its runs read `Completed` in `lm run list`, then apply the
entity:

```
$ lm entity apply -f docs/apps/demo/entities/10-customer.yaml
Applied entity "AcmeCustomer" → connector."v_acmecustomer"
```

The export:

```yaml
--8<-- "docs/apps/exports/10-sftp-daily.yaml"
```

**Replace `host`, `user` and `host_key_fingerprint` first**, with your partner's. The fingerprint:
`ssh-keyscan -p 22 sftp.partner.example | ssh-keygen -lf -`. Have your partner confirm it by phone or mail before you
use it. Copied as is, the run fails: there is no such server.

Store the private key once, then apply and run. The key is a multi-line PEM, so it goes in
through stdin:

```
$ lm secret set PARTNER_SFTP_KEY - < partner_ed25519
Created secret "PARTNER_SFTP_KEY"
$ lm secret scope PARTNER_SFTP_KEY desk     # the export's scope, and no other
scopes: desk
$ lm export apply -f docs/apps/exports/10-sftp-daily.yaml
Applied export "customers-daily" → entity AcmeCustomer, scope desk
$ lm export run customers-daily --wait
• export run d2828448-c4bb-4457-86e0-b717b2e1e744 accepted — waiting for the hub to record its outcome
Run           d2828448-c4bb-4457-86e0-b717b2e1e744
Export        customers-daily
Entity        AcmeCustomer
Scope         desk
Destination   sftp
Status        Completed
Trigger       manual
Attempt       1
Started       2026-12-28 21:54:19
Ended         2026-12-28 21:54:20
Rows          14
Bytes         1002
SHA-256       3bece3b0fb24c85f33465c26f59147030bf1e181b6e5029e6f2cda419d104259
Location      /inbound/customers-2026-12-28.csv
```

- **`--wait` exits 0 only on `Completed`.**
- Without `--wait`, `lm export run` returns as soon as the hub has *accepted* the run. Accepted
  does not mean delivered: the run is `Running`, or `Queued` with the run queue on.
- The `SHA-256` is computed over the exact bytes sent. Compare it with what the partner received.
- Times are shown in your terminal's time zone. The hub stores them in UTC.

## What an Export can send, and when

| You want to send | When | Read |
|---|---|---|
| an entity's rows | by hand, or on a cron | this page |
| one document's rows | the moment it enters a state: a loading ready to ship | <a id="deliver-when-a-document-enters-a-state"></a><a id="one-file-per-entry-in-order"></a><a id="a-document-with-no-row"></a><a id="the-document-key-in-a-file-name"></a><a id="when-the-definition-changes"></a><a id="when-the-destination-fails"></a>[When a document enters a state](exports-on-entry.md) |
| the newest result of a metric | by hand, or each time it is published | <a id="deliver-a-metrics-newest-result"></a><a id="on-each-publication"></a><a id="the-same-bytes-are-not-sent-again"></a><a id="when-the-hand-run-is-refused"></a><a id="when-the-partners-server-fails"></a><a id="what-the-partner-can-count-on"></a>[A metric's result](exports-metric.md) |
| a scope's open decisions | by hand, or on a cron | <a id="the-open-decisions-of-a-scope"></a><a id="what-the-file-holds"></a><a id="the-same-bytes-are-not-sent-again_1"></a><a id="when-something-changes-under-the-file"></a><a id="sizing"></a>[The open decisions](exports-decisions.md) |

<a id="when-a-unit-changes-under-it"></a>When the unit of one of its columns changes, an Export can be suspended: [An Export and its units](../units-changes.md#when-a-unit-changes-under-it).

## The manifest, field by field

| Field | Required | Rule |
|---|---|---|
| `metadata.name` | yes | the export's name, a slug, stored lower-cased (`Customers-Daily` becomes `customers-daily`), one per tenant. Re-applying the same name updates it |
| `spec.scope` | yes | one of the entity's declared `scopes`, and one you hold ([below](#scope-and-tenant)) |
| `spec.source.entity` | one of the three | an existing [entity](../entities.md), case-insensitive |
| `spec.source.metric` | one of the three | a materialised [metric](metrics.md) of the Export's scope ([A metric's result](exports-metric.md#deliver-a-metrics-newest-result)) |
| `spec.source.decisions.processes` | one of the three | the [Processes](processes.md) of the Export's scope whose open decisions it sends ([The open decisions](exports-decisions.md#the-open-decisions-of-a-scope)) |
| `spec.columns` | yes | canonical columns of the entity — a column it [joins from a metric](../entities-metric-joins.md#export-it) or a [formula](../entities-metric-joins.md#send-it-in-an-export) of it too, its run then recording the result of each metric it read —, no duplicates, in file order. Each one a bare name, or `{name, as, format, unit}` ([below](#shape-the-file-for-a-partner); `unit`: [in its receiver's unit](#in-its-receivers-unit)). `_entity_id`, `_conflicts`, `_resolution` and `_handle` are refused |
| `spec.filter` | no | the rows to keep: `column` plus `equals` or `in` ([below](#keep-only-some-rows)) |
| `spec.order` | yes | the sort, columns taken from `spec.columns` ([ordering](#ordering-and-the-receipt)) |
| `spec.format.kind` | yes | `csv`, the only format |
| `spec.format.delimiter` | no | one character, default `,`. Not `"`, a line break or NUL |
| `spec.format.encoding` | no | `UTF-8` (default) or `UTF-8-BOM`: the same, after a BOM, for [Excel on Windows](#open-it-in-excel) |
| `spec.format.header` | no | `true` (default) or `false` |
| `spec.destination` | yes | `kind: sftp` or `kind: s3`, [below](#destinations) |
| `spec.mode` | yes | `snapshot`, the only mode |
| `spec.schedule` | no | a 5-field UNIX cron, evaluated in UTC. Omit it for manual runs only |

Everything is checked at apply time: unknown keys, wrong types, a column the entity does not have,
a scope it does not declare, a bad cron or an unknown `${…}` token. The error names the field:

```
$ lm export apply -f customers-daily.yaml
Error: API error 400: spec.columns: 'phone' is not a column of entity 'AcmeCustomer'
```

## Destinations

**Credentials are never inline.** `password`, `private_key`, `access_key` and `secret_key` are
refused and the error names the `*_env` field to use instead. A `*_env` field holds the **name**
of a secret stored with [`lm secret set`](../admin-console-guide.md), never the value:

```
$ lm export apply -f leaky.yaml
Error: API error 400: 'password' is not accepted — store the credential via `lm secret set` and reference it as `password_env`
```

### SFTP

```yaml
destination:
  kind: sftp
  host: sftp.partner.example
  port: 22                          # optional, default 22
  user: lumnik
  path: /inbound/customers-${date}.csv
  key_env: PARTNER_SFTP_KEY         # OR password_env, exactly one of the two
  host_key_fingerprint: "SHA256:M0Is0aG8ubOr0cLpQs6QcDwVSxMkvmlfuW4K9Q6CJuc"   # required
```

- **The host key is always verified.** There is no `strict_host_key: false` on an export. Get the
  fingerprint from a machine you trust:
  `ssh-keyscan -p 22 sftp.partner.example | ssh-keygen -lf -`.
- The directory in `path` must exist. The hub does not create it.
- The partner never sees a half-written file. An existing file is never replaced.

### S3

```yaml
--8<-- "docs/apps/exports/20-s3-hourly.yaml"
```

- The object key is `prefix` + `filename`. `customers` and `customers/` both give
  `customers/x.csv`. A leading `/` is refused.
- `region` defaults to `eu-west-3`. Set `endpoint` only for S3-compatible stores (MinIO, R2…).
- `access_key_env` / `secret_key_env` default to `AWS_ACCESS_KEY_ID` / `AWS_SECRET_ACCESS_KEY`.
- An existing object is never replaced. The store must support conditional writes: AWS S3 does.
- Nothing is visible under the key until the upload completes.
- A write-only bucket works. If your account may also read the objects (`s3:GetObject`), the hub can tell its own file
  after a network cut: see [`collision`](#failures-and-whether-to-retry).

### File-name tokens

`path` (SFTP), `prefix` and `filename` (S3) accept two tokens, resolved in **UTC** against the run's
*artifact time*: the moment you asked for a manual run, or the cron slot for a scheduled one.

| Token | Resolves to | Two runs the same day |
|---|---|---|
| `${date}` | `2026-09-24` | the second one collides |
| `${timestamp}` | `20260924T040000Z` | distinct names (one per second) |

A literal name (`/inbound/customers.csv`) succeeds **once**. Every later run ends in
`collision`. Pick the token that matches your cadence: `${date}` for daily, `${timestamp}` for
anything more frequent.

An Export that delivers when a document enters a state also takes `${doc_key}` and `${entry_seq}`
([The document key](exports-on-entry.md#the-document-key-in-a-file-name)). An Export of a metric takes `${generation}`, and must carry it
([A metric's result](exports-metric.md#deliver-a-metrics-newest-result)).

## Scope and tenant

- **An export belongs to its tenant.** Another tenant never sees it, nor its rows.
- **`spec.scope` binds it.** To apply, the scope must be one the entity declares. If you are bound
  to scopes, it must also be one of yours. To list, read or run an export, you need that scope too;
  otherwise `Error: access refused (403): scope not granted`. See [Scopes](../rag/scopes.md).
- **A scheduled run has no user.** Its tenant and scope come from the stored manifest.
- **Every run checks the definition again** before any byte moves. If the entity was dropped,
  the scope was removed from it or a column is gone, the run fails with `definition`. That is the
  same sentence the apply would give today.

## The CSV bytes

| | |
|---|---|
| Encoding | UTF-8, **no BOM**; with `encoding: UTF-8-BOM`, the file starts with the 3 bytes `EF BB BF`, counted in its bytes and its SHA-256 |
| Line ending | `CRLF` (`\r\n`), after every record including the last |
| Delimiter | `spec.format.delimiter`, default `,` |
| Quoting | **every non-null value is quoted**, header included. `"` inside a value is doubled |
| NULL | an empty, **unquoted** field. In a file of one column, that is an empty line, which some CSV readers skip: they count fewer rows than `Rows` says |
| Empty string | `""` (quoted), so it stays distinct from NULL |
| Header | the `spec.columns` names in order, when `header: true` |
| No rows | a file with only the header, or a 0-byte file with `header: false` (the 3 bytes of the BOM alone with `UTF-8-BOM`). It is still published |

The desk's customers, as `lm entity export` writes them with the same rules (each line ends in
`\r\n`; P-1001 has no email):

```
"code","name","city","segment","credit_limit","email"
"P-1000","Hydraulique Lyon 1000","Lyon","GOLD","500","contact@hydraulique-lyon.example"
"P-1001","Roulements Bruxelles 1001","Bruxelles","SILVER","637",
```

Values are the canonical text in the entity view, as-is, unless the column declares
[`format` steps](#shape-the-file-for-a-partner).

### Open it in Excel

Excel on Windows reads a double-clicked `.csv` in the computer's own encoding, unless the file starts
with a BOM: without one, `Étanchéité` reads `Ã‰tanchÃ©itÃ©`. A French Excel needs the `;` delimiter, the
BOM and the decimal comma:

```yaml
format:
  kind: csv
  delimiter: ";"
  encoding: UTF-8-BOM
```

and [`format-number: { decimal-separator: "," }`](#format-number-decimal-comma-fixed-decimals) on each
decimal column. `lm entity export` writes the default, with no BOM: only an Export declares it.

!!! warning "A text that starts with `=`, `+`, `-` or `@` can become a formula"
    The file carries each value exactly as the source holds it. If someone typed `=HYPERLINK(…)` as a
    customer name, Excel runs it when you double-click the file. When you do not trust what is typed in
    the source, open Excel first: **Data → From Text/CSV**, choose the file, **Transform Data**, set the
    text columns to *Text*, then **Close & Load**.

## Shape the file for a partner

A partner's file spec usually asks for its own header names, its own codes, its own number
shape, no readable personal data, and only some rows. Declare it in the manifest. The hub then
builds the partner's file itself, with the same receipt and never-overwrite guarantees:

```yaml
--8<-- "docs/apps/exports/40-partner-file.yaml"
```

```
$ lm export apply -f docs/apps/exports/40-partner-file.yaml
Applied export "partner-customers" → entity AcmeCustomer, scope desk
$ lm export run partner-customers --wait
…
Status        Completed
Rows          8
Bytes         587
SHA-256       9599dfa99244aebf1677c2b0251bd07b37688761e46cd481b1cba97432e73c01
Location      s3://acme-outbound/partner/customers-2026-10-15.csv
```

The file the partner receives (`;` delimiter, each line ends in `\r\n`):

```
"CUST_NO";"RAISON_SOCIALE";"CAT";"ENCOURS";"EMAIL"
"P-1000";"Hydraulique Lyon 1000";"A";"500,00";"co**********************.example"
"P-1001";"Roulements Bruxelles 1001";"B";"637,00";
"P-1003";"Pneumatique Porto 1003";"A";"911,00";"ge*********************.example"
"P-1004";"Étanchéité Kraków 1004";"B";"1048,00";
…
```

A column is written in one of two ways. A bare name exports it as the entity holds it. The
long form renames it, formats it, or both:

```yaml
columns:
  - code                      # as the entity holds it, header "code"
  - name: segment             # the entity's column
    as: CAT                   # the header in the file
    format:                   # steps, run top to bottom on each value
      - lookup: { table: { GOLD: A, SILVER: B } }
```

- Headers must be unique in the file.
- `order` and `filter` always use the entity's names (`segment`, not `CAT`), and sort or filter on
  the entity's values, before any formatting.
- An empty cell stays empty. No formatter touches it.
- A [date column](../entities-types.md) is written in UTC, `2026-07-01 00:00:00+00`
  or `2026-07-01`, whatever zone the hub runs in; `format-date` gives it the partner's shape. It sorts
  by date, and a `filter` on it with dates is equal as an instant: `equals: "2026-07-01"` keeps the
  rows at that day's midnight UTC, as in a view.
- The same data gives the same file and the same SHA-256, so you can compare a retry.

### In its receiver's unit

A column may say the unit its receiver expects: `unit`, in its long form. The hub converts the
column into it as it reads it:

```yaml
columns:
  - code
  - name: weight              # the entity holds kg
    as: POIDS_LB
    unit: lb                  # the unit the receiver expects
    format:
      - format-number: { scale: 2 }
```

```text
"code","POIDS_LB"
"A","2.20"
"B","5.51"
```

- **The file does not name the unit.** It is the contract you agreed with the receiver.
- **The converted value is not rounded:** 1 kg is `2.2046226218487758` lb. `format-number`
  rounds it.
- **`order` and `filter` read the column in the entity's unit.**
- **A unit read from each row** (`unit: "{column}"` on the entity) converts when a `filter` holds
  that column to one unit, `{ column: chlore_unite, equals: g/L }`.
- **An Export of a metric** converts a measure from the unit the metric declares.
- **The apply refuses a column it cannot convert,** and every run asks again:

    ```text
    Error: API error 400: spec.columns[1].unit: weight holds kg — kg is a mass and m a length: one cannot become the other
    ```

    The other refusals:

    - the column holds no unit;
    - the unit is one the hub does not know, with its suggestion (`Lb`: did you mean `lb`?);
    - the column's unit is read from each row and no filter holds it to one;
    - two currencies.

### Keep only some rows

```yaml
filter:
  - column: segment
    in: [GOLD, SILVER]
  - column: city
    equals: Lyon
```

- Each entry is `column` plus `equals` (one value) or `in` (a list), never both. A row is kept only
  when **every** entry matches.
- `column` can be any column of the entity, even one you do not export.
- Values must match exactly what the entity holds: `Gold` is not `GOLD`. An empty cell never matches. The blanks
  at the end of a `CHAR` column do not count.
- Quote a value that looks like a number: `equals: "2024"`.

### Formatters

Four formatters exist. Each one below shows the manifest line, then what it writes.

#### `lookup`: your codes to the partner's codes

```yaml
format:
  - lookup: { table: { ACTIVE: A, CLOSED: C }, on-missing: error }
```

| Value | `on-missing` | Written |
|---|---|---|
| `ACTIVE` | any | `A` |
| `OTHER` | `keep` (default) | `OTHER` |
| `OTHER` | `UNKNOWN` (any other text) | `UNKNOWN` |
| `OTHER` | `error` | the run fails, nothing is published ([below](#what-is-checked-and-when)) |

`on-missing: ""` is refused when you apply: it would hand the partner empty cells without telling
anyone.

#### `format-date`: the partner's date shape

```yaml
format:
  - format-date: { pattern: dd/MM/yyyy HH:mm, zone: Europe/Paris }
```

| Value in the entity | `pattern` | Written |
|---|---|---|
| `2019-12-31` | `dd/MM/yyyy` | `31/12/2019` |
| `2004-10-18 23:42:39+00` | `dd/MM/yyyy HH:mm` | `18/10/2004 23:42` (UTC, the default) |
| `2004-10-18 23:42:39+00` | `dd/MM/yyyy HH:mm`, `zone: Europe/Paris` | `19/10/2004 01:42` |
| `2026-08-01 14:30:00` (no time zone in the value) | `HH:mm` | `14:30`: `zone` only converts a value that carries one |
| `2019-12-31` | `dd MMM yyyy` | `31 Dec 2019`: month names are in English |

Pattern letters: `dd` day, `MM` month, `yyyy` year, `HH` hour (00–23), `mm` minutes, `ss`
seconds. Capital **M** is the month, lowercase `mm` the minutes.

A letter that would write a wrong date is refused when you apply. The message gives the one to write:

```
$ lm export apply -f open-items-to-bank.yaml
Error: API error 400: spec.columns[1].format[0].format-date: pattern: 'm' is the minutes — write MM for the month
```

| You wrote | What it is | Write |
|---|---|---|
| `YYYY` | the year of the week: 28/12/2026 leaves as 28/12/2027 | `yyyy` |
| `DD/MM/yyyy` | the day of the year in place of the day | `dd/MM/yyyy` |
| `hh` alone | the hour on twelve: 14:30 leaves as 02:30 | `HH`, or `hh:mm a` |
| `dd/mm/yyyy`, `HH:MM` | the minutes for the month, the month for the minutes | `dd/MM/yyyy`, `HH:mm` |

An Export already in the hub with one of them fails at its next run (`definition`), with the same message. Correct it and
apply it again.

#### `format-number`: decimal comma, fixed decimals

```yaml
format:
  - format-number: { decimal-separator: ",", scale: 2 }
```

| Value | Parameters | Written |
|---|---|---|
| `1234.5600` | none | `1234.5600` |
| `1234.5600` | `decimal-separator: ","` | `1234,5600` |
| `1234.5650` | `decimal-separator: ","`, `scale: 2` | `1234,57` (rounded half up) |
| `-1234.5` | `scale: 0` | `-1235` |
| `42` | `scale: 2` | `42.00` |

No thousands separator is ever written.

#### `mask`: hide personal data

```yaml
format:
  - mask: { keep-first: 2, keep-last: 4 }      # mask-char: "*" by default
```

| Value | Parameters | Written |
|---|---|---|
| `4556123498761234` | `keep-last: 4` | `************1234` |
| `contact@example.com` | `keep-first: 2, keep-last: 4` | `co*************.com` |
| `1234` | `keep-last: 4` | `****` |

A value too short to keep anything is masked **entirely**.

### What is checked, and when

Every formatter and filter is checked when you apply. The error names the field:

```
$ lm export apply -f partner.yaml
Error: API error 400: spec.columns[3].format[0]: unknown formatter 'format-numbr' — expected one of [format-date, format-number, lookup, mask]
$ lm export apply -f partner.yaml
Error: API error 400: spec.filter[0].column: 'segmnt' is not a column of entity 'AcmeCustomer'
```

A value a formatter cannot write **fails the run** (`generation`). No file is published: a
half-formatted column is worse than none. The reason names the column and the formatter, never
the value. Here, the same manifest without its filter meets a `BRONZE` customer, which the table
does not list:

```
$ lm export run partner-customers-all --wait
…
Status        Failed
Failure       generation
Reason        column 'segment', formatter 'lookup': no entry in table for this value
```

To find the value, look at the column as the entity holds it, then add the value to the table,
choose an `on-missing`, or filter the row out:

```
$ lm entity export AcmeCustomer -o - | cut -d, -f1,4 | grep -v -e GOLD -e SILVER
"code","segment"
"P-1002","BRONZE"
"P-1006","BRONZE"
"P-1009","BRONZE"
"P-1011",
"P-1012",
"P-1013",
```

`BRONZE` is the value the table lacks. The three customers with no segment are not a problem:
an empty cell never reaches the formatter, so it stays empty in the file.

`format-date` fails the same way on a value that is not a date, `2019-02-30` included: it is
never moved to a valid day. It also fails when `pattern` asks for a field the value lacks
(`HH:mm` on a date). `format-number` fails on a value that is not a number.

`lm entity export` (the one-shot download) never formats or filters: it always gives every
column, as the entity holds it.

## Ordering and the receipt

- **The order never changes:** `spec.order`, then the other columns in their declared order,
  empty values last.
- **The same data gives the same bytes and the same SHA-256.**
- The receipt (`lm export status`) gives the rows, the bytes, the SHA-256 and the location. To
  check a delivery, compare the SHA-256 — not an S3 ETag.

## Managed export vs one-shot download

| | `lm export run` (managed) | `lm entity export` (one-shot) |
|---|---|---|
| Manifest | a `kind: Export` | none |
| Columns, order, format | from the manifest | all canonical columns, in declared order, default format (`,`, header) |
| Goes to | the SFTP / S3 destination | your machine |
| Ledger, retry, schedule | yes | no. Audited as data egress (rows, bytes, SHA-256) |

Use the one-shot for a quick look or a one-off hand-over:

```
$ lm entity export AcmeCustomer -o customers.csv
AcmeCustomer: 1099 bytes written to customers.csv (sha256 afa5c455ceaf9a2c6e0fae54b2fbc9b671893f22220c2c2c6a685969c0deceb5)
$ lm entity export AcmeCustomer -o customers.csv
Error: customers.csv already exists — refusing to overwrite it (use --force to replace it)
$ lm entity export AcmeCustomer -o - | head -3
```

- An interrupted download leaves nothing behind.
- An existing file is never replaced without `--force`.
- With `-o -`, bytes already written to stdout cannot be taken back. On failure the command
  still exits non-zero.

## Runs from `lm`

```
$ lm export list
NAME              SOURCE        SCOPE  DESTINATION  ON         STATE
customers-daily   AcmeCustomer  desk   sftp         0 4 * * *  
customers-hourly  AcmeCustomer  desk   s3           0 * * * *
$ lm export runs customers-daily
ID        STATUS     TRIGGER   ATTEMPT  ROWS  BYTES  STARTED           ENDED             FAILURE
c7d0e913  Failed     manual    1                   2026-09-24 11:30  2026-09-24 11:30  collision
3f1c0a2b  Completed  manual    1        14    1187   2026-09-24 10:02  2026-09-24 10:02
$ lm export status customers-daily           # the latest run in full; add a RUN_ID for another
$ lm export retry customers-daily 5e8a41f0 --wait
$ lm export get customers-daily              # the stored manifest
```

- `--timeout` (default 30m) and Ctrl-C only stop the **waiting**. The run carries on on the hub.
- `-o json|yaml` gives every command a stable machine-readable shape for scripts.
- Short ids from `lm export runs` are accepted everywhere.

### Stop a schedule or a trigger

To stop the scheduled runs, re-apply the manifest without `spec.schedule`. An export
[on a Workflow entry](exports-on-entry.md#deliver-when-a-document-enters-a-state) or
[on a metric's publication](exports-metric.md#on-each-publication) stops the same way, re-applied without `spec.on`:

```
$ lm export apply -f customers-daily.yaml        # the same manifest, schedule: line removed
Applied export "customers-daily" → entity AcmeCustomer, scope desk
$ lm export list
NAME             SOURCE        SCOPE  DESTINATION  ON  STATE
customers-daily  AcmeCustomer  desk   sftp
```

The export stays, for `lm export run` on demand, with its run history.

### Remove an export

`lm export rm` removes an export for good: a trial, a mistake, a partner that left.

```
$ lm export rm customers-daily
Error: API error 409: export 'customers-daily' has a run in flight: wait for it to end, then remove it
$ lm export rm customers-daily                   # once the run has ended
export customers-daily deleted
$ lm export runs customers-daily
Error: API error 404: no export named 'customers-daily'
```

What goes, at once:

- the manifest, and with it its schedule or its `spec.on` trigger;
- its deliveries still waiting (`Pending` in `lm export runs`);
- its paused or suspended queue.

What stays:

- its runs, with their receipts: what was delivered, where, when, its SHA-256.
  They are kept, but no `lm export` command shows them again: `lm export runs` answers `404` while
  the export is gone.

A run in flight (`Queued` or `Running`) refuses the removal with a `409`; `lm export runs NAME`
shows it, and the JSON answer names it in `runId`. Wait for it to end, then remove the export.

Applied again under the same name, even in another scope, it is a new export:

- it starts with an empty history: `lm export runs` lists none of the old runs;
- nothing the removed export delivered counts against it. A cron slot or a metric result the removed
  export delivered may be delivered again. At the same address, a file still there makes that run fail
  `collision`: a delivered name is never overwritten;
- a document that entered its Workflow entry before the new apply is not owed to it.

`lm export rm` needs the `lm_integrator` role and the export's scope, like every `lm export` command.

## Failures, and whether to retry

A run is `Running`, then exactly one of `Completed` or `Failed` (with the run queue on, it is `Queued` first). A failure carries a
`failureCode` and a `failureReason` written by the hub. The reason never contains a credential or a raw
third-party message.

| `failureCode` | What happened | What is on the remote side | Safe to retry? |
|---|---|---|---|
| `definition` | entity dropped, scope removed from the entity, column gone | nothing | after fixing the entity or the manifest |
| `generation` | reading or encoding the snapshot failed | nothing (temporary file removed, multipart aborted) | yes |
| `publication` | upload or commit refused (credentials, missing directory, network, host key) | **not confirmed.** Most often nothing. But when the connection drops at the very end, the file may be there, and the hub could not check that it is its own. On SFTP, a `.part` file may stay too, [below](#recovering-from-a-crash) | yes, once the cause is fixed: a retry never overwrites. If it ends in `collision`, look at the file |
| `collision` | the final name already exists | the existing file, untouched | **no, look first** |
| `interrupted` | the hub stopped mid-run (crash, restart) | possibly a leftover, [below](#recovering-from-a-crash) | yes: the retry [knows its own file](#what-a-retry-does) |

```
$ lm export status customers-daily c7d0e913
…
Status        Failed
Failure       collision
Reason        SFTP destination: /inbound/customers-2026-09-24.csv already exists — refusing to overwrite a previously delivered artifact
✖ export run c7d0e913-… failed (collision): … — retry with: lm export retry customers-daily c7d0e913
```

### What a retry does

It is a new run, `ATTEMPT 2`. It writes the whole file again, under the
**same file name**. So:

- A retry is always safe: it can never overwrite. At worst it ends in `collision`.
- **After an `interrupted` run, the file may already be there.** The retry looks:
    - the same file: the retry ends `Completed`, and nothing is sent twice;
    - another one, or one your account may not read: it ends in `collision`. The data may have changed since.
- **`collision` says that a file has this name, not that yours was delivered.** Compare the remote file's SHA-256 with a
  fresh one-shot (`lm entity export … -o - | sha256sum`, same columns and order). Then either leave it, or move it aside on
  the remote and retry.
- **On S3, a cut at the end of an upload is not a `collision`.** The hub recognises the file it has just sent, and the run
  ends `Completed`. An account that may only write cannot look: the run ends in `collision`, and the reason says *it may
  be this run's own file*.
- Only `Failed` runs can be retried. A scheduled slot that was delivered since answers
  `409 {"error":"already delivered"}`.

## Scheduling and concurrency

- The scheduler checks every minute and runs the export's **latest due slot, once**.
- **There is no back-fill.** After an outage, only the latest slot runs. An export applied after
  today's slot waits for the next one.
- **A changed schedule starts at its next slot.** Move 04:00 to 05:00 in the afternoon: the first file at 05:00
  leaves tomorrow. The same when you remove a schedule, then put it back.
- **There is no automatic retry.** A failed slot stays `Failed` until someone runs `lm export retry`.
  The next slot runs normally.
- **Only one run is in flight per export.** A second trigger gets `409 … already has a run in flight`.
  A slot that is due while a manual run is going is picked up on a later tick, if it is still the latest.
- **With several hub replicas, a slot is still delivered only once.**

| Setting | Default | Says |
|---|---|---|
| `LUMNIK_EXPORT_MAX_CONCURRENT_SCHEDULED_RUNS` | 2 | scheduled runs in flight per hub. Each takes one connection of the `admin` pool for its whole run |
| `lumnik.export.snapshot.timeout-seconds` | 1800 | the time a run has to write its file |

### Runs can queue

With the run queue on ([Turning on the run queue](../operations/upgrade.md#turning-on-the-run-queue)),
`lm export run` and `retry` leave the run `Queued` until a place frees. `--wait` waits through it.

- A queued run's file name is fixed when the hub accepts it: queued at 23:59, it keeps that day's
  `${date}`.
- A run not started within `LUMNIK_RUN_QUEUE_MAX_AGE` (an hour by default) ends `Failed`,
  `interrupted`.

## Recovering from a crash

When the hub stops during a run, that run says `Failed`, `interrupted`, within a minute of the restart. Run
`lm export retry`: it delivers, or finds [the file already there](#what-a-retry-does). An Export that
[delivers on its own](exports-on-entry.md) needs nothing from you: it tries again about a minute later.

The hub cannot remove what the lost run left on the remote side:

- **SFTP.** A `<name>.<uuid>.part` file stays next to the target. It never takes the final
  name. Remove it by hand, or with a housekeeping job that deletes `*.part` files older than a day.
- **S3.** An incomplete multipart upload stays invisible but its parts are **billed**. Add a
  lifecycle rule to the bucket once:

    ```json
    {
      "Rules": [{
        "ID": "abort-incomplete-exports",
        "Status": "Enabled",
        "Filter": {"Prefix": ""},
        "AbortIncompleteMultipartUpload": {"DaysAfterInitiation": 1}
      }]
    }
    ```

## Not in this version

- **CSV in UTF-8 only.** No JSON, Parquet or Excel, no compression, no encryption, no fixed width.
- **The whole source every time** (`mode: snapshot`): no delta, no append, never a file replaced. A slot missed is not
  caught up, and a run by hand or on a cron that failed is tried again by hand. On an entry or a metric, the hub
  [retries by itself](exports-on-entry.md#when-the-destination-fails) a server that does not answer.
- **One source per Export.** To send columns of two tables, [join them in the entity](../entities-joins.md#deliver-it).
- **`equals` and `in` only** in the filter, and four formatters: no computed nor constant column. Clean the data on the way in, shape it on the way out.
- **SFTP and S3 only:** no local disk, email or HTTP push, no `.done` marker file.
- **No disable:** [stop its schedule or its trigger](#stop-a-schedule-or-a-trigger), or [remove it](#remove-an-export).

## See also

- [Entities](../entities.md): what an export reads.
- [Scopes](../rag/scopes.md): what `spec.scope` binds.
- [Secrets](../admin-console-guide.md): `lm secret set` for `*_env` names.
- [CSV & files (SFTP/S3)](../connectors/csv.md): the same transports, on the way in.
- [CLI reference](../cli/lm-reference.md): every `lm export` flag.
