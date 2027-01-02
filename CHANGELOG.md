# Changelog — lumnik (open edition)

The open edition is a projection of the lumnik monorepo, republished per release. Version numbers
are aligned with it from v1.4.0 on: open-edition `vX.Y.Z` is the projection of monorepo `vX.Y.Z`.
Releases 1.1–1.3 existed upstream and were never published here — absent, not withdrawn.

This file lists only what ships in this repository. Closed modules (the RAG store, the langchain4j
binding, the Kafka connector, SCIM) are not part of it, and changes to them do not appear here.

## v1.29.0 — 2027-01-02

Fixes: the last part of what we found by playing the documentation on a real hub. A view gives one tenant, whoever reads it. What can
never arrive is said when you ask for it. A corrected file is computed at once. A cancel works with several hubs. Two database
migrations. `lm` 1.25.0.
Read **Before you upgrade** first: the upgrade guide (`docs/operations/upgrade.md`) has each gesture.

### Before you upgrade
- **If a tool reads `connector.v_*` or `connector.metric_*` as `lumnik_admin`,** make it run `SET app.current_tenant = '1'` first, with
  your tenant id. Without it, the views give no row.
- **If a connector archives its files in the folder it reads,** give it another archive folder. It stops archiving until then.
- **Look at your mail rules** with `lm notify list`. A rule with two addresses never sent a mail: add one rule per address.
- **If an entity has a column name over 63 bytes,** shorten it: its next `lm apply` is refused.
- **Install the new `lm` with the hub.**

### Added
- **The hub says how many views are left to bring up to date** after the upgrade, `views` in `GET /api/platform/health`.
- **A page to start from** on users, roles and scopes.

### Changed
- **The views give the rows of one tenant,** the one the connection names, to `lumnik_admin` too.
- **A mail rule takes one address.**
- **The table of a CSV or JDBC connector, or an entity column, over 63 bytes** is refused, with the field to change.
- **A workflow's `dormancy.after`** takes nine digits at most.

### Fixed
- **A mail rule or a webhook on an event that does not exist** warns when you add it.
- **A full refresh that was refused** fails again when its file is gone. It ended `Completed`.
- **SOAP and XML sources** read a last-page flag written `1` or `0`, and a list with no row.
- **`lm run cancel` works with several hubs** on one database.
- **After a failed computation, a corrected file is computed at once.** It waited up to an hour.
- **On a source of one file,** `lm run accept-loss` on the last run is enough.
- **A figure too large to compute** says so.
- **Applying a disabled process or workflow** says that it is still off.
- **On S3, a cut at the end of an upload** no longer ends in `collision` when the file is the run's own. Give the account `s3:GetObject`.
- **A start after an interrupted upgrade** waits for the migration left running. It stopped on `deadlock detected`.
- **`lm rag reindex`** fails and says that this edition has no AI module. It answered yes and did nothing.

### Documentation
- The sentences we found wrong are corrected, with real terminals.

## v1.28.0 — 2027-01-01

Fixes: the third part of what we found by playing the documentation on a real hub. A hub started with the wrong key says which one. A
table taken out of a manifest is read no more. A cancelled run stops its query at the source. An answer is read in the encoding it
names. Two database migrations. `lm` 1.24.0.
Read **Before you upgrade** first: the upgrade guide (`docs/operations/upgrade.md`) has each gesture.

### Before you upgrade
- **Start the new version with the `.env` you have.** The hub remembers the secret it resolves customers with, and resolves nothing under
  another one.
- **Read the warnings of your next `lm apply`.** A table or an endpoint your manifest no longer names stops there. Its rows stay.
- **If a date at the source now comes with a time,** the run stops and says how to change the table. The hours were lost until now.
- **If a REST, XML or SOAP source answers in another encoding than UTF-8** without naming it, its runs now fail. Ask its owner to add the
  `charset`.
- **If an entity reads a span of another entity,** declare the span on the entity that needs it: its next `lm apply` is refused.
- **With Helm, upgrade with `--reset-then-reuse-values`,** no longer `--reuse-values`. It needs Helm 3.14.
- **If you wrote a JDBC provider,** implement `notPageable`.
- **Install the new `lm` with the hub.**

### Added
- **`lm csv ingest --encoding`,** for a DOS file whose accents come out wrong.
- **The hub names the key that is not the right one,** in its log at startup and in `GET /api/platform/health`.

### Changed
- **`down.sh` stops everything:** the TLS proxy, Search and the services of your own override files. `--volumes` resets the project named
  in `.env`.
- **A connector with every endpoint off** refuses a run asked by hand.
- **A PostgreSQL source that goes down** is reported after up to 12 seconds, where it was 5.

### Fixed
- **A cancelled run stops its query** on PostgreSQL, within a second or two.
- **A refused login, an unknown database and a violated `unique` index** say what is wrong.
- **`money`, `citext`, `enum` and dates before Christ** are read. A key the hub cannot go on from is refused by its name.
- **REST, XML and SOAP answers** are read in the encoding they name.
- **`lm csv ingest`** says the columns it leaves out, and warns when it is not sure of the encoding. A new load under a name over 63
  characters is refused.
- **An entity with a `NaN` is readable.** `infinity`, old dates and times without a zone read as the database holds them.
- **A first process applied while a run is writing** knows that run's rows.
- **A process whose joined metric is invalid** says so, in `lm process list` and `lm status`.
- **In the app,** a filter says the unit it compares in, numbers follow your locale with every digit, and a hub that is down is no longer
  told as offline.
- **In the TUI,** a key never acts on a row you did not choose, and a list that is cut says so.

### Security
- **`lm`** takes a version of `golang.org/x/text` that no longer loops on an invalid input.

### Documentation
- The pages on JDBC, REST, CSV and keys show each case with a real terminal.

## v1.27.0 — 2026-12-31

Fixes: the second part of what we found by playing the documentation on a real hub. In a folder, the most recent file wins. What left
its source leaves the figures. A filter finds what you type. A tenant can be paused, and comes back. Seven database migrations, and
one for identity. `lm` 1.23.0.
Read **Before you upgrade** first: the upgrade guide (`docs/operations/upgrade.md`) has each gesture.

### Before you upgrade
- **Look for the tenants you deactivated in the past.** They are really paused after the upgrade. The guide gives the two commands to
  list them and bring one back.
- **If a connector reads a folder,** copy its files with their own date (`cp -p`, `rsync -t`, `scp -p`). The file modified last wins.
- **Run `lm entity resolve NAME` once** for each entity with a `resolution:`. It frees the rows deleted from their source.
- **If an SFTP or S3 folder missed files with an old date,** run `lm endpoint reset-cursor` on it.
- **Apply again a metric with a `where`** on a padded code, a date or a decimal.
- **If a script calls `lm csv ingest`,** know that it now ends in error when no file matches.
- **Install the new `lm` with the hub.**

### Added
- **A tenant can be paused and brought back.** Nothing runs, nothing leaves and nothing is lost meanwhile.
- **A user archived by mistake** can be brought back.

### Changed
- **In a folder of files, the row of the most recent file wins,** whole. Each row says which file it comes from.
- **`lm apply` warns** when a changed mapping, key or name meets a table that already holds rows, and gives the gesture.
- **A connector may write another one's table** only if it carries all its scopes.
- **A whole number too big for its column** widens it, as a decimal does.
- **"Next" refuses,** instead of skipping rows, when the last row of the page has moved.
- **The app** writes small figures as they are, keeps its ages true, and announces new decisions without moving the list.

### Fixed
- **A remote folder** reads a new file whatever its date, and tries again every file it could not archive.
- **`lm csv ingest` from SFTP or S3** says why the source failed.
- **A tenant can delete its connector** while another tenant uses a table of the same name.
- **A row deleted from its source** no longer holds a place among the resolved identities.
- **A process starts from a new reference** when its entity reads other columns, or when the connector of its table is deleted.
- **Filters** compare padded codes, dates and `infinity` by value. A record opens by a date or a decimal.
- **A schedule moved to an hour already past** waits for its next time, for a connector and for an export.
- **No scheduled job starts** before the hub has finished starting.

### Documentation
- The pages on folders, identities and processes show each case with a real terminal.

## v1.26.0 — 2026-12-30

Fixes: we played the documentation on a real hub, and this release corrects the first part of what did not hold. A read goes to
the source's last row. A decision or a delivery is no longer lost without a word. A figure is dated by the file it holds. The image
runs on ARM. Two database migrations. `lm` 1.22.0.
Read **Before you upgrade** first: the upgrade guide (`docs/operations/upgrade.md`) has each gesture.

### Before you upgrade
- **Look for `YYYY`, `DD` and `hh` in the `format-date` of your exports.** They wrote wrong dates. Such an export now fails, and the
  message gives the letter to write. The files already sent with them are wrong.
- **Behind the TLS proxy, run `./deploy/selfhost/up.sh` once,** so that the app can sign in at your address.
- **Stop applying manifests right after a run until each has been applied once.** The first apply after the upgrade still starts
  the processes on a joined metric again.
- **Read again the tables with `real` or `double precision` columns.** Their numbers were rounded, and stay so until then.
- **Join the customers already cut in two** by two sources run together. The guide gives the three commands.
- **If a REST source is read with `offset`,** look at its first run: one more request is sent, and a source that ignores the offset
  now fails and says what to declare.
- **If `parser.escape` is set,** quote the values that hold a separator: it escapes the quote and itself only.
- **Expect some old due alerts** at the first sweep: they had been lost.
- **Install the new `lm` with the hub.**

### Added
- **The image runs on ARM:** Macs with Apple silicon, Graviton, Raspberry Pi.
- **`lm export list` and `lm status` count the documents that failed** and were not delivered since.
- **`restore.sh --sent-up-to`,** to restore on another machine without giving a number twice.

### Changed
- **A connector pointed at another source reads it from the start,** and `lm apply` says so. It kept the position of the old one,
  and read nothing.
- **An older file put back is dated as what it is.** The figure, `lm status` and the app say that an older export is back.
- **After a restore, the numbers of events and of metric results go on past those already sent.** They become 14 digits long.
- **`parse-number` refuses `(-5)`.** It read 5.
- **Several rows of one document with the same due date** raise one alert.

### Fixed
- **A file replaced while it is read** no longer loses its first rows.
- **A second run of a large local file** no longer hangs, and can be cancelled.
- **`real` and `double precision` values** land with all their digits.
- **A REST source that caps its page size** is read to its last row. An error it answers with a `200` fails the run.
- **Two sources run at the same time** no longer cut a customer in two.
- **Applying the same manifests right after a run** loses no decision.
- **A row removed from one source** can raise the decision that the other sources call for.
- **No due alert is lost** past 1,000 late rows, or for a status with a tab around it.
- **A delivery cut short by a restart of the hub** leaves again by itself.
- **Behind https, the app signs in.**
- **In `lm ui`, `^R` and `^D`** do their gesture again, and the header says when the hub is down.
- **A database created by this edition** is opened by lumnik Pro.

### Security
- **A PostgreSQL address with a password in it** is no longer written in the hub's log when it cannot be read.

### Documentation
- Erasing a person's data: the order that works. The three keys to back up. What lumnik never writes, and what you choose.

## v1.25.0 — 2026-12-29

A figure says what it leaves out: a row without a key, a unit nobody knows. A CSV loaded by hand can update its rows. A key that
an API writes back no longer ends up in your tables. One tenant's silent sources no longer stop the others. The documentation
opens each page on its first success. Five database migrations. `lm` 1.21.0.
Read **Before you upgrade** first: the upgrade guide (`docs/operations/upgrade.md`) has each gesture.

### Before you upgrade
- **A confirmed figure may no longer be,** and a figure can go down. Rows without a key, or with a key made only of spaces, are
  left out, counted and shown. Correct the source, or accept them on the entity.
- **Stop the old hub, then start the new one.** The first start can be longer when two connectors write the same large table.
- **An API key sent in the URL may be in your database,** if the source repeats it in its answers. The upgrade does not clean the
  past. The guide says when to change the key.
- **From v1.22 or older, with a CSV hook that writes a `java.sql` date or time:** go through v1.24 first.
- **A JDBC view with an empty key now fails its run,** and the message names the column. It read nothing more, and said
  `Completed`.
- **A script that calls `lm data row`** must read the rows another way: the command is gone.
- **A script that reads the words of `lm status`:** four messages changed. Read the codes instead.
- **Install the new `lm` with the hub.**

### Added
- **`lm csv ingest --key COLUMN`** updates the rows of an earlier load instead of adding them beside the old ones.
- **`lm status`, `lm metric get` and the app count what an entity left out** of a figure. `rows_without_key: accepted` says such
  rows are ordinary in a source.
- **On a hub with several tenants, one place is kept for the others** among the scheduled runs.

### Changed
- **A row that two connectors write belongs to the last one that changed it.** `lm connector delete` and `lm endpoint purge`
  remove that connector's rows, and no other.
- **Deleting an entity disables the processes and workflows on it,** and their list says why. Enable them again yourself.
- **A workflow applied on another table starts again** from nothing. It kept what it had seen on the first one.
- **`lm status` says what to do** in the message itself.
- **`enrich-context` with `${now}` is warned about:** it makes every row a new one at each read.

### Fixed
- **A missing file is not confirmed** because its `expects` was changed, or its connector resumed.
- **An API key or a token that the source writes back** is hidden from the test sample, and no longer reaches the rows or the
  saved position.
- **A next page whose link repeats the key** is followed.
- **A large CSV is waited for up to 30 minutes.** `lm` gave up after 30 seconds while the hub went on.
- **Two tenants loading the same new name at once** get the right types.
- **`infinity` in a PostgreSQL `timestamp` column** is read.
- **In the app, two questions sent close together** each get their answer, and a record sheet stays on the one you opened.
- **About ten kinds of odd values** are refused with the reason. They answered an internal error.
- **A process that reads the clock** reads less at each pass on a large entity.

### Removed
- **`lm data row`.** It found no row of a connector.

### Documentation
- Processes, exports, workflows, entities, units, CSV and REST: one subject per page. The links you kept still work.

## v1.24.1 — 2026-12-27

Fixes only. What lumnik dropped or passed over in silence, it now refuses or says. A file, an answer or a webhook target
that goes wrong no longer costs the others. One database migration. `lm` 1.20.1.
Read **Before you upgrade** first: the upgrade guide (`docs/operations/upgrade.md`) has each gesture.

### Before you upgrade
- **Look at the hub's memory.** In the image and the Helm chart, the hub now uses up to 60 % of its container's memory for
  data, where it used 25 %. If you set `JAVA_TOOL_OPTIONS` yourself, read the guide.
- **One manifest per file.** A file that holds several, separated by `---`, is refused. Only the first one was applied.
- **Write `true` and `false`** in a `kind: Workflow` and a `kind: App`, and lists as lists. `yes` is refused; it was left
  out, and nothing said so.
- **Webhooks still waiting after 90 days are dropped,** unsent. `LUMNIK_WEBHOOKS_DELIVERY_RETENTION_DAYS` changes it.
- **A script on `lm conflicts list`** may now exit 1: an entity could not be read, and is named.
- **Install the new `lm` with the hub.** The runs that wait and the webhooks that wait need it.

### Changed
- **A hub out of memory stops and is started again,** instead of going on with errors.
- **Large REST answers take turns.** A run that waits is shown as `Running (waits its turn)`.
- **A CSV row longer than 16 million characters fails the run,** which names its line. Most often a quote is opened there
  and never closed. The rows before it are loaded, and the file stays where it is.
- **A webhook target that does not answer rests:** 60 seconds, then up to 10 minutes. Its events wait, in order.
- **`lm integration list` shows what waits:** how many events, since when, and when the oldest is dropped.
- **An integration switched off keeps the events already waiting,** and sends them when it is switched on again.
- **`lm` refuses a blank selector,** such as `--endpoint ""` from a shell variable that is not set. It took more than you
  asked.

### Fixed
- **A CSV separated by `;` whose values hold commas** is read with the right separator.
- **A PostgreSQL table with an array or an `xml` column** is read.
- **An entity that another one reads** can be applied again and deleted. When that would break the other one, the message
  says so and nothing changes.
- **One webhook target that hangs** no longer delays the others.
- **In the app, an open decision never leaves the Décisions tab** before it is treated.
- **In the app, long codes keep all their digits.**
- **`lm conflicts list` no longer says there is none** when an entity could not be read.

### Security
- **A manifest made of thousands of nested brackets** is refused at once. It kept the hub busy for 20 seconds.

## v1.24.0 — 2026-12-26

A value that reads wrong is refused or said, never stored as another one. A figure counts an unknown as unknown, and
cuts its dates in your time zone. A failure says what happened in plain words. A dropped connection, a silent source or a
stopped run no longer leaves a wrong table or a stuck run. A backup is whole or absent. The business user reads Lux in the
app, in a tab « État ». No database migration. `lm` 1.20.0.
Read **Before you upgrade** first: the upgrade guide (`docs/operations/upgrade.md`) has each gesture.

### Before you upgrade
- **Check the backups you already have.** One cut short by a full disk may look like a good one. The guide gives the
  command.
- **Look for names such as `SociÃ©tÃ©`** in a table loaded from a CSV with no `parser.encoding`. The rows stored keep
  their wrong letters until you load the file again.
- **Look for missing rows** if an SFTP or S3 connection dropped during a long CSV file. Put a fresh copy of the file in
  the source folder.
- **Apply your metrics again once,** `lm metric apply -f <file>`, when they filter on a date, use `over_time`, or read a
  unit you named after loading rows. Until then they keep their old figures.
- **Load again the tables that lost rows or zeros.** `lm csv ingest` kept one row per value of the first column, and read
  `01000` as `1000`. Delete the load, then load the file again.
