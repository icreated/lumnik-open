# Upgrading the hub

> Migrations run forward-only at boot. The pre-upgrade backup is the only rollback.

## The short version

Before you start, read the [release notes](#release-notes-that-need-a-gesture), the newest first: some gestures come
before the upgrade.

1. **Take a backup** — [backup-restore.md](backup-restore.md). The backup is the rollback.
2. Note the current schema versions:

    ```
    $ lm migration status
    SCHEMA     VERSION  PENDING  LAST APPLIED
    core       83       0        2026-10-25 07:04
    identity   18       0        2026-10-24 21:55
    rag        6        0        2026-10-24 21:55
    search_pg  3        0        2026-10-25 00:13
    ```

    `search_pg` appears only on a hub built with Search.

3. Point at the new image and restart:
    - **selfhost:** set `LUMNIK_VERSION` in `.env` (or leave it unset to track `main`), then
      `deploy/selfhost/up.sh`. It keeps the overlays the stack was started with (TLS proxy, Search).
      A stack with Search is rebuilt from source, not pulled: `git pull` first, as in
      [Running from source](#running-from-source).

    - **Helm (cloud edition):** bump `hub.image.tag`, then `helm upgrade`.
4. The hub migrates its database at boot, then reports healthy:

    | Path | Boot budget | On timeout |
    |---|---|---|
    | selfhost compose | ~210 s (90 s grace + 12 × 10 s) | the container shows `unhealthy`; it is not restarted |
    | Helm (cloud edition) | ~150 s (startup probe, `hub.startupProbe.failureThreshold` × 5 s) | Kubernetes restarts the pod |

    Follow the boot with `./deploy/selfhost/logs.sh hub`.
5. Run `lm migration status` again: a higher `VERSION` and `PENDING 0` on every schema means the
   migrations are done.
6. If an entity declares [`resolution:`](../entities-resolution.md), apply it again with the same
   manifest, then run `lm entity resolve NAME`.

## Turning on the run queue

`LUMNIK_RUN_QUEUE_ENABLED=true` (Helm: `runQueue.enabled`) makes manual connector runs and
on-demand export runs wait in status `Queued` ([connectors](../connectors/index.md),
[exports](../apps/exports.md#runs-can-queue)).

| Setting | Default | Effect |
|---|---|---|
| `LUMNIK_RUN_QUEUE_ENABLED` | `false` | queue manual and on-demand runs |
| `LUMNIK_RUN_QUEUE_MAX_AGE` | `1h` | a run still queued after this ends: `Cancelled` (connector), `Failed` (export) |
| `LUMNIK_RUN_QUEUE_POLL_INTERVAL` | `5s` | how often a waiting run is picked up |
| `LUMNIK_CONNECTOR_MAX_CONCURRENT_SCHEDULED_RUNS` | `4` | how many endpoint runs one hub drives at once. With several tenants, the last one is never given to a tenant that holds all the others. Each takes up to two connections of the `admin` pool: raise `quarkus.datasource."admin".jdbc.max-size` with it |

Set them in `.env`, then run `./deploy/selfhost/up.sh` (Helm: `runQueue.*`, and `hub.extraEnv`
for the last one). The pool size is not a `.env` setting: it
goes in an override file, as in [Turning up the volume](../recipes/logs.md#turning-up-the-volume).

The run queue is global to the deployment: upgrade **every** hub replica to the same release first,
then turn it on. Turning it off again:

- runs already queued still start, or end once they pass `LUMNIK_RUN_QUEUE_MAX_AGE`;
- new manual and on-demand runs start at once, except where a run is still queued: there a new
  connector run is born `Cancelled` and a new export run answers `409`, until the queued one drains;
- nothing is left stuck.

## Release notes that need a gesture

Some releases change what existing data means. Read every section from the release you leave, up to the one you install,
the newest first. Each says who is concerned, what you see and what to do.

### Coming to v1.29.0 { #coming-to-v1-29-0 }

**Install `lm` 1.25.0 with the hub.** Two things to do **before** the upgrade: let the Kafka runs end, and prepare the tools that read
the database as `lumnik_admin`.

#### Kafka: equal messages are no longer merged { #kafka-equal-messages-are-no-longer-merged }

**Who is concerned:** a hub with a Kafka connector (Pro).

**What you see:** three messages that hold the same are now three rows. They were one. Counts and sums over the table may go up.

**The gesture:**

1. **Before the upgrade,** let the Kafka runs end: `lm run list` shows none `Running`. A run stopped in the middle of a write may leave
   its last messages twice, 500 at most.
2. **After it,** to get back the messages merged before, read the topic again:

    ```bash
    lm endpoint reset-cursor <connector>/default
    lm connector run <connector>
    ```

**The first run may end `Partial`, once.** It names messages it may never have read. Was the topic deleted and created again? Read it with
a second connector, and keep the first one for its history. If not, there is nothing to do. See
[Created again just before an upgrade](../connectors/kafka/when-the-topic-misbehaves.md#created-again-just-before-an-upgrade-to-v1290-or-later).

Only the messages Kafka still holds come back. **Do not reset** a topic that was deleted and created again before the upgrade, nor a
connector whose `promote` you changed since: read the topic with a second connector. See [Get back equal messages that were merged](../connectors/kafka.md#get-back-equal-messages-that-were-merged).

#### The views want a tenant { #the-views-want-a-tenant }

**Who is concerned:** a tool, a script or a dump that reads `connector.v_*` or `connector.metric_*` as `lumnik_admin`.

**What you see:** the views give no row until the connection names a tenant. They gave the rows of every tenant, mixed. The screens, `lm`
and the chat do not change.

**The gesture:**

1. **Before the upgrade,** add one line at the start of each session:

    ```sql
    SET app.current_tenant = '1';   -- your tenant id
    ```

2. **After it,** wait until the hub has brought its views up to date, usually a few minutes:

    ```bash
    curl -s http://localhost:8080/api/platform/health -H "Authorization: Bearer $(lm token)" | jq -c .views     # {"status":"ok"}
    ```

If it stays `pending`, see [Views left after an upgrade](../recipes/analyze-the-database.md#views-left-after-an-upgrade).

**A dump you restore elsewhere** needs the tenant too, once: `ALTER DATABASE <your-database> SET app.current_tenant = '1';`. See
[Reversibility & exit](../reversibility.md#what-leaving-looks-like-concretely).

#### An archive in the folder you read { #an-archive-in-the-folder-you-read }

**Who is concerned:** a file connector that archives under the S3 `prefix`, or in the SFTP folder, it reads.

**What you see:** it read its own archives again, under a longer name each time. It now leaves the files where they are, and each run
says `file(s) read but not archived`. Its next `lm apply` is refused.

**The gesture:** give it another `archive_prefix`, `archive_bucket` or `archive_path`, and apply it again. Then remove the archives that
piled up. See [Archive away from what the connector reads](../connectors/csv.md#the-archive-lies-where-the-connector-reads).

#### A mail rule takes one address { #a-mail-rule-takes-one-address }

**Who is concerned:** a mail rule with two addresses.

**What you see:** it never sent a mail, and it still does not. A new one is refused.

**The gesture:** find it with `lm notify list`. Remove it, and add [one rule per address](../email.md).

#### A name over 63 bytes { #a-name-over-63-bytes }

**Who is concerned:** an entity with a column name over 63 bytes, or a CSV, JDBC or Kafka connector with a table name that long. An
accented letter counts for two.

**What you see:** the next `lm apply` is refused and names the field. The runs of such a connector already failed, with
`an internal step failed`. They now name the table.

**The gesture:** shorten the name, then apply again.

#### A refused file that is gone { #a-refused-file-that-is-gone }

**Who is concerned:** a connector whose file is the whole table (`full_refresh`).

**What you see:** the hub refused the file, and somebody took it away. The next run ended `Completed`, as if the old rows were good. It
now fails, until the file is back.

**The gesture:** put a good file in the folder. See [One file is the table](../connectors/csv.md#one-file-is-the-table-full-refresh).

### Coming to v1.28.0 { #coming-to-v1-28-0 }

**Install `lm` 1.24.0 with the hub.** One thing to check **before** the upgrade: the `.env` you start the hub with.

#### Upgrade with the keys you have { #upgrade-with-the-keys-you-have }

**Who is concerned:** a hub with an entity that declares `resolution:`.

**What you see:** the hub remembers the `LUMNIK_ENTITY_RESOLUTION_HMAC_SECRET` of its first start. Under another one, it resolves nothing
and says so.

**The gesture, before you upgrade:** keep your `.env` as it is. After the upgrade, ask the hub for its keys as an `lm_integrator`:

```bash
curl -s http://localhost:8080/api/platform/health -H "Authorization: Bearer $(lm token)" | jq -c .keys     # {"status":"ok"…}
```

If a key is `wrong`, see [Started with other keys](backup-restore.md#started-with-other-keys).

#### Ask refuses some totals { #ask-refuses-some-totals }

**Who is concerned:** a hub with Ask.

**What you see:** some totals and averages that came back are now refused, *"the total may count some rows several times"*. Some of them
were wrong: a customer with two orders counted twice. Others were right, but nothing showed it. Two tables of a connector (`t_…`) joined
together are the usual case.

**The gesture:** ask your usual questions once. For a refused one, declare the key in the `match` of an
[entity](../entities.md), or declare the total as a [metric](../apps/metrics.md). See
[Asking for a total](../transparency/ask-rules.md#asking-for-a-total-over-rows-that-have-others).

#### `lm ask` needs `lm_user` { #lm-ask-needs-lm-user }

**Who is concerned:** an account that runs `lm ask` or `lm chat` with `lm_integrator` alone.

**What you see:** the command is refused. An account with `lm_user` alone can now ask.

**The gesture:** grant `lm_user` to that account in Keycloak, then sign in again with `lm login`.

#### A table taken out of a manifest stops { #a-table-taken-out-of-a-manifest-stops }

**Who is concerned:** a connector that has a table or an endpoint its manifest does not name.

**What you see:** it was still read. The next `lm apply` stops it, keeps its rows and names it. A renamed table counts as one that left.

**The gesture:** read the warnings of your next `lm apply`. To keep a table, write it in the manifest. See
[Take a table out of the manifest](../connectors/index.md#take-a-table-out-of-the-manifest).

#### A date that now comes with a time { #a-date-that-now-comes-with-a-time }

**Who is concerned:** a JDBC or CSV column that is a date in the hub, and a date with a time at the source.

**What you see:** the run stops and names the column. Until now the hours were lost without a word.

**The gesture:** the message says how to change the table. See
[A date that gains a time](../connectors/jdbc.md#a-date-that-gains-a-time).

#### A source that does not name its encoding { #a-source-that-does-not-name-its-encoding }

**Who is concerned:** a REST, XML or SOAP source that answers in another encoding than UTF-8 and does not say so, or prints a text after
its JSON. A Kafka topic with such messages (Pro).

**What you see:** the run fails. Until now, broken letters landed, and what came after the JSON was dropped without a word. On Kafka,
the message goes to the dead letters and the topic goes on.

**The gesture:** ask the owner of the source.

- **Another encoding:** add the `charset` to its `Content-Type`. See [Accents](../connectors/rest.md#accents-the-encoding-of-an-answer).
- **A text after the JSON:** answer the JSON alone.
- **Kafka:** write the messages in UTF-8, then send them again.

#### An entity that reads another's minutes { #an-entity-that-reads-anothers-minutes }

**Who is concerned:** an entity that reads a [span](../entities-readings.md#time-in-a-condition-spans) of another entity, such as minutes
out of range.

**What you see:** it keeps working, and its metrics are computed again once in the first minutes. Its next `lm apply` is refused.

**The gesture:** declare the span on the entity that needs it.

#### `down.sh` stops everything { #down-sh-stops-everything }

**Who is concerned:** a self-host stack with the TLS proxy, Search or services of your own override files.

**What you see:** `deploy/selfhost/down.sh` stops them too. With `--volumes`, it also deletes the search index, and resets the project
named in `.env`.

**The gesture:** start them again the way you did the first time.

#### Helm: another option to upgrade { #helm-another-option-to-upgrade }

**Who is concerned:** a Helm install upgraded with `--reuse-values`.

**What you see:** that option leaves out the chart's new defaults.

**The gesture:** use `--reset-then-reuse-values` instead. It needs Helm 3.14 or later.

#### A hub started in a time zone { #a-hub-started-in-a-time-zone }

**Who is concerned:** a hub you start in another zone than UTC, with `timestamp` columns that have no zone.

**What you see:** `lm entity get`, `lm view`, the metrics, the chat, the processes and the workflows show these times as the database holds
them. They were shifted by the hub's zone.

**The gesture:** read again the conditions of your processes on these columns. The filters of a view were already right.

#### A PostgreSQL source that does not answer { #a-postgresql-source-that-does-not-answer }

**Who is concerned:** an alert on the time a source takes to be reported down.

**What you see:** a PostgreSQL source that goes down is reported after up to 12 seconds, where it was 5. Oracle keeps 5.

**The gesture:** give the alert that time.

#### A JDBC provider of your own { #a-jdbc-provider-of-your-own }

**Who is concerned:** a hub built with a JDBC provider you wrote.

**What you see:** it does not compile: `notPageable` is new.

**The gesture:** implement it. See [Writing a provider](../connectors/jdbc/writing-a-provider.md).

### Coming to v1.27.0 { #coming-to-v1-27-0 }

**Install `lm` 1.23.0 with the hub.** One check comes **before** the upgrade: the names of your models.

#### The model names take effect { #the-model-names-take-effect }

**Who is concerned:** a hub with the AI, whose settings name a model: `RAG_CHAT_MODEL`, `ASK_SQL_MODEL`, `RAG_EMBEDDING_MODEL` or
`JUDGE_MODEL`.

**What you see:** the hub asks for the model you name. Until now a published image ignored the name and used the default one.

**The gesture, before you upgrade:** read these names in your settings, and pull each model on your Ollama. If `RAG_EMBEDDING_MODEL`
is not `nomic-embed-text`, follow [Embeddings: model and dimension](../rag/models.md#embeddings-model-and-dimension-travel-together) after the
upgrade.

#### A tenant deactivated in the past is really paused { #a-deactivated-tenant-is-really-paused }

**Who is concerned:** a hub with several tenants, one of them deactivated.

**What you see:** its users are refused, and its connectors, exports and mails stop. They went on until now.

**The gesture:** list the tenants after the upgrade. Bring back those still in use, as `lm_superadmin`:

```bash
curl -s "http://localhost:8080/api/tenants?all=true" -H "Authorization: Bearer $TOKEN"     # "active":false
curl -s -X POST http://localhost:8080/api/tenants/12/reactivate -H "Authorization: Bearer $TOKEN"
```

See [Pause a tenant, and bring it back](../security/identity-admin.md#pause-a-tenant-and-bring-it-back).

#### A folder: the most recent file wins { #a-folder-the-most-recent-file-wins }

**Who is concerned:** a `csv-file` connector on a folder, local, SFTP or S3, when one key is in several files.

**What you see:** the entity shows the row of the file modified last. Some values may change at the next run. Rows read before the
upgrade carry no file: any file read after it wins over them.

**The gesture:** copy files with their own date, `cp -p`, `rsync -t` or `scp -p`. A plain `cp` makes an old file the most recent one.
See [Which row wins in a folder](../connectors/csv.md#which-row-wins-in-a-folder).

#### Files a remote folder never read { #files-a-remote-folder-never-read }

**Who is concerned:** an SFTP or S3 folder that receives files with an old date.

**What you see:** from now on, a new file is read whatever its date. A file missed before the upgrade is still not read.

**The gesture:** `lm endpoint reset-cursor <connector>/<endpoint>`, then `lm connector run`. The whole folder is read again.

#### Rows deleted from their source { #rows-deleted-from-their-source }

**Who is concerned:** an entity with `resolution:`.

**What you see:** a contact deleted in the CRM no longer holds a place on its customer. The rows deleted before the upgrade still do.

**The gesture:** `lm entity resolve NAME` once, for each of these entities.

#### Clean each search index once { #clean-each-search-index-once }

**Who is concerned:** a hub built with Search.

**What you see:** a record that changes key or leaves its source leaves the index. What an index kept from before stays in it.

**The gesture:** `lm search rebuild INDEX --wait`, once for each index. With OpenSearch, do it right after the upgrade: until then, a
filter on a code padded by a `CHAR` column finds nothing. With PostgreSQL Search, the first start is longer: it writes the
documents again.

#### A metric that filters { #a-metric-that-filters }

**Who is concerned:** a metric with a `where` on a padded code, a date or a decimal.

**What you see:** views, processes and exports find these rows at once. The metric keeps its old comparison.

**The gesture:** apply it again: `lm metric apply -f FILE`.

#### A Kafka topic that was blocked { #a-kafka-topic-that-was-blocked }

**Who is concerned:** a Kafka connector (Pro) whose runs failed on one message.

**What you see:** the next run sets the message aside and reads the others.

**The gesture:** read `lm dlq list`. [What each message says](../connectors/kafka/when-the-topic-misbehaves.md#a-value-that-does-not-enter-its-column)
gives what to correct.

#### A connector that is now refused { #a-connector-that-is-now-refused }

**Who is concerned:**

- a new REST connector or CSV load on a table that a connector of another scope writes;
- a new source column named `_file`, `_file_at`, `_file_run` or `_file_before`.

**What you see:** `lm apply`, `lm csv ingest` or the run refuses it, and says why. Connectors that already share a table go on.

**The gesture:** give the connector a table of its own, or the scopes of the other one. Rename the column.

#### Scripts around `lm csv ingest` { #scripts-around-lm-csv-ingest }

**Who is concerned:** a script that calls `lm csv ingest`, or an alert that reads the messages of a run.

**What you see:** the command ends in error when no file matches; it ended well. A missing S3 secret now says `no secret named …`, no
longer `S3 credentials unavailable`.

**The gesture:** correct the script or the alert.

### Coming to v1.26.0 { #coming-to-v1-26-0 }

**Install `lm` 1.22.0 with the hub.** Two gestures come **before** the upgrade: the dates of your exports, and the ingress of a
Helm install.

#### An export that wrote wrong dates now fails { #an-export-that-wrote-wrong-dates-now-fails }

**Who is concerned:** an export whose `format-date` has `YYYY`, `DD` for the day, `hh` without `a`, `mm` for the month or `MM` for
the minutes.

**What you see:** the export's next run is `Failed`, `definition`, and the message gives the letter to write.

**The gesture, before you upgrade:** look for these letters in your export manifests, correct them and apply them again. The files
already sent with them hold wrong dates: tell whoever received them. The table of letters is in
[Exports](../apps/exports.md).

#### Helm: name your ingress { #helm-name-your-ingress }

**Who is concerned:** a Helm install with `keycloak.hostname`, or whose values file puts `gateway.enabled`,
`search.cluster.enabled` or `auth.verifyWithIdp` between quotes.

**What you see:** `helm upgrade` is refused, and nothing changes.

**The gesture, before you upgrade:** say who may reach Keycloak beside the hub, and take the quotes off.

```yaml
keycloak:
  hostname: https://lumnik.example.com
  proxyFrom:                                  # your ingress: here, the namespace it runs in
    - namespaceSelector:
        matchLabels:
          kubernetes.io/metadata.name: ingress-nginx
```

Keycloak restarts once.

#### Behind the TLS proxy, the app signs in { #behind-the-tls-proxy-the-app-signs-in }

**Who is concerned:** a self-host stack with the TLS proxy.

**The gesture:** run `./deploy/selfhost/up.sh` once. It adds your address to the ones the app may sign in from. Run it again when the
address changes: it takes the old one back.

#### Numbers that were rounded { #numbers-that-were-rounded }

**Who is concerned:** a JDBC table with a `real` or `double precision` column, or a Kafka topic with numbers of more than 15 digits.

**What you see:** rows that land from now on have every digit. The rows already there stay rounded.

**The gesture:**

- A JDBC table: `lm endpoint reset-cursor <connector>/<endpoint>`, then `lm connector run`. The rounded rows are corrected in place.
- A JDBC table whose **key** is such a column, and a Kafka topic: `lm connector delete NAME`, apply it again, run it.

#### Customers cut in two { #customers-cut-in-two }

**Who is concerned:** an entity with `resolution:` whose sources ran at the same time.

**What you see:** from now on, one customer stays one. A pair already cut stays cut.

**The gesture:**

1. `lm entity resolve NAME`: the two halves become ambiguous.
2. `lm entity ambiguous NAME` lists them.
3. `lm entity assert-same` on each pair, then `lm entity resolve NAME` again.

#### Apply once, not right after a run { #apply-once-not-right-after-a-run }

**Who is concerned:** a process on an entity that joins a metric, when your CI applies the manifests after each run.

**What you see:** an unchanged manifest applied again no longer loses a decision. The **first** apply after the upgrade still does: a
definition stored by an older hub does not say what it computes.

**The gesture:** after the upgrade, apply your entities and metrics once **before** the next run.

#### A REST source read with `offset` { #a-rest-source-read-with-offset }

**Who is concerned:** a REST endpoint with `pagination.kind: offset`, or a source that answers its errors with a `200`.

**What you see:** the read goes on to the last row. It sends one more request, unless `total_path` is declared. Two sources now fail
where they ended `Completed`:

- one that answers its whole list whatever the offset: `the source answered the same page twice in a row`;
- one whose last page drops its list and adds a field no page had.

**The gesture:** for the first, declare `total_path`, or `pagination: { kind: none }`. For the second, `has_more_path` or
`total_path`. See [Pagination](../connectors/rest/pagination.md).

#### A CSV with `parser.escape` { #a-csv-with-parser-escape }

**Who is concerned:** a CSV connector that declares `parser.escape`.

**What you see:** `C:\new\table` lands as written; it came with a line break and a tab. The escape character now escapes the quote and
itself only. A line that holds `\,` outside quotes has one value too many, and goes to the dead letters.

**The gesture:** quote the values that hold a separator. To repair the rows already there, run `lm endpoint reset-cursor <connector>/<endpoint>`, then the
connector. For a drop folder, delete the connector and apply it again: a new read would add the right rows beside the wrong ones.

#### A connector pointed at another source { #a-connector-pointed-at-another-source }

**Who is concerned:** a connector you apply with another database, table, path, topic, request or hub table.

**What you see:** its next run reads the new source from the start, and `lm apply` says so. It kept the position of the old source and
read nothing.

- A new host name for the same database reads everything once again. Nothing is doubled.
- An address changed while a run reads ends that run, `Failed`, and it names what changed. A table, a schema or a path does not: the
  run ends on the old one.
- A new password or key keeps the position.

**The gesture:** none.

#### An older export put back { #an-older-export-put-back }

**Who is concerned:** a connector that reads one file, local or declared `refresh.snapshot`.

**What you see:** the figures are dated by the file the table holds, not by the newest one ever read. If an older export is in place,
their date moves back at the next check, and `lm status` says `an older export is back`.

**The gesture:** if it is a mistake, put the newer export again and run the connector.

#### Alerts and documents that come back { #alerts-and-documents-that-come-back }

**Who is concerned:** a workflow with due dates, and an export on a workflow entry.

**What you see:**

- Due alerts that had been lost are raised at the first sweep, some for old dates.
- `lm export list` and `lm status` count the documents that failed and were never delivered. The upgrade sends none of them.

**The gesture:** `lm export retry` for each document you still want to send.

#### A run that now says `Failed` { #a-run-that-now-says-failed }

**Who is concerned:** a drop folder whose files are replaced or completed while a run reads them.

**What you see:** the run fails and names the file. It said `Completed`, and the first rows of the new file were missing. The next run
reads it whole.

**The gesture:** write the file under another name, then rename it.

#### Kafka: rows that should not be there { #kafka-rows-that-should-not-be-there }

**Who is concerned:** a Kafka connector (Pro) on a topic written in transactions.

**What you see:** the messages of an aborted transaction no longer land. The rows they already made stay.

**The gesture:** `lm connector delete NAME`, apply it again, run it.

#### A password in the hub's old logs { #a-password-in-the-hubs-old-logs }

**Who is concerned:** whoever once wrote a PostgreSQL address with the password in it, that the hub refused.

**The gesture:** look for `JDBC URL` in the hub's old logs. If you find a password there, change it.

#### After your next restore { #after-your-next-restore }

**Who is concerned:** a receiver that keeps `X-Lumnik-Event-Id`, or the number in a file named with `${generation}`.

**What you see:** after a restore, these numbers become 14 digits long, so that none is given twice.

**The gesture:** the receiver must store them in a type large enough: 32 bits are not. To restore on another machine, read
[Restore](backup-restore.md#restore) first.

### Coming to v1.25.0 { #coming-to-v1-25-0 }

**Install `lm` 1.21.0 with the hub.** `lm csv ingest --key` needs both.

#### A figure that was confirmed may no longer be { #a-figure-that-was-confirmed-may-no-longer-be }

**Who is concerned:** an entity whose rows can come without a key, or with a unit the hub does not know, and every metric with
`materialize: true` over one.

**What you see:**

- After the upgrade, the hub computes each stored metric once more. Until then the figure stays, and `lm status` says
  `computed by an older hub — wait for the next computation`. If the entity has rows without a key, `lm status` says
  `not computed yet` instead, with no date.
- `lm status` counts what the entity left out: `connector.t_open_items: 1 row without a key, left out`. The trust is `unknown`,
  and `lm status --check` no longer exits `0`.
- **A figure can go down.** A key made only of spaces is a missing key. Before, forty invoices without a number were one row, and
  one of their amounts was in the figure. The hub brings the entities up to date by itself.

**The gesture:** correct the source. If rows without a key are ordinary there, say so on that source of the entity:
`rows_without_key: accepted`. For a unit, name it in your `kind: Units`. Each message has its gesture in
[What the entity leaves out](../apps/lux-repairs.md#what-lux-does-not-see).

Apply no entity while the old hub still runs beside the new one.

#### A changed `expects` no longer confirms a missing file { #a-changed-expects-no-longer-confirms-a-missing-file }

**Who is concerned:** a CSV connector with `expects`, applied with a change, or resumed after a pause, since its last deadline.

**What you see:** `UNCHECKED` in `lm connector get`, and a figure not confirmed, when the file of the last deadline did not come.
Before, the change alone made the figure confirmed.

**The gesture:** none. It ends when a new file comes, or at the next deadline.

#### A workflow moved to another table starts again { #a-workflow-moved-to-another-table-starts-again }

**Who is concerned:** a workflow you apply under the same name with another table, status column or key. Moving it from a table to
the view of its entity is such a change.

**What you see:** it forgets the documents of the old table: every dormancy clock starts from zero. A document still late can be
told late a second time. The apply says it with a warning.

**The gesture:** none. To correct a status value, add an alias: the clocks go on
([What a re-apply keeps](../apps/workflows.md#what-a-re-apply-keeps)).

#### Deleting an entity stops what watched it { #deleting-an-entity-stops-what-watched-it }

**Who is concerned:** a process or a workflow on an entity you delete.

**What you see:** it is disabled, and its list says why: `entity acmecustomer was deleted — apply the entity again, then enable
it`. Before, it still read `observing`, and decided nothing.

**The gesture:** apply the entity again, then `lm process enable NAME` or `lm workflow enable NAME`. Applying the entity alone does
not enable them.

#### A CSV load that shares its table is refused { #a-csv-load-that-shares-its-table-is-refused }

**Who is concerned:** a `lm csv ingest` first made by v1.23 or older, on a table that a connector writes too. Those versions took the
first column as the key.

**What you see:** `409` when you load it again. Before, the load replaced the rows of the connector.

**The gesture:** load the file under another `--name`.

#### `lm data row` is gone { #lm-data-row-is-gone }

**Who is concerned:** a script that calls `lm data row HASH`, or `GET /api/platform/data/row/{hash}`.

**What you see:** an unknown command, or `404`. It already answered `404` for every row a connector wrote.

**The gesture:** read the rows with `lm entity get` or a view.

#### Rows stored by v1.22 or older { #rows-stored-by-v1-22-or-older }

**Who is concerned:** a CSV connector whose hook writes a `java.sql` timestamp, date or time itself, with rows stored by
v1.22 or older. Every other source needs nothing.

What happens depends on how the connector writes its table, not on how many files it has:

| The connector | Its table | When such a row is read again |
|---|---|---|
| does a [full refresh](../connectors/csv.md#one-file-is-the-table-full-refresh): one local file, or one sftp file declared `refresh.snapshot: true` | replaced by each new version of the file | never stored twice. On v1.25 it is announced as new: webhooks and processes see it |
| only adds rows: everything else, **one remote file without `refresh.snapshot` included** | grows | stored a second time. v1.23 and v1.24 warn about it in the hub's log, v1.25 says nothing |

A file is read again, whole, when it is rewritten. A file that did not change is not.

**The gesture, for a full refresh:** upgrade to v1.24 first, and have the file read again there:
`lm endpoint reset-cursor NAME/default`, then `lm connector run NAME`. Without the reset, a file that did not change is not
read. Then upgrade to v1.25.

**The gesture, for a connector that only adds rows:** nothing, as long as no file with these rows is read again. If one must
be, rebuild the table:

1. **Check that you still have every file**, the archived ones too. The table will hold only what you give it again.
2. `lm connector delete NAME`. It removes the rows, and the connector's run history.
3. Put all the files back in the source folder, apply the manifest, and run the connector.

#### An API key left in a REST read's saved position { #an-api-key-left-in-a-rest-reads-saved-position }

**Who is concerned:** a REST connector that sends its key in the URL (`auth: { kind: api-key, in: query }`), and whose
source repeats that key in its answers.

**What you see:**

- Nothing about the past. Before this release, the hub could save the key in clear in its database: with the position of a
  read of several pages, in the history of the runs, in the dead letters, and in the rows. The backups hold it too. The
  upgrade cleans none of it: a saved position is read as it is.
- The rows could hold it in three cases: the source writes it escaped (`apikey\u003d…`), or in another case (`ApiKey=…`),
  or your parameter has a name such as `appid`.
- With `kind: cursor` or `relay`, a run can fail with `pagination.cursor_path reads a cursor that repeats the request's
  credential`. The source puts the key in its cursor, and the hub no longer sends it back.
- With `kind: body-link` or `link-header`, a run can fail with `it repeats the credential where the hub cannot take it out`.
  The source writes the key beside a `;` (`?page=2;apikey=…`), in the path, or inside another parameter.
- Rows that held the key are written again once, without it. A Process, a Workflow or an Export that watches the table sees
  them change.

**The gesture:**

1. If someone who must not know the key can read the database or its backups, change the key at the source, then
   `lm secret set NAME`. It is the only gesture that covers the history of the runs, the dead letters and the backups.
2. Remove the saved position, then run the connector: `lm endpoint reset-cursor CONNECTOR/ENDPOINT`, then
   `lm connector run CONNECTOR`. In this order, or the history keeps one more copy. The run reads everything again and
   writes the rows without the key. A row the source no longer returns keeps it: `lm endpoint purge` before the run
   removes them all.
3. A run refused for its cursor: if the cursor is the next page's address, use `kind: body-link`.
4. A run refused for its link: ask the source to leave the key out of it, or use `page`, `offset` or `cursor`.

More: [credentials a source writes back](../security/echoed-credentials.md).

#### Two connectors that write the same table { #two-connectors-that-write-the-same-table }

**Who is concerned:** a table that two connectors write, or two endpoints of one connector: REST endpoints with the same
`target.table`, or one of them and a `lm csv ingest`.

**What you see:**

- `lm connector delete` and `lm endpoint purge` can announce another number of rows. A row belongs to the last one that
  changed it, no longer to the one that created it.
- The first start can be longer. The hub reads those tables once, and gives each row to whoever last changed it. A row whose
  last run it does not know keeps its owner: a run before v1.15.0, or a `lm csv ingest`.

**The gesture:**

1. Stop the old hub, then start the new one. With Helm, scale the hub to zero, upgrade, then scale back. A row an old hub
   changes during the upgrade would keep its former owner. A CSV full refresh under way there can fail: run it again.
2. On Helm, with a shared table of a million rows or more, give the first start more time:
   `--set hub.startupProbe.failureThreshold=360` allows 30 minutes. Without it, Kubernetes stops the hub after 150 s, and the
   work starts over.
3. Before you delete one of the two, read the count: `lm connector delete NAME --dry-run`.

More: [who a shared row belongs to](../connectors/rest.md#who-a-shared-row-belongs-to).

#### Four messages of `lm status` say what to do { #four-messages-of-lm-status-say-what-to-do }

**Who is concerned:** a script that reads the words of `lm status`.

| It said | It says |
|---|---|
| `rows in the dead letters, not replayed or discarded` | `rows in the dead letters — recover them before marking them replayed, or accept the loss and discard them` |
| `encoding guessed, not read again under a declared one` | `encoding guessed — declare it, then read the file again` |
| `cells not delivered as declared, not read again whole or accepted lost` | `values lost in a run — read the source again whole, or accept the loss` |
| `computed by an older hub: what it holds cannot be proven yet — …` | `computed by an older hub — wait for the next computation` |

**The gesture:** read the reason's code instead, in `lm status -o json`: the codes did not change
([every code](../apps/lux-repairs.md#every-reason-and-what-to-do)). `lm status --check` did not change either.

#### One scheduled run's place is kept for the other tenants { #one-place-is-kept-for-the-other-tenants }

**Who is concerned:** a hub where two tenants or more have scheduled connectors.

**What you see:**

- A tenant runs at most 3 scheduled endpoints at once, not 4. The last place is kept for the other tenants. Before, four
  sources of one tenant that never answered stopped every schedule of the hub.
- When a tenant's scheduled endpoints have waited 5 minutes for its own runs, the hub's log says so once:
  `tenant 7 has waited 5 minutes …`. A manual run that waits in the queue is not in this line: `lm run list` shows it
  `Queued`.

**The gesture:** none. If a tenant needs its 4 places, raise `LUMNIK_CONNECTOR_MAX_CONCURRENT_SCHEDULED_RUNS` to 5, and the
`admin` pool with it ([the settings](#turning-on-the-run-queue)). With `1`, no place can be kept.

#### A JDBC key that is empty or infinite { #a-jdbc-key-that-is-empty-or-infinite }

**Who is concerned:** a JDBC connector that reads a view whose key column can be empty, or a PostgreSQL table with
`infinity` in its key or its watermark.

**What you see:**

- A run can fail with `pk_columns (…) is NULL in at least one row of …` or `watermark_column … is infinity in at least one
  row of …`. Before, the run said `Completed`, and the next ones read nothing.
- A table whose last position was `infinity`, in a `date` column, is read again from the start, once. Nothing is skipped, and
  a row that did not change raises no event.

**The gesture:** for a failed run, the one its message says ([the messages](../connectors/jdbc.md#troubleshooting)). For a table
read again, nothing.

### Coming to v1.24.1 { #coming-to-v1-24-1 }

#### The hub's memory { #the-hubs-memory }

**Who is concerned:** a hub in Kubernetes or run from the image alone, and anyone who sets
`JAVA_TOOL_OPTIONS` on it.

**What you see:** the hub uses more of the memory you gave it: up to 60 % for data, where it was 25 %. Out of memory, it
stops and is started again. With `up.sh` the share stays at 25 % of the machine.

**The gesture:**

- You set `JAVA_TOOL_OPTIONS`: yours replaces the image's. Add `-XX:+ExitOnOutOfMemoryError` to it.
- You run the image with `docker run`: add `--restart unless-stopped`, or a hub that stops stays stopped. Give the
  container a limit (`-m 2g`): without one, 60 % is of the whole machine.

More: [the hub's heap](sizing.md#memory-the-hubs-heap).

#### Manifests that are now refused { #manifests-that-are-now-refused }

**Who is concerned:** a script or a CI that applies files.

**What you see:**

- `another manifest starts here after a ---`: the file holds several manifests. Before, only the first one was applied.
- `must be true or false, without quotes`: a `yes` or a quoted value in a `kind: Workflow` or a `kind: App`. Before, it
  was left out.

**The gesture:** split the file, one manifest each, and apply them all: **the later ones were never applied**. Correct the
flags, then apply again. To find these files before the upgrade:

```bash
grep -c '^kind:' *.yaml      # 2 or more: several manifests in one file
grep -nE '(terminal|initial|default): *(yes|no|on|off|"|'"'"')' *.yaml
```

#### Webhooks that wait { #webhooks-that-wait }

**Who is concerned:** a hub with [webhook integrations](../outputs.md), one switched off or not answering above all.

**What you see:** `lm integration list` shows how many events wait, since when, and when the oldest is dropped. An event
still waiting after 90 days is dropped, unsent.

**The gesture:** read the `WAITING` column after the upgrade. To keep events longer, set
`LUMNIK_WEBHOOKS_DELIVERY_RETENTION_DAYS` before it.

#### A CSV read with the wrong separator { #a-csv-read-with-the-wrong-separator }

**Who is concerned:** a CSV with no `parser.delimiter`, separated by `;`, whose values hold commas.

**What you see:** before this release, every row in the dead letters, or a table with one column named like `a;b`.

**The gesture**, only for such a table: delete the connector or the load (`lm connector delete NAME`), then load the
file again.

### Coming to v1.24.0 { #coming-to-v1-24-0 }

Before the upgrade: [check the backups you already have](#check-the-backups-you-already-have). After it, apply your metrics
again once, `lm metric apply -f <file>`: several notes below ask for it.

#### Check the backups you already have { #check-the-backups-you-already-have }

**Who is concerned:** a self-host stack with backups taken before this release.

A backup cut short by a full disk or a restarted container may sit in `backups/`, looking like a good one. You would
find out on the day you restore it.

**The gesture:** check them all once, before the next backup:

```bash
for d in backups/*/*.dump; do
  docker compose -f docker-compose.selfhost.yml exec -T postgres pg_restore -f /dev/null < "$d" \
    && echo "whole  $d" || echo "BROKEN $d"
done
```

- `BROKEN`: delete that folder.
- No `keycloak.dump` in a folder: it cannot bring your users back. Either the backup stopped before it, or it was taken
  with `--no-keycloak`.

Backups taken after the upgrade need no check: `backup.sh` keeps whole ones only.

#### `LUMNIK_OUTBOUND_…` in `.env` counts { #lumnik-outbound-in-env-counts }

**Who is concerned:** a self-host stack with a line starting with `LUMNIK_OUTBOUND_` in `.env`, or in a compose
file of your own (`hub-settings.yml`).

**What you see:**

- **In `.env`,** the line had no effect before this release. After the upgrade it applies. With
  `LUMNIK_OUTBOUND_ALLOW_PRIVATE=false`, a source on your LAN is refused.
- **In your own compose file,** the line still applies, and wins over `.env`.

**The gesture:** before you upgrade, read these lines again:

```bash
grep LUMNIK_OUTBOUND_ .env
```

Keep the ones you want, remove the others. If your own compose file holds some, move them to `.env` and
remove them there: one place to look. What each one does:
[Where the hub connects](../security/outbound-addresses.md#the-settings).

#### A table holding each row twice after an interrupted run { #a-table-doubled-after-an-interrupted-run }

**Who is concerned:** a CSV connector whose one file is the whole table
([full refresh](../connectors/csv.md#one-file-is-the-table-full-refresh)), when a run was stopped in the middle of the
file before this release: a cancel, an error, a restart of the hub.

**What you see:** the table holds the old rows beside the new ones, and its totals are too high. The runs since then say
`Completed`.

**The gesture**, only for such a table. Read the file again from its start, with the removal guard lifted, since half the
rows will go:

1. In the manifest, set `refresh: { max_removed: off }`, and apply it.
2. Read the file again:

    ```bash
    lm endpoint reset-cursor <connector>/<endpoint>
    lm connector run <connector>
    ```

3. `lm run get <id>` says how many rows were removed. Put `max_removed` back as it was, and apply.

#### Accents stored wrong from a CSV file { #a-file-whose-first-accent-came-late }

**Who is concerned:** a CSV source with no `parser.encoding`, when the first accent of the file comes far from its
start. A customer list sorted by number is a typical case.

**What you see:** `SociÃ©tÃ© GÃ©nÃ©rale` in the app instead of `Société Générale`, though the run ended `Completed`.
New files are read right after the upgrade. The rows already stored keep their wrong letters until you load the file
again.

**The gesture**, only if you see such names:

- **One file is the table:** load it again from the start. The right rows replace the wrong ones.

    ```bash
    lm endpoint reset-cursor <connector>/<endpoint>
    lm connector run <connector>
    ```

- **A folder of files:** first check that you have every file, the archived ones too: only those in the folder are loaded.
  Then delete the connector, apply it again and run it ([the steps](../connectors/csv.md#wrong-accents)).
- **`lm csv ingest`:** delete the load (`lm connector delete NAME`), then run the same command again.

#### A long remote file cut during the read { #a-long-remote-file-cut-during-the-read }

**Who is concerned:** a CSV source on SFTP or S3 whose connection dropped in the middle of a long file, before this
release.

**What you see:** the table holds fewer rows than the file. The run may say `Completed`, or show one dead letter,
`The file cannot be read past this line`, on a line that is fine. With `after_process: archive`, the file sits in the
archive as if it had been read whole.

**The gesture**, only for a file with missing rows:

- Put a fresh copy of it in the source folder, then run the connector. The copy needs a date of today: a file older
  than the last one read is not read again.
- With `after_process: delete`, ask the sender for the file again.

The rows already there are not written twice. After the upgrade, a cut connection fails the run, and the next run
reads the rest.

#### A one-shot CSV load keeps every row { #a-one-shot-csv-load-keeps-every-row }

**Who is concerned:** a table loaded with `lm csv ingest` before this release, from a file whose first column repeats:
several orders of one client, for instance. When the first column is named `id`, look at the second one.

**What you see:** the table holds fewer rows than the file. Rows with the same value there replaced one another, and the
last one won.

**The gesture:** load such a table again, with every row this time:

```bash
lm connector delete stock_count          # the name `lm connector list` gives
lm csv ingest stock.csv --scope retail --name stock-count
```

- The delete removes every row of the table. If several files were loaded under that name, load each of them again. To
  keep the old table, load the file under another `--name` instead.
- Until you do, the table keeps one row per value of that column. Loaded again without the delete, the command says how many
  rows of the file replaced another. A row with no value there refuses the load.
- A Process or a Workflow on such a table: once it is loaded again, an edited row is a new row, so a Process may decide
  again, and a Workflow no longer sees a document come back to a status it already had. Read the file with a `csv-file`
  [connector](../connectors/csv.md) instead.
- In a new load, a row you edited in the file is added beside its old version
  ([load it again](../connectors/csv-quick-look.md#load-it-again)).
- **A script that reads the JSON:** `rowsWritten` counts the rows really written, `0` for a file loaded twice. The rows
  of the file are in `rowsRead`, those of the table in `tableRows`.

#### `lm csv ingest` keeps the zeros of a code { #lm-csv-ingest-keeps-the-zeros-of-a-code }

**Who is concerned:** a table loaded with `lm csv ingest` whose file holds codes that start with a zero: a postal code, a
SIRET, an account number.

**What you see:** the column is `bigint`, and `01000` reads `1000`. Loaded again, the command names the column.

**The gesture:** `lm connector delete NAME`, then load the file again. The column is then text. If the
command still names it, another tenant uses the table: load the file under another `--name`. A view, an entity or a
metric that adds up that column no longer can: a code is not a number.

#### A CSV file that repeats a column name is refused { #a-csv-file-that-repeats-a-column-name }

**Who is concerned:** a `csv-file` connector, or `lm csv ingest`, on a file whose header gives two columns the same name.

**What you see:** the run is `Failed`: `its header row gives columns 1 and 3 the same name`. Before, the first of the two
columns was lost, and past 500 rows the rest of the file went to the dead letters.

**The gesture:** rename one of the two at the source, or name the columns in the manifest:
[A column name given twice](../connectors/csv.md#a-column-name-given-twice). The next run reads the file. For the files
already read, the lost column is still in them: load them again.

#### A CSV file without a column that is read is refused { #a-csv-file-without-a-column-that-is-read }

**Who is concerned:** a `csv-file` connector whose file has a header line, but lacks a column that its `mapping:` or an
entity reads.

**What you see:** the connector's next run ends `Failed`, and its error names the file and the column:

```text
csv-file: in/customers.csv: its header row has no column 'phone', which the mapping reads — no row of the file was loaded. Put the column back in the file, or, if the file may come without it, name it in parser.optional_columns
```

The rows already in the table stay. Before, such a run ended `Completed` and the column was empty.

**The gesture:**

- **The file should have the column:** get the export corrected, then run the connector again.
- **The file may come without it:** declare it, then apply the connector and run it again:

    ```yaml
    parser:
      has_header: true
      optional_columns: [phone]
    ```

- **The column no longer exists:** take it out of the `mapping:` and of the entity's `map:`.

More cases: [A column that goes missing](../connectors/csv.md#a-column-that-goes-missing).

#### A date or a number read wrong is emptied { #a-date-or-a-number-read-wrong-is-emptied }

**Who is concerned:** a mapping with `parse-date`, `parse-number` or `parse-quantity`.

**What you see:** `CELL_ERRORS` may go up. These values were stored as other ones, without a word:

| In the file | Stored before | Read from this release |
|---|---|---|
| `31/02/2026` | `2026-02-28` | empty, +1 `cell_errors` |
| `12.5`, with `decimal-separator: ","` | `125` | empty, +1 `cell_errors` |
| `4200,00`, with `decimal-separator: "."` | `420000` | empty, +1 `cell_errors` |
| `1,23.5`, with no `decimal-separator` | `123.5` | empty, +1 `cell_errors` |

**The gesture:**

- With [`on-error: dlq`](../connectors/transformers.md#an-unreadable-amount-is-a-wrong-row-on-error-dlq), each such row goes to the dead letters, with its value.
- If the whole file is written the other way, correct `decimal-separator`. If it mixes the two, correct the source.
- With a declared `decimal-separator`, a number grouped by two digits (`12,34,567`) or padded with zeros (`001,234`) is read when it shows its decimals
  (`12,34,567.50`), and refused without them.
- The rows already stored keep their wrong value until their file is read again.

#### A metric's dates start at midnight in the entity's zone { #a-metrics-dates-start-at-midnight-in-the-entitys-zone }

**Who is concerned:** a metric over an entity that declares a `zone`, whose `where` (or a measure's) compares a date-time
column with a date or a time written without an offset: `ordered_at>=2026-08-01`. A `date` column is not concerned.

**What you see:** the date was midnight UTC, and the months of `by:` were the zone's. In Paris, the sales of the first two
hours of August were left out, and those of the first two of September came in. Once the metric is applied again, both
follow the zone.

A metric keeps its figures until it is applied again, its Entity is, or a run widens a column it reads.

**The gesture:** apply each such metric again, `lm metric apply -f <file>`. If you had written the offset by hand to work
around it, it is still read as written. A Process watching the metric starts a new baseline then: the change of
hours raises no decision.

#### A week whose amounts are all empty no longer counts 0 { #a-week-whose-amounts-are-all-empty-no-longer-counts-0 }

**Who is concerned:** a metric with [`over_time`](../apps/metrics-over-time.md), over a source where a row may come
without its amount.

**What you see:** a product with such a week had a mean too low, and often a more irregular class. Once the metric is
applied again, its mean, its spread and its class are empty, and `_period_count` still counts the week.

A metric keeps its figures until it is applied again, its Entity is, or a run widens a column it reads.

**The gesture:** apply each such metric again, `lm metric apply -f <file>`. Where a class is now empty, correct the amount
at the source. A Process watching the metric starts a new baseline then: the change raises no decision.

#### A metric computed before a unit was named { #a-metric-computed-before-a-unit-was-named }

**Who is concerned:** a tenant that named a unit in its `kind: Units` after rows had been loaded with it, and has a stored
metric (`materialize: true`) over them.

**What you see:** the Entity shows the rows converted, and the metric may still leave them out. `lm status` may confirm that
figure.

**The gesture:** apply each such metric again, `lm metric apply -f <file>`: it is computed again. For a unit named after the
upgrade, there is nothing to do.

#### A process stops when its table leaves its scope { #a-process-stops-when-its-table-leaves-its-scope }

**Who is concerned:** a hub with scopes, where an entity or a connector was moved to another scope after a process, a
workflow or a period close was set up on it. Also a workflow on a table whose connector carries another scope, or none.

**What you see:** `lm process list` shows the process `suspended`, and names the table and the scope. `lm workflow list`
gives the same reason. A period close answers `409`. Before, new rows still raised decisions in the old scope.

**The gesture:**

- To follow the table, apply the process or the workflow again with the scope it moved to.
- To keep the scope, give it to the connector: `lm connector scope add NAME SCOPE`.
- Decisions raised before the move stay in the old scope, and its users still read them. `lm inbox ack ID` takes one off
  the list.

#### A REST source that asks for a long wait fails its run { #a-rest-source-that-asks-for-a-long-wait }

**Who is concerned:** a REST, GraphQL or SOAP connector on an API with a daily or hourly quota.

**What you see:** when the API asks to wait more than 5 minutes, the run ends `Failed`:

```text
the source answered HTTP 429 and asks to wait 24 hours before the next call; a run waits 5 minutes at most — run the connector again after that
```

Before, the run stayed `Running` for the whole wait, and held a place among the hub's scheduled runs.

**The gesture:** lower `default_rate_limit`, or schedule the connector less often. An API that sends one answer for more
than 15 minutes fails its run too: lower the page size.

#### A JDBC watermark run reads its last rows again { #a-jdbc-watermark-run-reads-its-last-rows-again }

**Who is concerned:** a JDBC table read with `mode: watermark`.

**What you see:** for 10 minutes after a change, `IN` counts a few rows more. The runs read the last 10 minutes of
changes again, to catch those saved late ([how it works](../connectors/jdbc.md#a-change-that-arrives-late)). The rows that did not
change are not written.

**Before this release,** a change carrying the same date as the last row read, or saved while a run was passing, could
stay missing, with every run `Completed`. A column holding a date without a time was the most exposed.

**The gesture:**

- **To bring back the changes that were missed,** read the table once from its start:

    ```bash
    lm endpoint reset-cursor <connector>/<table>
    lm connector run <connector>
    ```

- **Your source saves in batches longer than 10 minutes:** set `lookback: 2h` on the table.
- **The runs that follow a bulk import are too long,** because thousands of rows share one date: set `lookback: 0s`.

#### A run's message no longer quotes the source { #a-runs-message-no-longer-quotes-the-source }

**Who is concerned:** a REST, GraphQL or SOAP source, and any script that reads the text of a failed run, of a dead
letter or of a `connector.run.failed` event.

**What you see:** a failed run gives a status or a code, without the answer of the source, which can hold business
data:

```text
✖ run failed: upstream returned HTTP 500 (transient) — refusing to ingest its body as data
```

- A dead letter of a local file names it as the manifest does, `orders.csv:9`, without the folders of the server.
- When the message reads `an internal step failed`, the cause is in the hub's log.

**The gesture:**

- To read what the source answered, test the connector: `lm source rest test <connector> -o json` shows it in
  `sample`.
- A script that looked for the source's words, or for a full file path, in these messages must look for the status,
  the code or the file's name instead.

#### A Kafka message holds one JSON value { #a-kafka-message-holds-one-json-value }

**Who is concerned:** a Kafka source (lumnik Pro) whose producer writes two JSON values in one message, or text after
the value.

**What you see:** the message goes to the dead letters, `text after the JSON value at column 9`. Before this release
its first value was stored and the rest was lost, with no trace.

**The gesture:** have the producer send one value per message. The lost values are not in the hub: send them again
from the producer.

#### The live event stream ends every 5 minutes { #the-live-event-stream-ends-every-5-minutes }

**Who is concerned:** a tool of yours that reads `GET /api/platform/events/stream`, and `lm ui` with an `lm` older than
1.20.0.

**What you see:** the stream ends with the caller's token, and after 5 minutes at the latest. It stayed open until the
connection dropped. An older `lm ui` shows `event stream closed by the hub`, then opens another a few seconds later.

**The gesture:** upgrade `lm`. In your own tool, open the stream again with the last `id` in `Last-Event-ID`:
[Live events](../admin-console-guide.md#watch-ingestion-runs-dead-letters-live-events).

#### The app shows a tab « État » { #the-app-shows-a-tab-etat }

**Who is concerned:** an app with no `spec.tabs`, when its scope holds a [vital](../apps/lux.md#declare-a-vital).

**What you see:** a last tab, « État ». It tells the business user whether each figure is good, and whether its data
can be trusted ([what it shows](../apps/pwa.md#etat-can-i-trust-the-figure)).

**The gesture:** none to keep it. To leave it out, list the tabs you want in the app's manifest, then apply it. An app
that already lists its tabs does not change: add `state` to show it.

```yaml
spec:
  tabs: [fiches, inbox, metrics]
```

### Coming to v1.23.0 { #coming-to-v1-23-0 }

#### An unquoted value the readers read apart is refused { #an-unquoted-value-the-readers-read-apart-is-refused }

**Who is concerned:** a manifest that writes one of these:

- without quotes, a number with a leading zero (`010`, `007`, `01000`, `010.5`), a leading dot (`.5`) or a `+`
  (`+1`);
- without quotes, a number with a `_` (`1_000`, `1e1_0`), or with a `0x`, `0b` or `0o` prefix (`0x1F`), in any case;
- without quotes, `True`, `TRUE`, `False`, `FALSE`, `~`, `Null` or `NULL`;
- `.inf`, `-.inf` or `.nan`, in any spelling, plain or tagged `!!float`;
- an explicit tag: `!!int` on a `0o` prefix, `!!float` on `010`, an empty `!!null`, `!!binary`;
- an alias (`*name`), as a value or as a key;
- a merge key `<<`, without quotes, or tagged `!!merge` even in quotes.

**A manifest already applied keeps working.** The hub reads it again as it was applied. Its next apply is refused,
by line and key.

Three readers read a manifest:

- the hub today;
- the hub in a coming release, which reads YAML another way;
- `lm`, for `lm connector apply` and the TUI's source edit: it reads the manifest before sending it.

They read these values apart:

| Unquoted | The hub today | The hub in a coming release | `lm` |
|---|---|---|---|
| `010` | 8 | text | 8 |
| `007` | 7 | text | 7 |
| `08` | text | text | 8 |
| `0x1F` | 31 | text | 31 |
| `.5`, `+1` | 0.5, 1 | text | 0.5, 1 |
| `True` | `true` | text | `true` |
| `~`, `Null` | null | text | null |
| `.inf`, `.nan` | refused | refused, or text (`.Inf`, `+.inf`, `.NaN`) | infinity, NaN: JSON cannot carry it |
| `b: *x` (after `a: &x foo`) | `"x"`, the anchor's name | `"x"` | `"foo"` |
| `<<: {b: x}` | a key named `<<` | a key named `<<` | `b: x`, merged |

Such a manifest would mean two things. The hub refuses it at apply, and `lm` refuses it before sending it. The
refusal names the line and the key, never the value, which may be a secret:

```text
line 7, spec.filter.postcode: this value is not read the same by every YAML reader lumnik uses: write a typed value as 31, 7, 0.5, 1, true or null; to keep the spelling, quote it with no tag, for example "007"
```

The hub refused `.inf` and `.nan` already. Only the message is new.

**The gesture:**

- **A typed value:** write it as JSON does: `31`, `7`, `0.5`, `1`, `true` or `null`.
- **A code, a postcode, any spelling you mean:** quote it, `postcode: "01000"`. It is then text everywhere.
- **A tagged value** (`!!float 010`): drop the tag, then write it as above. Quotes do not lift a tag.
- **An alias or a merge key:** write the value, or the merged keys, out in full where they are used.
- **Apply each manifest again** before you upgrade to the release that reads YAML another way. The refusal names
  each such value by its line and key. A manifest the hub accepts today reads the same in that release.

#### `lm` sends a date as written { #lm-sends-a-date-as-written }

**Who is concerned:** a connector applied with `lm connector apply`, or edited with the TUI's `e`, whose config
holds an unquoted date, a date-time, or a very large number.

`lm` changed some of these values on their way to the hub:

| Written | Sent before | Sent now |
|---|---|---|
| `since: 2026-12-21` | `"2026-12-21T00:00:00Z"` | `"2026-12-21"` |
| `at: 2026-12-21 10:30:00` | `"2026-12-21T10:30:00Z"`, a local time made UTC | `"2026-12-21 10:30:00"` |
| `id: 18446744073709551616` | `18446744073709552000`, rounded | `18446744073709551616` |
| `limit: 1e309` | `"1e309"`, text | `1e309`, a number |
| `id: !!int +18_446_744_073_709_551_616` | refused | `18446744073709551616` |
| `limit: !!float .5e310` | refused | `0.5e310`, which the hub reads as Infinity |
| `port: !!int 54.32` | refused, quoting the value | refused by its line: the value does not fit its tag |

`lm` now sends each value as the hub itself reads it from the same text. Before sending, `lm` also refuses:

- a number longer than the hub reads, 1000 characters;
- a key written twice in the same mapping;
- a key that is a list or a mapping;
- an alias with no anchor above it.

**The gesture:** to send such a value as written, apply its connector again. A REST endpoint's `params:` then
sends a date upstream with no time or zone added.

#### A JDBC watermark resumes in its own type { #a-jdbc-watermark-resumes-in-its-own-type }

**Who is concerned:** a JDBC connector on PostgreSQL whose watermark is a number, a date or a time of day, whatever
the size of its table.

A run failed from its second chunk on. The cursor it stored then made every later run fail the same way, also on a
table that fits in one chunk:

```text
JDBC read on public.orders failed (SQLSTATE 42883) — ERROR: operator does not exist: bigint > character varying
```

The cursor now keeps the value's type and every digit, for a `time`, `timetz`, `numeric` or `real` too. A cursor
that lost the digits below the millisecond skipped a row, or read it again on every run.

**The gesture:**

- **When the watermark is also the table's primary key** (what the hub proposes for a table without a timestamp), the
  next run resumes on its own.
- **Otherwise**, reset its cursor once: `lm endpoint reset-cursor <connector>/<endpoint>`. The next run reads the
  table again from the start. A row that changed is written, with its event. A row that did not change raises
  no event, and may be rewritten once to get its [corrected row hash](#a-row-read-again-gets-its-corrected-row-hash).

#### A row read again gets its corrected row hash { #a-row-read-again-gets-its-corrected-row-hash }

**Who is concerned:**

- a JDBC connector whose rows hold a timestamp with microseconds, such as a PostgreSQL `now()` or an Oracle
  `TIMESTAMP(6)` read without a declared `zone`. It is concerned when it reads rows it already holds: after
  `lm endpoint reset-cursor`, or after a change of `mode`, `watermark_column` or `pk_columns`;
- the same for a PostgreSQL `time` or `timetz` with a fraction of a second, or a `time` at `24:00`;
- a hub that did not run in UTC, for its dates, its timestamps without a zone, its `time` and its `timetz`. The
  published image runs in UTC: only a hub started by hand on a machine in another time zone, or with `TZ` set;
- a hook that writes a `java.sql` timestamp itself: on a CSV connector, a REST endpoint or a one-shot CSV ingest.

**The warning below is in v1.23 and v1.24 only.** v1.25 removed it: see
[rows stored by v1.22 or older](#rows-stored-by-v1-22-or-older).

A row's `_row_hash` now reads every digit of a timestamp. Two rows a microsecond apart are now two rows, not one. A
date, and a timestamp without a zone, hash the same whatever the hub's time zone. A timestamp without microseconds
keeps its hash. So do the dates and the timestamps without a zone of a hub that ran in UTC.

A `time` or a `timetz` is now stored with:

- every digit below the millisecond;
- a `time` at `24:00` as written, no longer as midnight;
- a `timetz` in UTC, `+00`, also on a hub that ran in another zone and stored its own offset (`12:34:56+01`).

The stored text keeps its shape, `12:34:56.123+00`. A value with none of these, on a hub that ran in UTC, keeps its
text and its hash. A value with milliseconds keeps its text and changes its hash. A `time` without a fraction keeps
its hash, and its older text until its row changes.

A row read again whose stored text changes is a changed row. With a key, its `update` goes out, and so does its
`data.row.changed`: webhooks and processes see it. Without a key, it is stored a second time, and not counted. On a
hub that ran outside UTC, that is every row with a `timetz` read again.

**A table with a key (JDBC):** a row read again is rewritten once, with its corrected hash. Its data did not change,
so no `data.row.changed` goes out: no webhook, no decision. The run's end counts these rows in the hub's log:

```text
run a97e7633-c3d3-43f6-8aac-a3dd0711aed7: connector erp, endpoint orders, table connector.t_orders: hash_only_migrations=1200 keyless_hash_movements=0 — their row hash changed, their content did not: no data.row.changed
```

A row whose data changed only below the millisecond is now written, and its `update` goes out. So does a row whose
`time` gets back its digits or its `24:00`, or whose `timetz` moves to `+00`: its stored text changes.

**A table without a key:** a row read again is inserted under its corrected hash. lumnik never removes the older one.
When the table still holds the same row under its older hash, the row is now there twice. The run says so, once:

```text
run 5c1e09d2-7b44-4f0a-9d3e-2f8b1c6a7e10: connector files, endpoint daily, table connector.t_daily: hash_only_migrations=0 keyless_hash_movements=2 — 2 row(s) of connector.t_daily are stored under both their legacy and corrected row hashes. A full refresh replaces them for a single-file endpoint. Other transports require operator reconciliation.
```

Two rows a microsecond apart were stored as one, the first one read. Read again after the upgrade, that first row
is there twice, and counted. The second row was lost. It now comes back, and is not counted. A row whose `time` gets back its
digits or its `24:00` is not counted either: its text differs from the older row's. Both stay.

**A REST endpoint or a one-shot CSV ingest** whose hook writes a `java.sql` timestamp itself: a row read again is
rewritten once, with its corrected hash. Its data and its promoted columns did not change, so no `update` goes out. A
REST endpoint's run counts it on its line, as for a table with a key. A one-shot ingest has no run, so no line.

**The gesture:**

- **A table with a key, a REST endpoint, a one-shot ingest:** nothing to do.
- **A table the warning names, whose connector does a full refresh:** run that
  [full refresh](../connectors/csv.md#one-file-is-the-table-full-refresh). It replaces the whole set. A row whose hash
  alone changed raises no `insert`: the run counts it as `hash_only_migrations`.
- **Any other table the warning names:** both rows stay, and the operator reconciles them in the table. The warning
  counts them; no `lm` command lists them.

#### Building from source needs Java 25 { #building-from-source-needs-java-25 }

**Who is concerned:** a hub built on the host with `mvn`, or a jar started by hand. The image needs nothing, and
neither does `up.sh --build`, which builds in Docker.

The hub builds and runs on Java 25. Java 21 stops at the first module:

```text
release version 25 not supported
```

**The gesture:** install a Java 25 JDK, point `JAVA_HOME` at it, then build.

#### A column named `_row_hash_form_one` { #a-column-named-row-hash-form-one }

**Who is concerned:** a hub that goes to **v1.23 or v1.24**, with a source whose rows carry a column named
`_row_hash_form_one`, or a table that already holds one. From v1.25 on, it is an ordinary name: nothing is refused, and
there is nothing to rename.

v1.23 and v1.24 reserve this name on every table, like a system column. They refuse a run whose rows carry it, and a full
refresh of a table that already holds it.

**The gesture:** before you upgrade to v1.23 or v1.24, bring the column to the hub under another name:

- **JDBC:** `source.tables[].rename`;
- **CSV:** a `map-columns` row hook under `spec.mapping`;
- **a table that already holds the column:** write the source to another table, or rename the column in the table.

#### Readers of the JSON and of `lm status` { #readers-of-the-json-see-some-cells-as-text }

**Who is concerned:** a script that reads a metric's rows, a view's or an Entity's cells, a row set aside
(`lm dlq get`), a `User` audit row, or the words of `lm status`.

| Where | Before | Now |
|---|---|---|
| a metric's rows, an instant | `2026-08-01T10:00:00.123+00:00` | `2026-08-01T10:00:00.123456Z`: UTC, to the microsecond |
| a `jsonb`, `json`, `interval` or `inet` cell | an object (`type`, `value`, `null`) | its text, as a string |
| an array cell | the request failed, `500` | its text, as a string |
| a row set aside, once closed | no `resolvedBy` | `resolvedBy`, the user who closed it |
| a `User` audit row | no `archivedAt`, no `deletedAt` | `archivedAt` and `deletedAt` |
| `lm status`, a figure behind its sources | `new data since the result, not computed yet` | `result needs recomputing` |

A decision stored before the upgrade still holds its `jsonb` fields as that object.

**The gesture:**

- Read an instant as ISO 8601, with its fraction.
- Read a `jsonb` cell as a string, and parse it.
- Match `result needs recomputing` in `lm status`. Better: read the reason's code, `result.behind`, in
  `lm status -o json`.
- A new field needs nothing, unless your script refuses fields it does not know.

#### `RAG_EMBEDDING_DIM` sets nothing { #rag-embedding-dim-sets-nothing }

**Who is concerned:** an `.env` that sets `RAG_EMBEDDING_DIM`, or Helm values that set `llm.embeddingDim`.

The hub never read either: the dimension is the index's column, `VECTOR(768)`. Both are gone from compose and from
the chart, and a value left behind is ignored.

**The gesture:** remove them. A model with another dimension is a migration of the index:
[model and dimension travel together](../rag/models.md#embeddings-model-and-dimension-travel-together).

### Coming to v1.22.0 { #coming-to-v1-22-0 }

#### Values a run emptied keep a vital unconfirmed { #values-a-run-emptied-keep-a-vital-unconfirmed }

**Who is concerned:** a hub that declares vitals, over a source whose runs counted `cell_errors`
([Values a run emptied](../apps/lux-repairs.md#values-a-run-emptied)).

The upgrade marks every run that counted a cell it did not deliver as declared. Lux reads such a source as
`unknown` until it is read again whole, or until someone accepts the values as lost:

```text
overdue-share  healthy   unknown  no         2026-12-13 06:57  accounting/default: cells not delivered as declared, not read again whole or accepted lost
```

**The gesture:** run `lm status`. For each source it names, run the connector once the file is right, or accept the
loss for every ended run of the source: `lm run accept-loss --connector <name>`. A folder of files, or a database or
REST source read incrementally, is never read again whole: accept the loss.

#### `parse-number` refuses `1,234` without `decimal-separator` { #parse-number-refuses-1234-without-decimal-separator }

**Who is concerned:** a connector whose `parse-number` declares no `decimal-separator`
([Without `decimal-separator`](../connectors/transformers.md#without-decimal-separator)).

`1,234` is 1234 in a US export and 1.234 in a French one. `parse-number` no longer guesses:

- `1,234` and `1.234` are refused: the cell is emptied, counted in `cell_errors`, and `on-error` decides;
- so is `12.500`, three decimals after a dot;
- `1,234,567` now reads as 1234567.

**The gesture:** declare the separator the source writes, `decimal-separator: ","` or `"."`, on each `parse-number`
without one, then apply the connector again.

**How you know:** `lm run get` counts the cells, and the dead letter says
`one separator before three digits reads two ways: declare decimal-separator`.

#### A metric measure in another unit than its column { #a-metric-measure-in-another-unit-than-its-column }

**Who is concerned:** a metric whose measure declares a `unit` other than the `unit` of the Entity column it reads
([A measure in another unit](../units.md#a-measure-in-another-unit)).

The hub now converts a measure into the unit it declares. A `sum: weight, unit: t` over a column in `kg` gave the sum in
kg, labelled t: it now gives tonnes. A unit it cannot convert into waits: another kind (`m` over `kg`), another currency,
or a `sum` of temperatures. The metric is then stored invalid, served by nothing, until the two agree.

A metric keeps its figures until it is applied again, or its Entity is.

**The gesture:** apply each such metric again, `lm metric apply -f <file>`, and read the answer: its definition says
`converted from kg to t`, or the metric is `stored invalid` with the reason. A Process watching it starts a new
baseline. A vital over it compares its thresholds with the converted figure: check them.

#### Apply each Process again to record its units { #apply-each-process-again-to-record-its-units }

**Who is concerned:** every Process applied before the upgrade, on rows or watching a metric
([Change a column's unit](../units-changes.md#change-a-columns-unit)).

A Process now records, at its apply, the unit of each column or measure its conditions compare: its thresholds are
written in it. When that unit changes later, the hub refuses the change, disables the Process or suspends it, and says
why. A Process applied before the upgrade recorded nothing:

- an enabled one on rows is still judged when its Entity changes a unit;
- a disabled one is enabled without being judged;
- one watching a metric is not suspended when the measure's unit changes: its thresholds would read the new unit.

**The gesture:** apply each Process again, unchanged, `lm process apply -f <file>`. It records its units.

#### An Entity column named `_units` or `_display` { #an-entity-column-named-units-or-display }

**Who is concerned:** an Entity that maps a source column to the canonical name `_units` or `_display`.

Both names are now the hub's: `_units` names the units a row could not read, and `_display` holds the figures a
tenant's display converts. An Entity that maps a column to one of them is refused at apply, and a stored one can no
longer be read.

**The gesture:** before you upgrade, search your Entity files for `_units` and `_display` as canonical names. Rename
the column, and apply the Entity. After the upgrade, apply it again with the column renamed.

#### With several hub replicas, stop them, then start the new one { #with-several-hub-replicas-stop-then-start-v1-22 }

**Who is concerned:** a hub run with more than one replica (Helm `hub.replicas` above 1).

While an old replica runs beside the new database:

- it runs an Export that a unit change suspended: it does not read the suspension;
- it applies a Process without recording its units.

**The gesture:** as for v1.21.0, scale to zero, upgrade, then scale back, rather than a rolling update.

### Coming to v1.21.0 { #coming-to-v1-21-0 }

#### A share of a total reads only a measure that adds up { #a-share-reads-only-a-measure-that-adds-up }

**Who is concerned:** a metric whose `across` declares `share`, `pareto` or `preset: abc` over an `avg`, a `min`, a
`max`, a `count_distinct` or a `formula` measure, and a `quantile` over one of them
([Which measure an entry reads](../apps/metrics-across.md#which-measure-an-entry-reads)).

The total of an average or a ratio is no figure. Such an entry is now refused at apply. A metric already stored with
one is no longer computed:

- `lm metric get` shows a `last error:` line, and the Processes that read the metric are suspended;
- that line does not name the reason yet, and `lm metric list` still says `valid`;
- a `quantile` over such a measure keeps its `_share` column until it is applied again.

**The gesture:** look for these entries in your metric files. Apply each metric again, `lm metric apply -f <file>`:
the refusal names the entry and the measure. Read a `sum` or a `count` instead, or rank with `rank` or `quantile`, or
drop the entry.

#### An Entity apply is judged against what watches it { #an-entity-apply-is-judged-against-what-watches-it }

**Who is concerned:** every Entity that an enabled Process on rows or a Workflow watches
([What watches the entity](../entities.md#what-watches-the-entity)).

An Entity apply is refused, `409`, while an enabled Process or Workflow on its view reads a column the view would not
return. This holds for a column the apply drops, and for one already missing: a Process left so before the upgrade
said `observing` and never decided again. Such a watcher now refuses every apply of its Entity, one that changes
nothing included.

- A Process is judged on its `when` lines and the `{column}` they compare with, its bands, its messages, `fields` and
  its key. A Workflow, on its status, key, order and due date columns.
- A Process or Workflow apply, and an enable, are refused over a column the Entity does not hold.
- On a shared Entity, another tenant's watcher never refuses the apply: the apply disables it, and that tenant reads
  why in `lm process list` or `lm workflow list`.

**The gesture:** if an Entity apply answers `409`, keep the column, or apply the Process again without it, or disable
or delete the Process or Workflow it names. After applying a shared Entity from `hubadmin`, ask each tenant to read
`lm process list` and `lm workflow list`.

#### `--wait-evaluated` judges the Processes on the run's table { #wait-evaluated-judges-the-processes-on-the-runs-table }

**Who is concerned:** a script that runs `lm run get --wait-evaluated`, or reads the `EVALUATED` column
([Quickstart](../apps/processes.md#quickstart)).

A run is now judged against the Processes that read its table when it started: a Process on that table, or on an Entity
that fuses it. A Process applied, enabled or disabled on another table changes nothing.

- A run whose table no enabled Process reads exits `1`. Before, it read `yes`.
- A Process on an Entity that only joins the table is not waited for: alone, it leaves the run exiting `1`.
- `EVALUATED` stays `no` while a Process holds the run's rows parked: during its starting point, or the clock's pass.
  The answer may come later than before, never earlier.

**The gesture:** read the exit code in your scripts. On `1`, read the inbox: the run's decisions are there whatever
the answer. Give `--timeout` room for a Process that reads the clock.

#### With several hub replicas, stop them again before you start the new one { #with-several-hub-replicas-stop-them-again }

**Who is concerned:** a hub run with more than one replica (Helm `hub.replicas` above 1).

While an old replica runs beside the new database:

- its metric builds fail: each computed result now names its metric's id, which it does not write;
- its Export deliveries are refused: each waiting delivery now names its Export.

**The gesture:** as for v1.20.0, scale to zero, upgrade, then scale back, rather than a rolling update.

#### Lux reads the doubts already there { #lux-reads-the-doubts-already-there }

**Who is concerned:** a hub that declares vitals ([Vitals and Lux](../apps/lux.md)).

Lux is new. It reads what the hub kept before the upgrade:

- a row of a stream waiting in the dead letters, from any run, keeps that stream `unknown`, until it is replayed or
  discarded;
- a csv run that guessed its file's encoding and wrote rows keeps its stream `unknown`, until the file is read again,
  whole, under a declared `parser.encoding`. The upgrade marks the `Partial` runs whose sentence says so.

The first start reads the run history and the dead letters once, to mark them and to index them. On a large hub, plan
a longer first start.

**The gesture:** before you declare a vital, list what waits, `lm dlq list --connector <name>`. Close it in one
gesture per run or per endpoint: `lm dlq replayed --run <run> --new-run-id <run>` if a later run carried the rows
again, else `lm dlq discard --connector <name> --endpoint <endpoint>`. For a guessed encoding, declare
`parser.encoding`, run `lm endpoint reset-cursor <connector>/<endpoint>`, then run the connector
([Rows read under a guessed encoding](../apps/lux-repairs.md#rows-read-under-a-guessed-encoding)).

**How you know:** `lm status` names each doubt and its source.

#### A read-only role created after the upgrade { #a-read-only-role-created-after-the-upgrade }

**Who is concerned:** you create `lumnik_readonly` yourself, and you create it, or create it again, after the hub
started on v1.21.0.

An Entity with `spans` reads one function with its owner's rights,
[`connector.table_as_of`](../security/rls.md#the-one-call-it-may-make-beyond-its-rights). The upgrade grants it to
`lumnik_readonly` once, if the role exists then. A role created later lacks it: a view, an Export or a question over
such an Entity is refused.

**The gesture:** none when the role already exists at the upgrade. Otherwise, as a superuser:

```sql
GRANT EXECUTE ON FUNCTION connector.table_as_of(regclass) TO lumnik_readonly;
```

**How you know:** the query in [The one call it may make](../security/rls.md#the-one-call-it-may-make-beyond-its-rights)
lists `connector.table_as_of(regclass)`.

### Coming to v1.20.0 { #coming-to-v1-20-0 }

#### Some metrics compute right once applied again { #some-metrics-compute-right-once-applied-again }

**Who is concerned:** a metric whose formula uses `least` or `greatest`, and an `over_time` metric whose
`_disputed` column you read.

- `least(x, 0)` and `greatest(x, 0)` are now empty when `x` is. Before, `greatest(x, 0)` wrote `0` for an unknown
  `x`.
- `_disputed` now counts a row whose period date two sources dispute.

A metric's query is built when it is applied, and an upgrade does not build it again: until you apply the metric
again, it computes as before.

**The gesture:** after the upgrade, apply each of these metrics again, `lm metric apply -f <file>`, or the Entity it
reads, which builds its metrics again.

#### An open decision is kept until it is acked { #an-open-decision-is-kept-until-it-is-acked }

**Who is concerned:** every hub with Processes or Workflows that raise decisions.

An open decision is no longer deleted after the retention period: it waits for its ack. An acked decision is deleted
`lumnik.events.retention-days` after its ack ([The decision inbox](../apps/inbox.md)). A decision stays visible in
the scopes it was born in: changing a Process's scope, or a connector's tags, no longer moves it.

The first start builds an index on the event table, and writes to it wait meanwhile: on a large hub, plan a longer
first start.

**The gesture:** ack the decisions that are done, `lm inbox ack`. Their message and evidence stay until then: read
[GDPR](../security/gdpr.md) if they name people.

#### With several hub replicas, stop them, then start the new one { #with-several-hub-replicas-stop-then-start }

**Who is concerned:** a hub run with more than one replica (Helm `hub.replicas` above 1).

While an old replica runs beside a new one:

- the decisions the old one raises are refused by the new database: they are retried, and it logs errors;
- a connector endpoint created on the old one is not counted in « data as of » until a new replica's run writes its
  table.

**The gesture:** scale to zero, upgrade, then scale back, rather than a rolling update. Create no connector endpoint
during the upgrade.

#### « data as of » counts each source, endpoint by endpoint { #data-as-of-counts-each-source }

**Who is concerned:** every view, metric and decision that shows « data as of »
([What it tells you](../apps/metrics.md#what-data-as-of-tells-you)).

« data as of » is now what the oldest source attests, never when a run ended. Some dates read earlier after the
upgrade, or are absent:

- a day without the expected file no longer moves the date;
- a table written by a disabled endpoint keeps the date that endpoint's runs last attested; a table that no live
  endpoint writes has none;
- a csv source whose encoding the hub guesses is dated by its file, not by its run;
- data that reads a joined metric is as old as that metric's result, and has no date while the metric has none;
- a csv-file source whose file has not changed since before v1.17 has no date until its next file: a file already
  read attests nothing, and runs before v1.17 recorded no coverage.

Each date is true: it is what the sources attest.

**The gesture:** none on the hub. Install the matching `lm`: an older one labels the new date `(last completed run)`.
Declare `parser.encoding` on a csv source whose encoding is guessed.

#### An expected delivery with an empty `zone:` or `on:` is judged { #an-expected-delivery-with-an-empty-zone-or-on-is-judged }

**Who is concerned:** a csv-file connector with `expects:`
([A file that did not come](../connectors/expected-delivery.md#a-file-that-did-not-come-an-expected-delivery)).

A `zone:` or an `on:` written with no value used to pass the apply, and the connector's deliveries were then never
judged, with nothing said. They now mean UTC and every day: from the first check after the upgrade, a missed deadline
opens a decision.

`expects.message` is now checked at apply: a blank one, or one naming another placeholder than `{by}`, `{zone}`,
`{day}` or `{last_file}`, is refused.

**The gesture:** read each `expects:` block. Give `zone:` and `on:` their values, or remove the keys to take the
defaults on purpose, then `lm connector apply -f <file>`.

### Coming to v1.19.0 { #coming-to-v1-19-0 }

#### A row Process decides when a row enters { #a-row-process-decides-when-a-row-enters }

**Who is concerned:** every Process on `data.row.changed`.

A Process on rows now decides when a row **enters** its conditions, once. A row that stays inside
decides nothing more ([Decided on entry](../apps/processes.md#decided-on-entry)).

At its first start, the hub reads each Process's rows once, silently. The rows already inside are its
starting point: they raise no new decision. `lm process list` shows `baselining`, then `observing`.

- **To hear every change of a row**, not only its entry: subscribe a webhook to `data.row.changed`
  ([Outputs](../outputs.md#wire-a-webhook)).
- **A Process on a CSV table** has no key to follow a row by: each changed line is a new row and may
  decide again. Its apply warns. Watch an [Entity](../entities.md) matched on the document's number
  instead, as `docs/apps/demo/processes/10-litige.yaml` does.

**The gesture:** none for most Processes. Re-apply a Process on a CSV table once, read its warning,
and move it to an Entity if a document must decide once.

#### A Workflow's fields show in the inbox { #a-workflows-fields-show-in-the-inbox }

**Who is concerned:** a Workflow that declares `spec.due.fields` or `spec.dormancy.fields`.

A Workflow decision now shows its fields in `lm inbox get` and in the app's Décisions tab
([Reading one decision](../apps/workflows.md#reading-one-decision)). Before, only an email or a
webhook carried them. Every user who holds the Workflow's scope sees them.

**The gesture:** read each Workflow's `fields`. Remove a column a user of that scope should not
read, then `lm workflow apply -f <file>`. The decisions raised before the upgrade keep no fields
in the inbox.

#### After a restore, events keep their order { #after-a-restore-events-keep-their-order }

**Who is concerned:** every installation that restores a backup, on this server or another one.

At its first start after a restore, the hub adapts the restored data by itself: nothing is lost or
delivered twice. The hub log says it once, starting with `This database was restored:`
([Backup and restore](backup-restore.md)).

**The gesture:** restore with the hub stopped, as `restore.sh` does. A log line `The hub cannot
read this PostgreSQL server's identity` means your PostgreSQL does not show the hub which server it
is: the hub then recognises a restore by the database alone.

### Coming to v1.18.0 { #coming-to-v1-18-0 }

#### The database runs PostgreSQL 18 { #postgresql-18 }

**Who is concerned:** every installation. The stack runs PostgreSQL 18; 16 is no longer
supported. A PostgreSQL 16 data directory does not open under 18: its data has to be moved
once.

**Self-host: `deploy/selfhost/up.sh` moves it.** The data now lives in the volume
`<project>_selfhost_pg18`. When `up.sh` finds the 16 volume `<project>_selfhost_pg` and no
moved data, it:

1. stops the stack;
2. opens the 16 volume in a container of its own, with no network;
3. dumps its roles and both databases, the hub's and Keycloak's, into
   `backups/<stamp>-postgres-16/`;
4. creates the 18 database and restores the dumps into it;
5. counts each table's rows on both sides, and starts the hub only when they match.

What it printed on a copy of a stack, under the project name `rh2237`:

```
==> moving the data from PostgreSQL 16 (rh2237_selfhost_pg) to 18 (rh2237_selfhost_pg18); the 16 volume is kept
    pg_dump lumnik -> backups/20261202T200718Z-postgres-16/lumnik.dump
    pg_dump keycloak -> backups/20261202T200718Z-postgres-16/keycloak.dump
    pg_restore lumnik
    lumnik: 440 tables, the same rows as on 16
    pg_restore keycloak
    keycloak: 101 tables, the same rows as on 16
    moved. Once the stack runs as it should: docker volume rm rh2237_selfhost_pg
```

- **The 16 volume is kept.** It is the way back: put the previous release back, and its
  `up.sh` opens that volume again.
- **A count that differs stops `up.sh`** before the hub starts. It prints the tables that differ
  (`<` on 16, `>` on 18) and leaves the 16 volume as it was. Re-running `up.sh` starts the
  move again from the beginning.
- **It takes time and disk space.** The stack is down while it runs. The dumps take about an
  eighth of the database's size: `pg_database_size` reported 1.8 GB for a 230 MB dump.
- **Roles you added yourself** (a reader for your BI tool) come along, with their passwords.

**The gesture:** take a [backup](backup-restore.md) as usual, then run `deploy/selfhost/up.sh`.
Once the hub answers, remove the 16 volume: `docker volume rm <project>_selfhost_pg`.

**Helm, embedded database:** the pod stops with `FATAL: database files are incompatible with
server`. Move the data by hand, with the release's superuser (`postgresql.superuserName`):

1. **Before** `helm upgrade`, dump from the running 16 pod:

    ```bash
    P=<release>-postgres-0
    kubectl exec $P -- pg_dumpall -U lumnik_super --roles-only > roles.sql
    kubectl exec $P -- pg_dump -U lumnik_super -Fc lumnik > lumnik.dump
    kubectl exec $P -- pg_dump -U lumnik_super -Fc keycloak > keycloak.dump   # auth.mode=oidc
    ```

2. Scale the StatefulSet to 0, delete the PVC `data-<release>-postgres-0`, then `helm upgrade`.
   The new pod creates an empty 18 database.
3. Scale the hub and Keycloak Deployments to 0, then restore the roles, then each dump:

    ```bash
    kubectl exec -i $P -- psql -U lumnik_super -d postgres < roles.sql   # "already exists" is expected
    kubectl exec -i $P -- sh -c 'cat > /var/lib/postgresql/data/r.dump' < lumnik.dump
    kubectl exec $P -- sh -c 'cd /var/lib/postgresql/data && dropdb -U lumnik_super --force lumnik &&
      createdb -U lumnik_super lumnik && pg_restore -l r.dump | grep -v " ACL pg_catalog " > r.list &&
      pg_restore -U lumnik_super -d lumnik -L r.list r.dump; rm -f r.dump r.list'
    kubectl exec -i $P -- psql -U lumnik_super -d lumnik < infra/postgres/init/02-extensions.sql
    ```

    For `keycloak.dump`, create the database with `-O keycloak`, then close it to the other roles
    again: a new database lets every role connect.

    ```bash
    kubectl exec $P -- bash /docker-entrypoint-initdb.d/03-keycloak.sh
    ```

    Then scale Keycloak and the hub back up.

**External database:** upgrade it to 18 with your provider's tool. If you use `pg_upgrade`,
note that 18 turns data checksums on by default and lumnik's 16 clusters have none: pass
`--no-data-checksums` to the new cluster's `initdb`. Then run `02-extensions.sql` again, as
the superuser.

### Coming to v1.15.0 { #coming-to-v1-15-0 }

#### An Entity over several sources reads faster once re-applied { #an-entity-over-several-sources-reads-faster-once-re-applied }

A re-applied Entity reads faster. Every value and every `_conflicts` entry stays the same, in the
same order.

- **How much faster depends on the disputes.** Measured on two sources and a million keys, a read
  takes about a third of the time when most keys agree, and a little less time when every key
  disagrees.
- **An Entity applied before this release** keeps its old view. Its answers are the same, at the
  old speed, until you re-apply it.
- **Re-applying an Entity recompiles its metrics,** as any apply does. A `materialize: true`
  metric over it rebuilds.
- **A shared Entity** is re-applied as `hubadmin`, and on a hub with several tenants only
  `lm_superadmin` applies an Entity: see [who changes a shared entity](#an-entity-a-view-or-an-app-belongs-to-the-tenant-that-applied-it)
  and [who writes entities](#on-a-hub-with-several-tenants-lm-superadmin-writes-entities-views-and-apps).

**The gesture:** after the upgrade, re-apply each Entity: `lm entity apply -f <file>`.

#### A REST endpoint sends its declared method, GET or POST { #a-rest-endpoint-sends-its-declared-method }

**Who is concerned:** a REST endpoint whose `method` is not `GET`. It sends the method it
declares, where it read with GET until this release.

- **An endpoint declared `PUT`, `PATCH` or `DELETE` is refused.** `lm validate` and `lm apply`
  refuse the manifest. An endpoint already on the hub stops at its next run, before anything is
  sent: `endpoint method must be GET or POST: a read never sends another`. Set `method: GET`
  (it was what the source received) and apply again.
- **An endpoint declared `POST` now sends POST.** If the source answers GET only, the run now
  fails with the source's status. Set `method: GET` and apply again.
- **A POST endpoint must only read.** It is sent on every run and every page, and again after a
  timeout or a `5xx`. Never point it at a POST that creates, sends or changes something.

#### A unique index over accented columns now holds for every tenant { #a-unique-index-over-accented-columns-now-holds-for-every-tenant }

A connector declares `indexes:` with `unique: true`. When its columns carry accents (`Libellé`,
`Référence`) and their names are long, two tenants writing to the same table shared one index
name. The second tenant got no unique index, and nothing said so: it could hold two rows with the
same values.

- **The upgrade repairs it.** Each tenant gets its own unique index. Nothing to do.
- **A tenant that never declared the index may get one too.** The hub does not record which tenant
  declared it, so it gives it to every tenant of the table. If such a tenant's run then fails on a
  duplicate, drop that tenant's index.
- **A tenant that already holds duplicates gets no index.** The upgrade log names the tenant, the
  table and the columns, and ends with the command that makes the index:

    ```text
    WARNING:  V102 (#2131): tenant 11 already holds two rows with one ("Libellé", "Désignation", "Référence") in connector.t_scenario_legacy_sud_a, so its unique index t_scenario_legacy_sud_a_uidx_Libellé_Désignat_f1a753136297_11 was not made; remove the duplicates, then run: CREATE UNIQUE INDEX "t_scenario_legacy_sud_a_uidx_Libellé_Désignat_f1a753136297_11" ON connector.t_scenario_legacy_sud_a ("Libellé", "Désignation", "Référence") WHERE tenant_id = 11;
    ```

    Remove that tenant's duplicate rows, then run the command with `psql` as the database owner.
    A new run of the connector does not make the index.

### Coming to v1.14.0 { #coming-to-v1-14-0 }

#### S3 connects without a proxy { #s3-connects-without-a-proxy }

**Who is concerned:** a hub that reaches its S3 stores through a proxy, set with
`-Dhttps.proxyHost` or `-Dhttp.proxyHost`.

**What you see:** S3 sources and exports connect to the store directly. Where the network allows
only the proxy, their runs fail with a connection timeout.

**The gesture:** open the route from the hub to the store. The hub checks the store's address at
every connection, so it cannot go through a proxy that picks the address itself.

**Also concerned:** a hub with `lumnik.outbound.allow-private=false` (the Helm default) that
reaches AWS S3 through a VPC endpoint with private DNS. The bucket's name resolves to a private
address, and its runs fail: `the host resolves to a private address, which this hub refuses`.
Reach S3 by its public address: drop the private DNS for S3, or route the hub to the public
endpoint.

`lumnik.outbound.allow-private=true` (Helm: `--set outbound.allowPrivate=true`) also works, but it
is a decision for the whole hub. It opens the private networks to every address a tenant
chooses: every connector, export and webhook, not S3 only.

#### S3 without `endpoint` goes to AWS { #s3-without-endpoint-goes-to-aws }

**Who is concerned:** a hub that sends S3 sources to MinIO, or to another store, through
`AWS_ENDPOINT_URL`, `AWS_ENDPOINT_URL_S3` or a profile's `endpoint_url`.

**What you see:** an S3 source or export with no `endpoint:` goes to AWS. Its runs fail, because
AWS does not know the key.

**The gesture, before upgrading:** write the store's address in each S3 transport and export:

```yaml
transport:
  kind: s3
  endpoint: http://minio:9000
```

#### A JDBC URL takes only the listed parameters { #a-jdbc-url-takes-only-the-listed-parameters }

A JDBC URL now takes only the parameters listed in
[Where the hub connects](../security/outbound-addresses.md#a-jdbc-url). Any other is refused by
name. The source does not connect, and its runs fail:

```
the hub cannot tell where this URL connects: it sets sslcert, which the hub does not take
```

- **PostgreSQL:** `sslcert`, `sslkey`, `sslrootcert`, `sslfactory` and the Kerberos settings name
  the hub's own files or tickets. `sslmode=verify-ca`, `verify-full` and `ssl=true` alone are
  refused too: they read a CA from the hub's files.
- **Oracle:** TCPS is refused for now: the driver would use the hub's own certificates. Connect
  over TCP, or wait for certificates from `lm secret`. The SSL settings are refused too, even over
  TCP: `ssl_server_dn_match`, `ssl_server_cert_dn`, and `SECURITY` in a descriptor. Remove them.
  A wallet, a token or a proxy is refused, in the URL or in a descriptor. So is a
  descriptor keyword outside the list, and a `?` inside a descriptor.
- **The hub presents no client certificate any more.** A server that requires one refuses the
  connection.
- **`lm validate` and `lm apply` refuse such a URL** with the same reason.

**The gesture:** remove the refused parameter. For an encrypted PostgreSQL connection, write
`sslmode=require`. The traffic stays encrypted, but the hub no longer checks the server's
certificate: someone on the network path could pose as the database. If you relied on
`verify-full`, keep the source on a network you trust until the hub can take a CA of yours.

#### `lm` sends no token over plain http to another machine { #lm-sends-no-token-over-plain-http-to-another-machine }

`lm` now refuses to send a token, a refresh token or a login over `http://` to a host that is not
this machine. `localhost`, `127.0.0.1` and names under `.localhost` or `.test` are unchanged.

```text
Error: refusing to send your token to http://hub.example.com:8080 in clear text: use https (the TLS proxy), or allow this context: lm config set-context prod --allow-insecure-http
```

**The gesture:** put the hub behind https ([the TLS proxy](../deploy.md#one-https-origin-the-tls-proxy)), then
point the context at it. On a network you trust, allow the context instead:
`lm config set-context prod --allow-insecure-http`. `--allow-insecure-http=false` takes it back.
`LUMNIK_ALLOW_HTTP=1` allows a single run.

`lm login` now checks the issuer that Keycloak names. Behind the TLS proxy, a context on
`http://localhost:8180/realms/lumnik` is refused there. Point it at the proxy's issuer:
`lm config set-context <name> --oidc-issuer https://erp.example.com/realms/lumnik`.

### Coming to v1.13.0 { #coming-to-v1-13-0 }

#### The TLS proxy serves the lumnik realm only { #the-tls-proxy-serves-the-lumnik-realm-only }

The TLS proxy passed every Keycloak realm, `master` included: anyone reaching it could try the
admin's password on `master`'s token endpoint. It now passes the `lumnik` realm only (`/realms/lumnik` and
`/realms/lumnik/*`); any other realm answers `404`.

- **Nothing changes for users, `lm` or the PWA:** they sign in on `lumnik`.
- **The Keycloak admin console** stays on `http://localhost:8180`, or an SSH tunnel to it, as
  before.

**The gesture:** re-run `./deploy/selfhost/up.sh`. It reloads the proxy and says so:

```text
    TLS façade: Caddyfile reloaded
```

#### Keycloak runs in production mode on PostgreSQL { #keycloak-runs-in-production-mode-on-postgresql }

The self-host Keycloak ran in development mode, with its realms in a file of its own. It now runs
in production mode, version 26.8.2, and keeps its realms in the stack's PostgreSQL, in a database
named `keycloak`.

- **`up.sh` moves your realm** at its first run: the `lumnik` realm, its users, their passwords
  and their attributes. It says so:

    ```text
    ==> moving Keycloak's realm from its H2 file to PostgreSQL (the volume lumnik_selfhost_kc is kept)
        realm lumnik moved, with its users and their passwords; every session ends: sign in again (lm login)
    ```

- **Every session ends.** Sign in again: `lm login`, and in the PWA.
- **The `master` realm starts anew.** Its admin is `KEYCLOAK_ADMIN` / `KEYCLOAK_ADMIN_PASSWORD`
  from `.env`. A change you made by hand in `master` is not moved.
- **The old file stays**, in the volume `<folder>_selfhost_kc`. Nothing uses it any more. Once the
  new Keycloak has served for a while, remove it: `docker volume rm lumnik_selfhost_kc`.
- **If that file changes, `up.sh` moves it again**, over the realm in PostgreSQL: restoring an
  older snapshot into the volume does that. What you changed in Keycloak since is lost.
- **Keycloak hands out `http://localhost:8180` addresses only.** A port you opened to other
  devices no longer signs them in: put the [TLS proxy](../deploy.md#one-https-origin-the-tls-proxy) in front.
- **A backup now holds `keycloak.dump`.** `restore.sh` refuses a snapshot taken before this
  release: [Backup & Restore](backup-restore.md#troubleshooting).
- **If the move fails, Keycloak does not start**, and nothing else changed. The message says why
  and how to see more.

**The gesture:** re-run `./deploy/selfhost/up.sh`, then `lm login`.

**Helm, with the bundled Keycloak (`auth.mode=oidc`):** Keycloak runs in production mode too, and
keeps its realm in the release's PostgreSQL. Its first start imports the realm ConfigMap; from then
on, restarting Keycloak no longer re-reads it. Users and changes made in the console stay.

1. Refresh the two ConfigMaps from this release: the realm, and the PostgreSQL init scripts.

    ```bash
    kubectl create configmap lumnik-kc-realm --from-file=infra/keycloak/lumnik-realm.json \
      --dry-run=client -o yaml | kubectl apply -f -
    kubectl create configmap lumnik-pg-init --from-file=infra/postgres/init/ \
      --dry-run=client -o yaml | kubectl apply -f -
    ```

2. Add a password for Keycloak's database role to your secrets: `secrets.keycloakDbPassword`
   (`openssl rand -base64 32`), or the key `KEYCLOAK_DB_PASSWORD` of a sealed Secret.
3. `helm upgrade`. Keycloak waits for its database:
   `kubectl logs deploy/<release>-keycloak -c wait-for-database` says `waiting for the keycloak database`.
4. Create that database. With the bundled PostgreSQL:

    ```bash
    kubectl exec <release>-postgres-0 -- bash /docker-entrypoint-initdb.d/03-keycloak.sh
    ```

    With your own PostgreSQL, run `infra/postgres/init/03-keycloak.sh` as its superuser, with
    `KEYCLOAK_DB_PASSWORD` set to the same password.

Keycloak then starts and imports the realm. Every session ends: sign in again. A password set
since Keycloak's last restart, by `up.sh` or in the console, is not carried over: set it again.

- **Set `keycloak.hostname`** to Keycloak's public origin, on a deployment others reach. Without
  it, the links in Keycloak's emails follow the `Host` a request sends.
- **A later change to the bundled realm comes with its own gesture.** Refreshing the realm
  ConfigMap no longer changes a running realm.

#### The public clients take no password { #the-public-clients-take-no-password }

`lm-cli` no longer takes a password, like `lumnik-spa` before it. Nobody who reaches the token
endpoint can try passwords there.

- **`lm login` is unchanged:** it uses the device flow.
- **An `lm` context first signed in by password** keeps working until its session ends. Then
  run `lm login`.
- **A script or a `curl` that minted a token by password** now gets
  `{"error":"unauthorized_client"}`. Use `lm token`: it prints the token of your `lm login`
  session, renewed when it is about to expire.

    ```bash
    curl -H "Authorization: Bearer $(lm token)" http://localhost:8080/api/platform/health
    ```

- **Postman:** a *Bearer Token* set from `lm token`, as in
  [Test the API](../recipes/test-the-api.md#the-same-thing-in-postman).
- **Self-host:** `./deploy/selfhost/up.sh` closes the password grant on both clients of an
  existing realm. It says so:

    ```text
      lm-cli: password grant now closed
    ```

- **Helm:** Keycloak keeps its realm in the release's database, and imports the realm file into an
  empty one only: a new ConfigMap or a restart changes nothing. Close the grant in the Keycloak admin
  console, realm `lumnik`: **Clients** → `lm-cli` → **Settings** → **Capability config**, untick
  **Direct access grants**, **Save**. Do the same for `lumnik-spa`.
- **`lm token` comes with `lm` 1.10.0.** Update `lm` first.

**The gesture:** update `lm`; re-run `up.sh` (self-host) or untick the two clients' grant in the
console (Helm); then replace each password mint in your scripts with `lm token`.

#### An access token lives 5 minutes { #an-access-token-lives-5-minutes }

The bundled realm's access tokens now live 5 minutes, not an hour. A role, a scope or an account
you disable in Keycloak stops within 5 minutes, even when the hub checks tokens locally.

- **The PWA and `lm` renew by themselves**, before a call. A phone that slept wakes into the app,
  unless it slept longer than the sign-in session's idle time (30 minutes): then it asks to sign in.
- **A token you pass yourself is never renewed:** `lm --token` or `LUMNIK_TOKEN` in a CI job, a
  token minted for `curl` or Postman. It lasts 5 minutes: mint another on `401`, or let `lm login`
  hold the session.
- **Self-host:** `./deploy/selfhost/up.sh` brings an existing realm's tokens to 5 minutes, and
  keeps a shorter value you chose. It says so:

    ```text
      access tokens: now 5 minutes (were 3600 s)
    ```

- **Helm:** Keycloak keeps its realm in the release's database, and imports the realm file into an
  empty one only: a new ConfigMap or a restart changes nothing. Set it in the Keycloak admin
  console, realm `lumnik`: **Realm settings** → **Tokens** → **Access Token Lifespan** = 5 minutes,
  **Save**. Keep a shorter value if you chose one.

**The gesture:** self-host, re-run `up.sh`; Helm, the setting above. Then mint the tokens your
scripts pin more often.

#### The Helm chart's pods run with fewer rights { #the-helm-charts-pods-run-with-fewer-rights }

- **Every pod mounts no service-account token and runs under the runtime's seccomp profile.** Every
  container drops its Linux capabilities and gains no right. Every pod but PostgreSQL runs as a
  non-root user. PostgreSQL's start still prepares its data as root, with five capabilities, then
  drops to its own user: your data is untouched.
- **The hub and PostgreSQL cannot change their own files.** The hub writes in `/tmp` only, an
  `emptyDir` of `hub.tmpSizeLimit` (8 GiB). Raise it if a connector reads a larger file.
- **The bundled PostgreSQL answers the hub only**, and the search cluster answers the hub only.
  Neither opens a connection out. A NetworkPolicy refuses any other traffic into the release's pods;
  the hub and Keycloak stay reachable on their ports.
- **Keycloak, PostgreSQL and the search cluster have a memory limit:** `keycloak.resources`,
  `postgresql.resources`, `search.cluster.resources`.

**The gesture:** `helm upgrade` as usual. Then list what of yours reaches the release's pods from
another pod: it is now refused.

- A backup job or pgAdmin on the bundled PostgreSQL.
- OpenSearch Dashboards or a snapshot job on the search cluster.
- A Prometheus scraping Keycloak.
- A Prometheus scraping the hub's metrics: name it in `hub.managementFrom` instead
  ([Scraping with Prometheus](observability.md#scraping-with-prometheus)).

Add a NetworkPolicy that lets that pod in, or run the tool with `kubectl exec` in the target pod.

#### The self-host containers run with fewer rights { #the-self-host-containers-run-with-fewer-rights }

- **The hub, Postgres, Keycloak, the TLS façade and Mailpit gain no right they did not start
  with**, and each one drops its Linux capabilities. Postgres keeps the five its start needs. The
  TLS façade keeps the right to listen on 80 and 443. The search cluster (`--search-cluster`) is
  not hardened yet.
- **The hub, Postgres, the TLS façade and Mailpit cannot change their own files.** The hub writes
  in `/tmp` only. `/tmp` is now a volume, `selfhost_hub_tmp`: a downloaded CSV stays on disk.
- **A file copied into the hub outside `/tmp` is refused:**
  `Error response from daemon: container rootfs is marked read-only`.

**The gesture:** re-run `up.sh`. A `LUMNIK_CSV_LOCAL_ROOT` on a volume you mount keeps working. One
you filled with `docker compose cp` outside `/tmp` does not: put it under `/tmp`, as in the
[CSV guide](../connectors/csv.md), copy the files again, then
`lm endpoint reset-cursor <connector>/<endpoint>`.

### Coming to v1.12.0 { #coming-to-v1-12-0 }

#### A connector's inline credentials are no longer served back { #inline-credentials-are-no-longer-served-back }

A manifest may write a credential in plain text instead of naming a secret: jdbc's `password`, a
`password=` in its URL, REST's `auth.token_value`, a credential header's `value`, the password in a
`base_url`. The hub stores it in the connector's config, and returned it whole to every read of
the connector or its endpoints. It now returns `<redacted>` in its place, `%3Credacted%3E` inside a
URL or an endpoint's path.

- **Sending a config back as you read it keeps the stored value**: `<redacted>` stands for it.
- **A new value replaces it**, as before.
- **`<redacted>` where nothing is stored**, or inside a value whose rest changed, is refused:
  write the value itself.
- **A changed address takes no stored credential**: change `base_url`, `url`, `token_url` or a
  host, and write the credentials again with it.

**The gesture:** none. Prefer naming a secret (`password_env`, `token_env`, `value_env`), stored
with `lm secret set`: then nothing of the credential is in the connector at all.

#### Health and metrics moved to port 9000 { #health-and-metrics-moved-to-port-9000 }

The hub answered `/q/health`, `/q/metrics`, `/q/openapi` and `/q/swagger-ui` on 8080, without a
token, and the TLS proxy forwarded them. They now answer on the hub's management port, 9000, which
nothing routes.

- **On 8080 they answer 404**, and so does the TLS proxy, for any `/q/*`.
- **The selfhost healthcheck and the Helm probes** read port 9000 by themselves.
- **Swagger UI** runs only on a hub started in dev mode.
- **`./deploy/selfhost/health.sh`** prints the health, as `curl localhost:8080/q/health` did.

**The gesture:**

- **A Prometheus job** scraping `<hub>:8080/q/metrics`: point it at `hub:9000/q/metrics` from inside
  the hub's network ([observability](observability.md#scraping-with-prometheus)).
- **A monitor** reading `/q/health` from outside: read it from inside instead, or use
  `GET /api/platform/health` with an `lm_integrator` token.
- **Postman's import by URL**: save the spec from inside the container
  ([Test the API](../recipes/test-the-api.md#import-the-whole-api)).
- **Do not publish 9000**, and do not give it a Service or a route.

#### Two tenants on one table name see only their own columns { #two-tenants-on-one-table-name-see-only-their-own-columns }

Two tenants that ingest the same source write one hub table. Now each one sees only the columns its own data brought.

- **In Ask,** "show everything" shows your columns only. A column you did not bring is answered as a column that
  does not exist.
- **In an entity,** naming another tenant's column is refused, as a column that does not exist.
- **A few rare question shapes** are refused in Ask: `I won't run this: the query names '<table>' in a way I cannot
  check against this scope's columns. Ask again, naming the columns you want.` Ask again,
  naming the columns you want.
- **Tables ingested before this release** may still show another tenant's columns to a tenant. The hub cannot tell
  them apart from the tenant's own, so it leaves them. No command sets a tenant's columns by hand yet.

**The gesture:** none. To keep two tenants fully apart, give each connector its own target table
([Two tenants, one table name](../security/rls.md#two-tenants-one-table-name)).

#### An entity, a view or an app belongs to the tenant that applied it { #an-entity-a-view-or-an-app-belongs-to-the-tenant-that-applied-it }

Each tenant sees only the entities, views and apps applied for it.

- **One tenant:** nothing changes. Your entities, views and apps stay yours.
- **Several tenants:** what you applied before is shared. Every tenant sees it. Change it as `hubadmin`.
- **Always shared:** the built-in apps, `clients` and `stock`.
- **To share one with every tenant:** apply it as `hubadmin`. That needs `lm_superadmin`, on top of the command's
  usual role. The bundled `hubadmin` has `lm_superadmin`; give it `lm_integrator` to apply a view or an app.
- **`lm rag reindex` as `hubadmin`** also needs `lm_superadmin`.
- **A name is unique on the hub.** If another tenant uses it, choose another:

  ```text
  409 {"error":"this name is already taken on this hub: choose another"}
  ```

- **Another tenant's entity, view or app** answers `404`. Ask does not see its entities.
- **The default app:** a tenant can have its own, with `default: true`. Without one, it opens the shared default.

**The gesture:** with one tenant, none. With several, change a shared entity, view or app as `hubadmin`.

#### On a hub with several tenants, `lm_superadmin` writes entities, views and apps { #on-a-hub-with-several-tenants-lm-superadmin-writes-entities-views-and-apps }

With several tenants, only `lm_superadmin` applies and deletes entities, views and apps.

- **One tenant: nothing changes.** `lm_admin` and `lm_integrator` apply and delete as before.
- **Several tenants: only `lm_superadmin` writes them.** That is `lm entity apply` and `delete`, `lm view apply` and
  `delete`, `lm app apply` and `delete`, and `lm rag reindex`. Anyone else gets:

  ```text
  403 {"error":"deployment-wide: this hub serves several tenants, and entities, views, apps and the platform corpus are written by lm_superadmin only"}
  ```

- **When it starts:** with the first tenant you create besides the bundled ones, or at once with
  `LUMNIK_TENANCY=multi`, the Helm default ([the rule](../security/role-management.md#on-a-hub-with-several-tenants)).

**The gesture:** with several tenants, give `lm_superadmin` to the integrator who applies them, in the tenant they
serve, beside the roles they hold ([Make someone superadmin](../security/identity-admin.md#make-someone-admin-integrator-superadmin)).
A view is checked against that tenant's data, so the bundled `hubadmin`, in its own tenant, is not the account for it.
With your own IdP, create the role and grant it.

#### The bundled Keycloak realm is stricter { #the-bundled-keycloak-realm-is-stricter }

A user could rewrite their own `tenant_id` from their account page once *Unmanaged attributes* was
**Enabled**. New installs get the stricter realm.

**An existing self-host install keeps its realm:** Keycloak imports the realm file once.

- **Run `./deploy/selfhost/up.sh`.** It declares `tenant_id` and `user_id` admin-only on your
  realm, and turns an **Enabled** *Unmanaged attributes* into **Admin can edit**. Your users keep
  their values. It says so:

    ```text
      tenant_id and user_id: now admin-only (the user profile declares them)
    ```

- **Helm:** Keycloak keeps its realm in the release's database, and imports the realm file into an
  empty one only. In the console, realm **lumnik**, **Realm settings → User profile**: give
  `tenant_id` and `user_id` (create them if absent) the permissions *view* and *edit* for **admin**
  only; then **Realm settings → General → Unmanaged attributes:** **Admin can edit**.
- **The rest is yours to set,** in the console (`http://localhost:8180`, realm **lumnik**):
    - **Realm settings → Events:** user events saved, expiring after 30 days; admin events saved,
      without representation.
    - **Authentication → Policies → Password policy:** Minimum length **12**, Not username, Not
      email.

What changes:

- **The PWA's client takes no password.** `up.sh` closes it, with `lm-cli`'s
  ([The public clients take no password](#the-public-clients-take-no-password)).

#### The hub checks the address it connects to { #the-hub-judges-the-address-it-connects-to }

A source, a webhook or an export no longer reaches the cloud metadata address, nor `localhost`.
What is refused, and the settings: [Where the hub connects](../security/outbound-addresses.md).

- **A source or a webhook on `localhost` or `127.0.0.1` fails.** Nothing is sent:
  `the host resolves to a loopback address, which this hub refuses (lumnik.outbound.allow-loopback)`.
  - **The gesture, on a hub run next to its source:** set `LUMNIK_OUTBOUND_ALLOW_LOOPBACK=true` in
    the hub's environment, then recreate the hub ([the settings](../security/outbound-addresses.md#the-settings)).
  - **In a container,** `localhost` is the container. Point the source at its host name instead.
- **On Helm, private addresses are refused too.** A source inside the cluster, such as
  `kubernetes.default.svc`, needs the chart value `outbound.allowPrivate=true`.
- **An Oracle connector named by a TNS alias fails:** `the hub cannot tell where this URL connects:
  it reads as a TNS alias`. So does an LDAP URL or a URL naming `TNS_ADMIN`.
  - **The gesture:** write the host into the URL (`jdbc:oracle:thin:@//erp-db:1521/ERP`), then
    `lm apply` the manifest.
- **A PostgreSQL URL with a `service=` parameter fails** the same way. Write the host into the URL.
- **A JDBC test or discovery answers `400` with the reason** when the address is refused. On a
  PostgreSQL server that never answers, it gives up within about 12 s.
- **A webhook test or replay no longer shows the receiver's body.** A failed delivery reads
  `HTTP 500` alone, those stored before too. Read the body in the receiver's own log.
- **A REST response over 64 MiB fails the run.** For a source that cannot page, raise
  `LUMNIK_OUTBOUND_MAX_RESPONSE_MB`.
- **Why:** a webhook test handed back whatever any address answered, the cloud metadata included.

#### A connector reads only the secrets whose scopes it carries { #a-connector-reads-only-the-secrets-whose-scopes-it-carries }

A connector reads a secret only when it carries every scope of the secret. An export reads it only
when the secret's one scope is the export's scope. Every secret stored before this release has no
scope: it keeps serving the connectors without scopes, and no other.

- **A run of a connector with scopes fails**, naming the secret and the connector's scopes:
  `secret ERP_PASSWORD does not serve scope ventes: lm secret scope ERP_PASSWORD SCOPES replaces the scopes it serves`.
  Nothing was sent: the check runs before any request leaves the hub.
- **So does an export run, and a one-shot `lm source csv` ingest from S3 or SFTP.** Such an ingest
  always has a scope: `--scope`, or `system` when none is given.
- **The gesture:** give each secret the scopes of the connectors that name it. The value does not
  change, and you do not type it again.

    ```bash
    grep -rlE '_env: *ERP_PASSWORD' manifests/ | xargs grep -h 'scopes:'   # the scopes that name it
    lm secret scope ERP_PASSWORD ventes
    lm secret list                                                       # the SCOPES column
    ```

- **One secret named by connectors of different scopes** (`ventes` and `achats`): give it to one
  scope, and store a copy for the other. Point that scope's connectors at the copy.

    ```bash
    lm secret set ERP_PASSWORD_ACHATS        # the same value
    lm secret scope ERP_PASSWORD_ACHATS achats
    ```

    Scoping it `ventes,achats` serves neither: it then serves only connectors carrying both.

- **Why:** a scope-bound integrator may write connectors in its own scopes. It could name any secret
  of the tenant in one, point it at its own server, and receive the value.

#### A declared index is per tenant { #a-declared-index-is-per-tenant }

An index declared under `indexes:` (csv-file, jdbc-generic) now starts with `tenant_id`. A
`connector.t_*` table is shared by every tenant ingesting under that name, so a unique index on
`code` alone let one tenant's key refuse another tenant's row.

- **The upgrade rebuilds the existing declared indexes**, under their own names, as
  `(tenant_id, <their columns>)`. Until it finishes, the tables that carry one take no writes, and
  the disk holds both copies of each index: on large tables this lengthens the upgrade. Reads go on
  until the last moment.
- **With several hub replicas, stop the runs while the upgrade applies.** An older replica writing
  to a table at that moment can make it fail, and a table it creates then gets an index of the old
  shape.
- **`unique` now means unique within a tenant.** No existing row can break the new index.
- **A declared index the upgrade cannot rebuild is left as it was, and named.** That is one a
  constraint or a foreign key holds, or one your database administrator set up for replication or
  on another disk. The upgrade log names each one in a warning that ends `rebuild it by hand with
  tenant_id first`. Do so, with `tenant_id` as its first column. An index you built yourself in another shape is left as it is, without a warning.

#### A REST target is a table under ext or connector { #a-rest-target-is-a-table-under-ext-or-connector }

An endpoint's `target.table` is `ext.<name>`, or `connector.<name>` for an Entity to fuse it.
The hub writes that table as its own database owner, so any other schema is refused.

- **`lm apply` refuses another schema, or a bare name**, at `spec.endpoints[i].target.table`:
  `must be ext.<name> or connector.<name>`. A connector stored before this release fails its runs
  with `target.table must be ext.<name> or connector.<name> (…): <its table>`. A save that carries
  its config is refused until the target is renamed.
- **A run refuses an existing table the hub did not make**, before it changes anything in it:
  `connector.connector is not a table this hub's writer made: name a new one under ext or connector as target.table`.
- **The gesture:** name the target under `ext`, then `lm apply -f` again. The table is created at
  the next run; the rows of the old one are not moved. A table the hub made under another schema
  (`public.<name>` for a bare name) is neither purged nor dropped with its connector: drop it by hand.

#### The hub writes only the REST tables it made { #the-hub-writes-only-the-rest-tables-it-made }

A REST endpoint and a one-shot csv write their rows into a table under `ext` or `connector`. The
hub now keeps the list of the tables it made. A run writes only into a table on that list. Purging
an endpoint and deleting a connector touch only those tables too.

- **The upgrade lists the tables the hub already made.** Nothing to do for them.
- **A run refuses any other existing table**, before it changes anything in it:
  `ext.orders is not a table this hub's writer made: name a new one under ext or connector as target.table`.
- **The hub repairs its own tables.** After each restart, the first run on a table puts back what
  keeps each tenant's rows apart and what lets Ask read them, if something was removed by hand.
- **A run refuses a table where someone added an access rule by hand.** Such a rule can show a
  tenant the rows of another:
  `ext.orders carries the policy see_all, which the hub did not make and which widens what each tenant sees: drop it to write here again`.
- **A table is created complete, or not at all.** If its creation fails, the run fails and leaves
  no table. The next run creates it again.
- **The first run on a table after a restart may start late:** it waits for the runs already
  writing into that table. So does a run that adds a promoted column. The other runs do not wait.
- **With several hub replicas, stop the runs and the connector deletes while the upgrade applies.**
  An older replica does not keep the list: a table it creates then is refused afterwards.

**The gesture:**

- **For a refused access rule:** remove it as the database owner, then run again:
  `DROP POLICY see_all ON ext.orders;`
- **For a table the hub made that is not on the list** (restored by hand, or created by an older
  replica during the upgrade): add it as the database owner, then run again. No `lm` command does
  this: it is one SQL line. Use the name `\dt ext.*` shows: Postgres cuts names at 63 characters.
  `INSERT INTO connector.hybrid_table (table_schema, table_name) VALUES ('ext', 'orders');`

#### A hook override carries no code { #a-hook-override-carries-no-code }

A tenant admin could store a Kotlin script as a hook override, and the hub ran it in its own process. It no longer
does: the hub runs the operator's scripts only, and an override only switches a hook on or off for its tenant.

- **`POST /api/platform/hooks/overrides` is refused** (`400`, `a hook override carries no code`). Switch a hook with
  `POST /api/platform/hooks/{hookId}/toggle`.
- **The upgrade clears the scripts already stored.** Export them before upgrading. A hook's code is now its
  module's: the script declared in the module's manifest (`handler: { type: kotlin, script: … }`), built into the
  hub. No command or setting brings an exported one back: it runs again only in a hub image you build yourself,
  with the script in a module's manifest. The hooks directory serves connector mapping scripts only, not lifecycle
  hooks.

    ```bash
    docker compose -f docker-compose.selfhost.yml exec -T postgres sh -c 'psql -U "${POSTGRES_USER:-lumnik}" -d "${POSTGRES_DB:-lumnik}" -c \
      "SELECT tenant_id, hook_id, script_content FROM core.hook_tenant_override WHERE script_content IS NOT NULL"'
    ```

- **The hook endpoints refuse a caller bound to a `scope:*` role**, as the webhook and notification endpoints do, and list
  the caller's tenant's hooks only.

#### A secret name resolves in `lm secret` only { #a-secret-name-resolves-in-lm-secret-only }

A manifest's `*_env` key — `password_env`, `token_env`, `key_env`, `brokers_env`… — names an
`lm secret` entry of the connector's tenant. So does SOAP's `{{env:NAME}}`. The hub's environment is
no longer read: it holds the hub's own passwords, and any tenant could name one.

- **A name only the hub's environment held fails the run**, naming it:
  `password_env 'ERP_DB_PASSWORD' is not in lm secret`.
- **The gesture:** put each value in the tenant that uses it, under the same name. The manifest
  does not change.

    ```bash
    grep -rhoE '[a-z_]+_env: *[A-Za-z0-9_-]+' manifests/ | sort -u   # the names your manifests use
    lm secret set ERP_DB_PASSWORD                                     # prompts; what you type is not shown
    ```

    On the self-host stack, a value kept in `.env`:
    `grep '^ERP_DB_PASSWORD=' .env | cut -d= -f2- | lm secret set ERP_DB_PASSWORD -`.

- **S3 without `access_key_env` / `secret_key_env`** reads the `lm secret` entries
  `AWS_ACCESS_KEY_ID` and `AWS_SECRET_ACCESS_KEY`. The hub's own AWS credentials are never used.
- **Event Hubs:** re-apply the manifest (`lm apply`). The preset now writes its fixed username,
  `$ConnectionString`, as itself: no secret to set for it.
- **A JVM property (`-DNAME=…`) is not read either.**

#### The local transport reads one folder { #the-local-transport-reads-one-folder }

- **A `csv-file` connector with `transport.kind: local`** reads its tenant's folder of
  `LUMNIK_CSV_LOCAL_ROOT` only: `<root>/<tenant id>`. Its `path` is relative to that folder; an
  absolute one is refused at `lm apply`, and fails the run of a connector stored before. Unset — the
  default — every run fails:
  `the local transport is off on this hub` ([CSV § Local](../connectors/csv.md#local-the-hubs-disk-not-yours)).
- **The gesture:** set `LUMNIK_CSV_LOCAL_ROOT`, then recreate the hub as in step 3: `deploy/selfhost/up.sh`
  (add `--build` for a stack run from source), or `helm upgrade` with it in `hub.extraEnv`. A plain
  restart keeps the old environment. Move each tenant's files into
  `<root>/<tenant id>/`. Rewrite each `path` relative to it (`/imports/*.csv` → `imports/*.csv`),
  `lm apply` the manifest, then start its endpoint from the first file again: the stored position
  names the old path. Until its path is rewritten, such a connector is also refused when saved through
  `lm connector apply` or the TUI.

    ```bash
    lm endpoint reset-cursor orders-drop/default
    ```

- **`lm csv ingest ./file.csv` is unchanged.** Its endpoint no longer reads a path of the hub's disk: a
  request naming one is a `400` (`a local ingest is the uploaded file`).

#### A hub started by hand refuses the published defaults { #a-hub-started-by-hand-refuses-the-published-defaults }

This is for a hub you start yourself: `docker run` of the image, or the jar. The self-host stack and
the Helm chart set every value already: nothing changes for them.

The hub no longer starts on a default this repository publishes. It names each setting and its
variable, never the value:

```text
lumnik refuses to start on a published default:
```

followed by one line per setting:

- the crypto key: set `LUMNIK_CRYPTO_SECRET_KEY` (`openssl rand -base64 32`);
- the three database passwords: `LUMNIK_APP_DB_PASSWORD`, `LUMNIK_ADMIN_DB_PASSWORD`,
  `LUMNIK_READONLY_DB_PASSWORD`, in the hub and in PostgreSQL;
- `lumnik.security.dev-bypass`, which checks no token: turn it off;
- `LUMNIK_TENANCY=single`: set `auto` or `multi`.

**The gesture:** set your own key and your own passwords. A hub in dev mode keeps its defaults.

#### An Entity reads connector tables only, within their scopes { #an-entity-reads-connector-tables-only-within-their-scopes }

An Entity's `sources[].table` and `joins[].table` are checked when you apply it.

- **A table no connector writes is refused:**
  `source table <name> is not a table a connector writes: an Entity fuses connector.t_<name> tables, the REST targets the hub made under connector, and other Entities' views`.
- **An Entity over another Entity's view** declares only scopes that view has. Otherwise its readers
  would read the other Entity without holding its scopes.
- **An Entity over a view whose Entity is not applied yet** answers `409`: apply that Entity first.
- **A caller with a `scope:*` role** applies an Entity only when every connector writing its tables
  carries every scope the Entity declares.
- **A connector cannot drop a scope an Entity reading its tables needs**: not by its tags, nor by
  re-applying its manifest. Its first write into such a table is refused the same way.
- **Entities applied before this release** keep serving until they are re-applied.

**The gesture:** re-apply your Entities after the upgrade, to see a refusal now rather than at the
next rebuild. For a scope refusal, align the Entity's `scopes:` with the connectors that write its
tables.

#### A caller with a scope role is refused the tenant-wide work { #a-caller-with-a-scope-role-is-refused-the-tenant-wide-work }

Some work acts on the whole tenant: secrets, users and roles, organisations, tenants, hooks, event
dead letters, `lm rag reindex`, SCIM tokens. A caller holding a `scope:*` role is now refused it,
whatever tenant the URL names:

```text
403 {"error":"scope not granted"}
```

A caller with no `scope:*` role is unchanged. `lm hook list` now needs `lm_admin`, like the other
hook commands, and lists your tenant's hooks only.

**The gesture:** do this work as an admin with no `scope:*` role.

#### Ask stays closed until the read-only role is hardened { #ask-stays-closed-until-the-read-only-role-is-hardened }

Ask runs the model's SQL as a read-only database role. That role must not be able to switch tenant.
A superuser file takes those rights from it, and Ask stays closed until it has run. Everything else
works meanwhile.

- **Nothing to do** on self-host (`deploy/selfhost/up.sh`) and on Helm with `LUMNIK_PG_MODE=external`:
  each start runs the file.
- **Run it once** on Helm with the bundled database, on the dev `docker-compose.yml`, or on a
  PostgreSQL you run yourself:

    ```bash
    psql -U <superuser> -d lumnik -f infra/postgres/init/02-extensions.sql
    ```

- **Until then, a question answers `503`:**
  `analytic ask is unavailable: the readonly database role is not hardened`. Ask opens by itself
  once the file has run, without a restart.
- **From 1.14.0 the file also takes sleeps, notify and large objects** from the role. Run it again
  where the hub does not: Ask answers `503` until then, and the hub's log names what the role still
  holds: `Ask is closed: the readonly role still holds …`.
- **The file now also stops the role writing a logical message to the write-ahead log (WAL)**,
  which can fill the disk shared by every tenant. Same gesture: run it again where the hub does
  not, and Ask opens by itself.
- **A query of Ask stops after 5 seconds**, and a result over 16 MB is refused:
  `The result of this query is too large to read. Ask for fewer rows or shorter columns.`
- **A backup role that is not a superuser** needs `set_config` back for `pg_dump`:
  `GRANT EXECUTE ON FUNCTION pg_catalog.set_config(text,text,boolean) TO <backup role>;`
- **A table you create by hand under `connector`** is no longer readable by Ask on its own. Grant it:
  `GRANT SELECT ON connector.<table> TO lumnik_readonly;`
- **Ask refuses a name that starts with `pg_`,** a string written `E'…'` or `U&'…'`, and a name written `U&"…"`. The model
  rarely writes them; when it does, the question answers `I couldn't translate that into a safe
  query.` Ask again in other words. A table or column named `pg_…` cannot be read by Ask: rename it.

More: [What the read-only role cannot call](../security/rls.md#what-the-read-only-role-cannot-call).

#### A rate limit is per user, under a tenant ceiling { #a-rate-limit-is-per-user-under-a-tenant-ceiling }

- **Each user has their own budget.** One busy user no longer gets the whole tenant refused.
- **Each tenant has a ceiling:** the limit × `LUMNIK_RATELIMIT_TENANT_FACTOR` (5; `0` switches it off).
- **Probing sources has its own limit**, 60 per minute: the JDBC test, discover and add, the REST
  probe and the OpenAPI import (`LUMNIK_RATELIMIT_SOURCE_PROBE_RPM`).
- **SCIM has its own limit**, 600 per minute (`LUMNIK_RATELIMIT_SCIM_RPM`). Raise it for a first sync
  of thousands of users.
- A refused call answers `429` with `rate limit exceeded` and a `Retry-After` header.

**The gesture:** a script that probes sources in a loop may now meet `429`. Slow it down, or raise
the limit.

#### The self-host stack: HSTS on request, three more settings read { #the-self-host-stack-hsts-on-request-three-more-settings-read }

- **HSTS comes from the TLS façade only, and only when you ask:** `LUMNIK_TLS_HSTS=true`. Use it for
  a public name with a real certificate; leave it off on a LAN name or `localhost`.
- **`OIDC_SUBJECT_CLAIM`, `LUMNIK_AUTH_VERIFY_WITH_IDP` and
  `LUMNIK_CONNECTOR_MAX_CONCURRENT_SCHEDULED_RUNS` are now read from `.env`.** A value you set there
  was ignored: it now takes effect.
- **`./deploy/selfhost/backup.sh` writes files readable by their owner only.** If another account
  ships `backups/`, let that account run the backup itself.

**The gesture:** read your `.env` for those three settings, then re-run `up.sh`.

### Coming to v1.10.0 { #coming-to-v1-10-0 }

#### A REST header reference must resolve { #a-rest-header-reference-must-resolve }

A REST connector header declared with `value_env` now reads like the auth fields: the `lm secret`
entry first, then the hub's environment ([REST § request headers](../connectors/rest.md#request-headers)).

- **A name that resolves nowhere fails the run**, `lm source rest test` and `lm source rest probe`:
  `Header X-Client-Id unavailable (env=CLIENT_ID)`. Before, the header was dropped and the request
  went out without it. Store the value (`lm secret set CLIENT_ID`), or remove the header from the
  manifest if the source does not need it.
- **An `lm secret` entry now outranks an environment variable of the same name** for a header. If
  both exist with different values, the secret's value is sent: remove the one you do not want.

### Coming to v1.9.0 { #coming-to-v1-9-0 }

#### Subscriptions are tenant-wide

Webhooks and email rules are refused to an admin bound to any `scope:*` role — see
[Outputs](../outputs.md). Ones a bound admin created earlier keep firing. A tenant-wide admin lists
them and removes what nobody owns:

```
$ lm notify list
ID    EVENTS            RECIPIENT        TEMPLATE            ENABLED
1000  decision.*        adv@example.com  decision-alert      true
1001  data.row.changed  ops@example.com  event-notification  true
$ lm integration list
ID    NAME            URL                        EVENTS                      ENABLED
1000  ops-automation  https://hooks.example.com  decision.*,connector.run.*  true
$ lm notify rm 1001
removed: 1001
$ lm notify list
ID    EVENTS      RECIPIENT        TEMPLATE        ENABLED
1000  decision.*  adv@example.com  decision-alert  true
```

A webhook goes the same way: `lm integration rm <ID>`.

#### One local csv file is the table's state { #one-local-csv-file-is-now-the-tables-state }

A `csv-file` connector whose local `path` names one file (no `*` or `?`) removes the rows the file
no longer holds — see [CSV § full refresh](../connectors/csv.md#one-file-is-the-table-full-refresh).
Before the upgrade, the table kept every older version of a changed row. The first run that reads
the file after upgrading counts those older versions as removed. A file is read again only once
it changes. Later runs count only the rows the file lost. On that first run:

- up to 30 % of the table: they are removed;
- beyond 30 %: the run fails, removes nothing and names the counts;
- to keep them, point the connector at a folder (`*.csv`); to let them go, set
  `refresh.max_removed: off` for that run, then remove the line.

#### A jdbc table holds one row per key { #a-jdbc-table-now-holds-one-row-per-key }

A `jdbc-generic` table holds one row per `pk_columns` value
([JDBC § one row per key](../connectors/jdbc.md#one-row-per-key-a-changed-row-replaces-its-version)).
The first run after upgrading keeps the newest row per key and removes the older versions, even
when it reads nothing new:

```
$ lm connector run demo-invoices
run scheduled: 13629016-e970-4a1a-92b7-aed86627f3f8
$ lm run get 13629016
ID        CONNECTOR      ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED
13629016  demo-invoices  invoices  Completed  0   0    0        0             2026-10-18 13:49  2026-10-18 13:49
• 2 row(s) removed — the source no longer holds them
```

If one earlier run read the same key twice with two different values, the run fails naming
`pk_columns` and removes nothing. Declare the source table's whole primary key, apply, run again.

## Running from source

```bash
git pull
make -C lm install                 # installs lm into ~/.local/bin (keep it on your PATH)
./deploy/selfhost/up.sh --build    # rebuilds and restarts the hub
```

Your data is kept; migrations run at the hub's next boot. On a TLS-proxy install, `up.sh` keeps
the proxy.

## Roll back

There is no down-migration. Rolling back is restoring the backup taken in step 1; writes made
since are lost.

1. Set `LUMNIK_VERSION` in `.env` back to the previous release.
2. `deploy/selfhost/up.sh`: the hub comes back on the previous image.
3. `deploy/selfhost/restore.sh backups/<UTC-stamp>`: the database as it was before the upgrade.

## If the boot fails mid-migration

**`deadlock detected` after a start you stopped?** Start the hub again. The migration of the start before was still running in
PostgreSQL. Nothing is lost, and there is nothing to restore.

For any other failure:

The migration stops at the failing version; later migrations do not touch your data, and the hub
does not become healthy.

1. Save the log: `docker compose -f docker-compose.selfhost.yml logs hub > hub-upgrade.log`.
2. Need service back now? [Roll back](#roll-back).
3. Report the failing version: the last `Migrating schema … to version …` line in the log.

## Changing the public address

Do not change the hub's public address during an upgrade: every user would log in as a new one.
[Keep the same public address](../security/byo-idp.md#keep-the-same-public-address).
