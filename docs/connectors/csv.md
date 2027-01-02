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
run scheduled: b2198671-8014-4c4c-8af0-9d08935bfc7a
```

"Scheduled" is not "done" — the result lands in the run ledger a second later:

```
$ lm run get b2198671
ID        CONNECTOR         ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
b2198671  csv-local-simple  default   Completed  2   2    0        0             2026-12-28 16:14  2026-12-28 16:14  2026-12-28 16:14
```

`STARTED` / `ENDED` are in your terminal's time zone (these screens: Paris); `schedule`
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
ID        CONNECTOR         ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
43ca6726  csv-local-simple  default   Completed  3   3    0        0             2026-12-28 16:14  2026-12-28 16:14  2026-12-28 16:14
1c4b0b4f  csv-local-simple  default   Completed  0   0    0        0             2026-12-28 16:14  2026-12-28 16:14
b2198671  csv-local-simple  default   Completed  2   2    0        0             2026-12-28 16:14  2026-12-28 16:14  2026-12-28 16:14
```

- **A file already read is not read again.** The second run says `IN 0`, and `lm run get` adds
  `• 1 file(s) unchanged since they were last read — not read again`.
- **A file that changed is read again in full** — replaced in place, or grown. The third run
  says `IN 3`. This holds even when the new copy kept the file's size and date.
- **Every file is read again after you change `mapping:`**, or the place in `transport:` (host, path, bucket…). `lm apply`
  tells you.