- **Some CSV files that passed are refused:** a header that gives two columns one name, or that lacks a column your mapping
  or an entity reads. The message says which. For a column a file may come without, use `parser.optional_columns`.
- **Dead letters or empty cells may appear** where a date or a number was read wrong: `31/02/2026`, or `12.5` when you
  declared a comma.
- **A process may stop** if its entity or its connector is no longer in its scope. `lm process list` says why.
- **A tool of yours on the live event stream** must open it again every 5 minutes.
- **Scripts that read a failure's text:** a run's message gives a status or a code, no longer the source's answer. A
  dead letter names a local file as its manifest does, no longer by its full path.
- **An app that lists no tabs gets « État »** when its scope holds a vital. To leave it out, list the tabs you want in
  `spec.tabs`.
- **Install the new `lm` with the hub.** The exports under `lm status` and the hints need it.

### Added
- **A tab « État » in the app.** One card per vital: is the figure good, and can its data be trusted. It names no
  source and no file. Its name in `spec.tabs` is `state`.
- **The exports that need a hand, under `lm status`:** one on hold, one that cannot start, one whose last run failed.
  `lm status --check` and `-o json` do not change. `lm export list` says a failed last run too.
- **An alert when events stop moving.** Three gauges on the management port tell when processes, exports, webhooks and
  emails no longer receive events: `lumnik_event_consumer_lag_seconds`, `lumnik_events_held` and
  `lumnik_events_check_age_seconds`.
- **The next step under an error.** `lm` prints the hub's hint on a line of its own, and so does the TUI.

### Changed
- **`lm csv ingest` keeps every row,** and tells the rows read, written and in the table apart.
- **`lm csv ingest` keeps the zeros of a code,** and looks at every row to choose a column's type.
- **A date in a metric's filter starts at midnight in the entity's time zone,** as its months do.
- **A week with sales and no amount is unknown** in `over_time`: the mean and the class are empty. It counted 0.
- **The live event stream** ends with the caller's token, and carries on where it stopped: no event is lost.
- **A failed run says its cause in plain words.** A REST, GraphQL or SOAP source is named by its status or a standard
  code. To read what it answered, run `lm source rest test <connector> -o json` and look at `sample`: it holds up to
  2,000 characters. A message that reads `an internal step failed` has its cause in the hub's log.
- **A manifest that does not parse** is refused by its line. A typo in a Connector manifest answers `400`, where it
  answered `500`.
- **A Kotlin hook that does not compile** is named by its script, line and column. The full report is in the hub's log.
- **An email that could not be sent** reads `unexpected failure`, or `render: failed on this event` when its template
  fails.
- **When `lm` cannot read an answer,** it names the request and says what to do. `-v` adds the detail for a bug report.

### Fixed
- **A CSV run stopped in the middle of a file** no longer leaves each row twice.
- **A JDBC row saved late,** or at the same instant as the last one read, is no longer missed.
- **A source that never answers** no longer keeps its run for ever, nor the scheduled runs behind it.
- **A unit you name converts the rows already loaded,** and the metrics over them are computed again.
- **Accents far from the start of a CSV file.** A UTF-8 file is read as UTF-8 wherever its first accent is.
- **A connection that drops during a long SFTP or S3 file** fails the run, and the next run reads the rest. The file was
  archived or deleted with its end unread.
- **The first load of a large JDBC table with a key** no longer slows down as the table grows.
- **`backup.sh` keeps whole backups only.** A failed one leaves nothing behind and exits with an error.
- **`restore.sh` that fails leaves the data you had.** It needs room on the disk for a second copy while it runs.
- **A schema card that cannot be read** answers `409` and says what to do. Several pages answered `500`.
- **On a phone, the tab bar** no longer covers the end of a long list.

### Security
- **A process no longer decides in a scope its table has left.** Workflows and period closes stop too.
- **Every refused call leaves a line in the log,** never the token. A flood is counted instead of filling the disk.
- **An open event stream no longer outlives its token.**
- **A failed run no longer shows the source's answer,** which can hold business data.
- **Runs and dead letters no longer show the server's folders.**

## v1.23.0 — 2026-12-24

The hub runs on Java 25 and Quarkus 3.40 LTS. A manifest value the YAML readers read apart is refused, by line and
key, and `lm` sends what is written. A row's hash reads every digit of a timestamp and of a time, and a JDBC watermark
resumes in its own type. A write whose events cannot be decided fails instead of landing silent rows. Lux says when a
result needs recomputing because a coverage moved or a joined metric has a new definition, and a vital reads a delay
between two dates. No database migration. `lm` 1.19.0. Read **Before you upgrade** first: the upgrade guide
(`docs/operations/upgrade.md`) has each gesture.

### Before you upgrade
- **Quote each manifest value the readers read apart, before you apply it again:** an unquoted number with a leading
  zero (`010`), a leading dot (`.5`), a `+`, a `_` or a `0x` prefix; `True`, `~`, `Null` and their kin; an alias
  (`*name`) or a merge key (`<<`). The hub and `lm` now refuse them, by line and key. A manifest already applied keeps
  working.
- **Reset the cursor of a JDBC connector whose watermark is a number, a date or a time of day** and is not the table's
  primary key: `lm endpoint reset-cursor <connector>/<endpoint>`. Its runs failed from the second chunk.
- **A table read again gets its corrected row hash.** A table with a key needs nothing. A table without one may hold a
  row twice: the run's warning names it.
- **Bring a column named `_row_hash_form_one` under another name.** The name is now the hub's: a run whose rows
  carry it is refused.
- **Build from source on Java 25.** A host build, or a jar started by hand, needs it. `up.sh --build` builds in Docker
  and needs nothing.
- **Install the new `lm` with the hub.** Its refusals before sending, the dates it sends as written and who closed a
  dead letter need it.
- **Readers of the JSON and of `lm status`:** a metric's rows write an instant in UTC to the microsecond
  (`2026-08-01T10:00:00.123456Z`); a `jsonb`, `json`, `interval`, `inet` or array cell is a string; a dead letter
  carries `resolvedBy`; a `User` audit row carries `archivedAt` and `deletedAt`. `lm status` says
  `result needs recomputing` where it said `new data since the result, not computed yet`.
- **A Process fan-out given up before the upgrade** keeps no dead letter: its rows are not taken up again.
- **The compose file no longer passes `RAG_EMBEDDING_DIM`.** It set nothing; remove it from `.env` if you set it.

### Added
- **A vital over two dates.** A metric with `durations` is read when each has `open: empty`: the share of the orders
  delivered after their promise, for instance. One with `open: coverage` is refused, naming it.
- **Who closed a dead letter.** `lm dlq get` ends its `Resolution:` line with `by user <id>`, the TUI's `:dlq` detail
  has a `resolution:` line, and its JSON carries `resolvedBy`.

### Changed
- **Java 25 and Quarkus 3.40 LTS.** The image runs on Java 25, the sources are at release 25. Quarkus 3.40 is supported
  until 2027-09-30. A `.kt` hook compiles under Kotlin 2.4's K2, and its compile error names its line in its own file.
- **A value the YAML readers read apart is refused** at apply, and by `lm` before it sends. The refusal names the line
  and the key, never the value.
- **`lm` sends what is written:** a date as its text, a number past Go's types unrounded. `.inf` and `.nan` are refused
  by line and key.
- **A metric's rows** write an instant as a view does, in UTC to the microsecond, and a date as its day.
- **Two currencies never convert,** and the refusal says what to do instead.
- **A row whose hash alone changed** raises no `data.row.changed` on a full refresh or a REST endpoint. The run counts
  it as `hash_only_migrations`. This transition is removed in v1.25.
- **`lm status` says `result needs recomputing`** for any change beneath a figure: new data, a moved coverage or a
  joined metric's new definition.
- **A hooks manifest's failed `not`** names the hook and the broken rule.

### Fixed
- **A row's hash reads every digit** of a timestamp, and a date hashes the same in every JVM zone. A PostgreSQL `time`
  or `timetz` keeps every digit, in the hash and in the stored text; `24:00` is no longer stored as midnight.
- **A JDBC watermark** on a number, a date or a time of day no longer fails from the second chunk. A key keeps every
  digit between the run's ceiling, the rows, the cursor and the resume.
- **A `jsonb`, `json`, `interval` or `inet` cell** is served as its text: the app's record detail showed
  `[object Object]`. An array cell no longer answers `500`.
- **A pause and a resume keep a missed delivery** judged before them. Lux said `attested`.
- **Lux says `result.behind`** beneath a joined metric cut at a coverage once that coverage owes it a build, and on a
  joined metric serving the result of its older definition. It confirmed both on content alone.
- **A write whose event subscriptions cannot be read fails,** instead of landing rows with no `data.row.changed`. The
  run is `Failed`; the one-shot CSV door answers `503`.
- **Two runs publishing a full refresh at once** on a busy pool no longer land their rows without `data.row.changed`.
- **A Process that cannot be looked up for an Entity's event** keeps the event as a dead letter, and its replay does the
  work.
- **A Process fan-out given up** after its last failed page keeps a dead letter, and its replay takes the rows up again.
- **A one-shot CSV ingest** commits its connector before its first batch: a load that fails halfway leaves rows
  `lm connector delete` finds, and a delete during a load waits for the batch being written, then stops the load with
  `409`.
- **A webhook whose receiver stalls its body** is closed at its deadline, even when the hub is busy.
- **A secret write's audit row** is written once the write commits, never before.

## v1.22.0 — 2026-12-18

A number carries its unit. The hub knows a catalogue of units: an Entity converts each source into its column's unit,
a metric measure into the unit it declares, an Export column into its receiver's. A reader whose unit contradicts what
it reads is refused, or waits. A tenant reads figures in its locale and its units, and names the units of its trade.
Lux no longer confirms a figure over values a run emptied. Six database migrations, applied at start. `lm` 1.18.0.
Read **Before you upgrade** first: the upgrade guide (`docs/operations/upgrade.md`) has each gesture.

### Before you upgrade
- **Rename an Entity column mapped to `_units` or `_display`** before you upgrade. Both names are now the hub's, and a
  stored Entity that maps one can no longer be read.
- **Declare `decimal-separator` on each `parse-number` without one** that reads values such as `1,234` or `12.500`.
  Such a cell is now refused instead of guessed.
- **After the upgrade, run `lm status`.** A source whose earlier runs emptied cells keeps its vitals unconfirmed: read
  it again whole, or run `lm run accept-loss --connector <name>`.
- **Apply again each metric whose measure declares another unit than its column.** It now converts, or waits invalid
  when it cannot.
- **Apply each Process again, unchanged.** It then records the units its thresholds are written in.
- **With several hub replicas, stop them, then start the new one.** An old replica runs an Export that a unit change
  suspended.
- **Install the new `lm` with the hub.** `lm units`, `lm run accept-loss` and the converted figures need it.
- **Readers of the JSON** see more fields: `display` on a metric read, `_display` on an Entity's or a view's rows, and
  each view column's `unit`.
- **New refusals:** a Process condition comparing two columns of known, different units; a vital `unit` its measure
  does not hold; an Entity, metric or Export unit that cannot convert; an apply that moves the unit an enabled Process
  compares (`409`).
- **`lm process list` says `disabled`** for a disabled Process, where it said `baselining` or `observing`.
- **A request path with a backslash in a parameter** is answered `400`.

### Added
- **A catalogue of units.** The hub reads the unit of an Entity column, a formula and a metric measure. `m3/h` and
  `m³/h` are one unit; `Kg` is warned about as a near miss of `kg`. A warning never refuses.
- **Two sources, two units.** `units` on a source says the unit it writes, or reads it from each row. The view
  converts into the column's unit before it fuses.
- **A measure in another unit.** `sum: weight, unit: t` over a column in kg gives tonnes.
- **An Export in its receiver's unit.** `unit` on a column: the file carries pounds where the Entity holds kilograms.
- **A quantity typed with its unit.** `parse-quantity` splits `12,5 kg` into a number and a unit.
- **How a tenant reads figures.** `kind: Units` declares a locale, a unit system and a unit per dimension. The app
  writes every number and date in that locale, and shows a converted figure with the stored one in its tooltip.
  `lm metric get`, `lm entity get` and `lm view` print it converted and say so. `lm units get`, `lm units apply -f`,
  `lm units rm`.
- **A tenant's own units.** `spec.units` names a unit of the trade as a factor of a known one: a `tonneau` is 900 L.
  The tenant's Entities, metrics, vitals, processes, exports and display read it.
- **Values a run emptied.** Lux does not confirm a figure over a source whose runs emptied cells, until it is read
  again whole or `lm run accept-loss` accepts the loss.
- **The Lux schema** is served at its `$id`.

### Changed
- **A unit that contradicts what reads it** is refused, or holds a metric invalid until they agree. A vital whose
  measure moved to another unit reads `policy.invalid` until it is applied again.
- **A unit change never leaves a reader in the old unit.** The apply is refused while an enabled Process compares the
  column; another tenant's Process is disabled; an Export delivering it is suspended until it is applied again; a
  Process watching a metric is suspended.
- **`parse-number` under `auto`** refuses `1,234` instead of guessing, and reads `1,234,567`.
- **`lm process list` says `disabled`** for a disabled Process.

### Fixed
- **A metric's last error is in words,** never a code label.

### Security
- **Quarkus 3.33.5.1,** with the LTS's fixes in the PostgreSQL JDBC driver, Netty, Vert.x and Jackson.

## v1.21.0 — 2026-12-13

A Process reads time: a condition on the clock, a reading too old to judge, a condition held for a duration, the
minutes a stream of readings spent out of range, the change over a window. A decision keeps the values it decided on
and names the members of its group, and a parent's fault holds its children's decisions. Lux answers twice for a
figure: the business verdict and the trust in the data under it. « data as of » names the source that holds it.
Ten database migrations, applied at start. `lm` 1.17.0.
Read **Before you upgrade** first: the upgrade guide (`docs/operations/upgrade.md`) has each gesture.

### Before you upgrade
- **Check each metric with `share`, `pareto` or `preset: abc` under `across`.** Over a measure that does not add up
  (an average, a minimum, a maximum, a distinct count, a formula), it is no longer computed, and its Processes are
  suspended. Apply it again: the refusal names the entry.
- **An Entity apply can now answer `409`.** An enabled Process or Workflow that reads a column the Entity does not
  hold refuses every apply of it, even an unchanged one, and so does one left without its column before. On a shared
  Entity, the apply disables another tenant's Process or Workflow instead, with its reason.
- **Read the exit code of `lm run get --wait-evaluated`.** A run whose table no enabled Process reads now exits `1`
  where it read `yes`. The answer may also come later: it waits for rows a Process holds.
- **With several hub replicas, stop them, then start the new one.** An old replica's metric builds fail and its
  Export deliveries are refused while the new database runs.
- **Before you declare a vital, close what waits.** A row waiting in the dead letters, or rows read under a guessed
  encoding, keep a vital unconfirmed. The upgrade marks the runs that guessed.
- **Install the new `lm` with the hub.** `lm status`, `lm vital`, `lm export rm`, the bulk close of dead letters and the
  `held by` source need it.
- **Readers of a decision's JSON** see more fields: `evidence.row`, `evidence.members` and `dataAsOfHeldBy`, in
  webhooks, the decisions Export and `-o json`.
- **New refusals:** a Process or Workflow apply or enable over a column its Entity lacks; a dead-letter replay with a
  run of another endpoint.
- **Plan a longer first start on a large hub:** the run history and the dead letters are read once and indexed.
- **A read-only role you create after the upgrade** needs one grant, given in the upgrade guide.

### Added
- **A condition that reads the clock.** A Process line can compare a date with `now`: `last_seen<now-15m`, or
  `now-{column}h` for each subject's own limit. It decides as time passes, with no new row: a pass every minute.
- **A reading too old to judge.** `valid_for` on an Entity column, counted from its `observed_at`: past it, the value
  is unknown, never its last value.
- **A decision keeps what it decided on.** Each value it read, with its unit and when it was measured, and the date of
  the data beneath. `lm inbox get` shows `READ` and `DATA AS OF`; the app, « Valeurs lues » and « Données ».
- **Held for a duration.** `hold: 30m` decides only once the condition has held, without a break, for that long.
  `{held_since}` writes when it started.
- **The latest reading by event time.** `latest_by` on a source keeps one row per key, the latest; a late reading
  never replaces a newer one.
- **A rate of change.** `previous: 10m` beside `latest_by` shows the reading of ten minutes before, as
  `<column>_before`. A formula computes the change.
- **Time in a condition.** `spans:` counts, for each row, the minutes a stream of readings spent in a condition
  within the row's interval: the lots inside a cold room while it was too warm. A gap is shown apart, never counted.
- **A delay in days on an Entity.** `durations:` counts the whole days between two dates of the row, a column like any
  other.
- **The members that put a group there.** `emit.members` lists, in the decision, the members of its group in a
  condition: a zone's silent detectors. `lm inbox get` shows them under `MEMBERS`; the app, under « Membres ».
- **One fault, one obligation.** `held_by` on a Process: while its parent is in its condition, the child does not
  decide. A dark site raises one decision, not one per zone.
- **A change in a joined Entity.** A Process on an Entity that joins another Entity's view is told when that one
  changes.
- **A band reached only from some bands.** `from: [band, …]` on a band: a move from elsewhere is silent.
- **Vitals and Lux.** `kind: Vital` declares thresholds over one figure. `lm status` answers twice for it: the business
  state and the trust in the data under it, with the path to each doubt. `lm status --check` exits as Nagios,
  Icinga, Zabbix and Checkmk expect.
- **Close many dead letters at once.** `lm dlq discard` and `lm dlq replayed` take a whole run, or a connector or one
  of its endpoints. The TUI's `:dlq` does it too, and shows the endpoint.
