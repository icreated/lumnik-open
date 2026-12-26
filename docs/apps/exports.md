# kind: Export — deliver data as CSV

> A `kind: Export` delivers **one source as one CSV file, to one destination** (SFTP or S3), on
> demand or on a schedule. The source is an entity, a metric's newest result, or a scope's open
> decisions. You pick the columns, and can rename and format them for the partner.
> Each run leaves a receipt. A delivered file is **never overwritten**.

| | |
|---|---|
| **Kind** | `Export` (`apiVersion: apps.lumnik.io/v1`, strictly checked) |
| **Source** | one [entity](../entities.md), the newest result of one materialised [metric](metrics.md) ([below](#deliver-a-metrics-newest-result)), or the open decisions of a scope ([below](#the-open-decisions-of-a-scope)) |
| **Format** | CSV, UTF-8 |
| **Shaping** | header names, per-column formatters, a row filter ([below](#shape-the-file-for-a-partner)) |
| **Destinations** | `sftp`, `s3` |
| **Schedulable** | cron, UTC |
| **Role** | `lm_integrator` for everything, reads included |

## Quickstart — apply, run, read the receipt

```yaml
--8<-- "docs/apps/exports/10-sftp-daily.yaml"
```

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
• export run 3f1c0a2b-9d4e-4b7a-a1c2-6e5f0d9b8c71 accepted — waiting for the hub to record its outcome
Run           3f1c0a2b-9d4e-4b7a-a1c2-6e5f0d9b8c71
Export        customers-daily
Entity        AcmeCustomer
Scope         desk
Destination   sftp
Status        Completed
Trigger       manual
Attempt       1
Started       2026-09-24 10:02:11
Ended         2026-09-24 10:02:12
Rows          14
Bytes         1187
SHA-256       9c1e5a0f3b7d2e48a6c4f19d0b3e7a25c8f61d4e0a9b72c35e8d1f6a4b0c9e27
Location      /inbound/customers-2026-09-24.csv
```

- **`--wait` exits 0 only on `Completed`.**
- Without `--wait`, `lm export run` returns as soon as the hub has *accepted* the run. Accepted
  does not mean delivered: the run is `Running`, or `Queued` with the run queue on.
- The `SHA-256` is computed over the exact bytes sent. Compare it with what the partner received.
- Times are shown in your terminal's time zone. The hub stores them in UTC.

## The manifest, field by field

| Field | Required | Rule |
|---|---|---|
| `metadata.name` | yes | the export's name, a slug, stored lower-cased (`Customers-Daily` becomes `customers-daily`), one per tenant. Re-applying the same name updates it |
| `spec.scope` | yes | one of the entity's declared `scopes`, and one you hold ([below](#scope-and-tenant)) |
| `spec.source.entity` | one of the three | an existing [entity](../entities.md), case-insensitive |
| `spec.source.metric` | one of the three | a materialised [metric](metrics.md) of the Export's scope ([below](#deliver-a-metrics-newest-result)) |
| `spec.source.decisions.processes` | one of the three | the [Processes](processes.md) of the Export's scope whose open decisions it sends ([below](#the-open-decisions-of-a-scope)) |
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
- A write-only bucket works.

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
([below](#the-document-key-in-a-file-name)). An Export of a metric takes `${generation}`, and must carry it
([below](#deliver-a-metrics-newest-result)).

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
| NULL | an empty, **unquoted** field |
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
- Values must match exactly what the entity holds: `Gold` is not `GOLD`. An empty cell never
  matches.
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
seconds. Capital **M** is the month, lowercase `mm` the minutes: mixing them up is the classic
mistake.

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
[on a Workflow entry](#deliver-when-a-document-enters-a-state) or
[on a metric's publication](#on-each-publication) stops the same way, re-applied without `spec.on`:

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
| `publication` | upload or commit refused (credentials, missing directory, network, host key) | nothing | yes, once the cause is fixed |
| `collision` | the final name already exists | the existing file, untouched | **no, look first** |
| `interrupted` | the hub stopped mid-run (crash, restart) | possibly a leftover, [below](#recovering-from-a-crash) | yes, and a `collision` then means it was delivered |

```
$ lm export status customers-daily c7d0e913
…
Status        Failed
Failure       collision
Reason        SFTP destination: /inbound/customers-2026-09-24.csv already exists — refusing to overwrite a previously delivered artifact
✖ export run c7d0e913-… failed (collision): … — retry with: lm export retry customers-daily c7d0e913
```

**What a retry does.** It is a new run, `ATTEMPT 2`. It writes the whole file again, under the
**same file name**. So:

- A retry is always safe: it can never overwrite. At worst it ends in `collision`.
- **`collision` on a retry means the earlier attempt did publish**, even though the ledger says it failed.
  Compare the remote file's SHA-256 with a fresh one-shot (`lm entity export … -o - | sha256sum`,
  same columns and order). Then either leave it, or move it aside on the remote and retry.
- Only `Failed` runs can be retried. A scheduled slot that was delivered since answers
  `409 {"error":"already delivered"}`.

## Scheduling and concurrency

- The scheduler checks every minute and runs the export's **latest due slot, once**.
- **There is no back-fill.** After an outage, only the latest slot runs. An export applied after
  today's slot waits for the next one.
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

## Deliver when a document enters a state

An Export can subscribe to a Workflow entry instead of a cron. Each time a document enters, the hub
delivers that document's file: once per entry, one at a time, in the order the documents entered.
The Workflow says what the states mean ([Entries](workflows.md#entries-a-document-enters-a-set-of-states)).
The Export only subscribes.

The demo sends a loading's parcels to its carrier when the loading is ready to ship. It adds
parcels to the loadings of the Workflow page. `parcels.csv` is already in the hub's folder: the
Workflow page copied the whole data folder. Land it, then apply the entity:

```
$ lm apply -f docs/apps/demo/sources/96-parcels.yaml
Applied connector "acme-desk-parcels" — 1 endpoint
$ lm connector run acme-desk-parcels
run scheduled: 7f4ed79a-4e33-49f9-bdb3-ac8b96f496f2
$ lm entity apply -f docs/apps/demo/entities/90-parcel.yaml
Applied entity "Parcel" → connector."v_parcel"
$ lm entity get parcel
PARCEL_NO  LOADING_NO  WEIGHT_KG  CONSIGNEE            _CONFLICTS
PC-4201    LD-0042     12.5       Boulangerie Petit    {}
PC-4202    LD-0042     4.0        Pharmacie du Centre  {}
PC-4401    LD-0044     30.0       Garage Moreau        {}
```

The Export:

```yaml
--8<-- "docs/apps/exports/50-carrier-parcels.yaml"
```

Store the carrier's password, scope it as the manifest's comment says, then apply:

```
$ lm secret set CARRIER_SFTP_PASSWORD - < carrier-password
Created secret "CARRIER_SFTP_PASSWORD"
$ lm secret scope CARRIER_SFTP_PASSWORD logistics
scopes: logistics
$ lm export apply -f docs/apps/exports/50-carrier-parcels.yaml
Applied export "carrier-parcels" → entity Parcel, scope logistics
$ lm export list
NAME             SOURCE  SCOPE      DESTINATION  ON                     STATE
carrier-parcels  Parcel  logistics  sftp         loading/ready-to-ship
$ lm export run carrier-parcels
Error: API error 409: export 'carrier-parcels' runs when a document enters loading/ready-to-ship: it has no document to run by hand — lm export retry <run> redoes a failed delivery
```

- `spec.on` and `spec.schedule` are exclusive. `spec.on.event` is `workflow.entered`.
- The Workflow and its entry must exist. `spec.scope` must be the Workflow's scope, and one the
  entity declares. A caller bound to scopes must hold the Workflow's.
- The file name must carry both `${doc_key}` and `${entry_seq}`: one name per entry.
- **`spec.filter` must keep the document's rows only**, with `equals: ${doc_key}` on the
  document's column: without it every document's rows would leave under one document's name.
  `${doc_key}` must be the whole value: `equals: ${doc_key}`, never `equals: LD-${doc_key}`.
- In the TUI, `R` is off on this Export, and the footer says why.

### One file per entry, in order

Day 2 of the loadings is the one the [Workflow page](workflows.md#what-enters-and-what-does-not)
lands: LD-0042 and LD-0045 enter `ready-to-ship`. LD-0045 has no parcel yet.

```bash
docker compose -f docker-compose.selfhost.yml cp docs/apps/demo/data/loadings-day2.csv hub:/tmp/drop/1/acme-desk/loadings.csv
```

```
$ lm connector run acme-desk-loadings
run scheduled: ddebe54c-05dd-4e52-b194-453cf6ad9c07
$ lm export runs carrier-parcels
ID        STATUS     TRIGGER  DOCUMENT    ATTEMPT  ROWS  BYTES  STARTED           ENDED             FAILURE
a4566d07  Failed     entry    LD-0045 #1  1                     2026-12-02 14:09  2026-12-02 14:09  empty
a1f4c530  Completed  entry    LD-0042 #1  1        2     147    2026-12-02 14:09  2026-12-02 14:09
```

The carrier's server now holds `/inbound/loading-LD-0042-1.csv`, that loading's parcels only:

```
"parcel_no","loading_no","weight_kg","consignee"
"PC-4201","LD-0042","12.5","Boulangerie Petit"
"PC-4202","LD-0042","4.0","Pharmacie du Centre"
```

- **One delivery per document and entry.** If LD-0042 goes back to `PREPARING` and enters again,
  its second file is `loading-LD-0042-2.csv`.
- **One at a time per Export, in the order the documents entered.** Ten loadings entering in one
  run leave one after another. Another Export does not wait for this one.
- **A document's failure does not stop the next one.** A destination that fails holds the queue
  instead: see [When the destination fails](#when-the-destination-fails).
- **The file holds what the hub held when the run started**, not when the loading entered. When a
  connector run is writing the Parcel tables, the delivery waits for it to end. The loadings may
  still land before their parcels: the hub cannot know about parcels no run has read yet.
- **The Export subscribes from its apply on.** A loading that entered before is not delivered.
- `lm export runs` lists the deliveries still waiting first, as `Pending`.
- Deliveries share the scheduled runs' places (`LUMNIK_EXPORT_MAX_CONCURRENT_SCHEDULED_RUNS`).

### A document with no row

No file is published: an empty file could read as a valid order, or as "cancel the lot".

```
$ lm export status carrier-parcels a4566d07
Run           a4566d07-d7fd-46d9-ae1a-64818e56f948
Export        carrier-parcels
Entity        Parcel
Scope         logistics
Destination   sftp
Status        Failed
Trigger       entry
Document      LD-0045 #1
Attempt       1
Started       2026-12-02 14:09:36
Ended         2026-12-02 14:09:36
Failure       empty
Reason        no row of entity Parcel matches this document (LD-0045): nothing was published
✖ export run a4566d07-d7fd-46d9-ae1a-64818e56f948 failed (empty): no row of entity Parcel matches this document (LD-0045): nothing was published — retry with: lm export retry carrier-parcels a4566d07
```

Land its parcels with the same gesture, `parcels-day2.csv` in place of `parcels.csv`, then retry it:

```bash
docker compose -f docker-compose.selfhost.yml cp docs/apps/demo/data/parcels-day2.csv hub:/tmp/drop/1/acme-desk/parcels.csv
```

```
$ lm connector run acme-desk-parcels
run scheduled: 79189829-46f1-4d21-8f8a-eae467a189a3
$ lm export retry carrier-parcels a4566d07 --wait
• the delivery goes next in its queue — waiting for its next attempt
Run           e473234c-2543-41d4-a48c-e12b0eed0905
Export        carrier-parcels
Entity        Parcel
Scope         logistics
Destination   sftp
Status        Completed
Trigger       entry
Document      LD-0045 #1
Attempt       2
Retry of      a4566d07-d7fd-46d9-ae1a-64818e56f948
Started       2026-12-02 14:09:50
Ended         2026-12-02 14:09:50
Rows          1
Bytes         94
SHA-256       d720b39311ceac51197826fc0a7168325455a462fe0a3ff98c7503e223069e13
Location      /inbound/loading-LD-0045-1.csv
```

- **A retry puts the delivery back at the head of the Export's queue.** It leaves next, before the
  deliveries behind it. No run starts beside the queue.
- A retry is refused:
    - while the delivery waits
    - while an attempt runs
    - once it is delivered
    - when the Export no longer subscribes as it did when the delivery was reserved: another entry,
      entity or scope, or a cron
    - while the queue is paused or suspended: `lm export resume` is that gesture.
- A cron or a hand-run Export keeps its own rule: a file with only its header is published.

### The document key in a file name

A loading numbered `WH/OUT/0050` enters. The same gesture, with `loadings-day2-wh.csv`:

```bash
docker compose -f docker-compose.selfhost.yml cp docs/apps/demo/data/loadings-day2-wh.csv hub:/tmp/drop/1/acme-desk/loadings.csv
```

```
$ lm connector run acme-desk-loadings
run scheduled: d75d9100-0549-4edc-9930-fe1029c51623
$ lm export runs carrier-parcels
ID        STATUS     TRIGGER  DOCUMENT        ATTEMPT  ROWS  BYTES  STARTED           ENDED             FAILURE
35282d29  Completed  entry    WH/OUT/0050 #1  1        1     98     2026-12-02 14:10  2026-12-02 14:10
e473234c  Completed  entry    LD-0045 #1      2        1     94     2026-12-02 14:09  2026-12-02 14:09
a4566d07  Failed     entry    LD-0045 #1      1                     2026-12-02 14:09  2026-12-02 14:09  empty
a1f4c530  Completed  entry    LD-0042 #1      1        2     147    2026-12-02 14:09  2026-12-02 14:09
```

Its file is `/inbound/loading-WH%2FOUT%2F0050-1.csv`.

- **The key becomes one safe segment of the name**: its UTF-8 bytes; `A-Z a-z 0-9 _ -` stay as
  they are; every other byte becomes `%HH`, in upper-case hex. `/`, `\`, `.`, `%` and spaces are
  encoded, so no key writes outside the directory.
- **Only the name is encoded.** The filter, `lm export runs` and the event keep the key as the ERP
  wrote it. A control character in a key is shown escaped (`\u000a`).
- `${date}` and `${timestamp}` resolve against the moment the document entered. A retry keeps them.
- A name longer than the destination takes (255 bytes per segment of an SFTP path, 1024 bytes for
  a whole S3 key) fails that delivery with `definition`, and the next one goes.

### When the definition changes

- **A delivery takes the definition current when it starts.** A fix to the destination, the path
  or the columns reaches every delivery not yet started. The apply's answer counts them:
  `3 waiting deliveries will use this definition.` Each run keeps the SHA of the definition it used.
  Deliveries reserved under another entry, entity or scope are counted apart:
  `3 waiting deliveries reserved under the old subscription will fail.`
- A delivery already started keeps its definition. Every later one takes the new one.
- **Another entry, another entity, another scope, or a cron:** the deliveries still waiting end
  `Failed`, `definition`, when their turn comes, and the queue goes on.
- **A subscription that cannot fire says so:**

    ```
    $ lm workflow disable loading
    workflow loading enabled=false
    $ lm export list
    NAME             SOURCE  SCOPE      DESTINATION  ON                     STATE
    carrier-parcels  Parcel  logistics  sftp         loading/ready-to-ship  waiting: workflow loading is disabled
    ```

    The other reasons are:

    - `workflow loading does not exist`
    - `workflow loading has no entry ready-to-ship`
    - `scope logistics is not workflow loading's`
    - `scope logistics is not declared by entity Parcel`

    A delivery reserved or started meanwhile fails `definition` with the same sentence.

- Deliveries already waiting when the Workflow is disabled are still delivered: the loadings did
  enter. If the Workflow is removed, they fail: its scope can no longer be checked.

The demo enables the Workflow again. Its entry starts again, silently:

```
$ lm workflow enable loading
workflow loading enabled=true
$ lm export list
NAME             SOURCE  SCOPE      DESTINATION  ON                     STATE
carrier-parcels  Parcel  logistics  sftp         loading/ready-to-ship
```

### When a unit changes under it

An Export delivers numbers in the unit their column holds, and its receiver expects that unit. If
an Entity's apply moves the unit of a column an Export delivers or filters on, from `kg` to `t`, the
Export is **suspended**. A column delivered [in its receiver's unit](#in-its-receivers-unit) is the
exception (below). Nothing more is delivered: no entry, no scheduled run, no run by hand, no
retry. Then you tell the receiver.

- **Your tenant's Export:** the Entity's apply still passes, and its answer names the Export:

    ```text
    warning: export 'carrier-weights' is suspended: the unit of weight changed, from kg to t — apply it again once its receiver expects the new unit
    ```

- **Another tenant's Export, on a shared Entity:** suspended too. Its tenant reads why in `lm export
  list` and in its audit trail:

    ```text
    NAME             SOURCE  SCOPE      DESTINATION  ON  STATE
    carrier-weights  Parcel  logistics  sftp             suspended: the unit of weight changed, from kg to t — apply it again
    ```

- **Only applying the Export again releases it.** `lm export resume` and a run by hand are refused,
  because neither changes what the Export delivers:

    ```text
    Error: API error 409: export 'carrier-weights' is suspended: the unit of weight changed, from kg to t — apply it again once its receiver expects the new unit
    ```

- **A column the Entity joins from a metric** (`joins:`) holds the unit of its measure. The metric
  applied again with that measure in another unit suspends the Export the same way, and so does the
  Entity joining the column from another measure. The metric's answer names your tenant's Export:

    ```text
    warning: export 'euj-out' is suspended: the unit of echu changed, from EUR to USD — apply it again once its receiver expects the new unit
    ```

- **No number moves:** the same unit, another name of it (`lb` and `lbs`), or a unit given to a
  column that had none.
- **A column delivered in its receiver's unit** stays delivered in it when the hub still converts
  the column's new unit: from `kg` to `t`, the receiver still gets `lb`, and the Export runs on. A
  move it cannot convert suspends it as any: `kg` to `m`, or the unit dropped. A column the Export
  filters on is judged as any, since the filter's values are written in the column's unit.
- **An Entity deleted, then applied again:** its Exports stay, but the hub has no earlier definition
  to compare units with. Every Export over it is suspended, whatever it delivers. The same happens
  when the stored definition is one the hub cannot read:

    ```text
    warning: export 'carrier-weights' is suspended: entity Parcel was applied with no stored definition to compare its units with (deleted before, or one this hub cannot read) — apply it again once its receiver expects the new unit
    ```

- **A run already started** waits for the Entity's apply before it reads its data, then delivers
  nothing. Its reason is the suspension, or, when the Export was applied again meanwhile:

    ```text
    entity Parcel was applied while this run started: run it again
    ```

- **An Export of a metric is not suspended:** it delivers the metric's figures, in the unit the metric
  declares. When its column moves to another unit, the hub converts the figure into it, or the metric
  itself waits, invalid ([Change a column's unit](../units.md#change-a-columns-unit)).

### When the destination fails

Whose failure it is decides what the queue does:

| Whose failure | Examples | The delivery | The Export's queue |
|---|---|---|---|
| **the document's** | no row (`empty`), a value a formatter cannot write, a name too long, `collision` | `Failed`; retry it once the data is fixed | goes on with the next document |
| **the destination cannot be reached** | connection refused, timeout, a host that does not resolve, a server error | waits at its turn | **paused**: tried again after 1 minute, then twice as long after each failure, up to 1 hour |
| **the destination refuses the configuration** | credentials, host key, private key, a missing directory, a permission, a certificate | waits at its turn | **suspended**: nothing is tried until you apply the Export again, or run `lm export resume` |

- Each attempt is a run, `Failed`, with its reason: the ledger shows every try.
- The documents behind the one that failed wait, in order. **The pause is per Export:** the other
  Exports go on.
- A failure the destination cannot classify counts as unreachable: the queue tries again, at most
  every hour, rather than stopping.

**Paused.** Day 3 starts: LD-0042, LD-0045 and WH/OUT/0050 go back to `PREPARING`. The file
lists every loading: the source reads one file whole. The same gesture, with `loadings-day3-back.csv`:

```bash
docker compose -f docker-compose.selfhost.yml cp docs/apps/demo/data/loadings-day3-back.csv hub:/tmp/drop/1/acme-desk/loadings.csv
```

```
$ lm connector run acme-desk-loadings
run scheduled: 5183dbd6-e182-436d-9f2f-64e5440247df
```

Leaving the set is not an entry: nothing is delivered. Then the carrier's server goes down. Later
that day, LD-0042 and LD-0045 are `READY` again. WH/OUT/0050 is still `PREPARING`. The same
gesture, with `loadings-day3-ready.csv`:

```bash
docker compose -f docker-compose.selfhost.yml cp docs/apps/demo/data/loadings-day3-ready.csv hub:/tmp/drop/1/acme-desk/loadings.csv
```

```
$ lm connector run acme-desk-loadings
run scheduled: 5f4fc15c-8b1b-4f68-a8eb-23e1ea418e48
$ lm export list
NAME             SOURCE  SCOPE      DESTINATION  ON                     STATE
carrier-parcels  Parcel  logistics  sftp         loading/ready-to-ship  paused: 2 waiting, next attempt 2026-12-02 14:12
$ lm export status carrier-parcels
Run            7b17c6b0-f019-4dc8-acb0-b361a738b9e2
Export         carrier-parcels
Entity         Parcel
Scope          logistics
Destination    sftp
Status         Failed
Trigger        entry
Document       LD-0042 #2
Attempt        1
Started        2026-12-02 14:11:00
Ended          2026-12-02 14:11:00
Failure        publication
Reason         SFTP destination: sftp.carrier.example:22 is unreachable (connection failed)
Queue          paused since 2026-12-02 14:11:00
Waiting        2 deliveries
Next attempt   2026-12-02 14:12:00
Resume         lm export resume carrier-parcels
✖ export run 7b17c6b0-f019-4dc8-acb0-b361a738b9e2 failed (publication): SFTP destination: sftp.carrier.example:22 is unreachable (connection failed) — its queue is paused: lm export resume carrier-parcels
```

A minute later the server is still down. The next attempt waits twice as long:

```
$ lm export list
NAME             SOURCE  SCOPE      DESTINATION  ON                     STATE
carrier-parcels  Parcel  logistics  sftp         loading/ready-to-ship  paused: 2 waiting, next attempt 2026-12-02 14:14
```

The server comes back. There is nothing to do: at the next attempt LD-0042 leaves, then LD-0045.

```
$ lm export runs carrier-parcels
ID        STATUS     TRIGGER  DOCUMENT        ATTEMPT  ROWS  BYTES  STARTED           ENDED             FAILURE
b32911fc  Completed  entry    LD-0045 #2      1        1     94     2026-12-02 14:14  2026-12-02 14:14
aff6cbec  Completed  entry    LD-0042 #2      3        2     147    2026-12-02 14:14  2026-12-02 14:14
89ed78ab  Failed     entry    LD-0042 #2      2                     2026-12-02 14:12  2026-12-02 14:12  publication
7b17c6b0  Failed     entry    LD-0042 #2      1                     2026-12-02 14:11  2026-12-02 14:11  publication
…
```

**Suspended.** The carrier changed its password. Day 4: WH/OUT/0050 is `READY` again. The same
gesture, with `loadings-day4-wh.csv`:

```bash
docker compose -f docker-compose.selfhost.yml cp docs/apps/demo/data/loadings-day4-wh.csv hub:/tmp/drop/1/acme-desk/loadings.csv
```

```
$ lm connector run acme-desk-loadings
run scheduled: ddcbe432-772c-4bd6-bd9d-d427b2cedab3
$ lm export list
NAME             SOURCE  SCOPE      DESTINATION  ON                     STATE
carrier-parcels  Parcel  logistics  sftp         loading/ready-to-ship  suspended: 1 waiting — lm export resume carrier-parcels
$ lm export status carrier-parcels
…
Document      WH/OUT/0050 #2
…
Failure       publication
Reason        SFTP destination: sftp.carrier.example:22 refused user lumnik — fix its secret (lm secret set)
Queue         suspended since 2026-12-02 14:14:25
Waiting       1 delivery
Resume        lm export resume carrier-parcels
```

Nothing is tried while the queue is suspended. Store the new password, then resume:

```
$ lm secret set CARRIER_SFTP_PASSWORD - < carrier-password
Updated secret "CARRIER_SFTP_PASSWORD"
$ lm export resume carrier-parcels
export carrier-parcels resumes: 1 delivery waiting, the oldest goes now.
$ lm export runs carrier-parcels
ID        STATUS     TRIGGER  DOCUMENT        ATTEMPT  ROWS  BYTES  STARTED           ENDED             FAILURE
7e8878bc  Completed  entry    WH/OUT/0050 #2  2        1     98     2026-12-02 14:14  2026-12-02 14:14
4f29c909  Failed     entry    WH/OUT/0050 #2  1                     2026-12-02 14:14  2026-12-02 14:14  publication
…
```

**A fix in the manifest resumes the queue by itself.** Here the carrier's server now presents
another host key than the one the Export declares. The two gestures of **Paused** are made again:
`loadings-day3-back.csv` and its run, then `loadings-day3-ready.csv` and its run. LD-0042 and LD-0045
enter a third time, and wait:

```
$ lm export status carrier-parcels
…
Document      LD-0042 #3
…
Failure       publication
Reason        SFTP destination: sftp.carrier.example:22 presented host key SHA256:Jp4/4qx6zgkEEILOrU0iT6QRbDIv4v73D3RWBGszM9k, not the declared one: confirm it, then apply the Export with it
Queue         suspended since 2026-12-02 14:15:10
Waiting       2 deliveries
Resume        lm export resume carrier-parcels
$ lm export retry carrier-parcels 1fdc4f0a
Error: API error 409: export 'carrier-parcels' is suspended: lm export resume carrier-parcels once its destination is fixed
$ lm export apply -f docs/apps/exports/50-carrier-parcels.yaml
Applied export "carrier-parcels" → entity Parcel, scope logistics
2 waiting deliveries will use this definition.
The queue was suspended: it resumes with this definition.
$ lm export runs carrier-parcels
ID        STATUS     TRIGGER  DOCUMENT        ATTEMPT  ROWS  BYTES  STARTED           ENDED             FAILURE
02f4531d  Completed  entry    LD-0045 #3      1        1     94     2026-12-02 14:15  2026-12-02 14:15
efc8b39b  Completed  entry    LD-0042 #3      2        2     147    2026-12-02 14:15  2026-12-02 14:15
1fdc4f0a  Failed     entry    LD-0042 #3      1                     2026-12-02 14:15  2026-12-02 14:15  publication
…
```

- **Every apply releases a held queue, even an apply that changes nothing.** Its answer says so.
- `lm export resume` releases a paused queue too: its oldest delivery is tried now, not at the next
  attempt. On a queue that is not held, it is refused.
- **A retry is refused while the queue is held.** `lm export resume` is that gesture. A delivery
  already delivered, or one with an attempt in flight, says so first.
- If you apply while an attempt runs and that attempt fails, the queue is not held. The next
  attempt uses the new definition at once.
- `lm export list` says `paused` or `suspended`. `lm export status` adds the cause, the next attempt
  and how many deliveries wait; `-o yaml` carries them too. In the TUI, `:exports` has a STATE
  column, and `d` describes the queue.
- `lm export list` also says when the last run of an export failed. `lm status` lists every export
  that needs a hand, [under the vitals](lux.md#an-export-that-did-not-leave).

## Deliver a metric's newest result

An Export can send the newest result of a materialised [metric](metrics.md) to a partner: by hand
with `lm export run`, or [each time the metric is published](#on-each-publication). The partner
receives the result the hub holds now, never a backlog, and never the same file twice at one address.

The demo reads the typed orders: land them, apply the entity and the metric, as in
[Metrics](metrics.md#land-the-typed-orders).

```yaml
--8<-- "docs/apps/exports/60-weekly-orders.yaml"
```

- `spec.source.metric` names a metric with `materialize: true`.
- `spec.scope` is the metric's scope.
- `spec.columns`, `spec.order` and `spec.filter` name the metric's columns, as `lm metric get` shows
  them. `_disputed` is refused.
- The file name must carry `${generation}`, the id of the result it holds. `${date}` and
  `${timestamp}` are the result's `computed` date.
- `spec.schedule` is refused: a file leaves for a new result, not at a fixed time.
- Without `spec.on`, the Export is sent by hand only.

```
$ lm export apply -f docs/apps/exports/60-weekly-orders.yaml
Applied export "weekly-orders" → metric orders_by_week, scope desk
$ lm export list
NAME           SOURCE                 SCOPE  DESTINATION  ON  STATE
weekly-orders  metric orders_by_week  desk   sftp
$ lm export run weekly-orders --wait
• delivery a65972de accepted — waiting for the run that takes it
Run           0e1489eb-1982-4660-af06-a001f213cd5d
Export        weekly-orders
Metric        orders_by_week
Scope         desk
Destination   sftp
Status        Completed
Trigger       metric
Attempt       1
Started       2026-12-02 13:54:23
Ended         2026-12-02 13:54:24
Rows          3
Bytes         121
SHA-256       10f948d10bd76e75d21887b4ae9a7006e824b9c711b759329aa6269fb2c25810
Location      /inbound/orders-by-week-1.csv
Generation    1
```

`lm export run` reserves a delivery of the current result, and the hub sends it: `--wait` follows
that delivery to its run. Nothing leaves when the Export is applied.

### On each publication

`spec.on` sends the newest result each time the metric is published:

```yaml
--8<-- "docs/apps/exports/61-weekly-orders-on-publication.yaml"
```

- `spec.on.event` is `metric.published`, and `spec.on.metric` must be `spec.source.metric`.
- A result published before the apply does not leave. `lm export run` sends it.
- Re-applied without `spec.on`, the Export stops: a delivery a publication reserved ends as a `Failed`
  run, `definition`. One a person reserved with `lm export run` still leaves.

```
$ lm export apply -f docs/apps/exports/61-weekly-orders-on-publication.yaml
Applied export "weekly-orders" → metric orders_by_week, scope desk
$ lm export list
NAME           SOURCE                 SCOPE  DESTINATION  ON                               STATE
weekly-orders  metric orders_by_week  desk   sftp         newest result of orders_by_week
```

A connector run that changes the orders publishes a new result, and its file leaves. Here
`acme-orders-day2.csv` adds an order:

```bash
docker compose -f docker-compose.selfhost.yml cp docs/apps/demo/data/acme-orders-day2.csv hub:/tmp/drop/1/acme-desk/acme-orders.csv
```

```
$ lm connector run acme-desk-orders-typed
run scheduled: 955fc0ef-6680-4ef6-9de1-f7b87ead1134
$ lm export runs weekly-orders
ID        STATUS     TRIGGER  DOCUMENT  ATTEMPT  ROWS  BYTES  STARTED           ENDED             FAILURE
8309505b  Completed  metric   #2        1        3     121    2026-12-02 13:54  2026-12-02 13:54
0e1489eb  Completed  metric   #1        1        3     121    2026-12-02 13:54  2026-12-02 13:54
```

A run that changes no row publishes nothing, so nothing leaves. A re-apply of the metric publishes
the same numbers again: the run ends `Unchanged`, and the partner receives nothing.

**One delivery waits at most.** While a delivery waits, a new publication adds nothing. The delivery
reads the newest result when it leaves. Here the partner's server is down while two results are
published: #3 by a run of `acme-orders-day3.csv`, then #4 by a re-apply of the metric:

```
$ lm export list
NAME           SOURCE                 SCOPE  DESTINATION  ON                               STATE
weekly-orders  metric orders_by_week  desk   sftp         newest result of orders_by_week  paused: 1 waiting, next attempt 2026-12-02 13:56
$ lm export runs weekly-orders
ID        STATUS     TRIGGER  DOCUMENT  ATTEMPT  ROWS  BYTES  STARTED           ENDED             FAILURE
-         Pending    metric
0409b749  Failed     metric             1                     2026-12-02 13:55  2026-12-02 13:55  publication
8309505b  Completed  metric   #2        1        3     121    2026-12-02 13:54  2026-12-02 13:54
0e1489eb  Completed  metric   #1        1        3     121    2026-12-02 13:54  2026-12-02 13:54
```

Once the server answers, only #4 leaves. #3 never does:

```
$ lm export resume weekly-orders
export weekly-orders resumes: 1 delivery waiting, the oldest goes now.
$ lm export runs weekly-orders
ID        STATUS     TRIGGER  DOCUMENT  ATTEMPT  ROWS  BYTES  STARTED           ENDED             FAILURE
1e4051b1  Completed  metric   #4        2        3     122    2026-12-02 13:55  2026-12-02 13:55
0409b749  Failed     metric             1                     2026-12-02 13:55  2026-12-02 13:55  publication
8309505b  Completed  metric   #2        1        3     121    2026-12-02 13:54  2026-12-02 13:54
0e1489eb  Completed  metric   #1        1        3     121    2026-12-02 13:54  2026-12-02 13:54
```

A transfer already under way finishes with the result it read. A result published meanwhile leaves
right after it.

**When a publication cannot leave**, `lm export list` says why under `STATE`. Here the metric was
re-applied without its `weekly_orders` measure, which the Export reads:

```
$ lm metric apply -f orders-by-week-without-count.yaml
Applied metric "orders_by_week" (definition version 3)
$ lm export list
NAME           SOURCE                 SCOPE  DESTINATION  ON                               STATE
weekly-orders  metric orders_by_week  desk   sftp         newest result of orders_by_week  waiting: metric orders_by_week has no column weekly_orders
```

| `waiting:` | Fix |
|---|---|
| `metric M does not exist` | Apply the metric again, or point the Export at another one. Until then, nothing is published. |
| `scope S is not metric M's` | Give the Export the metric's scope, or the metric the Export's. |
| `metric M is not materialised` | Add `materialize: true` to the metric. |
| `metric M has no column C` | Put the column back in the metric, or remove it from the Export. |
| `metric M is not computed yet` | Wait for its first result, `lm metric get` shows it. |

While the scope, `materialize` or a column is wrong, each publication ends as a `Failed` run with
the reason `definition`. A metric not computed yet keeps the delivery waiting until its first result.
Once the metric is fixed, its next result leaves. When its bytes are the same as the last file, the run ends `Unchanged`:

```
$ lm metric apply -f docs/apps/demo/metrics/30-orders-by-week.yaml
Applied metric "orders_by_week" (definition version 4)
$ lm export runs weekly-orders
ID        STATUS     TRIGGER  DOCUMENT  ATTEMPT  ROWS  BYTES  STARTED           ENDED             FAILURE
8e38686b  Unchanged  metric   #6        1        3     122    2026-12-02 13:56  2026-12-02 13:56  same bytes as /inbound/orders-by-week-4.csv
de7788f2  Failed     metric             1                     2026-12-02 13:55  2026-12-02 13:55  definition
1e4051b1  Completed  metric   #4        2        3     122    2026-12-02 13:55  2026-12-02 13:55
…
```

### The same bytes are not sent again

The run renders the whole file first. When it has the same bytes as the last file this Export
delivered to the same address, nothing is written, and the run ends `Unchanged`. Result #6 above is
one: the metric came back with the numbers of #4.

```
$ lm export status weekly-orders 8e38686b
Run           8e38686b-6cbf-442a-b9bf-a4a9aac115ac
Export        weekly-orders
Metric        orders_by_week
Scope         desk
Destination   sftp
Status        Unchanged
Trigger       metric
Attempt       1
Started       2026-12-02 13:56:06
Ended         2026-12-02 13:56:06
Rows          3
Bytes         122
SHA-256       fbc575edadc6b34dc660a963026634067729547e47701436ec4c8a73dbc8538a
Generation    6
Same as       /inbound/orders-by-week-4.csv
```

- The comparison is on the bytes. A new measure the Export does not read changes nothing, so the run
  ends `Unchanged`. A column, an order or a formatter of the Export that changes the bytes sends the
  next result.
- The comparison is per address: the destination's host, port, user and path, or its endpoint,
  bucket, region and key. No `port` and `port: 22` are one address, and so are
  `https://s3.partner.test` and `https://s3.partner.test/`. A secret, the host key, a comment or
  the key order are not part of it.
- An address the Export never delivered to has nothing to compare with: its first file leaves. An
  address it comes back to compares with its own last file.
- An empty result sends a file with its header only. A second one in a row ends `Unchanged`.
- A sum or an average over a floating-point column may differ in its last digit between two results.
  Those bytes differ, so the file leaves.

### When the hand run is refused

The first `lm export run` was typed right after the metric's last apply, the second once result #6 had ended
`Unchanged`:

```
$ lm export run weekly-orders
Error: API error 409: metric orders_by_week is not computed yet
$ lm export run weekly-orders
Error: API error 409: already delivered: /inbound/orders-by-week-4.csv
```

- **`not computed yet`:** the metric has no result, right after its apply for instance. Run it again
  once `lm metric get` answers.
- **`already delivered`:** the current result was already handled at this address. The answer names
  where its bytes are. The next result can leave.
- **`already waiting`:** a delivery of this Export waits for its turn.
- **`is paused` or `is suspended`:** the partner's server failed ([below](#when-the-partners-server-fails)).
  Nothing leaves until `lm export resume`, so the hand run is refused rather than left waiting.

### When the partner's server fails

As for an Export on a Workflow entry ([above](#when-the-destination-fails)): an unreachable server
pauses the queue, and a refused configuration suspends it. The delivery waits at its head. When it
leaves, it reads the newest result then, not the one that failed. `lm export retry <run>` reserves
the current result again, and refuses while a delivery waits or a run is in flight.

### What the partner can count on

- The newest result, once nothing is in flight. A transfer that already read its result may finish.
  A newer result leaves after it.
- One file per result at most, named by `${generation}`. The ids have gaps: above, the partner holds
  `orders-by-week-2.csv`, then `orders-by-week-4.csv`.
- A purge of the metric's source withdraws its result, and the hub computes it again over what
  remains. That result leaves: when nothing remains, a file with its header only.
- Not every result: a result that is replaced before it leaves never leaves.

## The open decisions of a scope

An Export can send the [decisions](inbox.md) a scope has open, as one file: the list a manager
reads in the inbox, for a partner or a spreadsheet. By hand with `lm export run`, or on a cron.

```yaml
--8<-- "docs/apps/exports/70-open-decisions.yaml"
```

- `spec.source.decisions.processes` lists the [Processes](processes.md) to read. Each must exist and
  belong to `spec.scope`.
- `spec.columns` is optional. It keeps some of the seven columns below, in the order you list them.
- The file name carries `${timestamp}`, the time of the run to the second: one name per run.
  `${date}` may be added beside it.
- `spec.order`, `spec.filter`, `spec.on`, and a column's `as` or `format` are refused: the order is
  fixed, and the file leaves by hand or on `spec.schedule`.

The desk has three open decisions: two disputed orders, and one large order. Store the partner's
password, scope it, then apply and run. Here a local SFTP server stands in for the partner's: the
same manifest, with its own host, port and fingerprint.

```bash
lm secret set PARTNER_SFTP_PASSWORD - < partner-password
lm secret scope PARTNER_SFTP_PASSWORD desk
```

```
$ lm export apply -f docs/apps/exports/70-open-decisions.yaml
Applied export "desk-open-decisions" → decisions: litige-ouvert, grosse-commande, scope desk
$ lm export list
NAME                 SOURCE                                     SCOPE  DESTINATION  ON         STATE
desk-open-decisions  decisions: litige-ouvert, grosse-commande  desk   sftp         0 6 * * *  
$ lm export run desk-open-decisions --wait
• export run 9f2daf22-188e-4d5a-97b1-04520bdf880e accepted — waiting for the hub to record its outcome
Run           9f2daf22-188e-4d5a-97b1-04520bdf880e
Export        desk-open-decisions
Source        open decisions
Scope         desk
Destination   sftp
Status        Completed
Trigger       manual
Attempt       1
Started       2026-12-10 23:01:00
Ended         2026-12-10 23:01:02
Rows          3
Bytes         425
SHA-256       95295333c30bc69efc182ab42f37cf998c236d82d2b729446d829f04b2a8a96d
Location      /inbound/open-decisions-20261210T220100Z.csv
```

The file on the partner's server:

```
"decision_id","occurred_at","process","subject","message"
"27","2026-12-10T22:00:38.055223Z","litige-ouvert","SO-000013","Commande SO-000013 du client P-1007 en litige — 860 €"
"32","2026-12-10T22:00:43.052402Z","litige-ouvert","SO-000014","Commande SO-000014 du client P-1003 en litige — 5000 €"
"33","2026-12-10T22:00:43.052402Z","grosse-commande","SO-000014","Grosse commande SO-000014 : 5000 € pour P-1003"
```

Ack SO-000013's dispute, then run again, twice:

```
$ lm inbox ack 27
acked.
$ lm export run desk-open-decisions --wait
• export run 2df647f4-0647-4722-8abb-3dd723399fb8 accepted — waiting for the hub to record its outcome
Run           2df647f4-0647-4722-8abb-3dd723399fb8
Export        desk-open-decisions
Source        open decisions
Scope         desk
Destination   sftp
Status        Completed
Trigger       manual
Attempt       1
Started       2026-12-10 23:01:09
Ended         2026-12-10 23:01:10
Rows          2
Bytes         301
SHA-256       e40d5a31deb6e1f5c8c05bca1cb48225a2347c08ded3327c535bea611f9ca598
Location      /inbound/open-decisions-20261210T220109Z.csv
$ lm export run desk-open-decisions --wait
• export run 75c209ec-4401-4dcd-88c0-e673b69118d6 accepted — waiting for the hub to record its outcome
Run           75c209ec-4401-4dcd-88c0-e673b69118d6
Export        desk-open-decisions
Source        open decisions
Scope         desk
Destination   sftp
Status        Unchanged
Trigger       manual
Attempt       1
Started       2026-12-10 23:01:12
Ended         2026-12-10 23:01:12
Rows          2
Bytes         301
SHA-256       e40d5a31deb6e1f5c8c05bca1cb48225a2347c08ded3327c535bea611f9ca598
Same as       /inbound/open-decisions-20261210T220109Z.csv
```

The first run writes a new file, without SO-000013's line. The second ends `Unchanged`: nothing
moved, so no file leaves ([The same bytes are not sent again](#the-same-bytes-are-not-sent-again_1)).
The second file, `open-decisions-20261210T220109Z.csv`:

```
"decision_id","occurred_at","process","subject","message"
"32","2026-12-10T22:00:43.052402Z","litige-ouvert","SO-000014","Commande SO-000014 du client P-1003 en litige — 5000 €"
"33","2026-12-10T22:00:43.052402Z","grosse-commande","SO-000014","Grosse commande SO-000014 : 5000 € pour P-1003"
```

The refusals at apply, each a `400`:

```
$ lm export apply -f process.yaml
Error: API error 400: spec.source.decisions.processes: no process named 'inconnu'
$ lm export apply -f name.yaml
Error: API error 400: spec.destination: an Export of decisions must carry ${timestamp} in its artifact name — one name per run
$ lm export apply -f order.yaml
Error: API error 400: spec.order: not accepted with spec.source.decisions — the order is fixed: occurred_at, then decision_id
$ lm export apply -f column.yaml
Error: API error 400: spec.columns: 'montant' is not a decisions column — one of decision_id, occurred_at, process, band, subject, message, evidence
$ lm export apply -f generation.yaml
Error: API error 400: spec.destination.path: ${generation} is accepted only on an Export of a metric
```

### What the file holds

One row per decision that is still open (not acked), of the listed Processes, born in the Export's
scope. The rows are in order of `occurred_at`, then `decision_id`.

| Column | Value |
|---|---|
| `decision_id` | the id `lm inbox` shows |
| `occurred_at` | when the decision was taken, UTC, ISO-8601 with `Z` |
| `process` | the Process name |
| `band` | the band of the table that fired, empty for a Process without a table |
| `subject` | the key of the document or row; a key longer than 200 characters shows as a `sha256:` digest, as in the inbox |
| `message` | the decision's message |
| `evidence` | the evidence stored with the decision, as JSON on one line, keys sorted; a value the hub cannot parse is written as stored |

- The evidence is what was true when the decision was taken, never the current values.
- A decision without evidence has an empty `evidence` field.
- Very deeply nested evidence is written as it is stored. The same evidence still gives the same
  bytes.
- No open decision writes a file with the header only. An empty portfolio is a fact, not a failure.
- The CSV rules are those of [every Export](#the-csv-bytes). A file with one column and an empty
  value writes an empty line, which some CSV readers skip.

### The same bytes are not sent again

The run renders the whole file first. When it has the same bytes as the last file this Export
delivered to the same address, nothing is written, no connection is opened, and the run ends
`Unchanged`, with the file it matches. A hand run follows the same rule: it is never refused for it.

- The address is the destination as you declared it, `${timestamp}` unresolved. Two runs write two
  names, and still one address.
- A header-only file after a header-only file ends `Unchanged`.
- An address the Export never delivered to has nothing to compare with: its first file leaves.

### When something changes under the file

- **A decision is acked:** it leaves the file at the next run. The next file differs, so it is sent.
- **A Process is removed or moved to another scope:** its open decisions stay in the file until they
  are acked. A decision keeps the scope it was born in.
- **A Process is re-applied in another scope:** its new decisions are born there, and never join
  this file.
- **A retry of a failed run** keeps the name of that run, and reads the list of Processes as it now
  stands. It is refused with a `409` only when the Export no longer reads decisions, or the run did
  not.

### Sizing

The file is built in memory, up to 64 MiB. A larger one fails the run with `GENERATION`. Open
decisions are kept until they are acked, so the file grows while nobody acks. One Process alone can
pass 64 MiB. The read has `lumnik.export.snapshot.timeout-seconds` in all, not per fetch: past it,
the run fails with `GENERATION`. Ways out:

- Leave out `evidence` with `spec.columns`. It is usually the widest column.
- Ack the decisions that are done.
- Split the Processes over several Exports.

## Recovering from a crash

A run whose hub died is closed as `Failed / interrupted` within a minute (at startup, and on every
scheduler tick). Run `lm export retry`: it either delivers or ends in `collision`, and a
`collision` means the lost run had already published. The hub cannot clean up what the lost run
left on the remote side:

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

- **Never overwrites** and never appends. A delivered name is final.
- **No partial upload.** A retry rewrites the whole file.
- **No delta or incremental export.** `mode: snapshot` means the full entity every time.
- **CSV only**, UTF-8 only. No JSON, Parquet or Excel, no compression, no encryption.
- **One entity per export.** No joins. The filter knows only `equals` and `in`: no ranges, no
  patterns, no `OR` between entries.
- **Four formatters.** No computed or constant columns, no fixed-width output, no inbound repair
  hooks (`fix-mojibake`, `parse-*`). Clean the data on the way in, and shape it on the way out.
- **No other destinations:** no local disk, email or HTTP push. No sidecar or `.done` marker file.
- **No disable** of an export: [stop its schedule or its trigger](#stop-a-schedule-or-a-trigger) by
  re-applying it without `spec.schedule` or `spec.on`, or [remove it](#remove-an-export).
- No back-fill of missed slots. A scheduled or hand-run export never tries again by itself.
- **On a Workflow entry:**
    - only `workflow.entered`
    - the file holds what the hub holds when the run starts, not a copy taken when the document
      entered
    - no resend of one document by hand
- **Of a metric:**
    - by hand or on each publication, never on a cron
    - the newest result, never every result in order
    - no resend of bytes an address already holds
    - no file per group of the result: one Export per partner, each with its `spec.filter`
- **Of a scope's open decisions:**
    - by hand or on a cron, never on an event
    - the order and the columns are fixed: no `spec.order`, no `spec.filter`, no formatter
    - no resend of bytes an address already holds
    - no spill to disk: the file is held in memory

## See also

- [Entities](../entities.md): what an export reads.
- [Scopes](../rag/scopes.md): what `spec.scope` binds.
- [Secrets](../admin-console-guide.md): `lm secret set` for `*_env` names.
- [CSV & files (SFTP/S3)](../connectors/csv.md): the same transports, on the way in.
- [CLI reference](../cli/lm-reference.md): every `lm export` flag.
