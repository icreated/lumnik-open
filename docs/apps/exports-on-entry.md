# Exports — when a document enters a state

> A loading is ready to ship: its parcels leave for the carrier at once, one file per loading, in order.

Start with [Exports](exports.md) for the manifest and the destinations, and play
[Workflows — entries](workflows-entries.md): this page uses its data, its loadings and its `ready-to-ship` entry.

## Send a loading's parcels when it is ready { #deliver-when-a-document-enters-a-state }

An Export can subscribe to a Workflow entry instead of a cron. Each time a document enters, the hub
delivers that document's file: once per entry, one at a time, in the order the documents entered.
The Workflow says what the states mean ([Entries](workflows-entries.md#entries-a-document-enters-a-set-of-states)).
The Export only subscribes.

The demo sends a loading's parcels to its carrier when the loading is ready to ship. It adds
parcels to the loadings of [Workflows — entries](workflows-entries.md). `parcels.csv` is already in the hub's folder: that
page copied the whole data folder. Land it, then apply the entity:

```
$ lm apply -f docs/apps/demo/sources/96-parcels.yaml
Applied connector "acme-desk-parcels" — 1 endpoint
$ lm connector run acme-desk-parcels
run scheduled: 7f4ed79a-4e33-49f9-bdb3-ac8b96f496f2
```

Once the run reads `Completed` in `lm run list`:

```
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

Day 2 of the loadings is the one the page [Workflows — entries](workflows-entries.md#what-enters-and-what-does-not)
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

### When the destination fails

Whose failure it is decides what the queue does:

| Whose failure | Examples | The delivery | The Export's queue |
|---|---|---|---|
| **the document's** | no row (`empty`), a value a formatter cannot write, a name too long, `collision` | `Failed`; retry it once the data is fixed | goes on with the next document |
| **the destination cannot be reached** | connection refused, timeout, a host that does not resolve, a server error | waits at its turn | **paused**: tried again after 1 minute, then twice as long after each failure, up to 1 hour |
| **the hub's**: it stopped during the delivery | a crash, a restart (`interrupted`) | waits at its turn | **paused**, the same way |
| **the destination refuses the configuration** | credentials, host key, private key, a missing directory, a permission, a certificate | waits at its turn | **suspended**: nothing is tried until you apply the Export again, or run `lm export resume` |

- Each attempt is a run, `Failed`, with its reason: the ledger shows every try.
- The documents behind the one that failed wait, in order. **The pause is per Export:** the other
  Exports go on.
- **When the hub stopped during the delivery**, the partner may already hold the file. The next attempt then compares
  the file it finds with its own. The same bytes: the run ends `Completed`, that document was delivered. Other bytes, or a
  server that lets nobody read the file back: `collision`. A file taken away in the meantime: it is tried again. It never
  overwrites a file.
- **A document that failed stays in sight** until it is delivered: while it waits for its next attempt, and when the next
  documents leave.
  `lm export list` and `lm status` count them: `1 document failed, not delivered since — lm export runs
  carrier-parcels`.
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
- `lm export list` also says when the last run of an export failed, and how many documents failed and were not
  delivered since. `lm status` lists every export
  that needs a hand, [under the vitals](lux.md#an-export-that-did-not-leave).

## Not in this version

- Of a Workflow's events, only `workflow.entered` triggers an Export.
- The file holds what the hub holds when the run starts, not a copy taken when the document entered.
- No resend of one document by hand.