- **Which source holds the date.** « data as of » says `held by <connector>/<endpoint>` or `held by metric <name>`,
  to a reader who may see that source.
- **Remove an Export.** `lm export rm` removes it for good; applied again, it starts with an empty history.

### Changed
- **`--wait-evaluated` judges the Processes on the run's table only.** A Process changed elsewhere no longer leaves
  a run unknown.
- **An Entity apply never leaves a Process or a Workflow blind.** It is refused, or on a shared Entity it switches the
  other tenant's watcher off with its reason.
- **A dead-letter replay names a run of the entry's own endpoint.**
- **A metric build no longer reads the whole run history** to find a table's newest run.

### Fixed
- **A share of a total reads only a measure that adds up.** A `share`, `pareto` or `preset: abc` over an average or a
  ratio is refused at apply.
- **A filter with `!=` or `<>` names the missing operator,** not a column `type!`.
- **A connector deleted and applied again runs on its first try.**

## v1.20.0 — 2026-12-11

An Entity computes a figure on each row. A metric compares calendar periods, counts a delay in days, reads a season
and sorts rare demand into Syntetos–Boylan's four classes. A Process can decide by bands. An open decision is kept until
it is acked, and a scope's open decisions can be sent as a file. « data as of » is what the oldest source attests.
Twelve database migrations, applied at start. `lm` 1.16.0.
Read **Before you upgrade** first: the upgrade guide (`docs/operations/upgrade.md`) has each gesture.

### Before you upgrade
- **Apply again a metric that uses `least` or `greatest`, or whose `_disputed` you read.** Until then it computes as
  before.
- **Ack what is done.** An open decision is no longer deleted after the retention period: it waits for its ack. Its
  message and evidence stay until then.
- **With several hub replicas, stop them, then start the new one.** An old replica's new decisions are refused while
  the new database runs; create no connector endpoint during the upgrade.
- **Some « data as of » dates read earlier, or are absent.** A day without the expected file no longer moves the date;
  a table no live endpoint writes has none; a csv source whose encoding is guessed is dated by its file. Install the
  new `lm` with the hub: an older one labels the date `(last completed run)`.
- **Check each `expects:` block.** An empty `zone:` or `on:` used to leave the connector never judged; it now means UTC
  and every day, so a missed deadline opens a decision. A blank `expects.message`, or one with an unknown placeholder,
  is refused.
- **Readers of a decision's JSON** see one more field, `parts`, in webhooks, the decisions Export and `-o json`. A
  connector's delivery state can read `UNCHECKED`.
- **New `409` answers:** a connector delete while an index is built on its table (retry), and an Entity or metric apply
  that would break a Process or a Workflow watching it.
- **Plan a longer first start on a large hub:** new indexes are built on the event table and the run history.

### Added
- **Figures computed on each row.** `formulas:` on an Entity computes a figure from the columns it holds, joined
  metric measures included. Units are checked; an empty input gives an empty result, never 0. `lm inbox get` and the
  app show them under « Chiffres composés ».
- **A metric that follows the calendar.** `periods:` compares a week, a month, a quarter or a year, to date or
  complete, each cut at what the sources attest. A Process reading it says what a new period does: `roll: rearm`
  starts over, `roll: continue` keeps the state. An Entity can join such a window.
- **A table of bands.** A Process can declare `bands`, a `default` and `descent: silent|decide` instead of one
  condition: a subject that climbs gets one decision naming the band it reached and the one it left. `lm period close
  --process` takes the tiers from it.
- **A scope's open decisions as a file.** An Export with `source: { decisions: { processes: [...] } }` sends them as a
  CSV, by hand or on a schedule; nothing is sent when nothing changed.
- **A delay in days.** `durations:` on a metric counts the days between two dates; an open line can be counted up to
  what the sources attest.
- **Rare demand, classed.** `preset: sb` on an `over_time` entry puts each product in `smooth`, `erratic`,
  `intermittent` or `lumpy`; `bounds: [adi, cv2]` moves the bounds.
- **A series over its season.** `season: { from: 7, to: 9 }` reads only July to September; `{ from: 11, to: 2 }`
  crosses the new year. Off-season the class holds still.
- **A missed delivery in your words.** `expects.message` writes the decision's sentence, with `{by}`, `{zone}`, `{day}`
  and `{last_file}`.
- **CSV for Excel on Windows.** `format.encoding: UTF-8-BOM` on an Export starts the file with a BOM, so accented
  letters open right. The docs have an « Open it in Excel » recipe.

### Changed
- **A decision stays in the scope it was born in.** Changing a Process's scope or a connector's tags no longer moves
  its open decisions.
- **A stuck endpoint holds its own table only.** « data as of » and a series' coverage count, for each table, the
  endpoints that wrote it.
- **The app says each part of a definition once** in « Pourquoi », « Métriques jointes » and « Chiffres composés ».
- **A Process on rows starts much faster on a large Entity:** a pass over 100,000 rows went from minutes to seconds.

### Fixed
- **« data as of » is what the oldest source attests,** never when a run ended. A run that read its file to the end
  while guessing its encoding now dates it, and its file counts as a delivery.
- **A deadline is judged when the run that looked ends,** not at the next sweep; `lm connector get` says `UNCHECKED`
  until then. An sftp snapshot found unchanged says `1 file(s) unchanged`.
- **`least` and `greatest` are empty when an input is,** and `_disputed` counts a row whose period date two sources
  dispute.
- **Re-applying an Entity never turns a column a Workflow watches into a computed one:** the apply is refused, or the
  other tenant's Workflow is switched off with its reason in `lm workflow list`.
- **Deleting a connector waits for an index build on its table,** up to 60 seconds, then asks you to try again.
- **A local file at an exact path is read alone,** never its whole folder.
- **An Export run never starts before the previous one ended.**

## v1.19.0 — 2026-12-06

A period can be closed: each subject's figures and tier on that day, kept as they were and read back months later. A
decision keeps every figure it shows, with its definition. A row Process decides when a row enters its conditions. An
Entity can join a stored metric. A measure can carry its own filter. A file that did not come opens a decision. Ten
database migrations, applied at start. `lm` 1.15.0.
Read **Before you upgrade** first: the upgrade guide (`docs/operations/upgrade.md`) has each gesture.

### Before you upgrade
- **A row Process decides when a row enters, once.** At the first start the hub reads each Process's rows silently:
  the rows already inside raise no new decision. To hear every change, subscribe a webhook to `data.row.changed`. A
  Process on a CSV table warns at apply: watch an Entity matched on the document's number instead.
- **A Workflow's `fields` show in the inbox** to every user who holds its scope. Remove a column they should not read.
- **Restore with the hub stopped.** After a restore the hub keeps the order of events by itself, and says so once in
  its log.

### Added
- **Closed periods.** `lm period close NAME --tier NAME=PROCESS… --default NAME` closes every subject of one source:
  each tier's condition evaluated on the day, the first that holds wins; an empty figure never puts a subject in a
  tier. Every figure kept with its unit and definition, each metric's result, where each
  source stood. A close never changes; `--replaces` corrects it with a new one. `lm period get`, `lm period list`.
- **An Entity joins a stored metric.** `joins: - metric:` brings a metric's values onto each row. A Process on it
  decides when a new result brings a row in, and cites the result it read. An Export writes the joined columns and
  records which result it read.
- **A measure with its own filter.** `where:` on a measure counts or sums only its rows: a rate over the same rows,
  its definition shown `filter (…)`.
- **A file that did not come.** `expects: { every: day, by: "07:00", zone, on }` on a csv-file connector: a missed
  deadline opens a decision in the inbox, one for a run of missed days. `lm run list` shows each run's `COVERAGE`.
- **One remote file is the table.** `refresh.snapshot: true` on one sftp file: the rows the new version no longer
  holds leave the table, with the same guards as one local file.
- **A Workflow decision says what it saw:** its state, the deadline passed or since when it has not moved, its fields,
  and whether the sources feeding its table delivered.

### Changed
- **A decision keeps everything it states.** The figures its message and fields show are kept beside the condition's,
  each with its unit and definition (`CITED` in `lm inbox get`), and a formula's definition names every measure it
  reads.
- **A refused full refresh publishes nothing.** Until the file is read to its end, the table does not change; a run
  the guards refuse, or one that stops half-way, leaves it as it was.
- **`lm inbox get` rounds a figure for reading:** a share to 2 decimals, any other number to 4. `-o json` keeps every
  digit.

### Fixed
- **A restored database keeps the order of its events:** no decision, webhook, email or export waits behind the old
  ones.
- **An sftp file name may hold `(`, `+`, `[`, `{`:** it is read as written; only `*` and `?` match several files.

## v1.18.0 — 2026-12-03

lumnik runs PostgreSQL 18. On a self-host install, `up.sh` moves a PostgreSQL 16 database once, and starts the hub
only when every table holds the rows it held. No database migration. `lm` 1.14.0.
Read **Before you upgrade** first: the upgrade guide (`docs/operations/upgrade.md#postgresql-18`) has each gesture.

### Before you upgrade
- **PostgreSQL 16 data does not open under 18: it is moved once.** Take a backup first.
  - **Self-host:** run `./deploy/selfhost/up.sh`. It dumps the 16 database, its roles and Keycloak's, restores them
    into the new volume `<project>_selfhost_pg18`, and compares each table's row count. The 16 volume is kept: it is
    the way back. Once the stack runs as it should, remove it: `docker volume rm <project>_selfhost_pg`.
  - **Start the stack with `up.sh`, not `docker compose up`:** only `up.sh` moves the data. It refuses to start on an
    18 volume it did not fill, and on a 16 volume that changed after the move.
  - **Helm with the bundled database:** dump, a new volume, restore. The guide has each command.
  - **Your own PostgreSQL:** upgrade it to 18 first, then run `infra/postgres/init/02-extensions.sql` again. The hub
    refuses an older server at start.
  - **The dev compose file:** its volume does not open under 18. `docker compose down -v` gives a fresh one.

### Changed
- **The hub needs PostgreSQL 18.** On an older server it stops at start and says which version it found.
- **`restore.sh` restores a backup taken on PostgreSQL 16** into the 18 stack, and gives the read-only role its
  hardening back after the restore.
- **Ask reads a vertical tab as PostgreSQL 18 does:** as a space between two words.
- **`up.sh` reloads only a TLS proxy it left running.** A proxy it has just started read its Caddyfile then: it is no
  longer reported as refusing a valid file. One that does not run is reported as down.

## v1.17.0 — 2026-12-02

An Export can now follow the business: one file per document that enters a Workflow state, or a metric's newest result
each time it is published, never the same file twice to one address. A metric can follow a measure over time and class
each group's demand X, Y or Z. Failures read in words. Seven database migrations, applied at start. `lm` 1.14.0.

### Added
- **Workflow entries.** `spec.entries` names a set of states. A document that enters it is one `workflow.entered`
  event, once per entry, in order, with its key and the state it came from.
- **An Export on a Workflow entry.** `on: { event: workflow.entered, … }`: one file per document that enters, in the
  order they entered, named after the document and its entry number. A document with no row fails alone.
- **A delivery queue that waits for the destination.** It pauses while the destination cannot be reached, and tries
  again, each wait twice the last. It is suspended while the destination refuses its configuration (credentials, a host
  key, a directory). `lm export resume` sends the oldest waiting delivery; `lm export status` shows the queue.
- **An Export of a metric's newest result**, by hand, on a schedule, or on each publication of the metric. A file with
  the same bytes as the last one delivered to that address is not sent again: the run ends `Unchanged`.
- **A measure over time.** `over_time` on a metric follows a measure day by day, week by week, month by month or year
  by year. A period with no row counts 0 only once its sources were read: a stopped feed holds the numbers. Each row
  gives the mean, the spread and what they were computed over.
- **The XYZ class.** `preset: xyz` classes each group by the regularity of its demand: X, Y or Z, with its numbers. A
  series too short, or with no demand, has no class, and says why. The app's Metrics tab shows each class and opens it.

### Changed
- **Failures read in words.** A run's or a delivery's failure says what kind of failure it was (`connection failed`,
  `host not resolved`, …), never a Java class nor a library's message. A failed database step reads
  `a database statement failed (SQLSTATE x)`.
- **`lm export resume`, `run` and `retry`** cover an Export on a metric too.

## v1.16.0 — 2026-11-29

A process can now watch a metric: one decision when a group enters a condition, with the evidence that made it true,
read in full in `lm` and in the business app. Two database migrations, applied at start. `lm` 1.13.0.

### Added
- **A process on a metric.** `on: { event: metric.published, metric: <name> }` over a materialised metric: the process
  decides when a group enters its condition, once. The groups already inside when it is applied are its starting
  point. A metric that no longer fits suspends the process, with the reason; it resumes by itself.
- **Each decision carries its evidence:** the result read, the group, the condition and its values, how far inside,
  since when, the disputed rows. `lm inbox -o json` shows it; a webhook receives it.
- **A decision read in full.** `lm inbox get <id>` says why, since when and what would end it. The TUI's `:inbox` pane
  and the business app's decision sheet say the same.

### Changed
- **An app's Décisions tab shows its own scope only**, even to a user who holds more. `lm inbox` still lists every
  scope the user holds.
- **The decision webhook carries `evidence`.** Fields are added; none is removed.

## v1.15.0 — 2026-11-28

A new kind of manifest: `kind: Metric`, a number your business declares once, which the chat reads and
cites, and which the business app shows. Six database migrations, applied at start. `lm` 1.12.0.
Read **Before you upgrade** first: the upgrade guide (`docs/operations/upgrade.md`) has each gesture.

### Before you upgrade
- **Re-apply each Entity over several sources.** An Entity applied before keeps its old view: the same
  answers, slower. `lm entity apply -f <file>` gives it the new one.
- **A REST endpoint takes `method: GET` or `POST` only.** `PUT`, `PATCH` and `DELETE` are refused by
  `lm validate` and `lm apply`. An endpoint declared `POST` now sends POST: if the source answers GET
  only, change the manifest.
- **Run `infra/postgres/init/02-extensions.sql` again** if you run your own PostgreSQL, the dev compose
  file, or Helm with the bundled database. It now also stops the read-only role writing to the
  write-ahead log. Until then Ask answers `503`.
- **A unique index over accented columns is rebuilt per tenant.** If a tenant already holds duplicates,
  a WARNING at start names it, with the rows.

### Added
- **`kind: Metric`.** Declare a count, a sum or an average once, over an Entity: the hub compiles it
  into a view, the chat answers from it and cites it, `lm metric` lists and reads it.
- **Heavy metrics are materialised.** `spec.materialize: true` computes the metric after the runs that
  change it; the chat, `lm` and the door say its state and its date.
- **A group's place among its peers.** `across` adds to each group its share, its rank and its class:
  a Pareto cut (`preset: abc`) or a quantile by number of groups (`Q4` to `Q1`). The chat answers
  "how many in A, what share do they carry", from the classes, and cites them.
- **The Metrics tab** in the business app: each class of a metric in one line, two bars, and the class
  opened onto its groups.
- **JDBC:** promote one key of a JSON column into a column of its own.
- **REST:** a JSON request body, with the offset or the page bound into it.
- **Every answer carries `Permissions-Policy`, `Cross-Origin-Opener-Policy` and
  `Cross-Origin-Resource-Policy`.**

### Changed
- **An Entity over several sources reads faster**, once re-applied. A filter on a typed column uses the
  column's own type, so an index can serve it.
- **The business app's files are checked on every load.** A new version reaches a returning visitor at
  once.

### Fixed
- **Ask:** a filter on a total, two answer columns of one name, a reference that does not exist, a
  question about a calendar quarter ("Q3 2026"), a class label written in the wrong case. The answer
  adds no currency or unit the rows do not hold.
- **"Data as of"** dates the rows the answer read.
- **A zero reads `0`**, never `0E-8`, in views, details and the data doors. **An amount in a currency
  keeps its cents** in the business app.
- **A REST run** reaches everything that follows a run's end: resolution, the workflow check, metrics.
- **A declared index name** is cut in bytes, as PostgreSQL cuts it.

## v1.14.0 — 2026-11-20

A security release: Ask, the outbound connections and `lm` are stricter. Two database migrations,
applied at start. `lm` 1.11.0.
Read **Before you upgrade** first: the upgrade guide (`docs/operations/upgrade.md`) has each gesture.

### Before you upgrade
- **Run `infra/postgres/init/02-extensions.sql` again** if you run your own PostgreSQL, the dev compose
  file, or Helm with the bundled database. It takes sleep, notify and large-object functions from the
  read-only role. Until then Ask answers `503`, and the hub's log names what the role still holds. The self-host
  stack, and Helm on an external database, do it at start.
- **Helm: name your metrics scraper in `hub.managementFrom`.** Port 9000 now answers only the peers
  listed there. The default is none: a Prometheus left out is refused.
- **A JDBC URL takes only the listed parameters.** Certificate files, Kerberos and driver classes are
  refused, by `lm validate`, `lm apply` and the run. Fix the URLs it names.
- **An S3 source without `endpoint` goes to AWS.** The hub's `AWS_ENDPOINT_URL` and a profile's
  `endpoint_url` no longer count: put `endpoint` in the manifest.
- **S3 follows no proxy.** `https.proxyHost` and the proxy variables are ignored for S3.
- **`lm` sends no token over plain http to another machine.** Use the TLS proxy, or
  `--allow-insecure-http` on the context. `lm login` checks the issuer: behind the TLS proxy, use its
  issuer.
- **A declared `unique` index is unique within a tenant.** The migration rebuilds each one per tenant.
  If one cannot be rebuilt, a WARNING at start names it.

