# One file, one command — `lm csv ingest`

> Load one export in one command, to look at it before writing a connector. Nothing is
> scheduled, nothing is transformed.

## Load it

```
$ lm csv ingest ./clients.csv --name quick-look --scope demo
Ingested ./clients.csv into ext.quick_look
  • rows read:       2
  • rows written:    2
  • rows in table:   2
  • promoted cols:   3
      - row_id (bigint)
      - email (text)
      - signup_date (text)

  • askable:         scope 'demo' — try: lm ask --scope demo "how many rows are in ext.quick_look?"
A dormant connector is registered — see `lm connector list`.
```

- The rows land in `ext.<name>`. `--name quick-look` gives `ext.quick_look`: the name is
  lower-cased, and any character other than a letter or a digit becomes `_`.
- Numbers and true/false become typed columns, when every row loaded holds one. Dates stay text, like `signup_date`
  above.
- A value with a useless zero in front is a code: `01000` makes its column text, and keeps its zeros.
- `id` and `data` are names the table keeps for itself. A column of the file with such a name does not become a column, and
  the load says so. Its values stay readable: `data->>'id'`. Rename it in the file to get a column.
- The name of the table holds 63 characters at most.
- The file is askable at once in the scope you pass (Pro, AI on). Without `--scope`, it goes to
  `system`.
- On lumnik Open, or with the AI off, the last lines read `A one-shot: no run recorded, nothing
  indexed for chat.` and `The rows are in ext.quick_look, and a dormant connector is registered`.

A **dormant** connector is registered under the table's name, here `quick_look`. It never runs on its own. Inspect it,
turn it into a manifest, or remove it with `lm connector delete quick_look`.

