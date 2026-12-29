# GraphQL

> Ingest a GraphQL API by putting the query in the manifest — a request shape on the REST
> engine (`connector_type` stays `rest-generic`), with Relay pagination required.

| | |
|---|---|
| **Type** | `rest-generic` (shape `graphql`) |
| **Protocol** | GraphQL over POST |
| **Target** | `ext.*` hybrid |
| **Schedulable** | cron |
| **Edition** | Open |

Auth, retry, rate limiting and the hybrid JSONB + typed storage are all shared with
[REST](rest.md). This page covers what is different: the query, Relay pagination, and what
happens when the server answers `200` and still says no.

## Quickstart

The screens below read [the demo API](rest/demo-api.md) that ships with the repo — the same one
the REST page uses, under its `POST /graphql` shape. Start it, and put its key in the registry:

```bash
python3 docs/connectors/rest/demo/acme-api.py
lm secret set ACME_API_KEY        # demo-key
lm secret scope ACME_API_KEY billing   # the demo connectors' scope
```

```yaml
--8<-- "docs/connectors/rest/demo/70-graphql-relay.yaml"
```

```
$ lm apply -f docs/connectors/rest/demo/70-graphql-relay.yaml
Applied connector "acme-graphql" — 1 endpoint
$ lm source rest test acme-graphql
ENDPOINT  METHOD  STATUS  ITEMS  VERDICT
partners  POST    200     500    ok
```

The pre-flight sends the request a run sends (`POST`): one page, 500 nodes, nothing written.

```
$ lm connector run acme-graphql
run scheduled: f0c8eb5c-cc1b-4eef-8de0-b2a45ecb2d78
$ lm run list --connector acme-graphql
ID        CONNECTOR     ENDPOINT  STATUS     IN    OUT   SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
f0c8eb5c  acme-graphql  partners  Completed  2400  2400  0        0             2026-12-28 21:28  2026-12-28 21:28  2026-12-28 21:28
```

## The manifest