### Added
- **Ask explains a question it cannot answer yet.** "Near", "the best", "recent", "big": it asks
  which place, measure, period or threshold you mean, and offers questions it can answer.
- **`lm config set-context <name> --token-stdin`** stores a token without putting it on the command line.

### Fixed
- **Ask is bounded on the server.** A query stops after 5 seconds. A result over 16 MB is refused:
  `The result of this query is too large to read. Ask for fewer rows or shorter columns.`
- **Ask checks every read in the hub's tables**, declared on the card or not.
- **No connector reaches the hub's port 9000**, whatever the outbound settings say.
- **The audit tables are closed to the request roles.**
- **Two runs of one connector started together:** one runs, the others are refused. Before, none could run.
- **The PWA:** a login answers only the tab that asked; a logout leaves nothing of the user; the page
  is checked again on each load; the map draws with OpenStreetMap.
- **`lm`:** its config file is readable by you only; hub text is shown as plain text; a CSV export
  cannot carry a spreadsheet formula.

## v1.13.0 — 2026-11-19

A security release on the bundled Keycloak and the deploy scripts. No database migration. `lm` 1.10.0.
Read **Before you upgrade** first: the upgrade guide (`docs/operations/upgrade.md`) has each gesture.

### Before you upgrade
- **Keycloak runs in production mode on PostgreSQL**, version 26.8.2, on the self-host stack and on
  Helm. Self-host: `./deploy/selfhost/up.sh` moves your realm from Keycloak's own file, with its users
  and their passwords, and keeps the old volume. Every session ends: sign in again (`lm login`).
  Helm: follow the four steps of the upgrade guide. The chart's Keycloak now keeps what you set in its
  console; set `keycloak.hostname` on a deployment others reach.
- **A self-host backup now holds `keycloak.dump`.** `restore.sh` refuses a snapshot taken before this
  release.
- **The public clients take no password.** A script that minted a token by password gets
  `unauthorized_client`: use `lm token` (`lm` 1.10.0).
- **An access token lives 5 minutes.** The PWA and `lm` renew by themselves. A token you pass yourself
  (`LUMNIK_TOKEN`, `curl`, Postman) lasts 5 minutes.
- **The TLS proxy passes the `lumnik` realm only.** Any other realm answers `404` there. The Keycloak
  admin console stays on `http://localhost:8180`.
- **The self-host containers and the Helm pods run with fewer rights**: no Linux capability unless
  needed, read-only roots. A file copied into the hub outside `/tmp` is refused. On Helm, a
  NetworkPolicy refuses traffic into the release's pods that is not the hub's or Keycloak's: a tool
  of yours reaching the database pod needs its own policy.

### Added
- **`lm` 1.10.0: `lm token`** prints the access token of your `lm login` session, renewed when it is
  about to expire; `--fresh` renews it now. `curl -H "Authorization: Bearer $(lm token)" …`.
- **The published image is signed.** Check it:
  `gh attestation verify oci://ghcr.io/icreated/lumnik:<version> -R icreated/lumnik-open`.
- **`keycloak.hostname`** (Helm) pins Keycloak's public origin, and the hub's expected issuer with it.

### Fixed
- **The PWA renews its session before a call**, not on a timer only. A phone that slept wakes into
  the app. When Keycloak does not answer, it says so instead of asking to sign in again:
  `Le service de connexion ne répond pas — réessaie dans un instant.`
- **No deploy script puts a secret on a command line**, where `ps` would show it.

## v1.12.0 — 2026-11-18

A security release. Several things that used to pass are now refused: read **Before you upgrade**
first. The upgrade guide (`docs/operations/upgrade.md`) has the exact messages and the
gestures. Nine migrations (V91 to V99) run by themselves at start. `lm` 1.9.0.

### Before you upgrade
- **A hook override carries no code any more. The upgrade deletes the scripts already stored** (V94);
  the on/off switches stay. Export them first with the query in the upgrade guide. To run one again,
  add it to a module of your own hub build.
- **A manifest reads `lm secret` only.** Every `*_env` key and SOAP's `{{env:NAME}}` no longer read the
  hub's environment. Store each value in the tenant that uses it: `lm secret set NAME`. S3 without its
  own keys reads the secrets `AWS_ACCESS_KEY_ID` and `AWS_SECRET_ACCESS_KEY`.
- **A connector reads a secret only when it carries every scope of the secret.** Secrets stored before
  have no scope and keep serving the connectors without scopes only. Scope them:
  `lm secret scope ERP_PASSWORD ventes`. An export needs a secret scoped to the export's scope.
- **The `local` file transport is off until you set `LUMNIK_CSV_LOCAL_ROOT`.** Each tenant reads
  `<root>/<tenant id>/` only, and a `path` is relative to it. Move the files, make each `path`
  relative, `lm apply`, then `lm endpoint reset-cursor <connector>/<endpoint>`.
- **The hub checks where an address leads before it connects**: REST, OAuth2, SOAP, GraphQL,
  `from-openapi`, webhooks, JDBC, S3, SFTP. The cloud metadata address is always refused. `localhost`
  is refused unless `LUMNIK_OUTBOUND_ALLOW_LOOPBACK=true`. On Helm, private addresses too, unless
  `outbound.allowPrivate=true`. A JDBC URL by TNS alias, LDAP or `service=` must name its host.
- **A REST response over 64 MiB fails the run.** Page the endpoint, or raise
  `LUMNIK_OUTBOUND_MAX_RESPONSE_MB`.
- **A REST `target.table` is `ext.<name>` or `connector.<name>`, and the hub writes only the tables
  it made.** The upgrade lists the existing ones (V98). Another table is refused before any change:
  rename the target under `ext`, then `lm apply -f`.
- **Declared `indexes:` start with `tenant_id`** and `unique` means unique within a tenant. The upgrade
  rebuilds them (V96); writes to those tables wait meanwhile. With several replicas, stop the runs
  during the upgrade. An index it cannot rebuild is named in the log: rebuild it by hand.
- **Health and metrics moved to port 9000** (`/q/health`, `/q/metrics`, `/q/openapi`). On 8080 they
  answer 404. Point Prometheus at `hub:9000/q/metrics` from inside the hub's network, and never
  publish 9000. `GET /api/bff/v1/openapi.json` is gone.
- **A hub started by hand refuses the published defaults**: dev-bypass, the crypto key, the three
  database passwords. Set your own. The self-host stack and Helm already do.
- **On a hub with several tenants, `lm_superadmin` writes entities, views and apps.** Give it to the
  integrator who applies them. One tenant: nothing changes. `LUMNIK_TENANCY` is `auto` or `multi`.
- **An entity, a view or an app belongs to the tenant that applied it** (V99). With one tenant,
  yours stay yours. With several, what existed is shared: change it as `hubadmin`. A name is unique
  on the hub; another tenant's answers `404`.
- **Two tenants on one table name see only their own columns.** An entity naming another tenant's
  column is refused as one that does not exist. Tables ingested before may still list another
  tenant's columns. A coming release brings a command to set them.
- **An Entity reads connector tables only, within their scopes.** A table no connector writes is
  refused. An Entity over another Entity's view keeps that view's scopes. A connector cannot drop a
  scope an Entity reading its tables needs. Re-apply your Entities after the upgrade to see any
  refusal now.
- **A caller with a `scope:*` role is refused the tenant-wide doors** (secrets, users and roles,
  tenants, hooks, dead letters): `403 {"error":"scope not granted"}`. `lm hook list` needs `lm_admin`.
- **The bundled Keycloak realm is stricter.** Run `./deploy/selfhost/up.sh`: it makes `tenant_id` and
  `user_id` admin-only. Then set events, the password policy, and untick *Direct access grants* on
  `lumnik-spa`, as the upgrade guide says.
- **Rate limits are per user, under a tenant ceiling** (`LUMNIK_RATELIMIT_TENANT_FACTOR`, 5). Probing
  sources has its own limit, 60 per minute (`LUMNIK_RATELIMIT_SOURCE_PROBE_RPM`).
- **HSTS is opt-in on the TLS façade**: `LUMNIK_TLS_HSTS=true` for a public name with a real
  certificate.
- **The self-host compose now passes `OIDC_SUBJECT_CLAIM`, `LUMNIK_AUTH_VERIFY_WITH_IDP` and
  `LUMNIK_CONNECTOR_MAX_CONCURRENT_SCHEDULED_RUNS` from `.env`.** A value set there was ignored; it
  now takes effect.
- **Webhooks show the receiver's status only**, never its body; the stored errors are trimmed (V97).
- **`sort-by` refuses `max-rows`**, which never had an effect. A column named by a number
  (`columns: [2024]`) is now checked like any other.

### Added
- **`lm` 1.9.0:** `lm secret scope NAME SCOPES` sets the scopes a secret serves, and `lm secret list`
  shows them. `lm apply` refuses an absolute local `path`. When Ask is closed, `lm` shows the hub's
  reason.
- **`parse-coordinates`** reads a pair of columns as one GPS point: decimal commas, hemisphere letters,
  degrees-minutes-seconds, swapped pairs.
- **A view on a map.** A View names a point of its Entity, `spec.map: { point: <name> }`; **Records**
  offers a list or a map. Set `LUMNIK_MAP_TILES` for a background map.

### Fixed
- A dead letter or an `on-error: fail` stop says why a transformer refused the value.
- `to-uuid: { generate-from: 2024 }` and `map-columns: { drop: [2024] }` are accepted.
- REST retries honour a `Retry-After` written as a date.
- A secret written with `lm secret` reaches every hub replica at its next read.
- A connector's inline credentials are returned as `<redacted>`, never in clear.
- A JDBC test no longer reads the hub's own `~/.pgpass`, and gives up in about 12 s on a silent
  server. SFTP no longer offers the hub's own SSH keys.
- The PWA sends `nosniff`, `Referrer-Policy` and a Content-Security-Policy.
- `./deploy/selfhost/backup.sh` writes files readable by their owner only.

## v1.11.2 — 2026-11-10

The open edition now has a public image. Each release tag builds the hub and pushes it to
`ghcr.io/icreated/lumnik` (tags `X.Y.Z`, `latest`, `main`) and to Docker Hub as `icreated/lumnik`.
`./deploy/selfhost/up.sh` pulls it: no more Maven inside Docker before a first run. `--build` still
works. No code change, no migration, `lm` stays at 1.8.0.

## v1.11.1 — 2026-11-09

The README opens on a real terminal: six `lm` commands, replayed on a Siebel over SOAP and a CSV
export, from the first run to a question answered with its SQL. No code change, no migration, `lm`
stays at 1.8.0.

## v1.11.0 — 2026-11-09

A Process can now run on REST rows and on a fused Entity; mails are stored, retried and replayable;
event patterns are strict; the csv reader tells you when it guessed the encoding. Four migrations
(V87 to V90), all new tables or indexes in `core`, run by themselves at start. `lm` 1.8.0.

### Before you upgrade
- **Migrations V87 to V90 add tables and one index. Nothing existing is altered.** They hold the paged
  work of a lookup fan-out (V87), the dead letters of outbox consumers (V88), the stored mail
  deliveries (V89) and one index on that last table (V90, a plain `CREATE INDEX` on a new table:
  the build is short). No action. The next free number is V91.
- **A rest-generic run that ended `Completed` with zero rows can now end `Failed`.** A
  `pagination.response_path` that reads nothing on the first page fails with `pagination.response_path
  reads nothing on the first page — check it against the source's answer`; one that reads an object
  fails with `pagination.response_path must read a list, not an object`. An empty list still
  succeeds. `lm source rest test` (also GraphQL and SOAP endpoints) now says the same instead of
  `200 0 ok`: a test that was green may turn red, and the run would have failed too.
- **Decimal columns are plain `NUMERIC`, no longer `NUMERIC(18,4)`.** A fifth decimal used to be
  rounded in silence; now it is kept. An existing table is widened by the next write that needs it.
  Whole values read `1024944`, not `1024944.0000`. Check any view or query that counted on four
  decimals.
- **`parse-date` with a `yy` format needs `century-from`.** `98` was read as 2098 without a word.
  Set `century-from` to the first year of your 100-year window (1950 covers 1950 to 2049).
  `lm validate` refuses the hook without it, and refuses `century-from` when no format reads `yy`.
- **Event patterns are strict** (mail rules, webhooks). A `*` is accepted only as a final `.*`, and
  `prefix.*` needs the dot: `decision.cold.*` no longer matches `decision.coldroom-x`. Create and
  update answer `400` with `event pattern '<p>' is not accepted: '*' is only allowed as a final
  '.*'.` Rules already stored with a stray `*` stay as they are and never match. List your rules and
  webhooks and fix them.
- **A mail rule with an unknown template is refused at creation** (`lm notify add`,
  `POST /api/notifications`), naming the shipped templates (`event-notification`,
  `decision-alert`). Before, every mail of such a rule was given up at render.
- **Mails are stored, one delivery per rule and event, and retried up to 3 times** by a 30-second
  sweep. They are at-least-once: a delivery whose outcome could not be written is sent again once its
  lease runs out. A rule on `notification.*` never receives the new `notification.mail.given-up`
  event (loop guard): carry it with a webhook.
- **A decision mail is subjected by the decision's sentence** (the `message` `lm inbox` shows, cut at
  100 characters). Other mails keep `lumnik event: <type>`.
- **A Process `when:` that compares to a `{x}` literal now means the column `x`.** Apply refuses it if
  `x` is not a column, and a condition already stored that way no longer matches. Re-read your
  `=` conditions for braces.
- **A Process on an Entity refuses a decimal join key, and a date joined to a timestamp.** These keys
  cannot be indexed under row-level security. Key the Entity on text, whole-number or timestamp
  columns.
- **A Workflow cannot use `spec.check.trigger: ingestion` on a REST table.** Apply refuses it with a
  sentence saying why. A Workflow can still watch a REST table.
- **A catch-all `data.row.changed` subscription (webhook or mail rule without an entity filter) now
  sees rows changed by REST connectors.**
- **A REST table gets a `(tenant_id, row_hash)` index on its next write.** The build is not
  concurrent: writes to that table wait while it runs. Upgrade off-hours if you hold big REST tables.
- **A changed `mapping:` on a csv-file connector drops its cursor.** The next run reads the files
  again. An identical re-apply keeps the cursor. `lm apply` also warns when a `parse-date`,
  `parse-number` or `parse-boolean` types a column the table holds as another type: the table is not
  retyped; delete the connector, apply, run.
- **A csv-file with no `parser.encoding` and bytes above 0x7F now ends the run `Partial`.** The run's
  `error:` says the encoding was guessed, and asks you to declare `parser.encoding`. Declare it, then
  `lm endpoint reset-cursor`. Only the first 8 KB are examined.
- **A byte the declared encoding has no character for stops the read with a dead letter** naming the
  encoding, the byte and the line. Rows before it are read; rows after it are not. Set the right
  `parser.encoding`, then `lm endpoint reset-cursor`.
- **A csv-file header is trimmed.** A header padded with spaces (a Firebird `isql` export) gives the
  bare name; values keep their padding.
- **A NUL byte in a text value dead-letters that one row.** Before, PostgreSQL refused it, the whole
  chunk failed and the run ended `Failed`. Add `clean: { remove-control-chars: true }` to keep the row.
- **A remote csv file (sftp or s3) is named after its stem**, as an upload is: `clients.csv` lands in
  `ext.clients`, not `ext.clients_csv`. A table already created as `ext.<name>_csv` keeps its name,
  and a new ingest of the same file creates `ext.<name>`. Check queries and Entities that read the old
  name.
- **A cron slot outside the schedule `window` is skipped**, not run late at the first in-window tick:
  `0 6 * * *` with window `22:00-06:00` used to run at 22:00. A slot inside the window missed while
  the hub was down still catches up.
- **An Entity read filter with a date-only operand is that day's midnight in the Entity's `zone:`**
  (UTC without one). `lm entity get --filter due=2026-07-01` can return other rows on an Entity with a
  zone. A date-time operand is still an instant.
- **Entity HMAC secret (`LUMNIK_ENTITY_RESOLUTION_HMAC_SECRET`): keep it stable for the life of the
  data.** Changing it in place is not supported. After a change, `lm entity resolve` leaves the rows an
  `exact` rule resolved ambiguous, with no entity id; a pair declared with `lm entity assert-same`
  keeps its link. If it changed by accident, put the old secret back before the next `lm entity
  resolve`: after a resolve ran, nothing brings the links back. No rekey command exists yet. Open view
  page links also stop working.
- **`metadata.name is required`** no longer says `(kebab-case)`: nothing enforced that case. To take
  over a one-shot csv ingest, use the name `lm connector list` shows.

### Added
- **A REST connector's rows can feed a Process and a Workflow.** Write a `kind: Process` or
  `kind: Workflow` on an `ext.*` table, once it exists (first ingest). It fires on new rows and on rows
  whose source content changed; rows that existed before the apply are not evaluated.
- **A Process can key its decision by a column:** `spec.emit.key: <column>`. `lm inbox` then shows the
  document (`analysisrequest-24`) instead of a row hash; a null or blank value falls back to the
  hash. An unknown column is refused at apply.
- **A Process `when:` can compare two columns of one row:** `"measured_at>{calib_valid_until}"`, quoted
  in a YAML list. Operators `=`, `>`, `>=`, `<`, `<=`; both columns of one kind; a null never
  matches.
- **A Process can listen on a `match:` Entity:** set `spec.on.table` to the Entity's view. The rule is
  evaluated on the fused row; one decision per source event and canonical key. Entities with
  `resolution:` are refused; rows already there at apply are not evaluated. A change in a lookup table
  (`joins:`) re-evaluates every fused row it reaches: durable, paged, resumes after a crash. The hub
  builds the indexes these reads need, and warns while one is still building.
