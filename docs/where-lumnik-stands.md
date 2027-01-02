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
| **Exports** | CSV only, one source per export, `mode: snapshot` only (no delta); SFTP and S3 only; four formatters, a row filter with `equals`/`in` only; no back-fill of missed slots, no automatic retry of a run by hand or on a cron | [Exports — Not in this version](apps/exports.md#not-in-this-version) |
| **Search** | a row deleted by a `DELETE` in the database stays searchable until the index is rebuilt, by you or by the hourly check | [SearchIndex — Rows deleted directly in the database](search/search-indexes.md#rows-deleted-directly-in-the-database) |
| **SCIM** (Pro) | no `/Groups`; no bulk, sorting, etags or `changePassword`; no pagination beyond the two `eq` filters; not the full PATCH path grammar; no `/Schemas` or `/ResourceTypes` | [SCIM — Not supported](security/scim.md#not-supported) |
| **Geography** | a map of a view's points only — no background unless the operator names a tile server; no geocoding (a place name has no coordinates), no route, no zone or polygon, no Lambert 93. A distance is measured on a sphere, between two declared points or from coordinates typed in the question | [Ask by distance](entities-distance.md#ask-by-distance-points) |
| **Identity** | SAML-only IdPs are not supported by direct trust — front them with a broker and point lumnik at the broker | [Bring your own IdP](security/byo-idp.md) |
| **Encryption** | rotating the **master** key. Rotating one secret's value is supported: `lm secret list` shows it under `ROTATED_AT` | [RLS and encryption](security/rls.md) |

Kafka and SCIM are in the Pro build only: see [The two editions](editions.md).

## What is not finished

Known defect of v1.29.0. It stays here until it is fixed.

| What happens | Until then |
|---|---|
| In the app, outside a view, a number with decimals and more than 17 digits is rounded at the last one | `lm` shows it whole |

## When `beta` goes away

When someone outside the lumnik team has run lumnik in production, with this list empty.
To be that first outside run, start with [the guided path](parcours.md).

## See also

- [The two editions](editions.md) — what each build contains
- [Guided path](parcours.md) — the three half-days
- [How lumnik works](how-it-works.md) — the mechanism behind all of it
