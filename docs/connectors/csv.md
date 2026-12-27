# CSV & files (SFTP/S3)

> Ingest CSV files — dropped locally, on an SFTP server, or in an S3 bucket — into a hub
> table on a schedule, with per-row error isolation.

| | |
|---|---|
| **Type** | `csv-file` |
| **Transports** | local, sftp, s3 |
| **Target** | `connector.t_<name>` |
| **Schedulable** | cron |
| **Edition** | Open |

## Quickstart — one local file, three commands and a look at the ledger

```yaml
--8<-- "docs/connectors/csv/10-local-simple.yaml"
```

The **hub** reads the manifest's `path:`, on its own disk, in your tenant's folder of the one folder
its operator names ([below](#local-the-hubs-disk-not-yours)). On the self-host stack, name a folder
in `.env`, recreate the hub with `up.sh` (add `--build` if the stack runs from source; a plain
restart keeps the old environment), and copy the sample file into the folder of tenant `1`:

```bash
echo 'LUMNIK_CSV_LOCAL_ROOT=/tmp/drop' >> .env && deploy/selfhost/up.sh
docker compose -f docker-compose.selfhost.yml exec hub mkdir -p /tmp/drop/1
docker compose -f docker-compose.selfhost.yml cp docs/connectors/csv/data/customers.csv hub:/tmp/drop/1/customers.csv
```

The manifest's `path: customers.csv` is relative to that folder: use it as is. A hub in dev mode
needs the same variable. From the repository root:

```
$ lm validate -f docs/connectors/csv/10-local-simple.yaml
✓ 10-local-simple.yaml — valid
$ lm apply -f docs/connectors/csv/10-local-simple.yaml
Applied connector "csv-local-simple" — 1 endpoint
$ lm connector run csv-local-simple
run scheduled: 2e37cb12-0a66-4c4c-a4c2-b796b2d40540
```

"Scheduled" is not "done" — the result lands in the run ledger a second later:

```
$ lm run get 2e37cb12
ID        CONNECTOR         ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED
2e37cb12  csv-local-simple  default   Completed  2   2    0        0             2026-10-19 01:39  2026-10-19 01:39
```

`STARTED` / `ENDED` are in your terminal's time zone (these screens: Paris, UTC+2); `schedule`
is evaluated in UTC.

What landed in `connector.t_csv_local_simple` — the header row became the columns:

```
lumnik=> select row_id, email, signup_date from connector.t_csv_local_simple order by row_id;
 row_id |    email    | signup_date
--------+-------------+-------------
 1      | alice@x.com | 02/06/2026
 2      | bob@x.com   | 15/01/2026
(2 rows)
```

Run it again on the unchanged file, then once more after a third line is appended:

```
$ lm run list --connector csv-local-simple
ID        CONNECTOR         ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED
2565ea5a  csv-local-simple  default   Completed  3   3    0        0             2026-10-19 01:39  2026-10-19 01:39
52d1ac0b  csv-local-simple  default   Completed  0   0    0        0             2026-10-19 01:39  2026-10-19 01:39
2e37cb12  csv-local-simple  default   Completed  2   2    0        0             2026-10-19 01:39  2026-10-19 01:39
```

- **A file already read is not read again.** The second run says `IN 0`, and `lm run get` adds
  `• 1 file(s) unchanged since they were last read — not read again`.
- **A file that changed is read again in full** — replaced in place, or grown. The third run
  says `IN 3`. This holds even when the new copy kept the file's size and date.
- **Every file is read again after you apply a changed `mapping:`.**
- **The table deduplicates**: after three runs it holds 3 rows, not 5.
- `SKIPPED` and `DEAD-LETTERS` are explained [below](#malformed-rows-the-per-row-dlq).

A file that arrives with a renamed column would fill the table with empty values. So say which columns it must
bring, in the manifest's `spec`:

```yaml
  mapping:
    dataset:
      - require-headers: { columns: [row_id, email, signup_date] }
```

The run then ends `Failed` and names the missing column. The rows of the last good file stay
([A column that goes missing](#a-column-that-goes-missing)).

## The three transports

The manifest's `transport:` block picks one:

| | `local` | `sftp` | `s3` |
|---|---|---|---|
| files are on | the **hub's** filesystem | a remote server | a bucket |
| selected by | path or glob | path or glob | `prefix` + `suffix` |
| a new run reads | one file: when it changed. A glob: new names sorting after the last one read | files modified since the last run | files modified since the last run |
| `after_process` | `none` only | all four | all four |
| credentials | — | `key_env` or `password_env` | `access_key_env` / `secret_key_env` |

### Local — the hub's disk, not yours

```yaml
transport:
  kind: local
  path: imports/*.csv         # relative to the tenant's folder; glob OK
```

- **The hub reads one folder, `LUMNIK_CSV_LOCAL_ROOT`.** Its operator sets it: in `.env` on the
  self-host stack, in `hub.extraEnv` on Helm. Unset, a local connector reads nothing — its run fails:
  `the local transport is off on this hub: an operator sets lumnik.csv.local-root (env
  LUMNIK_CSV_LOCAL_ROOT) to the directory it may read`.
- **A connector reads its tenant's folder of it: `<root>/<tenant id>`.** Tenant `1` reads
  `/tmp/drop/1/`, never `/tmp/drop/2/`.
- **`path` is relative to that folder.** `imports/*.csv` reads `/tmp/drop/1/imports/*.csv` for
  tenant `1`. An absolute path is refused by `lm validate` and `lm apply`, and by a run of a
  connector stored before: `a local path is relative to its tenant's folder of the root
  (lumnik.csv.local-root/<tenant id>): write orders/*.csv, not a path from /`.
- **A path that leaves the folder fails the run**: `a local path must lie inside its tenant's
  folder of the root: lumnik.csv.local-root/<tenant id>`. `..` and symbolic links are followed
  before the check, so neither leaves the folder. A file in it that links outside is not listed.
- **The folder is on the hub's filesystem.** On the self-host stack the hub can write in `/tmp`
  only, a volume that `down.sh --volumes` deletes: copy the files under `/tmp`, as above, or mount a
  volume of your own. Or use `sftp`/`s3`, or upload one file with [`lm csv ingest`](csv-quick-look.md).
- **Glob**: `*` and `?`, in the **final filename segment** only. `**` does not reach into
  subfolders.
- **A glob in a folder name fails the run**: `imports/*/x.csv` gives
  `csv-file: the files of imports/*/x.csv could not be listed`. So does a glob whose folder does
  not exist.
- **No name is excluded implicitly** — use `*.csv` to keep `.tmp` files out.
- **A path that matches nothing is not an error**: the run completes with `IN 0`. This holds for
  a glob in an existing folder, and for one file that does not exist.
- **A path without `*` or `?` names one file**, and that file is the whole table — see
  [full refresh](#one-file-is-the-table-full-refresh).

`path: ../2/*.csv`, from tenant `1`, on a hub whose folder is `/tmp/cap-drop`:

```
$ lm run get bdc787a3
ID        CONNECTOR        ENDPOINT  STATUS  IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED
bdc787a3  csv-local-other  default   Failed  0   0    0        0             2026-11-14 19:21  2026-11-14 19:21
✖ run failed: a local path must lie inside its tenant's folder of the root: lumnik.csv.local-root/<tenant id>
```

**A drop folder, run by run.** A 1 200-row export `2026-09-01-orders.csv`, then two more files:

```
$ lm run list --connector orders-drop
ID        CONNECTOR    ENDPOINT  STATUS     IN    OUT   SKIPPED  DEAD-LETTERS  STARTED           ENDED
b159e727  orders-drop  default   Completed  0     0     0        0             2026-10-19 01:39  2026-10-19 01:39
393a2729  orders-drop  default   Completed  10    10    0        0             2026-10-19 01:39  2026-10-19 01:39
165a4c6d  orders-drop  default   Completed  0     0     0        0             2026-10-19 01:39  2026-10-19 01:39
ff5b8f80  orders-drop  default   Completed  1200  1200  0        0             2026-10-19 01:39  2026-10-19 01:39
```

| run | the folder holds | `IN` | why |
|---|---|---|---|
| 1 | `2026-09-01` (1 200 rows) | 1 200 | first read |
| 2 | the same file | 0 | already read in full |
| 3 | plus `2026-09-02` (10 rows) | 10 | only the new file — it sorts **after** the last file read |
| 4 | plus `2026-08-31` (5 rows) | 0 | it sorts **before** the last file read — **never read** |

!!! warning "Drop-folder contract: names must grow lexically"
    A run resumes after the last file it read, in name order. Name incoming files
    monotonically (date-prefixed: `2026-07-25-orders.csv`), or use sftp/s3, which track
    modification time instead.

    - Have the producer write under a name the glob does not match (`.tmp`), then rename it.
    - Archive a file only after its run is `Completed`.

### SFTP — a remote folder, a secret, a fingerprint

```yaml
transport:
  kind: sftp
  host: sftp.example.com
  port: 22                    # optional, default 22
  user: lumnik
  path: /erp-export/*.csv     # glob OK
  password_env: SFTP_ERP_PASSWORD           # OR key_env (the PEM private key) — one is required
  host_key_fingerprint: "SHA256:M0Is0aG8ubOr0cLpQs6QcDwVSxMkvmlfuW4K9Q6CJuc"  # required unless strict_host_key: false
  # strict_host_key: true     # the default — refuses unless the fingerprint above matches
# spec level, next to transport:
after_process: archive
archive_path: /archive/       # default /archive/; required when after_process: move
```

**Credentials are never inline.** `key_env` / `password_env` name a secret stored with
[`lm secret`](../cli/lm-reference.md#data-runs-answers):

```
$ lm secret set SFTP_ERP_PASSWORD
Value for SFTP_ERP_PASSWORD:
Created secret "SFTP_ERP_PASSWORD"
```

A connector reads it only when it carries every scope of the secret:
`lm secret scope SFTP_ERP_PASSWORD demo` ([secret scopes](../admin-console-guide.md#which-connectors-may-read-a-secret-its-scopes)).

A manifest with neither credential is refused:

```
$ lm validate -f sftp-nocred.yaml
✗ sftp-nocred.yaml — 1 error(s), 0 warning(s)

  ERROR    spec.transport
          at least one of key_env, password_env is required when kind is sftp
          → Use `lm secret set <NAME> ...` then reference it via key_env: <NAME>

Fix errors above before running 'lm apply -f sftp-nocred.yaml'.
Error: validation failed: 1 error(s)
```

**One session per run.** Your server sees one SSH connection per running endpoint, for the whole
run. Mind its idle timeout and its limit on concurrent sessions.

**The host key is verified.** With `strict_host_key: true` (the default), `host_key_fingerprint`
must match what the server presents. Here a wrong fingerprint is declared:

```
$ lm run get b31b1efe
ID        CONNECTOR    ENDPOINT  STATUS  IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED
b31b1efe  sftp-badkey  default   Failed  0   0    0        0             2026-09-06 22:13  2026-09-06 22:13
✖ run failed: SFTP host key refused for sftp.example.com:22 — the server presented SHA256:M0Is0aG8ubOr0cLpQs6QcDwVSxMkvmlfuW4K9Q6CJuc, and it does not match the declared SHA256:0000000000000000000000000000000000000000000. Confirm that fingerprint out of band (ssh-keyscan -p 22 sftp.example.com | ssh-keygen -lf -), then set host_key_fingerprint: "SHA256:M0Is0aG8ubOr0cLpQs6QcDwVSxMkvmlfuW4K9Q6CJuc" in the transport block. Setting strict_host_key: false connects without checking at all — which accepts an impostor as readily as the real server.
```

- **Confirm the presented fingerprint out of band** (the `ssh-keyscan | ssh-keygen -lf -` line,
  from a machine you trust), then paste it.
- `strict_host_key: false` skips the check: an impostor would receive the password and feed
  rows. Use it only for a throwaway container whose key changes at every restart — as the demo
  manifest [`30-sftp-key.yaml`](#ingest-an-sftp-folder-nightly) does.

A wrong password:

```
$ lm run get f1842502
ID        CONNECTOR  ENDPOINT  STATUS  IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
f1842502  csv-sftp   default   Failed  0   0    0        0             2026-12-25 15:38  2026-12-25 15:38
✖ run failed: SFTP connect failed: the server refused the credentials
```

A user who cannot read the folder:

```
$ lm run get 1ca35610
ID        CONNECTOR  ENDPOINT  STATUS  IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
1ca35610  csv-sftp   default   Failed  0   0    0        0             2026-12-25 15:38  2026-12-25 15:38
✖ run failed: SFTP list failed for /upload/locked: permission denied
```

**Which files a run reads:**

- **A file is read once while it is unchanged.**
- **A file rewritten later** (newer modification time) is read again, even under the same name
  and at the same size.
- Files are read oldest first. A run that finds nothing new reads nothing.
- **Zero-byte files are never listed** — never ingested, never archived.

```
$ lm run list --connector sftp-c-bpartner-credentials
ID        CONNECTOR                    ENDPOINT  STATUS     IN     OUT    SKIPPED  DEAD-LETTERS  STARTED           ENDED
a9533cb5  sftp-c-bpartner-credentials  default   Completed  0      0      0        0             2026-09-06 22:09  2026-09-06 22:09
80032250  sftp-c-bpartner-credentials  default   Completed  6      5      1        1             2026-09-04 15:27  2026-09-04 15:27
8358fb91  sftp-c-bpartner-credentials  default   Completed  19009  19009  0        0             2026-09-04 14:40  2026-09-04 14:41
```

### S3 — a prefix in a bucket (AWS, MinIO, R2, GCS S3-compat)

```yaml
transport:
  kind: s3
  bucket: acme-exports         # required
  prefix: billing/             # optional key prefix filter, default ""
  suffix: .csv                 # optional filename filter, default "" (no filter)
  region: eu-west-3            # optional, default eu-west-3
  endpoint: http://minio:9000  # optional — only for non-AWS S3
  access_key_env: AWS_ACCESS_KEY_ID       # optional, default AWS_ACCESS_KEY_ID
  secret_key_env: AWS_SECRET_ACCESS_KEY   # optional, default AWS_SECRET_ACCESS_KEY
  archive_bucket: acme-archive # optional, for after_process archive|move (default: source bucket)
  archive_prefix: archive/     # optional, default archive/
```

- `billing/` + `.csv` reads `billing/2026-09-01.csv` and ignores `billing/2026-09-01.csv.tmp`.
- Same rule as SFTP: an object is read when new or rewritten, oldest first; zero-byte objects are skipped.
- `access_key_env` / `secret_key_env` are secret **names** (`lm secret set AWS_ACCESS_KEY_ID`),
  each carrying the connector's scopes (`lm secret scope AWS_ACCESS_KEY_ID demo`).
  The default names are `lm secret` entries too: the hub's own AWS credentials are never used.
  A key rotated with `lm secret set` is used from the next run on. On a hub with several
  replicas, a connector without scopes may take up to 5 minutes to see it.
- Without `endpoint`, the source reads from AWS. For MinIO or another store, write its
  `endpoint`: the hub's own AWS settings are not used.

**One export, archived after commit** — the manifest of the
[S3 how-to](#ingest-a-headerless-export-under-an-s3-prefix-and-archive-it):

```
$ lm run list --connector s3-c-bpartner
ID        CONNECTOR      ENDPOINT  STATUS     IN     OUT    SKIPPED  DEAD-LETTERS  STARTED           ENDED
ee860da1  s3-c-bpartner  default   Completed  10     5      5        5             2026-09-06 16:30  2026-09-06 16:30
dda81fcb  s3-c-bpartner  default   Completed  0      0      0        0             2026-09-06 16:21  2026-09-06 16:21
7329d11d  s3-c-bpartner  default   Completed  19009  19009  0        0             2026-09-06 16:03  2026-09-06 16:03
```

- **16:03** — the 19 009-row export, read and archived.
- **16:21** — nothing new under `billing/` (the file is in the archive bucket now): `IN 0`.
- **16:30** — a 10-record file, half malformed on purpose: 5 rows in, 5 dead-lettered.

## Parser

```yaml
parser:
  delimiter: ","                # optional, auto-detected if absent
  encoding: UTF-8               # optional, auto-detected if absent
  has_header: true              # default true
  bom_strip: true               # default true
  null_values: ["", "NULL", "null", "#N/A"]  # default as shown
  columns: [code, name, email]  # REQUIRED when has_header: false; ignored otherwise
  lines: false                  # true: one line = one row, one column `line` (fixed width, logs)
  short_rows: error             # default; skip-leading skips a key;value block before the table
  escape: "\\"                  # optional; the character that escapes a quote inside a value (default: the quote is doubled)
  optional_columns: [note]      # columns the file may come without (default: none)
```

- **The encoding and the delimiter are guessed per file.** A UTF-8 file needs no declaration. Declare
  `delimiter` or `encoding` when the guess is wrong.
- **A doubtful guess is said.** A DOS export (FoxPro, Clipper, dBase) read as windows-1252
  turns `Huré` into `Hur‚`. When the guess looks like that, the run ends `Partial`. Its error
  names the file and the encoding chosen. Declare the right encoding (`encoding: IBM850`), or the
  guessed one if it is right: the next runs stop being `Partial`. Then run
  `lm endpoint reset-cursor <connector>/<endpoint>`, so the next run reads the file again.
  Until that run, a vital over this source is not confirmed (`content.encoding-unproven`,
  [Lux](../apps/lux.md)). Meanwhile the `Partial` run still shows in `COVERAGE` when the file was
  written, and `data as of` dates the data by it. A folder of files only adds rows: reading its
  files again adds the right rows beside the wrong ones. There, delete the connector, apply it again
  with the encoding, and run it:
    - `lm connector delete NAME --dry-run` lists what goes: the connector's rows, its run history
      and its chat chunks ([below](#target-table)).
    - An entity that fuses its table must go first, `lm entity delete`. Its view and the search
      indexes over it go too ([Remove](../entities.md#remove)).
    - The new run reads only the files still in the folder.
- **A byte the encoding cannot read stops the file there.** The rows before it land. Its line
  goes to the dead letters (`MalformedSource`): `windows-1252 has no character for the byte 0x90
  at line 3`. The rows after it are not read. Declare the real encoding, then
  `lm endpoint reset-cursor <connector>/<endpoint>`.
- **A quote inside a quoted value may be escaped with a backslash**:
  `"Client: \"never received\", chased"`. The file then stops at that line. The line goes to the
  dead letters with `A quoted value does not close where expected`, and the rest of the file is
  not read. Declare the character:

    ```yaml
    parser:
      escape: "\\"
    ```

    The value then reads `Client: "never received", chased`. `escape` is one character, not the
    delimiter or the quote, and not allowed with `lines: true`.

- **A header name is trimmed.** ` DATE_MAJ ` gives `DATE_MAJ`. Values keep their padding;
  `clean: { strip: true }` removes it.
- **A value holding a NUL byte (`0x00`) sends its row to the dead letters** (`lm dlq list`).
  The other rows land. To keep the row, remove the byte:

    ```yaml
    cell:
      - { clean: { columns: [packed], remove-control-chars: true } }
    ```

- **Headerless files need names**, in file order (`"\t"` is a tab in YAML):

    ```yaml
    parser:
      delimiter: "\t"
      has_header: false
      columns: [c_bpartner_id, name, created, isactive]
    ```

    Without `columns`:

    ```
    $ lm validate -f hl.yaml
    ✗ hl.yaml — 1 error(s), 0 warning(s)

      ERROR    spec.parser.columns
              required field missing (required when has_header is false and lines is off)
              → Add parser.columns: [code, name, ...] in file order

    Fix errors above before running 'lm apply -f hl.yaml'.
    Error: validation failed: 1 error(s)
    ```

- **A block before the table** (batch, instrument, method: an instrument export opens with a
  `key;value` block) is skipped with `short_rows: skip-leading`. It needs `has_header: false`
  and the `columns` of the table:

    ```yaml
    parser:
      delimiter: ";"
      has_header: false
      columns: [sample, mz_theo, mz_meas]
      short_rows: skip-leading
    ```

    Against this file:

    ```
    BATCH;B-42
    INSTRUMENT;QTOF
    METHOD;QC
    caffeine;195.08765;195.08771
    MRFA;524.26496
    MRFA;524.26496;524.26524
    ```

    - **Only the lines before the table are skipped.** Short lines are skipped until the first
      full one. Here the three first lines count in `SKIPPED`, with no dead letter. The hub log
      says `3 leading short row(s) skipped`.
    - **A short line after that is still a dead letter.** Here the fifth line, `MRFA` with two
      values, goes to `lm dlq list`. The other rows land.
    - `short_rows` is refused with a header line and with `lines: true`.

- **A fixed-width file** (positions, not separators: mainframe extracts, bank or payroll files)
  is read one line per row with `lines: true`. Each line lands in one column, `line`. Then
  [`regex-extract`](transformers.md#regex-extract-pull-a-piece-into-its-own-column) cuts it by
  position. The file:

    ```
    --8<-- "docs/connectors/csv/data/payroll-fixed.txt"
    ```

    The manifest's parser and mapping:

    ```yaml
      parser:
        lines: true
      mapping:
        cell:
          - regex-extract:                     # employee 6, name 30, salary 10
              column: line
              pattern: "^(.{6})(.{30})(.{10})"
              groups: { 1: employee, 2: name, 3: salary }
          - clean: { columns: [employee, name, salary], strip: true }
          - parse-number: { column: salary, decimal-separator: "." }
    ```

    What lands:

    ```
    lumnik=> select employee, name, salary from connector.t_payroll;
     employee |     name      | salary
    ----------+---------------+---------
     E00001   | Martin Claire | 3250.00
     E00002   | Dupont Jean   | 2980.50
     E00003   | Nguyen Linh   | 4100.00
    (3 rows)
    ```

    `lines: true` refuses `delimiter` and `has_header`. Full example:
    `docs/connectors/csv/73-lines-fixed-width.yaml`.

- **An empty value is a present column.** `1,` against two columns is written, and the second
  value is `null`: `""` is in the default `null_values`. To keep `""`, declare your own list.

### A column that goes missing

An export renames `days_overdue` to `days_late`. The run ends `Failed`, and no row of that file is loaded:

```text
csv-file: accounting/open-items.csv: its header row has no column 'days_overdue', which the mapping reads — no row of the file was loaded. Put the column back in the file, or, if the file may come without it, name it in parser.optional_columns
```

- **A column is required when something reads it:** a hook of the manifest's `mapping:`
  ([`require-headers`](transformers.md#require-headers-refuse-a-file-with-the-wrong-shape) included), or an
  [entity](../entities.md) over the connector's table.
- **A column that `map-columns` drops is required too.** Renamed, it would enter the table under its new name. When the
  export stops sending it, take it out of `drop`.
- **Any other column may go or come.** A new one is added to the table. A column that only a process, a workflow or a
  view reads is one of these: name it in `require-headers`.
- **A column the file may come without** goes in `optional_columns`, spelt as in the header. Its cells are then empty
  in the rows of a file without it. If `require-headers` names it, take it out of there.
- **In a folder of files**, the refused file stops the run. The files after it wait, and a few small ones just before it
  may wait with it. Correct the file, or take it out of the folder: the next run reads them all.
- **A column renamed for good:** give it its old name back in the `mapping:`. The table, the entity and the figures over
  them change nothing. Files that still have the old name are read too:

    ```yaml
    mapping:
      row:
        - map-columns: { rename: { days_late: days_overdue } }
    ```

    If `require-headers` names the column, write the new name there: it reads the file as it comes.

- A file read without a header line (`has_header: false`, `lines: true`) has no column to lose: its rows must have the
  declared number of values.

### A column name given twice { #a-column-name-given-twice }

An export may write `Code` for the customer and `Code` again for the article. A row holds one value per name, so one of
the two would be lost: the run fails and no row of the file is loaded.

```
csv-file: orders.csv: its header row gives columns 1 and 3 the same name, and one of them would be lost: rename one
```

Rename one at the source. If you cannot change the export, name the columns yourself. The header line is then a row like
the others: `filter-where` takes it out.

```yaml
parser:
  has_header: false
  columns: [customer, label, article]
mapping:
  dataset:
    - filter-where: { column: customer, regex: '(?s)(?!\s*Code\s*$).*' }   # the header line
```

`Code` and `code` are two names. `Code` and `Code ` are one: the spaces around a name are removed.

## Malformed rows — the per-row DLQ

A malformed row never fails the file. It goes to the dead-letter queue (**DLQ**), reason
`MalformedSource`, and the run continues. A 6-row file with two bad rows:

```csv
"c_bpartner_id","name"
1004194,"DUPONT SARL"
1019809,"MARTIN"
BADROW,"trop de colonnes","erp legacy glitch"
1030001,"LAMBERT & FILS"
BADROW2
1030002,"NAUTILUS SAS"
```

```
$ lm run get 58541d0f
ID        CONNECTOR      ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
58541d0f  csv-malformed  default   Completed  6   4    2        2             2026-12-24 16:00  2026-12-24 16:00  2026-12-24 16:00
⚠ 2 rows quarantined — see: lm dlq list --run 58541d0f-b608-40ed-8211-73703a8049ee
$ lm dlq list --run 58541d0f-b608-40ed-8211-73703a8049ee
ID        CONNECTOR      RUN       REASON           ATTEMPTS  RESOLUTION  MESSAGE
0cfb9379  csv-malformed  58541d0f  MalformedSource  1                     erp-export/c_bpartner_malformed.csv:6 — Record has 1 value b…
ae520af4  csv-malformed  58541d0f  MalformedSource  1                     erp-export/c_bpartner_malformed.csv:4 — Record has 3 values …
```

The entry keeps every raw value, with the file and line:

```
$ lm dlq get ae520af4
ID:        ae520af4-2001-4ba1-9e0a-788cf290d5f5
Connector: csv-malformed (154d9d50-c7ee-45f4-8042-c3112749c894)
Run:       58541d0f-b608-40ed-8211-73703a8049ee
Reason:    MalformedSource
Attempts:  1
Message:   erp-export/c_bpartner_malformed.csv:4 — Record has 3 values but only 2 columns are declared
Detail:    {"file":"erp-export/c_bpartner_malformed.csv","line":4,"message":"Record has 3 values but only 2 columns are declared"}
Payload:   {"raw":["BADROW","trop de colonnes","erp legacy glitch"],"file":"erp-export/c_bpartner_malformed.csv","line":4}
Resolution: open
```

**Malformed = the value count differs from the declared columns, in either direction:**

| the row | against 2 declared columns | result |
|---|---|---|
| `BADROW,"trop de colonnes","erp legacy glitch"` | 3 values | DLQ — `Record has 3 values but only 2 columns are declared` |
| `BADROW2` | 1 value | DLQ — `Record has 1 value but 2 columns are declared` |
| `1,` | 2 values, one empty | **written**, `name` is `null` |
| `1,2,` | 3 values — a trailing delimiter is one column too many | DLQ |
| `3,"open` (unclosed quote) | swallows the rest of the file | DLQ — one entry; the lines after it are never rows |

- **An extra value is never dropped to make the row fit.**
- **A trailing delimiter on every line sends the whole file to the DLQ** — strip it producer-side.
- **`SKIPPED` and `DEAD-LETTERS` move together** for malformed rows.
- Fix the export, run again, then close each entry:
  [Diagnosing a failed run](../recipes/diagnose-a-run.md#3-fix-re-run-close-the-loop).
- Rows a `validate-row` hook drops land here too, reason `ValidationFailed`.

## One file is the table — full refresh

A local `path` with no `*` or `?` names one file, and that file is the table's whole state. A
run that reads it to the end and succeeds removes the rows the file no longer holds.

```yaml
transport:
  kind: local
  path: imports/articles.csv     # one file: full refresh
after_process: none
refresh:
  max_removed: 30%               # the default — off, or 100%, lifts the guard
```

Ten articles, then `A07` deleted from the file:

```
$ lm run get 2a1c346f
ID        CONNECTOR  ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED
2a1c346f  articles   default   Completed  9   9    0        0             2026-10-19 01:41  2026-10-19 01:41
• 1 row(s) removed — the source no longer holds them
```

The removed count sits outside `IN = OUT + SKIPPED`: the run never read those rows.

**A full refresh publishes whole, or not at all.** Until the file is read to its end, the table
does not change. Then the guards judge the run. An accepted run changes the table at once: the new
rows, the rows met again and the rows removed, with their events. A refused run
changes nothing: no row, no event, and every metric and export reads what it read before. A run
that stops half-way publishes nothing either: the next one reads the file again from its first row. If the
file is gone by then, that run fails and says so, until the file is back.

**Four guards: the run fails and nothing is published.** The next run reads the whole file again,
and judges it against the table the last accepted run left.

- **The table would shrink by more than `refresh.max_removed`** (30% unless declared). A truncated
  export looks exactly like a purge. Here the file is cut to 4 lines; the purge is real, so the
  threshold is raised:

```
$ lm run get d4fa0d53
ID        CONNECTOR  ENDPOINT  STATUS  IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED
d4fa0d53  articles   default   Failed  4   4    0        0             2026-10-19 01:41  2026-10-19 01:41
✖ run failed: 5 of 9 rows would be removed: the file holds 4 where the table held 9, more than refresh.max_removed (30%) allows — nothing was removed. If the file really lost them, raise refresh.max_removed (or set it to off) and run again.
$ tail -3 articles.yaml
  after_process: none
  refresh:
    max_removed: 60%
$ lm apply -f articles.yaml
Applied connector "articles" — 1 endpoint
$ lm connector run articles
run scheduled: 54de3ded-1939-449a-bd99-73eb36813a1d
$ lm run get 54de3ded
ID        CONNECTOR  ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED
54de3ded  articles   default   Completed  4   4    0        0             2026-10-19 01:41  2026-10-19 01:41
• 5 row(s) removed — the source no longer holds them
```

- **A row of the file went to the dead letters** while rows would be removed: its last good
  version stays. A row a `validate-row` hook drops counts the same way.

```
$ lm run get 08cb8fb5
ID        CONNECTOR  ENDPOINT  STATUS  IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED
08cb8fb5  articles   default   Failed  4   3    1        1             2026-10-19 01:41  2026-10-19 01:41
⚠ 1 rows quarantined — see: lm dlq list --run 08cb8fb5-286b-4fe0-84bd-eafec50d10f5
✖ run failed: 1 row(s) of the file went to the dead letters this run (lm dlq list --run 08cb8fb5-286b-4fe0-84bd-eafec50d10f5): a full refresh removes nothing while a row of the file is in the dead letters, whatever its reason (unreadable, dropped by validate-row…) — nothing was removed. Fix the cause each dead letter reports (lm dlq get <id>) and run again.
```

- **An empty file** (a header and no rows) never empties the table:

```
$ lm run get 4f61dcf3
ID        CONNECTOR  ENDPOINT  STATUS  IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED
4f61dcf3  articles   default   Failed  0   0    0        0             2026-10-19 01:41  2026-10-19 01:41
✖ run failed: the file is empty: a full refresh never empties a table from an empty file — nothing was removed. If the source really is empty, delete the connector's data instead (lm connector delete).
```

- **The file changed while the run was reading it** — the producer rewrote it mid-run. The run
  fails with:
  `the file changed while this run was reading it, so the run met parts of two versions — nothing was removed`.
  Have the producer write elsewhere, then rename the file in.

The first three guards speak only when rows would be removed; a file that changed while it was read is always refused. A dead letter on a new row, with nothing to
remove, completes as usual (`IN 5  OUT 4  DEAD-LETTERS 1`).

**A changed row is not a removed row.** The run writes its new version and drops the old one.
It is not counted as removed, and the guard sees no shrink. Ten articles, then the price of
`A03` changed:

```
$ lm run get dd0a52c4
ID        CONNECTOR  ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             EVALUATED
dd0a52c4  articles   default   Completed  10  10   0        0             2026-10-25 11:17  2026-10-25 11:17  yes
```

The removed count is how much the table shrank. A row lost while another is added counts as a
changed row: nothing is counted as removed.

**What never removes a row:**

| the run | why |
|---|---|
| finds the file unchanged | it is not read again |
| reads a glob (`*.csv`) | a drop folder only adds |
| reads an sftp or s3 transport, not declared a snapshot | each file is read when new or rewritten; nothing is compared |

### One remote file is the table — a declared snapshot

An ERP that overwrites its export on a server every morning hands over the whole state each time:
an invoice paid since yesterday is no longer in the file. Declare it, and the remote file is read as
one local file is:

```yaml
transport:
  kind: sftp
  host: erp-export.internal
  user: lumnik
  path: /export/open-items.csv     # one file, without * or ?
  password_env: ERP_EXPORT_PASSWORD
after_process: none                # the next export overwrites it where it is
refresh:
  snapshot: true                   # each version is the whole state
  max_removed: 30%
```

- Each new version of the file is read from its first row, and the run is judged and published
  whole, with the same guards. A row the new version no longer holds leaves the table.
- A version already read is not read again: nothing is published, nothing removed. As for a local file, `lm run get`
  says `• 1 file(s) unchanged since they were last read — not read again`.
- An older export put back on the server is read like any other version, whatever its date.
- Without `snapshot: true`, the same remote file only ever adds rows.
- A snapshot is read over **sftp** only. An s3 source reads every object under its prefix, never one key: `lm
  validate` refuses `refresh.snapshot` there.
- `lm validate` refuses a snapshot on a glob (`*.csv`: several files are not one state) and with
  `after_process` archive, move or delete (the file must stay for the next run to compare).
- A file rewritten while it is read refuses the run; the next run reads the new version. After a run
  that stopped half-way, the next one reads the file from its first row.

A `refresh` block on a drop folder is flagged:

```
$ lm validate -f drop.yaml
! drop.yaml — 0 error(s), 1 warning(s)

  WARN     spec.refresh
          refresh is read only for one local file, or one sftp file declared refresh.snapshot: true (a path without * or ?): this source is a drop folder and never removes rows, so the block does nothing here
          → Remove the refresh block, point transport.path at the one file that holds the table, or declare an sftp file refresh.snapshot: true
```

A removed row also leaves the entities fused from it, `lm ask`, and any Search index over them.

## A file that did not come — an expected delivery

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

- Between the deadline and the end of that run, `lm connector get` says `UNCHECKED` since the deadline.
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
• delivery default: UNCHECKED since 2026-12-03 18:57 (no completed run has judged it yet) · last file 2026-12-01 18:54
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
  starts it again from now. Deadlines in between are not judged. A miss judged before the pause is kept. After
  `resume`, the endpoint is `MISSED` again until a new file ends the streak. The inbox keeps the same decision.
- **A changed expectation starts again from now.** Applying the same expectation again keeps an open streak.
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

## Scheduling & lifecycle

- **`schedule`** — optional cron, 5 fields, in **UTC**: `0 6 * * *` is daily at 06:00 UTC.
  It is checked at apply. The hub fires it — no OS cron. A re-apply without `schedule`
  unschedules the connector.
- **`window`** — `window: "22:00-06:00"` fences scheduled runs. UTC, end exclusive.
- **`after_process`** — required. What happens to a file once its rows are committed:

| | `none` | `archive` | `move` | `delete` |
|---|---|---|---|---|
| does | leaves the file in place | relocates it | relocates it — same action, `archive_path` mandatory | removes it |
| sftp | ✓ | → `archive_path` (default `/archive/`) | → `archive_path` | ✓ |
| s3 | ✓ | → `archive_bucket`/`archive_prefix` (defaults: source bucket, `archive/`) | same | ✓ |
| local | ✓ | **refused** | **refused** | **refused** |

- **The archived name carries the file's modification time:** `livraisons.csv` read with its mtime at
  16:35:44 UTC on 22 October 2026 is archived as `livraisons.20261022T163544Z.csv`. An export that
  drops the same name every night keeps one archive per night; none replaces another. A source with
  sub-second times keeps them: on s3, `livraisons.20261022T163544.047Z.csv`.
- **Only the version that was read is archived.** Have the producer write under a name the glob
  does not match, then rename it in.
- **A file that cannot be archived is said on the run** — an archive folder the user cannot write,
  say. The file was read; it stays in the source folder, and `lm run get` says so:

```text
• 1 file(s) read but not archived — still in the source folder (after_process failed; see the hub log)
```

**A misspelled key is flagged**, and the manifest still applies. Inside `mapping`, a misspelt tier is [refused](transformers.md#how-a-mapping-reads).

```
$ lm validate -f typo.yaml
! typo.yaml — 0 error(s), 1 warning(s)

  WARN     spec.windo
          unknown key — ignored by the runtime
          → Remove it, or check the spelling
```

## Target table

- One table per connector, `connector.t_<name>`, columns from the header (or `parser.columns`).
- **Reserved column names:** `id`, `_row_hash`, `_ingested_at`, `_source`, `_run_id`,
  `_mapping_version`, `tenant_id`, [`_row_hash_form_one`](../operations/upgrade.md#a-column-named-row-hash-form-one), and `_seen_run` on
  a one-file table. A source column with one of these names is refused: rename it with
  [`map-columns`](transformers.md#map-columns-legacy-column-names-cust_nm).
- **Two identical lines are one row.** `OUT` counts the lines; the table holds distinct rows.
- **`target.indexes`** declares Postgres indexes — `{ columns: [...], unique: <bool> }`
  (`unique` defaults to false); a malformed entry fails validation. Each index starts with
  `tenant_id`, so `unique` means unique within your tenant: the table is shared with the other
  tenants that ingest under the same name.

    ```yaml
    target:
      indexes:
        - { columns: [email], unique: true }
        - { columns: [bpartner_id, dateordered] }
    ```

- **The business scope is on the connector**: `metadata.scopes` (see [Scopes](../rag/scopes.md));
  the validator warns when none is declared.
- **`lm connector delete` removes the connector's rows**, its run history and its RAG chunks
  (the table goes with the last connector writing into it):

    ```
    $ lm connector delete csv-local-simple --dry-run
    Would delete connector csv-local-simple (csv-file) — 3 rows of connector.t_csv_local_simple, its run history and RAG chunks (dry run, nothing deleted)
    ```

- **`lm endpoint purge` refuses a `csv-file` endpoint.** Delete the connector instead.

## Transform at ingestion

An optional `mapping` block repairs legacy data as it flows in — dataset → row → cell hooks,
in that order, on every connector run:

```yaml
mapping:
  cell:
    - fix-mojibake: { columns: [name, city] }      # "BÃ©nÃ©dict" → "Bénédict"
```

Every hook, by business problem: [Transformers](transformers.md). A value a hook cannot read is
emptied, the row is still written, and the run counts it in `cell_errors`.

## One file, one command: `lm csv ingest`

To look at one export before writing a manifest, `lm csv ingest` loads it in one command. It
does not schedule, transform or set rows aside: [One file, one command](csv-quick-look.md).

## How to…

### Ingest an SFTP folder nightly

1. Store the secret the manifest names:

    ```
    $ lm secret set CSV_SFTP_PASSWORD
    Value for CSV_SFTP_PASSWORD:
    Created secret "CSV_SFTP_PASSWORD"
    $ lm secret scope CSV_SFTP_PASSWORD demo
    scopes: demo
    ```

2. Apply the manifest — this one targets the docker-compose demo server:

    ```yaml
    --8<-- "docs/connectors/csv/30-sftp-key.yaml"
    ```

3. `lm connector run csv-sftp` reads every file under `/upload/seed/*.csv`. Once it looks
   right, add `schedule: "0 6 * * *"`, and `after_process: archive` with an `archive_path`.

Watch it in the TUI ([CLI & TUI](../cli/lm-reference.md)): `:runs` for the run's status, `:dlq`
for rejected rows.

### Ingest a headerless export under an S3 prefix, and archive it

```yaml
--8<-- "docs/connectors/csv/45-s3-headerless-archive.yaml"
```

**Result:** the [run ledger above](#s3-a-prefix-in-a-bucket-aws-minio-r2-gcs-s3-compat) — 19 009
rows on the first run, `IN 0` on the next because the file is in `lumnik-archive` now. Column 1
lands as `c_bpartner_id`, column 2 as `name`, and so on. For MinIO or another S3-compatible store,
add `endpoint:` — see `40-s3-prefix.yaml` in `docs/connectors/csv/`.

## Troubleshooting

| Symptom | Cause | Fix |
|---|---|---|
| `SFTP host key refused for host:22 — the server presented SHA256:…` | `host_key_fingerprint` absent or wrong, with `strict_host_key: true` (the default) | confirm the presented fingerprint out of band (`ssh-keyscan -p 22 HOST \| ssh-keygen -lf -`), paste it into `host_key_fingerprint` |
| `SFTP connect failed: the server refused the credentials` | wrong password or key | `lm secret list`, then `lm secret set <NAME>` (a private key is many lines — pipe it with `<NAME> -`) |
| `SFTP list failed for /erp-export: permission denied` (or `no such file or folder`; `SFTP open failed for …` for one file) | the user cannot read the folder of `path`, or a file in it, or it is not there | check the folder, the file and their rights on the server |
| `at least one of key_env, password_env is required when kind is sftp` | neither credential declared | `lm secret set <NAME>`, then `password_env: <NAME>` or `key_env: <NAME>` |
| run `Failed`: `S3 credentials unavailable (access_key_env=…, secret_key_env=…)` | no `lm secret` holds one of those names — the hub's own AWS variables are not read | `lm secret set <NAME>` for each name the message gives |
| run `Failed`: `the local transport is off on this hub` | `LUMNIK_CSV_LOCAL_ROOT` is not set | the operator sets it to the folder the files land in, then recreates the hub: `deploy/selfhost/up.sh` (add `--build` for a stack run from source), or on Helm `helm upgrade` with it in `hub.extraEnv`. A plain restart keeps the old environment |
| `lm apply` refused, or run `Failed`: `a local path is relative to its tenant's folder of the root` | `path` starts with `/` | write it relative to `<root>/<tenant id>`: `orders/*.csv`, not `/tmp/drop/1/orders/*.csv` |
| run `Failed`: `a local path must lie inside its tenant's folder of the root` | `path` reaches out of `<root>/<tenant id>` through `..` or a link | move the files into the tenant's folder, and write `path` relative to it |
| run `Failed`: `… (Service: S3, Status Code: 403, …)` | invalid S3 credentials, or a bucket policy that refuses the user | check the secrets named by `access_key_env` / `secret_key_env`, and the bucket's policy |
| run `Failed`: `remote read failed for /in/x.csv: the transfer failed` (or `the transfer timed out`) | the SFTP or S3 stream broke while the file was read | nothing to undo: nothing was archived or skipped, and the next run reads the file on from the last chunk it wrote (from its first row if none was). If it comes back, mind the server's idle timeout (*One session per run*, above) |
| run `Failed`: `csv-file: /in/x.csv: a quoted value in its header row does not close where expected` | a quoted value in the header row has no closing `"`, or a character right after it (in a data row, it is a dead letter instead) | fix the file at the source: until then every run fails on it, and the files after it wait |
| run `Failed`: `csv-file: /in/x.csv: its header row has an empty column name` | a header like `id,name,` — a trailing delimiter names an empty column | fix the header at the source, or `has_header: false` with `parser.columns` |
| run `Failed`: `csv-file: /in/x.csv: its header row gives columns 1 and 3 the same name, …` | two columns of the export have one name | rename one at the source, or see [A column name given twice](#a-column-name-given-twice) |
| run `Failed`: `csv-file: in/x.csv: its header row has no column 'amount', which the mapping reads` (or `which an Entity reads`) | the file came without a column that is read | get the file corrected, or see [A column that goes missing](#a-column-that-goes-missing) |
| run `Failed`: `csv-file: the hub could not keep a local copy of /in/x.csv` (or `could not make`) | the hub's own disk, where it copies a remote file before reading it (full, say) | the operator frees room on the hub's temporary folder; the next run reads the file again |
| dead letters `Record has 2 values but 12 columns are declared`, one per line of a `key;value` block | an export that opens with a block before its table | `has_header: false`, `columns`, and `parser.short_rows: skip-leading` — see [Parser](#parser) |
| `required field missing (required when has_header is false and lines is off)` | a headerless parser without names | `parser.columns: [a, b, …]` in file order |
| `after_process: archive is not executed on local connector runs` | a relocation on a local transport | `after_process: none`, or an sftp/s3 transport |
| `… is not read by connector runs` | `file_filter`, `pre_process`, `post_process` or `max_file_size` in a connector manifest | drop the key |
| run `Failed`: `connector.t_… is already written by connector '…'` | another connector of the tenant already writes the table named after this one | apply it under another `metadata.name`, then `lm connector delete` the refused one — see [JDBC](jdbc.md#two-connectors-reading-a-table-of-the-same-name) |
| run `Failed`: `the row that starts at line N is longer than 16 million characters` | a quote opened there and never closed, or a value that long | correct the file, `lm endpoint reset-cursor <connector>/<endpoint>`, run again. The file was neither archived nor deleted |
| run completes with `IN 0` | nothing new — or the local path matches nothing on the **hub's** disk | `lm connector get NAME` shows the path (`config.transport.path`); check it exists under `<root>/<tenant id>` on the hub |
| a file dropped in a local folder is never read | its name sorts before the last file read ([drop-folder contract](#local-the-hubs-disk-not-yours)) | name incoming files monotonically, or switch to sftp/s3 |
| run `Failed`: `The cursor's file … is gone, but files sorting after it are waiting` | a file was archived before the run that read it completed | `lm endpoint reset-cursor <connector>/<endpoint>`; archive only after `Completed` |
| `DEAD-LETTERS` > 0, reason `MalformedSource` | value count differs from the declared columns — trailing delimiter, unclosed quote, or a quote escaped by a backslash (`parser.escape`) | `lm dlq get ID` shows the raw values, file and line; fix the export or `parser:` |
| rows missing, DLQ empty | `filter-where` / `skip-empty-rows` excluded them (counted in `SKIPPED`) | see [Transformers § Troubleshooting](transformers.md#troubleshooting) |
| a mapped column is blank for some rows | a `parse-*` or `lookup` hook nulled a value it could not read | `cell_errors` on `lm run get <id>` — see [the reference](transformers-reference.md#when-a-hook-cannot-deliver-cell_errors-and-on-error) |
| run `Failed`: `N of M rows would be removed: the file holds …` | the one local file lost more rows than `refresh.max_removed` allows | check the file; for a real purge raise `refresh.max_removed` (or `off`), re-apply, run again — see [full refresh](#one-file-is-the-table-full-refresh) |
| run `Failed`: `the file is empty: a full refresh never empties a table` | the one local file holds a header and no row | fix the export; to empty the table, `lm connector delete` |
| run `Failed`: `N row(s) of the file went to the dead letters this run` | a line of the one local file could not be read | `lm dlq list --run <id>`, fix the export, run again |
| run `Failed`: `… is gone, and the last run stopped before its end` | the last run stopped in the middle of the file, and the file has been moved or deleted since | put it back and run again; if it will not come back, `lm endpoint reset-cursor <connector>/<endpoint>` |
| run `Failed`: `the file changed while this run was reading it` | the producer rewrote the file mid-run | run again; have the producer write elsewhere and rename the file in |
| rows gone from a local table after a run | the file no longer holds them | `lm run get <id>` says `N row(s) removed`; to keep history, ingest a folder (`*.csv`) |
| a source column shares a reserved column name | one of the [reserved columns](#target-table) | rename it with `map-columns` |

## See also

- [Overview](index.md) — the lifecycle every connector shares: validate → apply → run.
- [Transformers](transformers.md) — every hook, with input → output.
- [Scopes](../rag/scopes.md)
- [Diagnosing a failed run](../recipes/diagnose-a-run.md)
