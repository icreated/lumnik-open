# Where lumnik stands

**beta.** Nobody outside the lumnik team has run lumnik in production yet.

What each release adds: the [release notes](https://github.com/icreated/lumnik-open/releases).

## What is deliberately not there

Each line is a decision, declared on the page of its surface and gathered here.

| Surface | What is not there | Declared in |
|---|---|---|
| **GraphQL** | mutations, subscriptions, schema-introspection discovery, persisted queries, query batching, per-endpoint header overrides, `on_error: warn` | [GraphQL — Not yet supported](connectors/graphql.md#not-yet-supported) |
| **REST** | `mode: api_cursor` — accepted with a warning, and run as `full`. Per-endpoint headers — declare them once, at `spec.headers` | [REST](connectors/rest.md) |
| **SOAP** | SOAP **1.1** envelopes only — a service that requires SOAP 1.2 (`application/soap+xml`) cannot be read | [SOAP](connectors/soap.md) |
| **Kafka** (Pro) | JSON only — no Avro, Protobuf or Schema Registry; one topic per connector, no filtering by key or header; no mapping block, so no hooks at ingestion; no pre-flight test; SASL/SCRAM, mTLS and OAuth | [Kafka — Limitations](connectors/kafka.md#limitations) |
| **Transformers** | `validate-row` after `split-row`, and `aggregator` on a `csv-file` run — both refused at `lm apply`, with the arithmetic reason | [Transformers](connectors/transformers.md) |
| **Events** | a Process does not evaluate rows that existed before it was applied: only later inserts and source changes fire it | [How lumnik breathes](respiration.md) |
| **Chat** | declared status aliases feed the dormancy watch and the chat's background knowledge, **not** the chat's SQL or a view's filters — the chat matches the literal values in the column | [How lumnik breathes](respiration.md) |
| **Workflows** | the transition journal is kept until `lm workflow rm`. Each dormancy check (every 15 minutes by default) reads the whole watched table | [Workflows](apps/workflows.md) |
| **Exports** | CSV only, one entity per export, `mode: snapshot` only (no delta, no resume); SFTP and S3 only; four formatters, a row filter with `equals`/`in` only; no back-fill of missed slots, no automatic retry | [Exports — Not in this version](apps/exports.md#not-in-this-version) |
| **Search** | a row deleted outside ingestion (a `DELETE` in the database, `lm endpoint purge`) stays searchable until the index is rebuilt | [SearchIndex — Rows deleted directly in the database](search/search-indexes.md#rows-deleted-directly-in-the-database) |
| **SCIM** (Pro) | no `/Groups`; no bulk, sorting, etags or `changePassword`; no pagination beyond the two `eq` filters; not the full PATCH path grammar; no `/Schemas` or `/ResourceTypes` | [SCIM — Not supported](security/scim.md#not-supported) |
| **Geography** | a map of a view's points only — no background unless the operator names a tile server; no geocoding (a place name has no coordinates), no route, no zone or polygon, no Lambert 93. A distance is measured on a sphere, between two declared points or from coordinates typed in the question | [Ask by distance](entities.md#ask-by-distance-points) |
| **Identity** | SAML-only IdPs are not supported by direct trust — front them with a broker and point lumnik at the broker | [Bring your own IdP](security/byo-idp.md) |
| **Encryption** | rotating the **master** key. Rotating one secret's value is supported: `lm secret list` shows it under `ROTATED_AT` | [RLS and encryption](security/rls.md) |

Kafka and SCIM are in the Pro build only: see [The two editions](editions.md).

## What is not finished

Known defects of v1.24.0. Each stays here until it is fixed.

**A source**

| What happens | Until then |
|---|---|
| A CSV separated by `;` whose values hold commas can be read with the wrong separator: every row in the dead letters, or one column | declare [`parser.delimiter`](connectors/csv.md#parser) in a connector; `lm csv ingest` has no option for it |
| A PostgreSQL table with an array or an `xml` column cannot be read: the run fails | read a view that leaves the column out, or casts it to `text` |
| A JDBC view whose key holds an empty value is read once, then never again: the runs say `Completed`, 0 rows | leave those rows out of the view |
| `infinity` in a PostgreSQL `timestamp` column fails every run | replace it in a view |
| A very large answer (52 MB seen), or a quote never closed in a CSV of hundreds of MB, can take all the hub's memory | keep files and pages small; give the hub more memory ([Sizing](operations/sizing.md)) |
| `enrich-context` with `${now}` makes every row a new one when a file is read again | use `_ingested_at`, which every table has |
| `lm csv ingest` gives up at 30 seconds on a large file; the hub goes on loading it | look at the table before you load the file again |
| Two tenants loading the same new name with `lm csv ingest` at the same moment may write in different types | give each its own `--name` |

**A manifest**

| What happens | Until then |
|---|---|
| A file with several manifests separated by `---` applies the first only, and says nothing | one manifest per file |
| `yes`, or a list written as a text, in a `kind: Workflow` or a `kind: App` is taken for « no » or left out, and says nothing | write `true` and `false`, and lists in brackets |
| An entity that another entity reads cannot be applied again nor deleted: `500` | delete the reader, apply, then apply the reader again |
| A workflow applied under the same name on another table keeps what it saw of the first one | give the new one another name |
| A process on an entity since deleted still reads `observing`, and decides nothing | `lm process disable NAME`, or `lm process rm NAME` |

**What you read**

| What happens | Until then |
|---|---|
| In the app, a number of more than 16 digits is shown rounded | type long codes as text; `lm` shows them whole |
| In the app, an open decision older than the 50 newest leaves the Décisions tab | `lm inbox` lists them all |
| In the app, a second question sent before the first answer can lose one of the two | wait for the answer |
| `lm conflicts list` can say there is none when the read of an entity ran out of time | ask for one entity, `--entity NAME`, and look at the hub's log |
| Lux does not count what an entity leaves out | [What Lux does not see](apps/lux.md#what-lux-does-not-see) |
| Applying a changed `expects` while a file is missing makes Lux confirm until the next deadline | wait for the file before you change it |

**Every day**

| What happens | Until then |
|---|---|
| A webhook target that does not answer delays the others, those of other tenants too | take the target that hangs out, `lm integration rm ID`, until it answers |
| `lm dlq discard` with an empty selector, a shell variable that is not set, takes more than you asked | check your variables: a discard has no way back |
| On an entity of hundreds of thousands of rows, a process that reads the clock slows the others down | keep `now`, `hold` and `held_by` for smaller entities |

## When `beta` goes away

When someone outside the lumnik team has run lumnik in production, with this list empty.
To be that first outside run, start with [the guided path](parcours.md).

## See also

- [The two editions](editions.md) — what each build contains
- [Guided path](parcours.md) — the three half-days
- [How lumnik works](how-it-works.md) — the mechanism behind all of it
