# Exports — the open decisions

> The list a manager reads in the inbox, sent as one file to a partner or a spreadsheet.

Start with [Exports](exports.md) for the manifest and the destinations. The example sends the decisions of two processes:
play the [quickstart of Processes](processes.md#quickstart), then
[its second condition](processes.md#watch-a-second-condition-on-the-same-orders). Without them, the apply is refused.

## Send the decisions of a scope { #the-open-decisions-of-a-scope }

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
moved, so no file leaves ([The same bytes are not sent again](#the-same-bytes-are-not-sent-again)).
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
- The CSV rules are those of [every Export](exports.md#the-csv-bytes). A file with one column and an empty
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

## Not in this version

- By hand or on a cron, never on an event.
- The order and the columns are fixed: no `spec.order`, no `spec.filter`, no formatter.
- No resend of bytes an address already holds.
- The whole file is held in memory, up to 64 MiB: [Sizing](#sizing).