- **`lm process apply` and `lm entity apply` print each hub warning on stderr** as `warning: …`. The exit
  code stays 0.
- **Dead letters for outbox consumers.** A consumer that fails on an event no longer loses it.
  `GET /api/platform/events/dead-letters` (optional `consumer=`, `open=true`; the 200 most recent)
  lists them; `POST /api/platform/events/dead-letters/{id}/replay` redoes one (Process, webhook and mail
  letters). A failed replay answers `500` and leaves the letter open. No `lm` command yet.
- **Mail deliveries are visible and replayable.** `lm notify deliveries [--limit N]` lists them, given-up
  first: status, attempts, when, kind of failure; never subject or body. `lm notify replay ID` sends a
  given-up mail again. A sent mail answers 409, another tenant's 404. HTTP:
  `GET /api/platform/notification-deliveries` and `POST …/{id}/replay`, same roles as the webhook door.
- **A given-up mail is told by an event:** `notification.mail.given-up` (`delivery_id`, `rule_id`,
  `event_type`, `failure`; never the mail or the address), emitted once. Carry it with a webhook. A
  failure names its kind: `authentication refused (SMTP 535)`, `recipient refused (SMTP 550)`,
  `refused by the relay (SMTP n)`, `relay unreachable`, `TLS refused`.
- **Several hub nodes follow each other's Entity changes.** A node checks every 3 s
  (`lumnik.entity.registry.refresh-every`) and reloads only when the stored Entities changed.
- **An Entity can declare `zone: Europe/Paris`.** A date is its midnight in that zone, for alignment,
  the ledger's day comparison, join keys and search marks. Absent means UTC: existing Entities do not
  move. A region name; an offset is refused.
- **REST:** `transform: from_odata_date` reads `/Date(<ms>)/` and `/Date(<ms>±<minutes>)/` (OData v2) as a
  UTC timestamp. Pagination presets `odata-v2` and `odata-v4`: the count arrives only if the endpoint
  `path:` asks for it (`$format=json&$inlinecount=allpages`, `$count=true`). `pagination.total_header`
  reads a range total such as `items 0-19/57` (a `*` total is refused).
  `http_version: "1.1"` or `"2"` on the connector, for a service that resets its HTTP/2 stream after
  an error reply; write it as a string.
- **csv-file:** `parser.short_rows: skip-leading` skips short lines only before the first full line (a
  `key;value` block above the table). `parser.escape` is one character for a backslash-escaped quote.
- **`lm source jdbc discover --include-views`** lists views (PostgreSQL and Oracle); `add` still
  refuses a view. Provider authors: the dialect contract gains `listViews`, with no default.
- **A multi-file csv ingest reports each file** (`lm csv ingest s3://bucket/prefix/`): its table, rows
  and columns, then the total. One file: output unchanged.
- **`lm rag status` with the AI off** prints `ai: switched off (LUMNIK_AI_ENABLED=false)`. A workflow
  applied with the AI off warns that it is not indexed for chat.

### Fixed
- A jdbc `mode: watermark` read whose first chunk ended on a row with no watermark stored a bad
  cursor, and every later run read nothing. The cursor now rests on the last row that has a watermark.
  A run already stuck at `IN 0`: reset the endpoint cursor.
- `lm source rest test` names a SOAP Fault on a non-2xx, as the run does.
- A cited REST row no longer answers 500 in the citation drill-down.
- A list promoted as `text` on a REST table no longer escapes slashes.
- `parse-number` strips the no-break and narrow no-break spaces used as French grouping.
- REST writes are faster when something subscribes to the table.
- A Process failing on one event no longer loses it for other Processes on the table. A stored Entity
  the hub cannot read gives a `400` at Process apply, not a `500`.
- Oracle: a table never analyzed shows `ROWS -1` in discover, not `0`.
- `lm` says `this hub has the AI switched off (LUMNIK_AI_ENABLED=false)` for ask, rag search, scopes
  and chat, instead of a bare 404. `lm` tables show a tab or line break inside a cell as `\t`, `\n`;
  `-o json` and `-o yaml` keep the exact value. `lm chat` refuses `:topK` outside 1 to 50.

## v1.10.3 — 2026-11-04

REST connectors refuse to report a partial read as complete. `lm describe connector-type` now tells you
what each key requires and what it defaults to. No migration.

### Before you upgrade
- **A rest-generic run that used to end `Completed` can now end `Failed`.** Each case lost rows in
  silence. Run `lm validate` on your connectors, then watch the first runs.
  - The source answers the same page twice in a row. The run stops with `the source answered the same
    page twice in a row — the paging parameter is not reaching it (check offset_param, page_param or
    the preset)`.
  - The read reaches the 10,000-page cap with pages left: `reached the page cap (10000 pages) before
    the source's last page — refusing to report a partial extract as a complete one`.
  - The list's declared total moves during the read. It is read again once from page 1; if the total
    moves again the run stops, naming both totals. This now covers the presets `nestjs`, `spring-page`,
    `spring-paged-model`, `micronaut`, `fastapi`, `spring-hateoas` and `drf-page`.
- **Manifests refused at `lm validate` that passed before.**
  - A `path:` query that names the pagination's own parameter (`path: /items?size=500` with
    `kind: fastapi`). Before, the parameter was sent twice.
  - A `promote` entry with a reserved column name (`id`, `data`, `row_hash`, …), a duplicate name, or a
    JSONPath that does not compile. Before, the run died at its first chunk.
  - A blank value where a rule needs one (for example `watermark_column: "  "` with `mode: watermark`).
  - An invalid `default_rate_limit` is no longer ignored after the first use.
- **Wording moved.** A script that reads these must follow: the `lm run get` cell-error line now reads
  `N cell(s) not delivered as declared (…) — the rows were still written`; a bearer auth missing its
  token is reported at `spec.auth`; index errors carry `spec.target.indexes[n].columns`.
- **Stored values.** A CSV header named `row_hash` stays in `data` and no longer becomes a column. An S3
  export prefix made only of spaces publishes at the bucket root.

### Added
- **rest-generic**:
  - `auth: { kind: session }` logs in with a form (Spring Security `_csrf` and Tomcat
    `j_security_check` shapes), holds the cookie per connector and tenant, and logs in once more and
    replays when it expires.
  - `response_format: xml` reads an XML answer. Attributes sit under `@`, text under `#text`; a DTD
    and external entities are refused.
  - The preset `prestashop`.
  - On the `page` strategy, `total_path` with `size_param` ends the read once the rows read reach the
    total, so a Micronaut 4 list no longer asks for one empty page more.
- **Cell hook `parse-boolean`** (`0/1`, `O/N`, `Oui/Non`, `true/false`, `yes/no`, `vrai/faux`, `t/f`,
  or your own `true:` / `false:` lists) gives a real boolean column.
- **`lm conflicts list --entity NAME`** (and `GET /api/entities/conflicts?entity=NAME`). An unknown
  entity is `404`; an entity outside your scope is the uniform `403`.
- **`lm describe connector-type`** prints the rules of each key (`required when`, `ignored unless`,
  `one of`, `at least one of`, element shapes) and `default:`. `-o json` keeps `default`.

### Fixed
- A JDBC source no longer keeps idle sessions: a pool closes its idle connections after about 30
  seconds, and a pool nobody asked for in 10 minutes is closed. The first read after a pause pays one
  connect. A rotated source password is followed. A slow source no longer stalls other connectors.
- A deleted connector drops its OAuth2 token and session cookie at once; both are dropped after an
  hour idle.
- A whitespace-only cell stays empty under the `parse-*` hooks and is no longer counted in
  `cell_errors`.
- `lm source rest probe` drafts `id_2` instead of a reserved promote name.
- `regex-replace` and the constant patterns of CSV inference compile once.
- Process and Workflow manifests accept a `spec.scope` with spaces around it, stored stripped, as the
  other kinds already did.

## v1.10.2 — 2026-11-02

REST connectors read more real APIs, and stop with a clear message when an answer cannot be read,
instead of syncing nothing. Workflows re-check their declaration after each ingestion. Error
messages no longer carry the values of a row. One small migration.

### Before you upgrade
- **Take a backup.** This release carries one migration, V86: a new table,
  `core.workflow_undeclared_value`. It is a plain `CREATE TABLE`, with no lock on existing tables.
  Migrations are forward-only. See `docs/operations/upgrade.md`.
- **A rest-generic run that used to end `Completed` can now end `Failed`.** Each case below lost
  data in silence. Run `lm validate` on your connectors, then watch the first runs.
  - The endpoint answers `200` with XML or an HTML login page. The run stops with
    `the response is not JSON (Content-Type application/xml) — rest-generic reads JSON`. Before, it
    showed `Completed` with 0 records. SOAP is unchanged.
  - The source sends back the cursor it was given and still says there are more pages. The run stops
    with `Endpoint 'events': the source sent back the cursor it was given while saying more pages —
    the cursor is not reaching it (check cursor_binding, and cursor_param or cursor_var)`. Before, it
    showed `Completed` with the first pages only.
  - A `cursor` or `relay` page says "more" but carries no cursor. The run stops. Before, it showed
    `Completed` with the rest unread.
  - A pagination flag (`has_more_path`, `last_path`) that is not a boolean, a count path that is not a
    number, or a pagination path that selects several values is refused. The message names the key and
    the JSON type, never the value.
- **An entity name of 62 characters or more is refused** when you apply it:
  `name has 62 characters; at most 61 — its view v_<name> must fit PostgreSQL's 63-byte names`.
  Before, PostgreSQL cut the view name without a word. An entity already stored under a longer name
  still loads.
- **The hub refuses a malformed identity at the door.**
  - On a `dev-bypass` hub, an `X-Tenant-ID`, `X-User-ID` or `X-Impersonate-Tenant` that is not a
    positive integer gets `400 {"error":"X-Tenant-ID must be a positive integer"}`. `X-Tenant-ID: 0`
    is refused too: leave the header out for a caller without a tenant. Before, the header was
    dropped and the request ran with no tenant and every dev role.
  - A token whose `tenant_id`, `user_id` or `acting_as_tenant` is zero, negative, fractional or too
    large gets `401`. Before, `1.9` was cut to tenant 1.
- **Fix scripts that read error bodies.**
  - Refusals from the connector, entity, view, process, workflow, export, secret and source doors,
    and from the rate limiter, are always JSON: `{"error": …}`. Before, some came as YAML or text,
    following the request. Status codes and messages are unchanged.
  - `lm run get` (`error_message`), an export's `failure_reason`, the `502` bodies of the JDBC source
    doors and the batch writers' reasons no longer quote the database driver, which could repeat a
    value of the row. They read `<what failed> failed (SQLSTATE 23505)`. A syntax or structure error
    keeps its sentence. The full text stays in `error_stack` and in the hub log.

### After you upgrade
- **A `promote` path with a filter or a wildcard stores one value.**
  `$.status.conditions[?(@.type=='Ready')].status` now stores `False`, not `["False"]` (or NULL in a
  boolean column). Several values give an empty cell and one cell error. Rows already written keep
  their old text until they are read again. `jsonb` columns and plain paths are unchanged.
- **A whole-number column that receives a decimal now widens under a view.** An entity's views are
  rebuilt around the change. Before, PostgreSQL refused it and every later run failed on the same
  chunk. A widened column is a plain `numeric`.

### Added
- **Workflow re-check after each ingestion.** `spec.check.trigger: ingestion` re-reads the status
  values after every completed run that writes the watched table. A spelling no earlier report named
  raises one `workflow.undeclared.<workflow>` event: `--events 'workflow.undeclared.*'`. It is not a
  decision, so it is not in the inbox.
- **Workflow `spec.on.order`** names the column that orders a document's versions. Dormancy and due
  sweeps then work on a fused entity view, and read the latest version. `apply` reports
  `invalidOrderValues`, `keysWithSeveralRows` and `columnsUnverified`.
- **Dormancy and due messages carry your columns.** `{name}` in `message` reads a column of the
  watched table, and `fields: [...]` adds columns to the payload. A reserved name (`{state}`,
  `{since}`) wins. Whoever receives `fields` sees those columns.
- **rest-generic**:
  - `spec.tls.ca_secret` trusts an internal CA, per connector. There is no skip-verify switch.
  - An endpoint `mapping` runs hooks, Kotlin included, over its promoted columns.
  - `transform: parse_quantity` reads `100m` as `0.1` and `64Mi` as `67108864`.
  - `unique_key: { path, transform: last_path_segment }` keys an item by its self link.
  - `pagination.total_header: X-Total-Count` checks the declared total from a response header.
  - `pagination: { kind: none, response_path: … }` reads a list returned in one answer.
  - The preset `spring-paged-model` reads a Spring `PagedModel`.
  - `cursor` pagination no longer needs `has_more_path`: an empty cursor ends the read.
  - `body-link` and `json-api` follow a link object by its `href`.
  - `auth: { kind: bearer, scheme: Token, … }` sends `Authorization: Token …`.
  - `lm source rest probe` finds a lone list under an unknown key, and always drafts `response_path`.
- **`lm config set-context NAME --tenant ID --user ID`** gives a context the identity a `dev-bypass`
  hub needs. A remote `https://` context refuses it. The `401` now says how to fix it.
- **`deploy/helm/up.sh`**: `KIND_CONFIG=<file>` and `LUMNIK_HOOKS_CONFIGMAP=<name>`.

### Fixed
- `LUMNIK_TOKEN` works on a machine with an expired `lm login` session. Before: `auth: refresh failed`.
- After a column changed type, the readonly pool and the table browser could fail once per pooled
  connection with `cached plan must not change result type` (a `500` in the browser). They no longer
  keep a prepared plan.
- Dormancy and due sweeps over a fused view are much faster: a repeat sweep over 100,000 documents
  went from 87 s to 1.9 s.
- An entity apply or delete that fails while rolling back reports the real cause. Before, a precise
  `409` could turn into a generic `500`.
- On a host set to Turkish, `parse_email lower: true` emptied the cell and `after_process: archive`
  became `LEAVE`. Case is now folded the same way everywhere.
- Deleting a rest-generic connector drops its hybrid table under `connector.*`.
- A next link that already carries the query parameters no longer gets them added again.
- A transaction left half-done by an abnormal failure is rolled back, not committed by the pool: the
  take-down of a connector, an app apply, a run cancel, an entity apply, a table creation.

## v1.10.1 — 2026-10-25

Fixes for a first install and for clearer messages. No migration, nothing to do before upgrading:
status codes and JSON shapes are unchanged, only some English wording.

### Fixed
- **`deploy/selfhost/up.sh` no longer writes a fresh `.env` over an earlier install's volumes.**
  The volumes keep the passwords of the `.env` that created them; new secrets used to leave Keycloak's
  admin and the realm accounts locked. It now stops, writes nothing, names the volumes, and prints
  two ways out: put back the old `.env`, or `docker compose -p <project> … down -v`, which deletes
  the data. If Docker cannot list the volumes, it stops too.
- **`lm ask`, `lm chat`, `lm rag search` and `lm scopes` say why Ask is not there.** On this edition:
  `this hub's build has no Ask: lumnik Open has no chat, no lm ask and no semantic search (lm module
  list shows no rag module); Ask ships in lumnik Pro`. Before, they printed
  `API error 404: Unable to find matching target resource method`.
- **The no-scopes warning says what is lost on this edition**: `no scopes declared — a user bound to
  a scope will not see this connector, its runs or its dead letters`.
- **English text says "scope", "business app" or "business user"**, not the French "métier": hub
  messages, `lm` and TUI help, docs. Two `kind:Workflow` apply refusals now read
  `belongs to another scope` and `in a scope you do not hold`.
- The v1.10.0 notes said a mapping naming "a column the file does not hold" is refused. It is refused
  only when the columns are declared (a headerless file with `columns:`, or `parser.lines: true`).

## v1.10.0 — 2026-10-25

A manifest that would fail a run is now refused when you validate it: a hook that does not exist, a
parameter it does not read, a column outside the declared ones, a wrong shape. Events are no longer
missed when database transactions end out of order. Processes say when they have read a run.
Workflows alert on due dates. New hooks read EDIFACT, fixed-width files and Windows mojibake.

### Before you upgrade
- **Take a backup.** This release carries ten migrations (V76–V85). Migrations are forward-only.
  See `docs/operations/upgrade.md`.
- **Removed secrets are deleted for good.** V84 deletes every secret removed with `lm secret rm`
  before this release, in every tenant. The value is gone, not hidden. This cannot be undone.
- **Plan for short locks at first boot.**
  - V85 builds two indexes on `core.event_outbox`. Writes to the outbox wait while they build.
  - V78 checks every dead letter once under a table lock.
  - Time both on a copy if those tables are large.
- **Run `lm validate` on every manifest.** Each of these used to pass and now is refused:
  - in a csv-file mapping: an unknown hook, a parameter the hook does not read
    (`upper hook: unknown parameter 'colums' — accepted: columns`), parameters that are not a map,
    a tier that is not a list, an unknown key under `spec.mapping`, a column that is not declared
    (a headerless file with `columns:`, or `parser.lines: true`; a header read at run time is not checked),
    a value outside a knob's allowed values, two `regex-extract` writing the same column;
  - a boolean written `yes`, `no`, `on` or `off`: write `true` or `false`;
  - a `mapping:` block on `jdbc-generic` or `rest-generic`: those rows land as the source holds
    them, remove the block;
  - in rest-generic `spec.defaults`: `base_url`, `auth`, `default_rate_limit`, `graphql_path` or a
    key that switches the request shape;
  - a GraphQL `incremental.param` the query does not declare;
  - a Kotlin `script:` that is not `classpath:` or `hooks:`, and `column:` on a `kotlin` hook;
  - an unknown SOAP `{{placeholder}}`, an unknown `on-error` mode.