- **The table deduplicates**: after three runs it holds 3 rows, not 5. Two lines with the same values are one row.
- **A changed `mapping:` on a folder leaves the old rows in the table.** The next run adds the new version of each row beside
  the old one. `lm apply` warns you. To keep one of each:
    1. delete the entities that read the table;
    2. `lm connector delete NAME --force`: its rows go with it;
    3. put back in the folder the files a run moved or deleted;
    4. `lm apply -f` the manifest, then `lm connector run NAME`.

    For one local file, or an SFTP file with `refresh.snapshot: true`, there is nothing to do: the next run replaces
    the rows.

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
| a new run reads | one file: when it changed. A glob: new names sorting after the last one read | new and rewritten files, whatever their date | new and rewritten files, whatever their date |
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
$ lm run get 8bc9e556
ID        CONNECTOR        ENDPOINT  STATUS  IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
8bc9e556  csv-local-other  default   Failed  0   0    0        0             2026-12-28 16:14  2026-12-28 16:14
✖ run failed: a local path must lie inside its tenant's folder of the root: lumnik.csv.local-root/<tenant id>
```

**A drop folder, run by run.** A 1 200-row export `2026-09-01-orders.csv`, then two more files:

```
$ lm run list --connector orders-drop
ID        CONNECTOR    ENDPOINT  STATUS     IN    OUT   SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
cb56d3ce  orders-drop  default   Completed  0     0     0        0             2026-12-28 16:14  2026-12-28 16:14
330a30d2  orders-drop  default   Completed  10    10    0        0             2026-12-28 16:14  2026-12-28 16:14  2026-12-28 16:14
0cd11917  orders-drop  default   Completed  0     0     0        0             2026-12-28 16:14  2026-12-28 16:14
8b69a4db  orders-drop  default   Completed  1200  1200  0        0             2026-12-28 16:14  2026-12-28 16:14  2026-12-28 16:14
```

| run | the folder holds | `IN` | why |
|---|---|---|---|
| 1 | `2026-09-01` (1 200 rows) | 1 200 | first read |
| 2 | the same file | 0 | already read in full |
| 3 | plus `2026-09-02` (10 rows) | 10 | only the new file — it sorts **after** the last file read |
| 4 | plus `2026-08-31` (5 rows) | 0 | it sorts **before** the last file read — **never read** |

!!! warning "Drop-folder contract: names must grow lexically"
    A run resumes after the last file it read, in name order. Name incoming files
    monotonically (date-prefixed: `2026-07-25-orders.csv`), or use sftp/s3, which read a new
    file whatever its name and its date.

    - Have the producer write under a name the glob does not match (`.tmp`), then rename it.
    - Archive a file only after its run is `Completed`.
    - Write each file whole first. Lines added once the run has left the file are never read.
    - A file replaced while a run reads it fails that run, and the message names the file. The next run reads the new one
      from its first row.
    - With [`fill-down`](transformers.md#fill-down-a-value-written-once-for-the-rows-that-follow) in the mapping, run
      `lm endpoint reset-cursor` after any change to a file.

### Which row wins in a folder

The same product is often in several files. **The row of the most recent file wins.** The supplier sends its price list on
1 September. An entity shows it:

```
$ lm entity get SupplierPrice
SKU       PRICE   _CONFLICTS
FILT-A1   129.50  {}
PUMP-075  349.00  {}
```

On 2 September a second file arrives, with one line: `PUMP-075` at 359. After the run:

```
$ lm entity get SupplierPrice
SKU       PRICE   _CONFLICTS
FILT-A1   129.50  {}
PUMP-075  359.00  {}
```

`PUMP-075` has the new price. `FILT-A1` is not in the second file, and stays: a folder never removes a row.

- **The most recent file is the one modified last**, on `local`, `sftp` and `s3`. Same date: the path that sorts last.
- **Copy files with their date**: `cp -p`, `rsync -t` or `scp -p`. A plain `cp` gives an old export today's date, and its
  prices win.
- **An older file that arrives late** never replaces the row of a more recent one.
- **The whole row is taken**, never one column from each file. When one file holds the key twice, `_conflicts` shows both.
- **The same rows sent again are silent**: no event, no decision.
- **A row from a file wins** over a row that another kind of source writes in the same table.
- **To see which file a row comes from**, read the columns `_file` and `_file_at` of the table.

### SFTP — a remote folder, a secret, a fingerprint

```yaml
transport:
  kind: sftp
  host: sftp.example.com
  port: 22                    # optional, default 22
  user: lumnik
  path: /erp-export/*.csv     # glob OK
  password_env: SFTP_ERP_PASSWORD           # OR key_env (the PEM private key) — one is required
  host_key_fingerprint: "SHA256:L4JIC3Jz3Rii+I3Lt0O2DnLbjTvTlo2DMBX8hjUCvIE"  # required unless strict_host_key: false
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
$ lm run get 2b26b453
ID        CONNECTOR    ENDPOINT  STATUS  IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
2b26b453  sftp-badkey  default   Failed  0   0    0        0             2026-12-28 16:14  2026-12-28 16:14
✖ run failed: SFTP host key refused for sftp.example.com:22 — the server presented SHA256:L4JIC3Jz3Rii+I3Lt0O2DnLbjTvTlo2DMBX8hjUCvIE, and it does not match the declared SHA256:0000000000000000000000000000000000000000000. Confirm that fingerprint out of band (ssh-keyscan -p 22 sftp.example.com | ssh-keygen -lf -), then set host_key_fingerprint: "SHA256:L4JIC3Jz3Rii+I3Lt0O2DnLbjTvTlo2DMBX8hjUCvIE" in the transport block. Setting strict_host_key: false connects without checking at all — which accepts an impostor as readily as the real server.
```

- **Confirm the presented fingerprint out of band** (the `ssh-keyscan | ssh-keygen -lf -` line,
  from a machine you trust), then paste it.
- `strict_host_key: false` skips the check: an impostor would receive the password and feed
  rows. Use it only for a throwaway container whose key changes at every restart — as the demo
  manifest [`30-sftp-key.yaml`](#ingest-an-sftp-folder-nightly) does.

A wrong password:

```
$ lm run get 985a6d7a
ID        CONNECTOR  ENDPOINT  STATUS  IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
985a6d7a  csv-sftp   default   Failed  0   0    0        0             2026-12-28 16:14  2026-12-28 16:14
✖ run failed: SFTP connect failed: the server refused the credentials
```

A user who cannot read the folder:

```
$ lm run get 2b58096f
ID        CONNECTOR  ENDPOINT  STATUS  IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
2b58096f  csv-sftp   default   Failed  0   0    0        0             2026-12-28 16:14  2026-12-28 16:14
✖ run failed: SFTP list failed for /upload/locked: permission denied
```

**Which files a run reads:**

- **A file is read once.** Archived, then put back unchanged, it is not read again.
- **A file rewritten later** (newer modification time) is read again, even under the same name
  and at the same size.
- Files are read oldest first. A run that finds nothing new reads nothing.
- **A file that arrives late is read too**, even when it is older than the last one read. The most recent file still
  [wins](#which-row-wins-in-a-folder).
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
- **Archiving in the same bucket needs a `prefix`.** Without one, the connector reads the whole bucket, its archive
  included: [the manifest is refused](#the-archive-lies-where-the-connector-reads).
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
- **Accents wrong, and the run is `Partial`?** The hub was not sure of the encoding, and the run names the one it chose. See
  [Wrong accents](#wrong-accents).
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
    delimiter or the quote, and not allowed with `lines: true`. A path keeps its backslashes, except just before a quote:

    | In the file | Lands as |
    |---|---|
    | `C:\new\` | `C:\new\` |
    | `"C:\new\\"` | `C:\new\` |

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

### Wrong accents

A DOS export (FoxPro, Clipper, dBase) read as windows-1252 turns `Huré` into `Hur‚`. The run ends `Partial` when the guess
looks like that.

**Declare the encoding** in the manifest, under `spec.parser`. Name the right one, or the one the run chose if the accents are
right:

```yaml
spec:
  parser:
    encoding: IBM850
    has_header: true
```

What comes next depends on how the connector writes its table.

**It does a [full refresh](#one-file-is-the-table-full-refresh)** (one local file, or one sftp file declared
`refresh.snapshot: true`). The new read replaces the rows:

```bash
lm apply -f FILE.yaml
lm endpoint reset-cursor NAME/default
lm connector run NAME
```

**It only adds rows** (every other source, one remote file included). The wrong rows would stay beside the right ones, so the
table is rebuilt:

1. **Before you delete anything, check that you have every file**, the archived ones too. The table will hold only the files
   you give it again. With `after_process: delete`, the source no longer has them: without another copy, do not go further.
2. `lm connector delete NAME --dry-run` lists what goes: the rows, and the run history. An
   [entity that fuses the table](../entities.md#remove) must be deleted first.
3. `lm connector delete NAME`.
4. Put all the files back at the source, the archived ones too.
5. `lm apply -f FILE.yaml`, then `lm connector run NAME`.

Until then, a vital over this source is [not confirmed](../apps/lux-repairs.md#every-reason-and-what-to-do).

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
$ lm run get d4dacf95
ID        CONNECTOR      ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
d4dacf95  csv-malformed  default   Completed  6   4    2        2             2026-12-28 16:14  2026-12-28 16:14  2026-12-28 16:14
⚠ 2 rows quarantined — see: lm dlq list --run d4dacf95-b715-47ec-94cc-2f35e71ba200
$ lm dlq list --run d4dacf95-b715-47ec-94cc-2f35e71ba200
ID        CONNECTOR      RUN       REASON           ATTEMPTS  RESOLUTION  MESSAGE
40254f20  csv-malformed  d4dacf95  MalformedSource  1                     erp-export/c_bpartner_malformed.csv:6 — Record has 1 value b…
2fd01e28  csv-malformed  d4dacf95  MalformedSource  1                     erp-export/c_bpartner_malformed.csv:4 — Record has 3 values …
```

The entry keeps every raw value, with the file and line:

```
$ lm dlq get 2fd01e28
ID:        2fd01e28-b5bc-4563-84a3-4cf43f8420cc
Connector: csv-malformed (0ee00e08-d40c-4ef2-bc20-78a1ddfd7124)
Run:       d4dacf95-b715-47ec-94cc-2f35e71ba200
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
$ lm run get 203f804e
ID        CONNECTOR  ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
203f804e  articles   default   Completed  9   9    0        0             2026-12-28 16:14  2026-12-28 16:14  2026-12-28 16:14
• 1 row(s) removed — the source no longer holds them
```

The removed count sits outside `IN = OUT + SKIPPED`: the run never read those rows.

**The table changes in one go,** when the file has been read to its end. If the run is refused, or stops half-way, nothing
changes: no row, no event. The next run reads the file again from its first row. If a refused or half-read file is gone by
then, that run fails and says so, until the file is back.

**Four guards: the run fails and nothing is published.** The next run reads the whole file again,
and judges it against the table the last accepted run left.

- **The table would shrink by more than `refresh.max_removed`** (30% unless declared). A truncated
  export looks exactly like a purge. Here the file is cut to 4 lines; the purge is real, so the
  threshold is raised:

```
$ lm run get 229c6128
ID        CONNECTOR  ENDPOINT  STATUS  IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
229c6128  articles   default   Failed  4   4    0        0             2026-12-28 16:14  2026-12-28 16:14
✖ run failed: 5 of 9 rows would be removed: the file holds 4 where the table held 9, more than refresh.max_removed (30%) allows — nothing was removed. If the file really lost them, raise refresh.max_removed (or set it to off) and run again.
$ tail -3 articles.yaml
  after_process: none
  refresh:
    max_removed: 60%
$ lm apply -f articles.yaml
Applied connector "articles" — 1 endpoint
$ lm connector run articles
run scheduled: 4d8a3e67-c293-45a5-9caf-9a949f9c605f
$ lm run get 4d8a3e67
ID        CONNECTOR  ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
4d8a3e67  articles   default   Completed  4   4    0        0             2026-12-28 16:14  2026-12-28 16:14  2026-12-28 16:14
• 5 row(s) removed — the source no longer holds them
```

- **A row of the file went to the dead letters** while rows would be removed: its last good
  version stays. A row a `validate-row` hook drops counts the same way.

```
$ lm run get 6889ebb3
ID        CONNECTOR  ENDPOINT  STATUS  IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
6889ebb3  articles   default   Failed  4   3    1        1             2026-12-28 16:15  2026-12-28 16:15
⚠ 1 rows quarantined — see: lm dlq list --run 6889ebb3-8fc4-4da0-ae1e-9db7343f0c7c
✖ run failed: 1 row(s) of the file went to the dead letters this run (lm dlq list --run 6889ebb3-8fc4-4da0-ae1e-9db7343f0c7c): a full refresh removes nothing while a row of the file is in the dead letters, whatever its reason (unreadable, dropped by validate-row…) — nothing was removed. Fix the cause each dead letter reports (lm dlq get <id>) and run again.
```

- **An empty file** (a header and no rows) never empties the table:

```
$ lm run get d21ce59a
ID        CONNECTOR  ENDPOINT  STATUS  IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
d21ce59a  articles   default   Failed  0   0    0        0             2026-12-28 16:15  2026-12-28 16:15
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
$ lm run get a265802c
ID        CONNECTOR  ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
a265802c  articles   default   Completed  10  10   0        0             2026-12-28 16:15  2026-12-28 16:15  2026-12-28 16:15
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
- **Put an older export back, and the table goes back to it**, with its date. One local file does the same. The run says
  it under `COVERAGE`, and so does [`lm status`](../apps/lux.md#an-older-export-was-put-back):

    ```
    $ lm run get e37d6936
    ID        CONNECTOR   ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
    e37d6936  open-items  default   Completed  9   9    0        0             2027-01-01 11:27  2027-01-01 11:27  2026-12-28 06:30 (back from 2026-12-29 06:30)
    • 1 row(s) removed — the source no longer holds them
    ```

    A mistake? Put the newer export again and run the connector: its rows and its date come back.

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

## When a file does not come

<a id="a-file-that-did-not-come-an-expected-delivery"></a><a id="the-decisions-sentence"></a>An export that stops is silent: the run is `Completed`, and the table keeps yesterday's rows. Say when the file is expected
(`expects:`), and a missed one opens a decision in the inbox: [An expected delivery](expected-delivery.md).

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
- <a id="the-archive-lies-where-the-connector-reads"></a>**Archive away from what the connector reads.** An archive it
  would read again is refused:

    ```
    $ lm validate -f s3-orders.yaml
    ✗ s3-orders.yaml — 1 error(s), 0 warning(s)

      ERROR    spec.transport.archive_prefix
              the archive lies where the connector reads: each archived file would be read and archived again, under a longer name each time
              → Read one folder and archive beside it: prefix: exports/ with archive_prefix: archive/
              → Or archive into another bucket: archive_bucket: <name>

    Fix errors above before running 'lm apply -f s3-orders.yaml'.
    Error: validation failed: 1 error(s)
    ```

    On SFTP, a folder below the one you read is fine: `/export/archive/` is not read by `/export/*.csv`.

- **Only the version that was read is archived.** Have the producer write under a name the glob
  does not match, then rename it in.
- **A file that cannot be archived is said on the run** — an archive folder the user cannot write,
  say. The file was read; it stays in the source folder, and `lm run get` says so:

```text
• 1 file(s) read but not archived — still in the source folder (after_process failed; see the hub log)
```

  Give the user the right to write in the archive folder. The next run moves the files.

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
  `_mapping_version`, `tenant_id`, `_file`, `_file_at`, `_file_run`, `_file_before`, and `_seen_run` on
  a one-file table. A source column with one of these names is refused: rename it with
  [`map-columns`](transformers.md#map-columns-legacy-column-names-cust_nm).
- **Two identical lines are one row.** `OUT` counts the lines; the table holds distinct rows.
- **`target.indexes`** declares Postgres indexes — `{ columns: [...], unique: <bool> }`
  (`unique` defaults to false); a malformed entry fails validation. Each index starts with
  `tenant_id`, so `unique` means unique within your tenant: the table is shared with the other
  tenants that ingest under the same name.
  In a drop folder, a corrected row is a second row: `unique` refuses it, and the run fails with
  `two rows hold the same email, which target.indexes declares unique`. Declare it only on a file that is
  [the whole table](#one-file-is-the-table-full-refresh).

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

2. Take the manifest below. Set `host`, `port`, `user` and `path` to your server's. Replace `strict_host_key: false` by your
   server's `host_key_fingerprint`. Then apply it:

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
| `lm validate`: `it names the hub table connector.t_…, which has 70 bytes, and PostgreSQL keeps 63 of a name` | the table is named after the connector, and the name is too long | give the connector a name of 61 characters at most |
| `SFTP host key refused for host:22 — the server presented SHA256:…` | `host_key_fingerprint` absent or wrong, with `strict_host_key: true` (the default) | confirm the presented fingerprint out of band (`ssh-keyscan -p 22 HOST \| ssh-keygen -lf -`), paste it into `host_key_fingerprint` |
| `SFTP connect failed: the server refused the credentials` | wrong password or key | `lm secret list`, then `lm secret set <NAME>` (a private key is many lines — pipe it with `<NAME> -`) |
| `SFTP list failed for /erp-export: permission denied` (or `no such file or folder`; `SFTP open failed for …` for one file) | the user cannot read the folder of `path`, or a file in it, or it is not there | check the folder, the file and their rights on the server |
| `at least one of key_env, password_env is required when kind is sftp` | neither credential declared | `lm secret set <NAME>`, then `password_env: <NAME>` or `key_env: <NAME>` |
| run `Failed`: `no secret named …` | no `lm secret` holds one of those names — the hub's own AWS variables are not read | `lm secret set <NAME>` for each name the message gives |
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
| `the archive lies where the connector reads` | the archived files land under the S3 `prefix`, or in the SFTP folder, the connector reads | another `archive_prefix`, `archive_bucket` or `archive_path` — see [above](#the-archive-lies-where-the-connector-reads) |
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
| run `Failed`: `… is gone, and the last run did not publish it` | the last run refused the file, or stopped in the middle of it, and the file has been moved or deleted since | put it back and run again; if it will not come back, `lm endpoint reset-cursor <connector>/<endpoint>` |
| run `Failed`: `the file changed while this run was reading it` | the producer rewrote the file mid-run | run again; have the producer write elsewhere and rename the file in |
| rows gone from a local table after a run | the file no longer holds them | `lm run get <id>` says `N row(s) removed`; to keep history, ingest a folder (`*.csv`) |
| a source column shares a reserved column name | one of the [reserved columns](#target-table) | rename it with `map-columns` |

## See also

- [Overview](index.md) — the lifecycle every connector shares: validate → apply → run.
- [Transformers](transformers.md) — every hook, with input → output.
- [Scopes](../rag/scopes.md)
- [Diagnosing a failed run](../recipes/diagnose-a-run.md)