**Every row of the file is kept.** No column is taken as a key: a row is known by its whole content. Two rows that are
the same in every column count as one. To update rows with a later file, name their key: [`--key`](#update-the-rows-key).

A load that stops halfway keeps the rows it wrote. Load the same file again to complete it, or remove everything with
`lm connector delete quick_look`.

## Where the file can be

```bash
lm csv ingest ./clients.csv                                       # a file on your machine, uploaded
lm csv ingest sftp://user@host/export/clients.csv --key-secret ACME_SFTP_KEY \
    --host-key-fingerprint "SHA256:…"                             # or --password-secret NAME
lm csv ingest s3://acme-exports/billing/ --region eu-west-3 --suffix .csv
```

- **SFTP on another port:** `--port 2222`.
- **A folder on SFTP:** end the path with `/`, as in `sftp://user@host/export/`. Its `*.csv` files are read. For other names,
  add `--pattern '*.txt'`. `--pattern` is for such a path only.
- **A folder on S3:** `--suffix .csv` keeps the objects whose name ends with it. Without it, every object is read.
- An uploaded file is limited to 10 MB. A larger one: put it on SFTP or S3.
- A remote file is limited to 500 MB, and stays where it is.
- Without `--name`, the table is named after the file, without its extension. `clients.csv`
  lands in `ext.clients`, uploaded or remote.
- A folder holds several files: each lands in its own table, named after the file. `--name`
  takes one file only, and is refused on a folder. The summary lists each table with its rows
  and columns.

## Wrong accents: `--encoding`

The hub guesses the encoding of a file that is not in UTF-8. On an old DOS export it may guess wrong: `Huré` becomes `Hur‚`.
The load warns you when it is not sure:

```
$ lm csv ingest ./suppliers.csv --scope demo
Ingested ./suppliers.csv into ext.suppliers
  • rows read:       2
  • rows written:    2
  • rows in table:   2
  • promoted cols:   3
      - no (bigint)
      - name (text)
      - city (text)
  • warnings:
      - the encoding was guessed as windows-1252 (confidence 41%): a DOS file reads so with wrong accents. If they are wrong, delete the load and load it again with its real encoding, as in --encoding IBM850

A one-shot: no run recorded, nothing indexed for chat.
The rows are in ext.suppliers, and a dormant connector is registered — see `lm connector list`.
```

Look at the rows. If the accents are wrong, delete the load with `lm connector delete suppliers`, then load the file again
with its real encoding:

```
$ lm csv ingest ./suppliers.csv --scope demo --encoding IBM850
Ingested ./suppliers.csv into ext.suppliers
  • rows read:       2
  • rows written:    2
  • rows in table:   2
  • promoted cols:   3
      - no (bigint)
      - name (text)
      - city (text)

A one-shot: no run recorded, nothing indexed for chat.
The rows are in ext.suppliers, and a dormant connector is registered — see `lm connector list`.
```

`--encoding` takes any usual name: `IBM850` for a DOS export, `windows-1252`, `ISO-8859-15`, `UTF-8`.

## Load it again

The same name adds to the same table. A row the table already holds is not written again:

```
$ lm csv ingest ./clients.csv --name quick-look --scope demo
Loaded ./clients.csv into ext.quick_look again
  • rows read:       2
  • rows written:    0 (2 already there, or twice in the file)
  • rows in table:   2
  • promoted cols:   3
      - row_id (bigint)
      - email (text)
      - signup_date (text)

  • askable:         scope 'demo' — try: lm ask --scope demo "how many rows are in ext.quick_look?"
A dormant connector is registered — see `lm connector list`.
```

- **A row you edited in the file is added beside its old version.** The old one stays: nothing says which row it
  replaces, unless you [name a key](#update-the-rows-key).
- **A new column with values makes every row a new one,** for the same reason.
- **To replace the table by the new file,** delete the load, then load again:

    ```bash
    lm connector delete quick_look
    lm csv ingest ./clients.csv --name quick-look --scope demo
    ```

- **To follow a file that changes,** write a `csv-file` connector on it:
  [the file is the table](csv.md#one-file-is-the-table-full-refresh).

A different `--scope` moves the table to that scope.

### Update the rows: `--key`

Name the column that identifies a row, at the first load:

```bash
lm csv ingest ./clients.csv --name clients --scope demo --key email
```

Load the name again, with or without `--key`: a row whose key is already there replaces the old one, a new key adds a row. A
row missing from the new file stays.

- The key is the cell as the file writes it: `01000` and `1000` are two keys.
- A file where a key is empty, repeated, or longer than 1,000 bytes is refused. Nothing is written. The message names
  the column and the records: record 2 is the second one after the header. A record can span several lines, so its number is not
  a line number.
- A table another connector writes too is refused: the load would replace its rows. Choose another `--name`. If that
  connector starts to write during the load, the load stops with a `409`. What it wrote stays. Deleting the load
  then removes its rows, and keeps those the connector has changed since
  ([who a shared row belongs to](rest.md#who-a-shared-row-belongs-to)).
- In a folder, two files that land in the same table are refused: the second would replace the rows of the first.
- A table first loaded without a key does not take one later: load the file under another name, or delete the load first.

## What it does not do

| | A `csv-file` connector | `lm csv ingest` |
|---|---|---|
| Runs on a schedule | yes | no |
| Repairs the data ([transformers](transformers.md)) | yes | no |
| A malformed row | set aside, the run continues | **the whole load is refused**, nothing written |
| Moves or deletes the source file | sftp/s3: yes | no |
| Lands in | `connector.t_<name>` | `ext.<name>` |

To make it recurring, write a `csv-file` connector under **the registered name**, then wake it:
[Make it nightly](../quickstart/other-sources.md#make-it-nightly).

## Troubleshooting

| You see | Do this |
|---|---|
| `Error: API error 400: malformed CSV row at line 3 — Record has 3 values but only 2 columns are declared` | Fix line 3 of the file, load it again. |
| `Error: API error 400: … has no character for the byte 0x90 at line 2 …` | The guess is wrong. Give the file's encoding: [`--encoding`](#wrong-accents-encoding). |
| `Error: API error 400: the table ext.… cannot be made: its name has 71 characters …` | Give the load a shorter name with `--name`. |
| `Error: API error 413 (request too large): the hub accepts a request body up to 10 MB …` | Put the file on SFTP or S3, and load it from there. |
| `Error: no answer within 30m: the hub may still be loading the file …` | `lm data tables` shows the rows landed so far. Run the same command again later: it writes only the rows still missing. |
| `Error: API error 409: the name 'articles' belongs to a configured connector …` | Pass another `--name`. |
| `Error: API error 400: no file matches /export/clients.csv …` | Check the path, or `--pattern`. An empty file is not read. Nothing was loaded. |
| `Error: API error 400: SFTP host key refused for sftp.acme.io:22 — the server presented SHA256:… …` | Check that fingerprint with whoever runs the server, then pass it: `--host-key-fingerprint "SHA256:…"`. |
| `Error: API error 400: no secret named ACME_SFTP_KEY …` | Create it: `lm secret set ACME_SFTP_KEY -`. Then give it the scope of the load: `lm secret scope ACME_SFTP_KEY billing`. |
| `Error: API error 400: SFTP key auth: the secret ACME_SFTP_KEY holds no private key the hub can read …` | Store the private key itself, not the `.pub` file, and without a passphrase. |
| `Error: API error 400: the file has a column named 'ctid' …`, or `two columns of the file begin with the same 63 bytes …` | Rename the column in the file's header. |
| `Error: API error 502: SFTP connect failed: …`, `SFTP list failed for …`, `S3 failed: …` | The source did not answer, or refused. The end of the message says why: check the host, the credentials, the rights on the file, or the bucket's name. |
| `Error: API error 400: ext.clients is already written by a connector outside the scopes of …` | A connector of another scope writes that table. Pass another `--name`. In a folder, load that file alone, with its `--name`. |
| `Error: API error 400: the file cannot be loaded: its header row gives columns 1 and 3 the same name …` | Rename one of the two columns in the file. |
| `column 'cp' of the table is bigint since its first load, and the file holds other values in it …` | The first load read `cp` as a number. Load the file under another `--name`, or delete the load with `lm connector delete NAME` and load it again. If the message comes back, another tenant uses the table: take another `--name`. |
| `name 'clients' would ingest 3 files into one dataset …` | Drop `--name` (one table per file), point at one file, or write a connector with a glob. |
| `2 rows of the file replaced another with the same 'client' …`, or `the check for replaced rows is incomplete …` | This table was first loaded before v1.24.0, by its first column. Load the file under another `--name` to keep every row ([upgrade note](../operations/upgrade.md#a-one-shot-csv-load-keeps-every-row)). |
| `record 12 of the file has no value in 'client', the column this one-shot knows its rows by` | Fill the cell, or load the file under another `--name`: every row is then kept. |
| A second connector appears after `lm apply -f` | The manifest's `metadata.name` differs from the registered name. Delete the duplicate. |