- **Fix scripts that parse `lm` output.**
  - `lm apply -f`, `lm process apply` and `lm workflow apply` print one line, not JSON.
  - `lm -o yaml` uses the JSON key names (`recordsIn`, `cellErrors`).
  - `lm inbox` prints `[acked]` and English ages.
- **Fix scripts that close dead letters.** `lm dlq replayed` needs `--new-run-id`: the run that
  carried the row. An entry no run carried is closed with `lm dlq discard`. Past `REPLAYED` entries
  with no run become `DISCARDED`.
- **Fix scripts that call the API by hand.**
  - The notification, integration and tenant-user doors refuse an unknown JSON key with `400`.
    Write keys in camelCase (`entityFilter`, not `entity_filter`).
  - `GET /api/entities/{name}` answers `400` for a filter on a column it cannot filter. Before, the
    filter was ignored and every row came back.
  - A `409` from the identity and secret doors now carries `{"error": …}`. Before, it was empty.
- **Helm: authentication is on by default.** `auth.mode` is `oidc`. `dev-bypass` renders only with
  `auth.iUnderstandNoAuth=true`.
- **A REST header `value_env` that resolves to nothing stops the run.** It reads `lm secret` first,
  then the environment. The run stops with `Header X unavailable (env=Y)`. Before, the header was
  left out.

### After you upgrade
- **Columns declared `on-error: dlq` or `fail` now act.** Before, the mode was accepted and ignored.
- **`lookup on-missing: null`** (unquoted) now empties the cell, as documented. Before, it kept the
  value.
- **Kotlin `context` values keep their YAML types.** A script that casts a number `as String` fails.
- **rest-generic incremental runs look back.** The next request starts before the mark, by the
  last run's length plus 60 s. Rows near the mark are read again and upserted.
  `incremental.lookback: 0s` restores the old behaviour.
- **GraphQL incremental runs now read only what changed.** The mark goes in the query variables.
  Before, it went in the URL, and every run read everything.
- **Entity columns fed by numbers become numbers.** All whole numbers fuse as `bigint`, any decimal
  as `numeric`. Before, both were text. Re-apply the entity. The entity JSON still sends strings.
- **Archive names carry the file's time**: `deliveries.20261022T163544Z.csv`. Update anything that
  looked for the old names.
- **The default dormancy alert is in English.** `spec.dormancy.message` sets your own sentence.

### Added
- **Processes say when they have read a run.** `lm run get` shows `EVALUATED`;
  `lm run get ID --wait-evaluated` waits for it.
- **Workflow due dates.** `spec.due` alerts `decision.overdue` once per document and deadline.
- **New hooks and options**: `fill-down` (carries a value onto the empty cells below it),
  `fix-mojibake`, `parser.lines: true` (one line, one row: fixed-width files and logs),
  `split-row escape:` (EDIFACT) and `position:`, `regex-extract required:`, `to-uuid generate-from:`,
  `parse-number integer: true`.
- **Kotlin hooks from the operator's folder**: `script: hooks:<name>.kts`, loaded from
  `LUMNIK_HOOKS_DIR` and compiled at apply. Each run records the scripts it ran and their SHA-256.
- **rest-generic `auth.kind: oauth2`** (client credentials). `lm source rest from-openapi` drafts
  auth from the spec.
- **Entities**: `columns.<col>.prefer:` picks the source that wins a column;
  `columns.<col>.conflicts: false` stops reporting sources that progress. `lm entity history` shows
  who asserted a decision and why.
- **Filters**: `lm inbox --process/--type`, `lm observations list --workflow`, and
  `lm observations transitions` for the transition journal.
- **`lm ask --previous`** asks a follow-up question.
- **SOAP `{{page}}`** pages a SOAP source.

### Fixed
- **No event is missed when transactions end out of order**, by the live tail, webhooks, email or
  processes. An event waits while an older write transaction stays open; the hub logs a warning
  after two minutes.
- A local or sftp file replaced with the same name and size is read again.
- A csv full refresh no longer counts changed rows as removed.
- An unreachable jdbc source gives one plain sentence on the run.
- A view over a column its entity lost answers `400` naming the column, not `500`.
- An entity apply or delete refreshes every tenant's schema card.
- A SearchIndex on a hub without a Search provider reports `not_installed`, not `building`.
- `deploy/selfhost/up.sh` keeps the overlays the stack was started with.

## v1.9.0 — 2026-10-20

A hub table now holds what its source holds: one row per key for a database table, the file's rows
and no others for a single CSV file. Dates keep their type through an entity, align across sources,
and read the same whatever zone the hub runs in. `lm ui` becomes the integrator's workbench: every
kind can be browsed, created and acted on without leaving it. A caller bound to a métier is now
bound everywhere: connectors, runs, dead letters, workflows and the decision inbox.

### Before you upgrade
- **Take a backup.** This release carries six migrations (V70–V75), and migrations are
  forward-only. See `docs/operations/upgrade.md`.
- **Plan for a lock at first boot.** V73 rebuilds the unique key of every existing `t_*` table as
  `(tenant_id, _row_hash)`: one index per table, and every table stays locked until the migration
  commits. Time it on a copy if your tables are large.
- **Add `--force` to scripts that delete.** `lm connector delete`, `lm entity delete` and `lm search
  rm` now ask you to type `delete`. Without a keyboard they stop: `aborted: no confirmation read
  (EOF) — pass --force in a script`, and nothing is deleted.
- **Stop using `lm migration apply` and `lm mapping`.** Both are removed. The hub migrates at every
  start; the mapping template surface acted on nothing (V70 drops its table).
- **Check manifests the validator now refuses.** Each of these used to pass `lm validate` and fail
  every run:
  - a `jdbc-generic` table with no `schema`, on the table or in `defaults`;
  - an `sftp` csv-file with a strict host key (the default) and no `host_key_fingerprint` (the hint
    gives the `ssh-keyscan` command for your host and port);
  - a REST endpoint with `pagination.kind: custom`.
- **Helm: OpenTelemetry is now off by default**, as on self-host. If your hub exported traces, add a
  `hub.extraEnv` entry `QUARKUS_OTEL_SDK_DISABLED=false`.

### After you upgrade
- **Watch the first run of each `jdbc-generic` table.** It moves the table to one row per key:
  the newest version of each key stays, the others are removed, and `lm run get` reports how many.
  Two different rows under one key now fail the run naming `pk_columns`: declare the source's real
  primary key. A key combined with an `on-conflict` other than `SKIP` is refused.
- **Watch the first run of each single-file CSV connector.** A `csv-file` reading one local file
  (no glob, `after_process: none`) now removes the rows the file no longer holds. A run that would
  remove more than 30% of the table fails and removes nothing; `spec.refresh.max_removed` changes
  the limit (`off` disables it).
- **Re-apply your entities** (`lm entity apply -f …`, same manifest). A view is compiled at apply,
  so an existing entity keeps its old rules until then. After it:
  - each source key is read from the newest run that brought it, so an updated source row no
    longer conflicts with its own old version;
  - a column every source holds as a date stays a `date`, and dates mixed with timestamps become a
    `timestamptz` (a date is its midnight UTC). A column with one text source stays text;
  - a source's day and another's time on that same day agree instead of conflicting;
  - a join key that is a date or a time finds a day-keyed lookup row.
- **If your hub does not run in UTC, expect dates to read differently.** Views, view filters,
  process rules and messages, entity reads and raw rows now all read and write in UTC, so the same
  filter picks the same rows everywhere. The published Docker image runs in UTC.
- **If a webhook or n8n flow parses timestamps by exact format, check it.** View JSON and the
  process payload `fields` now carry `2026-07-01T00:00:00.000500Z` (microseconds kept) instead of
  `2026-07-01T00:00:00.000+00:00`. Both are RFC 3339.
- **Review notifications and webhooks if you use `scope:*` roles.** Notification rules,
  integrations, deliveries and the event stream are now tenant-wide administration: a caller
  bound to a métier is refused them. Existing subscriptions keep firing; `lm notify list` and
  `lm integration list` show what is there.
- **A credential now leaves with the last connector that uses it.** The delete confirmation names
  it.
- **SOAP `{{secret:NAME}}` now reads `lm secret` first, then the environment.** A tenant secret
  outranks a hub variable of the same name; write `{{env:NAME}}` to read the environment only.

### Added
- **`lm ui`, the integrator's workbench.** New pages: `:entities` (rows, identities, history),
  `:tables` (the `t_*` tables with real row counts and their raw rows), `:views`, `:apps`,
  `:workflows`, `:exports`, `:search`, `:integrations`, `:notify`, `:secrets` and `:context` (switch
  hub without leaving). `:new` creates every kind, validating before it applies. A JDBC source is
  onboarded from the TUI, a REST endpoint is pre-flighted and probed there, and `/` filters most
  lists. Every action runs off the screen's loop: a slow hub no longer freezes a key.
- **A jdbc connection declares its zone.** `spec.connection.zone: Europe/Paris` reads a source's
  `timestamp` (no time zone) in that zone, each time at its own offset. Without it, such times are read as UTC, as before. To move rows already landed:
  `lm apply`, `lm endpoint reset-cursor`, `lm connector run`.
- **jdbc `source.tables[].target`** names the hub table a source table lands in.
- **Delete says what goes before it asks.** `lm connector delete` names each table, its rows and the
  credential that goes with it; `--dry-run` on connector delete and `lm endpoint purge` show it
  without deleting.
- **The audit trail records connector, entity, view, workflow and process writes.**
- **New commands**: `lm entity list`, `lm app get NAME` (an applyable manifest), `lm view NAME
  [KEY]` (a saved view by name), `lm outputs replay ID`.
- **Settings that reach the hub**: rate limits, the workflow sweep and OpenTelemetry can now be set
  through `.env` on self-host and `hub.extraEnv` on Helm.

### Changed
- **A métier-bound caller is bound everywhere.** Connector doors (get, update, delete, run, pause,
  endpoints, tags) act only on connectors whose scopes the caller holds, and lists are filtered;
  so are runs, dead letters, the `lm source` doors, workflow graphs and tape, and the decision
  inbox. Another métier's object is the uniform `403 {"error":"scope not granted"}`. A caller with
  no `scope:*` role keeps tenant-wide administration.
- **A second connector cannot write another connector's table.** Its run fails naming the holder
  and the way out (jdbc: `target`; csv: rename the connector). A sharing that existed before
  keeps working, and deleting one of the sharers removes only its own rows.
- **A row identical to another tenant's is stored** (it was silently dropped while the run counted
  it).
- **A SearchIndex re-apply that removes or changes what is served is withheld** until a rebuild of
  the new declaration cuts over, and an index made invalid by an entity re-apply serves nothing.
  `lm search status` shows `withheld` and `invalid`.
- **The flat connector door (`lm connector apply -f`) creates only what it can run**: `jdbc-generic`,
  `rest-generic` and unknown types are refused naming `lm apply -f`.
- **Errors stop quoting what they should not.** A webhook delivery, a REST probe or run, a database
  failure and a workflow apply now say the kind of failure and its SQLSTATE, never a message that
  can carry a URL credential or a stored value. Rows written before keep their text.
- **Output**: `lm config view` redacts tokens (`--raw` shows them); `lm connector run` prints one
  run id per endpoint; `lm dlq list` shows whether an entry was replayed or discarded; `lm view`
  says when the 1 000-row cap dropped rows; `lm secret set` without `--description` keeps the
  stored one; the `lm inbox` header reads `WHEN`.
- **Refusals that were 500s**: a taken connector name is a 409 naming its holder; a malformed CSV
  row in a one-shot ingest is a 400 naming its line; a body over 10 MB says the limit; an
  integration in `HMAC` or `BEARER` mode without a secret is refused; a schedule on `lm source jdbc
  add` must be a 5-field cron.

### Fixed
- A connector delete no longer removes a table another connector shares, or another tenant's rows.
- A process rule on a `DATE` column fires on the day it names, whatever the hub's zone.
- Several replicas no longer copy an audit row twice.
- `lm migration status` no longer fails on a schema with no applied migration.
- A SOAP or GraphQL endpoint without `method` is stored as `POST`, the method it is sent with.

## v1.8.1 — 2026-10-15

What the documentation already showed is now in the binary: export files shaped for a partner,
corrections that name a row the way you see it, and a time zone you can declare. And a date and
time with no time zone is now stored the same way wherever the hub runs.

### Before you upgrade
- **Nothing to do.** No migration, no new setting.

### After you upgrade
- **If your hub runs from the jar on a machine not set to UTC, read this.** A date and time with no
  time zone used to be stored in that machine's zone: `23:30` landed as `21:30` UTC on a machine in
  Paris in summer. It is now stored as UTC. This concerns `parse-date` with a time, and a
  `jdbc-generic` source column of type `timestamp`.
  - The published Docker image runs in UTC and was never affected.
  - Rows already landed keep their value until their source row changes.
  - If the source's times are in a known zone, say so: `parse-date: { …, zone: Europe/Paris }`.

### Added
- **Exports shaped for a partner.** A column can be renamed in the file (`as:`) and formatted:
  `lookup` (your codes to the partner's), `format-date`, `format-number` (decimal comma, fixed
  decimals), `mask` (hide personal data). `spec.filter` keeps only some rows. A value a formatter
  cannot write fails the run and nothing is published. Existing export manifests are unchanged.
  See *Shape the file for a partner* in the exports page.
- **`parse-date` takes `zone:`**: say which time zone the source's times were written in.
- **Name a row by what you see.** `lm entity assert-same` and `lm entity assert-distinct` take
  `<source table>:<source id>`, the same pair `lm entity history` takes:
  `lm entity assert-same Customer --left t_res_crm:9003 --right t_res_erp:C-003 --reason "…"`.
- **A guide to entity resolution** for the installer, with every screen from a live hub
  (*Entities — resolve*).

### Changed
- `lm` 1.4.1 (the assertion handles above).

## v1.8.0 — 2026-10-15

The hub now sends data out as well as taking it in. Three capabilities land whole:
- **Entity resolution** gives the same customer or product one identity across systems that never
  shared a key, and lets a person correct it.
- **Managed exports** deliver an entity as CSV to SFTP or S3, on a schedule or on demand, without
  ever overwriting a file.
- **Queued runs** let a busy endpoint wait for its turn instead of refusing.

Views read past their old 1 000-row cut. And a long list of hot paths stopped holding a database
connection or reading a whole table when they didn't need to.

### Before you upgrade
- **Set `LUMNIK_ENTITY_RESOLUTION_HMAC_SECRET`.** The hub refuses to start without it: 16
  characters or more, not the placeholder.
  - `deploy/selfhost/up.sh` adds it to your existing `.env` for you.
  - With Helm, set `secrets.entityResolutionHmacSecret`.
  - Keep it with your other secrets: changing it later invalidates every resolution fingerprint and
    every open page link in a view.
- **Take a backup.** This release carries 21 migrations (V49–V69), and migrations are forward-only.
  See `docs/operations/upgrade.md`.
- **Delete any duplicate SearchIndex you don't want.** If two SearchIndex manifests target the same
  entity, the upgrade keeps the earliest valid one and purges the other.
- **Decide on webhook history.** Deliveries older than 90 days are purged at the first 05:00 run
  after the upgrade, and can no longer be replayed. Set `LUMNIK_WEBHOOKS_DELIVERY_RETENTION_DAYS=0`
  to keep everything.
- **The database image is now `pgvector/pgvector:0.8.6-pg16`** in the compose and Helm files.
- **Re-running `deploy/helm/up.sh` over a live cluster now refuses.** It used to regenerate every
  secret, including database passwords the database never learned.
  `LUMNIK_ALLOW_SECRET_REGENERATION=true` is the explicit way through.

### After you upgrade
- **Re-apply some entities with the same manifest** (`lm entity apply -f …`): every entity that
  declares `resolution:` or `joins[]`, and any entity a SearchIndex observes. Their views changed
  shape.
- **Rename reserved columns.** `_entity_id`, `_resolution`, `_source_id` and `_handle` are now
  reserved column names; a manifest that uses one is refused at its next apply.
- **Check values landed by rewriting hooks.** Before this release, rewriting cell hooks ran twice on
  every `csv-file` and `jdbc-generic` chunk: `regex-replace` could land `X-X-42`, and `split` came
  out mangled. Check data such hooks wrote.
- **Fix scripts that relied on `lm` exiting 0.** An unknown word after a command group (`lm
  connector lst`) now exits 1 instead of printing help and exiting 0. `lm export run` now reports
  `accepted`.

### Added
- **Entity resolution.** In a `kind:Entity` manifest, `resolution:` declares how rows from different
  sources become one entity: an ordered cascade of exact rules over normalised fields.
  - **What it never does**: an ambiguous match never merges, and a resolved link is never moved
    silently.
  - **Reviewing**: `lm entity ambiguous NAME` lists what needs a human, and `lm entity history NAME
    SOURCE ID` explains a decision, including which entities were set aside and why.
  - **Correcting**: `lm entity assert-same` / `assert-distinct` record a correction that survives
    every replay. Retracting a `same` splits the identity back off.
  - **Replaying**: `lm entity resolve NAME` replays the whole entity.
  - **In the TUI**: `:ambiguous` shows the same list.
  - **In the entity view**: rows carry `_entity_id` and `_resolution`, and unresolved rows carry a
    `_handle`, so `lm conflicts list` can name every row.