| Field | Where | Required | Notes |
|---|---|---|---|
| `graphql_path` | `spec` | no | The single POST endpoint; requests go to `base_url + graphql_path` (default `/graphql`) |
| `kind: graphql` | endpoint | no | An endpoint carrying a `query` is treated as GraphQL either way — the examples declare it for readability |
| `query` | endpoint | yes | The query document; declare the cursor variable it expects (e.g. `$after`) |
| `variables` | endpoint | no | Static variables sent with every request; the relay cursor is injected on top |
| `pagination` | endpoint | yes | **Hard rule:** `kind: relay` with `cursor_binding: variable`. `lm apply` refuses anything else, and shows the block to write |
| `cursor_var` | pagination | yes | The variable that receives `endCursor` (e.g. `after`) |
| `cursor_path`, `has_more_path`, `response_path` | pagination | yes | JSONPaths to `endCursor`, `hasNextPage` and the node list |
| `target` | endpoint | yes | The same hybrid target as REST: `table`, `unique_key`, `promote` |
| `incremental` | endpoint | no | `mode: watermark` sends the mark as the variable named by `param` — see [Incremental](#incremental-the-mark-rides-in-a-variable) |

`path` and `method` are implicit: the request is always a POST to `graphql_path`.

- In the query the variable carries its sigil (`$after`). `cursor_var: after` names it without.
- There is no page-size field: page size is in the query itself (`first: 500` above).
- `response_path` points at the nodes (`edges[*].node`): each node is one row, without the
  `edges` wrapper.

## The two ways a GraphQL server says no on HTTP 200

A GraphQL server may answer `200` with an `errors` array, or with `"data": null`. Both are
refused. `lm source rest test` says so before any run:

```
$ lm source rest test acme-graphql-errors
ENDPOINT      METHOD  STATUS  ITEMS  VERDICT
errors-array  POST    200     0      GraphQL response carried 1 error(s)
null-data     POST    200     0      GraphQL response has no errors and null/absent data (malformed envelope)
Error: 2 of 2 enabled endpoint(s) did not answer with readable data
```

A run fails with the same message:

```yaml
--8<-- "docs/connectors/rest/demo/80-graphql-errors.yaml"
```

```
$ lm run list --connector acme-graphql-errors
ID        CONNECTOR            ENDPOINT      STATUS  IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
89a76b49  acme-graphql-errors  null-data     Failed  0   0    0        0             2026-12-25 22:29  2026-12-25 22:29  
b2a77e5c  acme-graphql-errors  errors-array  Failed  0   0    0        0             2026-12-25 22:29  2026-12-25 22:29  

$ lm run get b2a77e5c
ID        CONNECTOR            ENDPOINT      STATUS  IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
b2a77e5c  acme-graphql-errors  errors-array  Failed  0   0    0        0             2026-12-25 22:29  2026-12-25 22:29  
✖ run failed: GraphQL response carried 1 error(s)
```

Nothing is ingested and nothing is dead-lettered.

The message never quotes the server's answer: its error messages are its own, and they can carry
business data. It names the count, and the first error's `extensions.code` when it is one GraphQL
servers share (`UNAUTHENTICATED`, `FORBIDDEN`, `GRAPHQL_VALIDATION_FAILED`…). To read the answer
itself, ask the pre-flight: `lm source rest test acme-graphql-errors -o json` shows it in
`sample`. Then fix the query, or the permission it needs, and run again.

## Headers

`spec.headers[]` applies to every request, as for [REST request headers](rest.md#request-headers).

## Incremental: the mark rides in a variable

On a graphql endpoint, `incremental.param` names a **GraphQL variable**. The stored mark is
sent in the request's `variables`, on every page of the run:

```yaml
endpoints:
  - id: partners
    kind: graphql
    query: |
      query($after: String, $updated_since: String) {
        partners(first: 500, after: $after, updatedSince: $updated_since) {
          edges { cursor node { id name updated_at } }
          pageInfo { hasNextPage endCursor }
        }
      }
    incremental:
      mode: watermark
      param: updated_since              # the variable, without the $
      watermark_path: "$.updated_at"
```

- The query must declare the variable. `lm apply` refuses a `param` the query does not declare.
- Declare it nullable (`String`, not `String!`). The first run has no mark yet and sends none.
- The server filters on it. The [demo API](rest/demo-api.md) reads `$updated_since` and
  returns the partners changed at or after it.

The demo's `acme-graphql` with this `incremental` block (and `updated_at` added to the node),
run twice:

```
$ lm run get 0e15e816
ID        CONNECTOR         ENDPOINT  STATUS     IN    OUT   SKIPPED  DEAD-LETTERS  STARTED           ENDED             EVALUATED
0e15e816  acme-graphql-inc  partners  Completed  2400  2400  0        0             2026-10-25 11:16  2026-10-25 11:16  yes
$ lm run get beb5aab8
ID        CONNECTOR         ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             EVALUATED
beb5aab8  acme-graphql-inc  partners  Completed  2   2    0        0             2026-10-25 11:16  2026-10-25 11:16  yes
```

The second run asks only from the mark. It reads a little before it, by the length of the
previous run plus one minute: [a change during a run](rest.md#a-change-during-a-run).

## Not yet supported

Mutations, subscriptions, schema-introspection discovery, persisted queries, query batching,
per-endpoint header overrides.

## How to…

### Send static variables with every request

```yaml
endpoints:
  - id: partners
    kind: graphql
    variables: { locale: fr-FR }   # merged into every request
```

**Result:** every request carries `locale: fr-FR` in its GraphQL `variables`, beside the relay
cursor.

### Read a second collection from the same API

Add a second endpoint with its own query, its own `pagination` paths (they name the collection:
`$.data.<collection>.pageInfo.endCursor`) and its own table. One connector, one API, one
credential. `lm run list` shows one run per endpoint.

## Troubleshooting

| Symptom | Cause | Gesture |
|---|---|---|
| Run fails though the HTTP status was 200 | an `errors[]` array, or `data: null` with no errors | `lm source rest test <connector> -o json` shows the server's answer in `sample`: the run's message names the count and a shared code, never the server's words |
| Run failed on `pagination.response_path reads nothing on the first page` | `response_path` does not match the envelope | `lm source rest test <connector>` shows the same message as its verdict; check `response_path` against the answer |
| `cursor_binding: variable` refused at apply | that binding is only valid on `relay` on a graphql endpoint | use `query` or `header` binding on a plain REST endpoint |
| Run failed on `the source sent back the cursor it was given while saying more pages` | `cursor_path` reads a value that does not change, or `cursor_var` is not the query's variable | point `cursor_path` at `pageInfo.endCursor`, the opaque cursor the server hands back; check `cursor_var` against the query |

## See also

- [REST](rest.md) — the engine underneath (auth, retry, rate limit, storage layout)
- [Pagination](rest/pagination.md) — `relay`, and the binding rule above
- [The demo API](rest/demo-api.md) — the source these screens read
- [Overview](index.md)
- [Transformers](transformers.md)
- [Diagnosing a failed run](../recipes/diagnose-a-run.md)