- **`kind:Export` — deliver an entity as CSV to SFTP or S3.**
  - **The file**: deterministic bytes (UTF-8, CRLF, a stable order).
  - **Publishing**: always atomic and never over an existing file. SFTP uses a `.part` file and a
    rename, with the host key always verified; S3 uses a conditional multipart upload with
    checksums.
  - **Running**: on a cron schedule (latest slot only, no back-fill) or on demand, with a ledger of
    every run.
  - **Commands**: `lm export apply|list|get|run|retry|runs|status`, and `lm entity export NAME -o
    FILE` for a one-shot download.
  - **Docs**: `docs/apps/exports.md`.
- **Queued runs** (`LUMNIK_RUN_QUEUE_ENABLED=true`, off by default).
  - **What changes**: a manual connector run, or an on-demand export, that meets a run already in
    progress waits as `Queued` and starts when the endpoint is free.
  - **Cancelling**: `lm run cancel` ends a queued run.
  - **Before turning it on**: upgrade every replica first; `docs/operations/upgrade.md` says why.
- **Views read past 1 000 rows.** `POST /api/views/render` pages with `pageSize` and an opaque
  `cursor`.
  - **The app's Fiches tab**: it pages, with the pager above and below the results, and filters
    through typed controls built from each column's kind.
  - **Filters that can never match** on a column's type are refused with a 400, instead of
    returning an empty table. Scientific notation (`1e-5`) is accepted.
  - **`spec.links`**: a cell can lead to a filtered view or to an external page.
- **`joins[]` on `kind:Entity`.** A many-to-one lookup table enriches an entity after fusion: no
  match gives NULL, several matches give NULL plus a conflict entry. Keys compare by numeric value
  (`1000021` joins `1000021.0000`).
- **JDBC dialect providers.** PostgreSQL is now a provider behind `lumnik-jdbc-spi`, and a connector
  resolves its dialect strictly: an explicit `dialect:` wins, otherwise exactly one provider must
  accept the URL. `docs/connectors/jdbc/writing-a-provider.md` explains how to write one.
- **Choosing what an app shows.**
  - **`spec.tabs`**: on a `kind:App`, it lists the tabs that app shows. A tab this hub does not offer
    comes back as a warning, never a refusal.
  - **Seeing the result**: `lm app list` shows your apps, and `lm module list` shows each module
    with the reason it is active or not.
  - **Docs**: "Choosing what your hub offers".
- **Proposal dossiers.** `POST /api/proposal/check` replays a prospect's dossier against your real
  data, read-only. `lm proposal draft` turns it into a `kind:Workflow` draft, and never applies it.
- **SearchIndex declarations.** `lm search apply|rm|query|status|rebuild` and the
  `titleField`/`links` keys. This edition carries no Search provider, and
  `GET /api/search/capability` says so.
- **Webhook delivery retention.** `LUMNIK_WEBHOOKS_DELIVERY_RETENTION_DAYS` (default 90) bounds the
  delivery journal, which used to keep every payload and response forever.

### Changed
- **Webhooks and email are sent after their batch commits**, with no database transaction held
  across the remote call.
  - **Webhooks**: delivery is at-least-once, and `X-Lumnik-Event-Id` is the idempotency key.
    HMAC/Bearer retries that used to fail now deliver.
  - **Email**: a crash between commit and send loses that batch's mails instead of sending them
    twice.
  - **Failures**: one failing event, or a NUL byte in a receiver's answer, no longer stalls the
    consumer.
- **The outbox drains far faster**: about 6 200 events per tick instead of 100.
- **Local CSV says when something is wrong instead of ending quietly.**
  - **A missing cursor file**: if the cursor's file is gone while later files wait, the run fails
    and names the fix, `lm endpoint reset-cursor <connector>/<endpoint>`.
  - **A file removed mid-run**: a listed file removed before the run reaches it fails the run.
  - **Already-read files**: a fully read, unchanged file is not read again.
  - **New files**: the folder is listed once per run, so a file dropped mid-run waits for the next
    run.
- **Remote CSV (SFTP/S3) keeps one connection per run** instead of one per chunk, and relists every
  100 files. Your SFTP server's idle timeout and session cap now apply to a whole run.
- **Scheduled runs and exports are bounded per instance**: 4 and 2, set with
  `lumnik.connector.max-concurrent-scheduled-runs` and `lumnik.export.max-concurrent-scheduled-runs`.
  Runs beyond the bound wait instead of failing on pool timeouts.
- **Faster where it was slow**, each change measured in its PR: the runs list, the data freshness
  indicator, the inbox, the delivery pages, JDBC chunk fetches, row hashing and date parsing, and
  repeated REST reads of unchanged rows.
- **Inbox acks**: only an ack written by `POST /api/inbox/{id}/ack` folds a decision; a hand-emitted
  ack event no longer does.
- **`lm source jdbc discover --skip-pattern`** defaults to empty; the dialect applies its own
  defaults.
- **The app no longer shows a Chat tab** in this edition, where it never worked.

### Testing
- **OTK silver**: 182 of 182 scenarios with 0 findings on this tree. The managed-export delivery case
  needs a real SFTP destination and stays dormant without one.
- **`lm` binaries**: this release ships `lm` **1.4.0** (archives and `checksums.txt` alongside).

## v1.7.3 — 2026-09-20

A métier app no longer needs a hub rebuild. This release's headline is `kind:App`: declare a métier
app's title, scope, icon and theme as a manifest, apply it, and the app surface picks it up live.
Everything else here tightens doors that were already meant to refuse and, in a few places, quietly
didn't.

### Added
- **`kind:App` manifests.** `lm app apply -f app.yaml` declares a métier app at runtime — title,
  `spec.scope`, a curated icon, and an accent/background theme (checked for WCAG AA contrast,
  since the accent colour is the chat bubble's background, not just its text). `lm app rm` removes
  one, refusing rather than silently promoting a successor if it would leave the deployment with no
  default app. The app surface (`/app/?m=<tag>`) now resolves its identity from this live registry
  instead of a name baked into the build: an unrecognized or out-of-scope tag gets a clear refusal
  instead of silently opening the wrong app.
- **`kind:Workflow` and `kind:View` gain delete and enable/disable**, matching what `kind:Process`
  already had. `lm workflow rm|enable|disable` and `lm view rm`.
- **Webhook deliveries carry `X-Lumnik-Event-Id`.** If you subscribe to both a `decision.*` event
  and its later acknowledgement, this header — the same id on the initial delivery, every retry,
  and every replay — is what lets you join the two without inventing your own correlation key.
- **The hub reports its own edition, and `lm login` shows it** alongside the binary version already
  printed there.
- **Six `lm` detail commands honour `-o json/yaml`** where they used to silently print the table
  form regardless: `describe connector-type`, `dlq get`, `secret describe`, `rag status`, `mapping
  get`, `hook get`. `hook get` also now decodes the *right* response shape — it used to print a
  correct id and silently blank everything else.
- **`lm hook apply/delete/reload` refuse honestly** instead of a bare 404. Hooks are registered
  once, from classpath manifests, at startup; there is no live CRUD to route those commands to,
  and now they say so.

### Changed — read before upgrading
- **A connector manifest apply and a flat CRUD write can no longer race each other into handing a
  manifest to the wrong métier.** Four apply doors (View, Process, Workflow, Entity) used to check
  who owns a name and write it in two separate steps; a concurrent legitimate apply landing between
  them could move a manifest out of a scope its actual owner still holds. The connector apply door
  gets the same guarantee through a row lock, since it works differently under the hood. Nothing
  changes in a manifest you apply alone; this only closes a window that needed two integrators
  racing the same name.
- **A connector edit that omits `tags` no longer wipes its scope.** If you use the `get → edit →
  apply` round trip on a scoped connector and your edited body doesn't carry `tags`, the connector
  keeps its existing scope grant instead of silently becoming visible tenant-wide. (`tags` are also
  now carried by the flat create/update door at all — a short-lived gap this same release closed
  and then closed again.)
- **A malformed cron schedule on the flat connector door is refused at write time**, not discovered
  later as a connector that silently never runs. The manifest apply door already validated this;
  the flat door now shares the same check.
- **`spec.scope` is validated the same way on every manifest kind.** `kind:View`, `Process` and
  `Workflow` used to accept a scope tag no Keycloak role could ever carry — the manifest applied
  cleanly and then was invisible to every scope-bound user, with no way to fix it afterwards.
- **An Ask answer that has to give up now always tells you why**, whichever of the three ways it
  gave up: no schema, a rejected generated query, or zero matching rows. All three now carry the
  same door signpost when your scope declares a lifecycle or a fused entity that could have
  answered instead.
- **A column you renamed with `map-columns` stays where it was** in the row instead of jumping to
  the end.
- **The schema shown for a dynamic table follows the source's real column order** again in every
  case — a storage detail had been scrambling it in the schema card (and in the text an ask query
  is generated against) even though the table itself was already correct.
- **A second connector mapped onto a column an earlier one created no longer fights it.** If a
  later chunk would need a wider column type than the one already on disk, the writer now checks
  the real table before deciding, instead of trusting its own fresh guess and failing on the
  insert that should have widened it.
- **`GET /app` redirects to `/app/`** instead of a bare 404.

### Testing
- The acceptance harness's Gold badge (`make otk-gold`) now measures coverage of a fixed 136-case
  catalogue instead of a scenario count that measured nothing meaningful. A new calibration mode
  (`make otk-calibrate`) deliberately breaks the hub with a declared fault to prove the checks can
  still fire, not only that they stayed quiet.
- This release ships `lm` **1.3.2** binaries (six archives, `checksums.txt` alongside).

## v1.7.2 — 2026-09-15

A patch release about refusals that said nothing. A `400` from the API used to reach `lm` with no
body at all, so the sentence naming your mistake never left the server. A run whose row had been
deleted mid-flight ended without telling anyone. And this is the first release you can install
without a Go toolchain.

### Added
- **Pre-built `lm` binaries are attached to this release.** Five archives — macOS (Intel and Apple
  Silicon), Linux (x86-64 and arm64), Windows x86-64 — with a checksums file beside them. Take the
  one for your platform, unpack it, put `lm` on your `PATH`; the Go toolchain is now needed only if
  you would rather build. The archives carry **`lm`'s own version**, which advances on its own tags
  rather than the hub's — that is why `lm_1.3.1_…` hangs on a `v1.7.2` release. `lm version` prints
  that number for a downloaded binary and `dev` for one you built, which is the line to quote in a
  bug report.

### Changed — read before upgrading
- **A refused request now tells you why.** Eleven doors used to answer `400` with an empty body, so
  `lm` printed `API error 400 (no details from the server)` and the admin console sent you to the
  server log to find the sentence. The sentence now travels on the wire. Nothing you send changes;
  what comes back does. One gap is deliberately left named rather than claimed closed: a request
  body malformed enough that the JSON parser gives up still answers empty.
- **A manifest key written with nothing after it is treated as absent — except inside a map you
  wrote.** `rename: {id: null}` still refuses, because "rename id to nothing" is a typo and not an
  omission; a declaration left empty means you did not declare it. The two look identical in YAML
  and only the schema tells them apart, so the doors now ask for absence by name instead of
  guessing. If a manifest of yours relied on the older, inconsistent reading, `lm validate` will
  say so before an apply does.
- **Building from source now needs Go 1.26+** (the floor is `lm/go.mod`, which CI follows). This
  only concerns you if you build rather than download.

### Fixed
- **A run whose connector was deleted mid-flight no longer goes silent.** The run row is read once
  when the chunk loop starts, and deleting a connector removes its runs — so a run already under
  way could find its own row gone. It then either left the row stuck at `Running` until the next
  restart, or finished it `Failed` **without emitting the event**, which is what `lm run list`, the
  TUI and every webhook subscriber read. It is a refusal now, announced like any other ending.
- **A chunk whose refusal could not even be built escaped the same funnel** — one layer down, the
  same defect.

## v1.7.1 — 2026-09-14

A patch release about what a key written with nothing after it means. Three blocks and one path
answered that question four different ways, and one of the answers moved your processed files into a
directory literally named `null`. Also: a first boot against an empty database stops logging errors
it was already recovering from on its own.

### Changed — read before upgrading
- **`spec.target` is no longer required, and your manifests can lose the line.** Its only key —
  `indexes` — was already optional, so every csv and jdbc manifest carried a `target: {}` the runtime
  read nothing from. On `csv-file` the block is now optional: write it and it is still checked key by
  key. On `jdbc-generic` it is gone entirely — nothing on that kind ever read it, since a jdbc
  connector's indexes are declared per table on `source.tables[].indexes`, so `target.indexes` was
  accepted and then dropped without a word. **A manifest still carrying the line keeps applying**, and
  a jdbc one now comes back with a warning inviting you to delete it. The same is true of csv's
  `spec.parser`, whose keys all carry a default. The manifests on this site and the `lm new` templates
  are already a line shorter.
- **`after_process: move` without an `archive_path` is now refused.** Written empty — `archive_path:`
  with nothing after it — it used to validate green and then move every processed file into a directory
  called `null`. Both layers close: `lm validate` refuses the combination, and an apply never stores
  that string whatever `after_process` says. A manifest of yours with that shape will now be refused;
  it was already not doing what it said.
- **Deleting the `parser` block now gets you the auto-detection the page promises.** An apply starts
  from the connector's existing configuration, so removing the block used to leave the previous run's
  delimiter in place, in silence. The same was true of `indexes`. Note what this does not do: removing
  an `indexes` declaration does not drop an index that was already created.

### Fixed
- **A first boot against an empty database no longer logs `relation does not exist`.** Scheduled work
  starts on its own threads, independently of the migrations, so its first tick could reach a table
  Flyway had not created yet — on `up.sh` against fresh volumes, and on a first cloud start. The error
  was caught and the next tick recovered, so nothing was ever lost; the log simply said otherwise.
  Scheduled work now waits until every migration has run.

### Added
- **`lm login` shows which binary you are running.** The page where you first meet a binary you may not
  have built now carries its version, next to the product signature. A binary you built yourself says
  `dev` — which is the truth, and a signal of its own.

## v1.7.0 — 2026-09-13

Six days of running the product against real sources — a live JDBC database, and a REST / GraphQL /
SOAP service the reader can start — rather than asserting about it. Five migrations run at startup,
one of them **deletes rows** and one **revokes a grant**: read **Changed** before upgrading. The
chat surface, the model bindings and the Kafka connector are closed modules and their changes are
not listed here.

This release also adds [**Where lumnik stands**](/docs/where-lumnik-stands.md) — one page carrying
the whole boundary: what is deliberately absent, what is started and not finished, and the one
thing we do not know yet. lumnik is **beta**, and that page says exactly what the word covers.

### Changed — read before upgrading
- **A cursor left by a different configuration is discarded, and the table is read again from the
  start.** Switching an endpoint between `full` and `watermark`, or changing the cursor column or
  the primary key, used to resume from the old position without saying so — a table of 100 rows
  reported 0 of 100, then 50 of 100. The stale position is now refused with a warning in the log,
  and the next run re-reads the table in full. Expect that one re-ingestion after any such change.
  `lm endpoint reset-cursor` asks for it on purpose.
- **A bounded run can end `Partial`.** A run that drains to the head of the data it found reports
  `Partial` rather than `Success`. If you parse run status, handle the fifth value.
- **Five migrations**, applied at startup:
    - One **removes the per-table mapping rows** `lm source jdbc add` used to write. Nothing ever
      read them back, and they held a name that `connector delete` never released — so a table you
      deleted could never be added again. Deleting them fixes that; no configuration of yours moves.
    - Three make a **deleted name usable again** — secrets, endpoints and integrations. A soft
      delete left the name reserved: `lm secret list` no longer showed it, `lm secret rm` answered
      *not found* for it, and creating it again failed with an anonymous `500`. The name is free now.
    - One makes the **audit trail append-only for the request-path database role**. Nothing in the
      hub ever wrote to it from there, but the grant allowed it — and an auditor reads grants, not
      intentions. No action needed unless your own tooling writes to `core.audit_event` as
      `lumnik_app`; it will now be refused.
- **An unknown key in a manifest is named instead of ignored in silence.** `poll_timeout: 50` in a
  spec that has no such key used to apply with no warning, so an integrator read a value the
  runtime never used. Nothing changes about what is accepted: the manifest is still valid, still
  applies, and the key is still stored — it just no longer reads as if it did something.

### Security
- **A disabled account can be refused at once instead of at token expiry.** Set
  `LUMNIK_AUTH_VERIFY_WITH_IDP=true` and the hub asks the identity provider on every request. It
  costs one call per request; off by default.
- **The audit trail cannot be edited or erased by the request-path role** (the migration above).
- **A refused configuration reaches you as a refusal, not as a `500`.** Whatever the door thought
  was wrong, it now says so.
- Every refusal is logged at `WARN` — previously some were, some were not.
- Credentials written inline in a manifest now draw an advisory that a successful `apply` hands
  back, instead of applying silently.

### Added
- **Cancel a running ingestion.** `lm run cancel <id>`, `c` on the TUI's `:runs` view, or
  `POST /api/platform/runs/{id}/cancel`. The run stops at the next chunk boundary; what was already
  written stays written.
- **A run says what it is doing, in the hub's log.** It announces itself at start and at every end,
  and each of its log lines carries the run id and the tenant — so two concurrent runs can be read
  apart. A run whose position stops moving is noticed rather than left turning.
- **The run ledger names the endpoint each row was read from**, so a multi-endpoint connector's
  history can be read per source.
- **A REST source's declared total becomes the run's witness** — when the API says how many records
  exist, the run checks itself against that number.
- **Integration as code.** Every `-f` door accepts a manifest on stdin, so a manifest can be piped
  from a generator or a secret store instead of landing on disk first. The discovery commands hand
  back data rather than a rendering, which makes them scriptable.
- `lm chat` accepts `:scope TAG`. An entity can declare the name it is called by, and a view
  inherits it as its title.

### Fixed
- **JDBC** — the reader pages on the whole primary key, so a composite key no longer skips or
  repeats rows. The persisted cursor reaches the last row: small tables are incremental too, and
  there is no tail re-read on every run. The guided `lm source jdbc add` refuses a table it cannot
  ingest, works in the schema you declared, and leaves nothing behind when it refuses. Secrets typed
  at a prompt are never echoed, and the terminal is restored if you interrupt with `Ctrl+C`.
- **A run could be left `Running` forever** — a transactional read was rewriting rows that carry
  JSON, which orphaned the run that owned them.
- **REST / GraphQL / SOAP** — a dead source no longer reads as a successful empty sync; the
  pre-flight test knocks the way a real run knocks, so it stops passing where the run fails; an
  authentication failure reports the request that was actually composed, headers included; a naive
  ERP timestamp lands instead of being refused, and when the database does refuse one, the reason
  reaches you.
- **`lm run list`** narrows at the hub rather than in the terminal, and says so when a page is full.
- An entity `apply` refusal carries the message it promises. A workflow can declare a lifecycle over
  the column name the source actually chose. The `apply` doors tell you about the scopes they are
  about to overwrite.
- The JDBC, REST, GraphQL and SOAP documentation pages were rewritten over benches you can run
  yourself, and the security section now reads like the rest of the site.

## v1.6.2 — 2026-09-07

The same tree as upstream v1.6.0 for everything that ships here, published under the next free
number: this edition's release proofs refused v1.6.0 and v1.6.1, each time on one upstream test
that could only run in the monorepo. Both tests are fixed; nothing that ships here changed. Read
the v1.6.0 entry below for what is new.

## v1.6.0 — 2026-09-07

Six days of using the product on a deployed stack, sixty-six fixes upstream. Two migrations run
at startup (identity V16–V18); one manifest field changes name — read **Changed** first. The
chat surface is a closed module and its changes are not listed here.

### Changed — read before upgrading
- **A connector's métier scope is declared in `metadata.scopes`.** The two older fields,
  `metadata.tags` and `spec.target.tags`, are refused at `lm apply` with the line to paste in
  their place. Rename the field; nothing else in the manifest moves. `lm connector tag` /
  `retag` became `lm connector scope ls|set|add|rm|sync`; `lm csv ingest --tag` is gone and
  `--scope` may be repeated. Stored data, JSON fields and API routes are unchanged, so an older
  `lm` keeps working against this hub — but a `scopes:` manifest applied to an **older hub** is
  accepted and silently unscoped. Upgrade the hub before the manifests.
- `lm run get`'s cell-error line now reads *"N cell(s) a hook could not process — the rows were
  still written"*: a hook may leave a value intact and still count it (see `fix-mojibake` below).
- `to-uuid` gains `on-invalid: null | generate | keep` for a cell that holds something
  unreadable. The default is `null`; a manifest that relied on `generate: true` minting an id
  over junk like `N/A` must now say `on-invalid: generate` — no invented identifier unless asked
  for by name.

### Security
- **The caller's identity comes from the token, never from a request header.** Five hub doors
  read an `X-User-Id` header the caller could write: one let any user read and change another
  user's default scope; manual DLQ discards and manual runs were recorded in the audit trail
  against user 0. The header is no longer read anywhere.
- **The event stream (`/api/platform/events/stream`, the TUI's live feed) returned every
  tenant's events to any integrator** — run errors, secret names, business row values. It is now
  bound to the caller's tenant.
- A user bound to some scopes could apply a connector manifest declaring scopes they do not hold;
  the connector door now refuses with the same `403 scope not granted` as the entity door.

### Fixed
- **Some reads answered empty or 404 under row-level security** because the tenant binding is
  transaction-scoped and those doors read outside one: `lm secret list` printed `(no secrets)`
  over a stored secret, `lm secret describe` 404'd, `lm integration test` answered 404 on every
  hub, org create/update failed every parent lookup, and the superadmin's tenant list counted
  0 orgs / 0 users for every other tenant. All corrected; a build-time check refuses any new
  door of that shape.
- **A fresh install had no user row for the bundled `integrator`**, so `lm scope set` answered
  404 and every door that loads the user behaved as if nobody were there. The install now seeds
  it (V16), seeds tenant 11 with `hubadmin` — which had never been able to log in (V17) — and the
  PWA's client emits the same `user_id` claim as `lm`, so both reach one hub row.
- **A `kotlin` cell hook could exhaust the hub's memory** on a large file: the script engine
  retained a generated class per evaluated row. Scripts are now compiled once and evaluated per
  row — 2 000 evaluations went from 42.8 s to 12 ms with no retained memory. Same for
  `after_process: custom_kotlin` file hooks.
- **CSV rows and hooks no longer lose values silently:**
  - a row with more values than the header declares is quarantined to the DLQ with its raw
    values, not trimmed and counted as written;
  - `split` keeps trailing empty parts, creates every declared column (`null` when a part is
    missing) and counts a value whose part count differs from `into`;
  - `fix-mojibake` declines a cell it cannot repair losslessly (CJK, `€`, emoji beside
    double-encoded Latin text) and leaves it as it was, counted — it used to write `?`; it also
    repairs past the first line of a multi-line cell;
  - `lower` / `upper` / `titlecase` touch text cells only (a date, an amount or bytes pass
    through untouched, so the column keeps its type) and no longer follow the server's locale;
    the REST `TO_LOWER` / `TO_UPPER` promotes likewise;
  - `regex-extract` refuses a bad `groups` key at apply time instead of silently skipping it — a
    negative key used to abort the whole chunk — and a non-match still creates the declared
    columns as `null`, counted;
  - `map-columns` refuses the four bad rename shapes at the csv `lm apply` door and at the flat
    `lm connector apply` door, as the jdbc door already did; a renamed column whose value is
    `null` keeps its place instead of vanishing from the table;
  - a `lookup` whose `table:` is not a map and a `filter-where` with a bad regex are refused with
    the hook and knob named, instead of a silent no-op or a stack trace;
  - a malformed hook entry (`- [a, b]`) is refused in a csv mapping as it already was in a jdbc
    one, instead of being dropped.
- **Deleting and re-creating:** `lm connector delete` on a table feeding a fused entity answered
  500 — it now refuses with a 409 naming the entity and the gesture, and `lm entity delete
  <name>` exists to perform it; re-ingesting a deleted one-shot under the same name 500'd; a
  one-shot's dormant endpoint was missing from `GET …/endpoints` and `lm endpoint purge` on it
  500'd.
- **Re-ingesting under an existing name** is now a gesture, not an error: `lm csv ingest` on a
  name that belongs to an earlier one-shot re-reads the file into the same table (rows dedup by
  the stored key, new columns added), and the result line says so. A name that belongs to a
  configured connector still refuses with a 409 and the two ways out.
- `lm connector apply` given a CSV, or a `kind:` manifest, now says which it is and names the
  command that takes it (`lm csv ingest` / `lm apply`) instead of a YAML unmarshal error or an
  anonymous 500. The CLI reference no longer calls the two apply doors the same upsert.
- Every date column in `lm` tables and the TUI renders in your local timezone (13 sites);
  `lm connector list` gains a LAST RUN column so a stale `Failed` carries its date.
- `lm dlq list --run` and `--connector` accept the 8-character run prefix and the connector
  name; `lm run list` is newest-first; `lm connector pause` / `resume` print what they did;
  `lm dlq list` shows the connector's name next to its id.
- Every hub 404 carries a body naming what was missing (`lm` used to print "no details from the
  server"); an unmatched route answers JSON instead of an HTML page.
- `deploy/selfhost/up.sh`: the bootstrap superuser named in `.env` is verified against the
  database volume on every run; a regenerated `.env` claiming a role the volume does not hold is
  corrected instead of believed.
- The TUI's live event tail could skip events committed in the same instant as one already
  shown; it now cursors by id.
- A one-shot's `ext.*` table grouped its grants so that one missing role silently cost the
  read-only role both its `SELECT` and its schema `USAGE`; each grant now stands alone.

### Added
- `lm entity delete <name>` · `lm connector scope …` · `make -C lm install` (build and install
  `lm` into `~/.local/bin` in one step) · `to-uuid: on-invalid` · a bad hook parameter is refused
  before the first row, even on an empty chunk.
- Docs: real `lm` screens on the integrator pages (login, apply, run, DLQ, secrets, sources,
  views…); *Transformers* rewritten with every hook's input → output table and one real manifest
  running all of them (`docs/connectors/csv/60-s3-every-transformer.yaml`); *CSV & files* with
  every transport's screens and the drop-folder cursor traced run by run; the from-source upgrade
  loop and its trap (`docs/operations/upgrade.md`).

## v1.5.3 — 2026-09-01

An evening of real first-install testing; every catch fixed the same day.

### Fixed
- A fresh install without SMTP configured failed to start (the compose file passed an
  empty mail host, which the platform now refuses at boot). No action needed: the
  default is inert while mail delivery is mocked, the install default.
- `lm csv ingest` without `--name` created tables and connectors named after an internal
  temporary file (`ext.resteasy_reactive…upload`). The table, the connector and the
  endpoint now carry your file's name, as the `--name` help always promised.
- `lm connector delete` on a CSV one-shot removed the connector but left its `ext.`
  table behind. Ext tables now die with their connector, one-shots included.
- Numeric CSV columns mixing whole and decimal values (or containing blanks) were
  promoted as TEXT; they now promote as NUMERIC. Re-ingest to pick up the better types.
- Re-running `deploy/selfhost/up.sh` on an install whose database volume predates the
  current init scripts could leave ingestion failing with `permission denied`; `up.sh`
  now re-applies the (idempotent) grants on every run.

### Added
- A new recipe, *Analyze the database directly*: connecting psql, pgAdmin or IntelliJ
  to your install's PostgreSQL — the three database roles, the safe port-forward, and
  the one habit that makes your session see what the product sees.

## v1.5.2 — 2026-09-01

One installer fix, found during a real first install of this edition.

### Fixed
- **Re-running `deploy/selfhost/up.sh` on a fresh install broke the stack**: the script
  guessed the Postgres bootstrap superuser from the age of `.env` and could pin the
  legacy name onto a new volume, after which the password-alignment step failed with
  `FATAL: role "adempiere" does not exist`. It now records the name at first install
  and, for older installs, asks the running database which name the volume was
  initialized with. If you hit this: set `POSTGRES_USER=lumnik` in `.env` (or remove
  the line) and re-run `up.sh`.

## v1.5.1 — 2026-09-01

One fix, found by this edition's own release proofs before v1.5.0 could ship here —
which is why the open edition goes straight from v1.4.1 to v1.5.1.

### Fixed
- **Scope-bound reads (view render, view detail, workflow data-truth, ask execution)
  answered 500** on the Quarkus 3.33 platform: the connection pool now refuses a JDBC
  read-only toggle inside a transaction, and the tenant-scoping path used one. The toggle
  is removed; read-only-ness is enforced where it always was — by the `lumnik_readonly`
  database role (`default_transaction_read_only=on`, SELECT-only grants). An integration
  test now exercises the exact production posture.

## v1.5.0 — 2026-09-01

The platform catches up. Nothing to migrate: no schema change, no API change, the fast-jar
layout and every operator gesture are untouched.

### Platform
- **Quarkus 3.17 → 3.33 LTS** (upstream-patched until March 2027; Java 21 unchanged), carrying
  Hibernate ORM 7, Testcontainers 2 and the aligned extension ecosystem.

### Security
- **Ed25519 SFTP host keys now ride Bouncy Castle.** The unmaintained `net.i2p.crypto:eddsa`
  (Ed25519 signature-malleability advisory, never patched upstream) is removed. Host-key
  verification behaves exactly as before — and an integration test now asserts the negotiated
  key really is ed25519, so a silent fallback to RSA cannot pass unnoticed.

### Fixed
- `GET …/deliveries?limit=0` returned a 500 instead of an answer; the limit now clamps.
- A per-tenant hook-script edit could accumulate compiled scripts in memory indefinitely;
  script caches are bounded.
- The hub module build ran every Quarkus build step twice; builds are roughly 2× faster.

## v1.4.1 — 2026-08-30

Fixes only. Nothing to migrate, no schema change, no API removed.

Most of what follows came out of a single exercise: folding families of near-identical tests into
parameterized tables, then reading the axes the table exposed. Twelve defects surfaced that way, and
nine were reproduced by running the new rows before anything was fixed.

### Ask-to-SQL

- **The 200-row bound was not always applied.** The guard matched patterns against the model's raw
  output, so a query ending in a `--` comment received its `LIMIT 200` *inside* that comment and ran
  unbounded. Row-level security and the read-only datasource still held, so no data crossed a tenant
  boundary — but the bound this project promises did not hold. Both guard layers now read lexer
  tokens rather than text.
- **Honest questions were refused.** Reading raw text, the same guard blocked a customer in a town
  called Grant, a note containing the word "update", and a reference `A;B`. A `;` inside a string
  literal is a character again, and a quoted `"insert"` is a column name.
- **`NOT IN` was refused under a column that exists in no schema.** `WHERE segment NOT IN (…)` built
  its filter on the operator instead of the column, so the refusal named `"NOT"` — a daily shape of
  model output, refused for a reason the reader could not act on.
- **An accent split an identifier in two.** `WHERE crédit = 'X'` was refused as `"dit"`: the lexer
  read ASCII only, so an accent ended one identifier and the letters after it began another.
  Identifiers are Unicode now; numbers stay ASCII, because a foreign digit is not a page size.

### Ingestion

- **`split` with `into-array` produced a value that could not be stored.** The documented option
  puts a list in the row; it reached the `jsonb` column as `character varying` and Postgres refused
  it. A nested map failed earlier still, on hstore. Either way the chunk failed, the cursor did not
  advance, and the retry replayed the same failure. Both shapes now land as real `jsonb`, queryable
  with `@>` and indexable with a GIN index — when the chunk that creates the column carries a value.
  When it is null-only there, the column is typed `text` and stays that way; column types are never
  widened.
- **Four cell hooks crashed on a malformed manifest.** `truncate`, `mask`, `regex-replace` and
  `regex-extract` threw raw runtime errors on a bad parameter instead of refusing the manifest the
  way every other validator does.
- **`kind: Entity` silently ignored keys it does not honour.** A misspelled key was accepted and
  dropped. It is now named.
- **`default_rate_limit` was validated by nobody.** The value was read by the limiter and checked by
  no validator, so a nonsensical setting reached the engine intact.
- **A chunk template rendered `_id` as empty** into every chunk it produced.

### Métier scope and identity

- **The scope boundary did not reach three app-ladder doors.** Entity apply, process apply and the
  process manifest store answered a scope-bound caller as if the caller were unscoped. They now give
  the same uniform refusal as every other scoped door.
- **The tenant in the URL is now compared to the caller's own.** Ten identity endpoints took the
  tenant from the path without checking it against the caller's claim. Row-level security already
  blocked the rows — a cross-tenant request found nothing and returned `404` — so nothing was
  readable that should not have been. What changes is that the refusal now says what it means:
  `403`, not a `404` that misdescribes why.

### Tests

These are not behaviour changes, but this repository ships its tests and they are meant to be
read. Six inventory
tests were added: each enumerates its axis from the production source and fails in both directions,
so a new subject cannot arrive unguarded and a stale exemption cannot outlive its reason. A registered
after-each callback now rolls back any transaction a test leaves open, so one failing test can no
longer make an unrelated one fail after it.

## v1.4.0 — 2026-08-28

### Breaking

- **The business value-lists API is removed.** Migration `core/V42` drops `core.list_definition` and
  `core.list_value`; the `/api/tenants/{tid}/lists…` endpoints and the `list.value.*` events are gone
  from the catalog. Nothing in the platform ever read those tables — no ingestion, mapping,
  ask-to-SQL, view or workflow path consulted a value, and no enum carried the `@ListMirror`
  annotation its bootstrapper scanned for. **Export your rows before upgrading if you wrote any.**
  What that API reached for now exists in `kind:Workflow`: declared states, aliases for dirty legacy
  values, transitions.

- **A batch the writer refuses wholesale now fails the chunk** instead of reporting success. Before,
  a `WriteOutcome.AllFailed` left its rows outside the conservation identity
  (`records_in = records_out + records_skipped`), sent nothing to the dead-letter queue, and let the
  cursor advance past rows nothing had written. It now behaves like a read or prepare failure: no
  counters, no cursor movement. **Read this one if you build connectors on `BulkItemWriter` or
  `CopyItemWriter`** — they are the two writers that can return `AllFailed`.

### Fixed

- A window that yields no usable row but isolates malformed ones now counts them on both sides of the
  conservation identity and dead-letters them, instead of dropping them silently.
- Two authentication guards on `/api/platform/rag/*` now actually execute. They lived as nested test
  classes, which the test runner discovers by file name and therefore never ran; one of them also
  expected `403` where an anonymous request correctly gets `401`. A repository check now refuses that
  shape so a third cannot appear.
- A stream could leak on the CSV reader's fallback path. Latent — an upstream guard makes that branch
  unreachable today — but the trap is removed.

### Quality

- Blocker and critical static-analysis findings **25 → 2**; cognitive-complexity criticals **7 → 0**;
  reliability rating **E → A**. Reliability, security, security-review and maintainability all **A**;
  0 bugs, 0 vulnerabilities, 0 security hotspots to review.
- 2069 tests, 0 failures.

### Verified for this release

`mvn verify` on the extracted tree (freshly created, so there is nothing to clean) · `lm` builds
and its unit suite · the repository's guard
scripts · a from-scratch boot of the open edition · secret scanning. A red proof aborts the
publication before anything is pushed.

## v1.0.0 — 2026-08-26

First publication of the open edition.
