# RAG over HTTP — the chat, search and scope API

> The JSON contract behind `lm ask`, the TUI and the PWA — chat, search, scopes, corpora and the
> admin schema endpoints, with every guard refusal and every HTTP error shape a caller can hit.

`lm ask`, the TUI's `:ask` and the PWA call a few JSON endpoints on the hub. This page is the
contract for calling them yourself, from a script or an app. The PWA's chat is one
`POST /api/rag/chat` with `mode: "analytic"`.

Requests and responses are `application/json` unless noted. The payloads below are real answers
from the demo desk. Where an `lm` command does the same, it is named.

## Quickstart — one chat call with curl

Mint a token as in [Test the API](../recipes/test-the-api.md#mint-a-token), then ask, the way the
PWA does:

```bash
curl -s https://your-hub.example.com/api/rag/chat \
  -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -d '{"question": "Combien de clients GOLD sont à Lyon ?", "mode": "analytic", "scope": "desk", "lang": "fr"}'
```

The answer comes with its SQL and its rows: [the analytic response](#analytic-response-mode-analytic).
Read the SQL before you trust a zero.

## The two doors

The same chat lives behind two paths with different audiences:

| Door | Path | Role |
|---|---|---|
| **User** | `POST /api/rag/chat` | `lm_user` — the PWA, `lm ask`, `lm chat` |
| **Platform** | `POST /api/platform/rag/chat` + everything else under `/api/platform/rag/*` | `lm_integrator` — scripts, tooling, the other `lm` commands |

Both answer the same way, with the same [scope binding](scopes.md#binding-users-to-scopes-opt-in)
and [guards](../transparency/ask-honesty.md); only the role and the rate-limit bucket differ. An app
for end users uses `/api/rag/chat`.

Four admin endpoints (`status`, `reindex`, `schema`, `rediscover`) also require `lm_admin`: the
token must carry both `lm_integrator` and `lm_admin`. On a hub with several tenants, `reindex` rebuilds what every tenant
reads, and requires `lm_superadmin` ([Roles & permissions](../security/role-management.md#on-a-hub-with-several-tenants)).

## Authentication

Every call carries a Bearer JWT:

```
Authorization: Bearer <access-token>
```

Get one from your OIDC issuer: [Test the API — mint a token](../recipes/test-the-api.md#mint-a-token).
A token lasts 5 minutes on the bundled realm: mint another when a call answers `401`.

The **tenant comes from the token**, never from a header.

## Chat

```
POST /api/rag/chat              (lm_user)
POST /api/platform/rag/chat     (lm_integrator)
```

One endpoint, two modes, selected by the `mode` field:

| Field | Type | Meaning | Default |
|---|---|---|---|
| `question` | string | the natural-language question — **required** (blank → 400) | — |
| `mode` | string | `"analytic"` (case-insensitive) = text-to-SQL over the ingested hub; anything else or absent = semantic retrieval + chat | semantic |
| `scope` | string | the data-scope tag — see below | your default / `system` |
| `corpus` | string | **semantic only**: restrict retrieval to one corpus (a workflow or a loaded file, see [corpora](#corpora)) | all corpora |
| `topK` | integer | **semantic only**: how many chunks to retrieve as context, 1 to 50. Outside → `400 {"error":"topK must be between 1 and 50"}` | 10 |
| `lang` | string | the answer language, a two-letter code (`"fr"`) — see below | the question's |
| `previous` | string | **analytic only**: the question the last answer was given for, so that this one may continue it (*« Et HAWARD ? »*) — see [follow-up questions](#follow-up-questions) | — |

`scope`:

- `"all"` means no specific scope.
- Blank or absent means **your default** (`lm scope set`) if you set one, else none.
- Semantic mode: retrieval keeps only the chunks carrying the tag.
- Analytic mode: it names the schema card to ask over. A scope-bound user must name a granted scope,
  or have one as default ([scopes](scopes.md#binding-users-to-scopes-opt-in)).

`lang`:

- The answer is written in it, whatever the question's language. A terse question such as
  `SO-000004 statut ?` has no language of its own.
- Absent: the question's own language.
- Any other value → `400 {"error":"lang must be a two-letter language code"}`, in either mode.
- The PWA sends `fr`. `lm ask` sends `--lang`, else the language of `LC_ALL`, `LC_MESSAGES` or
  `LANG`, in that order.
- Fixed sentences (abstentions, guard refusals) follow `lang` too, in French or English — see
  [how refusals surface](#how-refusals-surface-in-the-payload).

`previous`:

- Blank or absent: a standalone question.
- Over 1000 characters → `400 {"error":"previous must be at most 1000 characters"}`.
- Sent in semantic mode → `400 {"error":"previous is only read in analytic mode"}`.

`corpus` and `topK`:

- `corpus` sent in analytic mode → `400 {"error":"corpus is only read in semantic mode"}`.
- `topK` sent in analytic mode → `400 {"error":"topK is only read in semantic mode"}`.
- Leave them out of an analytic question.

### Semantic response

This mode answers from your workflows and the list of the files loaded with `lm csv ingest`. **It does
not read your rows.** For a question about them, use the analytic mode (`lm ask`).

The hub finds the passages closest to the question, in your tenant and scope. The model answers **from
those passages only**:

```json
{
  "answer": "Les transitions autorisées pour une livraison correspondent à la transition d'état EN_ROUTE vers LIVREE.\n\nSelon les déclarations de workflow, seule cette transition est autorisée entre ces deux états.\n\n[No specific source is cited for the given context, but it can be inferred that it should follow a standard naming convention.",
  "citations": [],
  "abstained": false
}
```

When no passage matches, the model is not asked. `answer` is a fixed sentence (French or English,
following `lang`), `citations` is `[]` and `abstained` is `true`:

```json
{
  "answer": "No indexed passage matches this question in your scope.",
  "citations": [],
  "abstained": true
}
```

The semantic answer is the model's text, checked by no guard: here it ends with a stray sentence.
Read it with care; for figures, use the analytic mode.

- `citations` is always `[]` here: no passage is a row.

### Analytic response (`mode: "analytic"`)

The question is translated to a single read-only `SELECT` over the scope's declared schema,
guarded, executed, and phrased back:

```json
{
  "answer": "Il y a 2 clients GOLD à Lyon.",
  "sql": "SELECT COUNT(*) FROM (SELECT \"code\", \"name\", \"city\", \"segment\", \"credit_limit\", \"email\" FROM connector.\"v_acmecustomer\") AS \"v_acmecustomer\" WHERE \"segment\" = 'GOLD' AND \"city\" = 'Lyon'\nLIMIT 500",
  "rowCount": 1,
  "rows": [
    {
      "count": 2
    }
  ],
  "dataAsOf": "2026-12-11T17:47:35.535303Z",
  "otherDoors": [
    "conflicts"
  ],
  "disputed": [
    {
      "key": "P-1008",
      "column": "city",
      "label": "Ville",
      "matched": "Lyon",
      "retained": "Lyon",
      "counted": true,
      "sources": [
        {
          "src": "t_acme_desk_erp",
          "value": "Lyon"
        },
        {
          "src": "t_acme_desk_crm",
          "value": "Villeurbanne"
        }
      ]
    }
  ],
  "disputedTruncated": false,
  "abstained": false,
  "understoodAs": null,
  "metrics": [],
  "dataAsOfHeldBy": {
    "connector": "acme-desk-crm",
    "endpoint": "default"
  }
}
```

Every field is always present, except `dataAsOfHeldBy`.

- `dataAsOf` is how recent the data the query read is: what the oldest source of its tables
  attests (the newest file a run read, or a run's start for a database), never when a run ended
  ([the rule](../apps/metrics.md#what-data-as-of-tells-you)). `null` when a source attests nothing
  yet, and on refusals.
- `dataAsOfHeldBy` names that oldest source, only when you may open it:
    - `{"connector": "…", "endpoint": "…"}`: a connector's endpoint. You are an integrator
      holding the connector's scopes.
    - `{"metric": "…"}`: a [joined metric](../entities-metric-joins.md). You may read it.
    - Absent otherwise, and whenever `dataAsOf` is `null`
      ([who sees the name](../apps/metrics.md#which-source-holds-the-date)).
- `sql` is the query that ran (or was refused).
- `disputed` (`[]` when empty) names the fused records the answer filtered on while
  their sources disagree; `disputedTruncated` says more exist than the ten listed. When it is
  non-empty, `otherDoors` carries `conflicts`. When it appears:
  [Disputed rows](../transparency/ask-rules.md#disputed-rows-a-disclosure-not-a-veto).

| `disputed[]` field | Meaning |
|---|---|
| `key` | the record's match key |
| `column`, `label` | the filtered column and its label |
| `matched` | the filter value at stake |
| `retained` | the value the fused record kept |
| `counted` | `true`: counted on a disputed value; `false`: left out while a source holds `matched` |
| `sources` | the `_conflicts` entries (`src`, `value`), in ledger order |

- `metrics` (`[]` when the answer cites no declared [metric](../apps/metrics.md)) cites the
  metrics the query read, only when the answer shows a metric's own figures, as the metric holds
  them ([There is no line](../apps/metrics.md#there-is-no-line) says when it does not). Only the
  measures the answer shows are cited. When the answer holds a value, a disputed metric the query
  read is always named, even with no measure cited. The unit and the definition come from the
  manifest, not from the model. A script tests `metrics`, never the wording of `answer`.
  Here the answer showed `open_amount`:

```json
  "metrics": [
    {
      "name": "open_orders",
      "title": "Commandes en cours",
      "definitionVersion": 2,
      "disputed": false,
      "measures": [
        {
          "column": "open_amount",
          "unit": "EUR",
          "definition": "sum(amount) where status~cours"
        }
      ]
    }
  ]
```

| `metrics[]` field | Meaning |
|---|---|
| `name` | the metric's name; its view is `connector.metric_<name>` |
| `title` | its `spec.title` |
| `definitionVersion` | the definition version the number came from, as `lm metric apply` prints it: it grows on each metric apply, and on each apply of its entity. `0`: unknown, beside empty `measures` only |
| `disputed` | `true` when rows behind the metric have sources that disagree on a column it reads, or when the hub could not tell; `otherDoors` then carries `conflicts` |
| `measures` | one entry per measure that holds a value of the answer: `column`, `unit` (`null` for a count) and `definition`. Empty when the answer cites no measure of a disputed metric, when the hub could not check the answer's rows against the metric, or could not read its words (they do not read, or the metric was deleted between the read and the citation): the metric is then cited by its name, `title` is its name, and `disputed` is `true` |

`lm ask -o json` prints the same fields, plus `columns`.

- `rows` is the raw result, one `{column: value}` map per row, at most 500 rows. A timestamp reads as its UTC instant, `2026-07-01T14:30:00Z`, with its microseconds when it has some, whatever zone the hub runs in. A date reads as its day, `2026-07-01`. A `jsonb` value reads as its text, `{"a": 1}`, as PostgreSQL writes it. An array reads as its literal, `{a,b}`. An interval reads as the driver writes it, `1 days 2 hours 3 mins`.
- Execution is read-only, limited to your tenant, with a statement timeout.

### How refusals surface in the payload

A [guard](../transparency/ask-honesty.md) refusal arrives as a normal `200` analytic response: the
refusal message as `answer`, `rowCount: 0`, `rows: []`, and `sql` holding the refused query (`""`
when the model abstained before writing any):

```json
{
  "answer": "Je ne peux pas répondre à partir des données disponibles pour ce périmètre — la question ne correspond pas au schéma déclaré.",
  "sql": "",
  "rowCount": 0,
  "rows": [],
  "dataAsOf": null,
  "otherDoors": [],
  "disputed": [],
  "disputedTruncated": false,
  "abstained": true,
  "understoodAs": null,
  "metrics": []
}
```

`otherDoors` names the doors that *can* answer when this one abstains, as tokens; `[]` otherwise:

| Token | The scope… | Where to go next |
|---|---|---|
| `lifecycle` | declares a [`kind: Workflow`](../apps/workflows.md), read by the semantic chat | `lm chat` |
| `conflicts` | fuses an entity whose disagreements are in its ledger | `lm conflicts list` |

`lm ask` prints the command as a `try:` line — see
[Abstention exit](../transparency/ask-rules.md#2-abstention-exit-the-models-honest-i-cant).

- The `answer` names no command: map each token to the gesture your surface has, and skip a token
  you do not recognise.
- A token is offered only when the question is about what that door holds (sources that disagree; a
  lifecycle, its stages, a blocked document); an unrelated refusal carries none.

**Branch on `abstained`, never on the words.** The fixed sentences (abstentions, refusals, the
zero-row caveat) follow `lang`, in English or French; anything else gets English. `abstained` is
`true` when the door declined to answer:

- the model's own "cannot answer", or a scope with no schema;
- rejected SQL, or a table, column or value the scope does not declare;
- a filter that matches several rows, or a query the database refused;
- a query that returned no rows, or a count of 0 or a total with no value (`rows` holds that one row);
- a phrased answer withheld for a figure the rows do not back;
- a model that could not write the answer (the query ran: `rows` and `sql` are the result).

A model that answers with an empty text is not one of them: `"answer": null` under `"abstained": false`. Show the rows.

Treat `rowCount: 0` as *"read the answer text"*, never as *"there are none"*. A count of 0 under
`abstained: true` keeps its row (`rowCount: 1`, `rows: [{"count": 0}]`): branch on `abstained`, not
on `rowCount`.

Refusals that happen **before** the ask — a scope-bound user naming a scope they don't hold —
are HTTP errors instead: `403 {"error":"scope not granted"}` (see
[scopes](scopes.md#binding-users-to-scopes-opt-in)).

### Follow-up questions

Send the previous question in `previous` (`lm ask --previous "…"`). The hub keeps nothing between
calls: your client holds the thread, one sentence long. Send the response's `understoodAs` back as the
next `previous`; when it is absent (a first question), send the question as asked.

Played on a hub whose scope `catalogue` holds eight articles (`lm csv ingest ./articles.csv --scope catalogue`). Only
four fields of each response are shown:

```console
$ curl -s https://your-hub.example.com/api/rag/chat -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
    -d '{"question": "Et HAWARD ?", "previous": "Donne-moi les références dont la description contient Badu.",
         "mode": "analytic", "scope": "catalogue", "lang": "fr"}' | jq '{answer, sql, understoodAs, abstained}'
{
  "answer": "Il y a 2 références dont la description contient HAWARD :\n\n1. 4100.000.001\n2. 4100.000.002\n\nTotal de références : 2",
  "sql": "SELECT reference FROM \"ext\".\"articles\" WHERE description ILIKE '%HAWARD%'\nLIMIT 500",
  "understoodAs": "Donne-moi les références dont la description contient HAWARD.",
  "abstained": false
}
$ curl -s https://your-hub.example.com/api/rag/chat -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
    -d '{"question": "Et seulement celles de la catégorie Pompes ?", "previous": "Donne-moi les références dont la description contient HAWARD.",
         "mode": "analytic", "scope": "catalogue", "lang": "fr"}' | jq '{answer, sql, understoodAs, abstained}'
{
  "answer": "Les références de la catégorie Pompes dont la description contient HAWARD sont : 4100.000.001.",
  "sql": "SELECT reference \nFROM \"ext\".\"articles\" \nWHERE categorie = 'Pompes' AND description ILIKE '%HAWARD%'\nLIMIT 500",
  "understoodAs": "Donne-moi les références de la catégorie Pompes dont la description contient HAWARD.",
  "abstained": false
}
$ curl -s https://your-hub.example.com/api/rag/chat -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
    -d '{"question": "Et le deuxième, il coûte combien ?", "previous": "Donne-moi les références dont la description contient HAWARD.",
         "mode": "analytic", "scope": "catalogue", "lang": "fr"}' | jq '{answer, sql, understoodAs, abstained}'
{
  "answer": "Je n'ai pas pu rattacher cette question à la précédente. Posez-la en entier, avec la valeur ou le nom auquel elle renvoie.",
  "sql": "",
  "understoodAs": null,
  "abstained": true
}
```

- `understoodAs` is present only when the question was resolved against `previous`. It is `null` for a standalone
  question and on that refusal. After a refusal, keep the `previous` you had: the user usually asks again in other
  words.
- The answer is phrased for `understoodAs`, not for the follow-up alone. Every guard reads `understoodAs`.
- `understoodAs` is never longer than 1000 characters, so it always fits the next `previous`.
- A follow-up costs one more model call, except a bare *« Et X ? »* over a question holding one value, which the hub
  resolves itself. What a resolution may and may not do, and when it is refused:
  [ask honesty](../transparency/ask-rules.md#a-question-that-follows-the-previous-one).
- A question may open by addressing the chat by name, *« lumnik, combien d'articles… ? »*. The address is removed
  before anything reads the question. A question that is nothing but the address (*« lumnik, »*) is kept as written.

## Search

```
POST /api/platform/rag/search     (lm_integrator)        lm rag search QUERY --top-k N
```

The retrieval layer under the semantic chat: the nearest chunks, no model answer.

| Field | Type | Meaning | Default |
|---|---|---|---|
| `query` | string | the search text — **required** (blank → 400) | — |
| `topK` | integer | number of hits, 1 to 50 (`lm rag search` asks for 5). Outside → `400 {"error":"topK must be between 1 and 50"}` | 10 |
| `corpus` | string | restrict to one corpus (source) | all |
| `scope` | string | restrict to chunks carrying this scope tag; `"all"`/blank = no tag filter (for a scope-bound user, rewritten onto their granted set — never unfiltered) | none |

```json
{
  "results": [
    {
      "rowHash": null,
      "ref": "workflow/acme-order-lifecycle",
      "content": "Workflow acme-order-lifecycle — cycle de vie de la colonne status de la table connector.t_acme_desk_orders (declared by the integrator). États: BROUILLON (initial, « Brouillon »), EN_COURS (« En préparation », alias: en cours, encours), TERMINE (terminal, « Terminée », alias: fini), ANNULE (terminal, « Annulée »). Transitions autorisées: BROUILLON->EN_COURS, BROUILLON->ANNULE, EN_COURS->ANNULE, EN_COURS->TERMINE.",
      "similarity": 0.5389897637416403,
      "metadata": {
        "scope": "desk",
        "table": "connector.t_acme_desk_orders",
        "provenance": "declared"
      }
    }
  ]
}
```

One hit shown. `rowHash` is `null`: no passage is a row. `similarity` runs from 0 to 1. The same scope binding applies: a
scope outside a bound user's grants → `403 {"error":"scope not granted"}`.

## Scopes

```
GET /api/platform/rag/scopes      (lm_integrator)        lm scopes
```

The scopes with indexed chunks in this tenant ([a scope is declared on the
connector](scopes.md#a-scope-is-declared-on-the-connector)):

```json
[
  {"scope":"demo","connectors":0,"chunks":1,"lastIndexed":"2026-10-24T19:59:25.582921Z"},
  {"scope":"desk","connectors":0,"chunks":2,"lastIndexed":"2026-10-24T21:35:19.934093Z"},
  {"scope":"retail","connectors":0,"chunks":1,"lastIndexed":"2026-10-24T19:55:42.964543Z"}
]
```

`lastIndexed` is an ISO instant, or `""` if unknown. A scope-bound user sees **only their
granted scopes** in this list.

### Your default scope

`GET` / `PUT /api/platform/users/me/scope` (`lm scope` / `lm scope set TAG`) read and set the default
the chat doors use when a request names no scope (`{"defaultScope": "compta"}`; empty string clears it). The `PUT` takes any text: a scope that does not exist is stored too, and the chat then finds
nothing. Both answer
`404 {"error":"no user record on this hub for user_id N"}` when your token names a hub user id
that has no row on this hub ([BYO IdP](../security/byo-idp.md#troubleshooting)).

## Corpora

```
GET /api/platform/rag/corpora     (lm_integrator)
```

Lists the corpora with indexed chunks (no `lm` command; `:corpus` in `lm chat` picks one). A corpus is a workflow
(`workflow:<name>`) or a file loaded with `lm csv ingest` (`oneshot:<table>`).

```json
[
  {
    "name": "oneshot:ext.stock_count",
    "chunkCount": 1
  },
  {
    "name": "workflow:acme-delivery-lifecycle",
    "chunkCount": 1
  },
  {
    "name": "workflow:acme-order-lifecycle",
    "chunkCount": 1
  },
  {
    "name": "workflow:commande-lifecycle",
    "chunkCount": 1
  }
]
```

This listing is scope-bound too: a scope-bound user sees only corpora carrying at least one
granted scope tag — and an **untagged** corpus belongs to no scope, so it is invisible to a
bound user.

## Schema (admin)

```
GET  /api/platform/rag/schema?scope=<tag>        (lm_admin)    lm source schema --scope TAG
POST /api/platform/rag/rediscover?scope=<tag>    (lm_admin)    lm source rediscover --scope TAG
```

`schema` returns the scope's **schema card** — the exact tables/columns (with business labels,
descriptions, examples and declared value-domains) the analytic mode is allowed to query.
`404` if no card exists for the scope; run discovery first. `409` if the stored card cannot be read (edited by
hand, or in a shape this hub does not know); rediscovery replaces it. `rediscover` rebuilds the card from
the ingested tables and returns a summary:

```json
{ "scope": "clients", "tableCount": 3, "columnCount": 41, "enriched": true, "sourceType": "connector" }
```

Both are served by the hub itself, so they exist in the Open edition and with the AI switched off.

## Status and reindex (admin)

```
GET  /api/platform/rag/status     (lm_admin)    lm rag status
POST /api/platform/rag/reindex    (lm_admin)    lm rag reindex
```

```json
{"indexed": true, "chunks": 9, "indexedAt": "2026-11-09T11:25:01.989332379Z", "provider": "ollama-nomic", "embeddingModel": "nomic-embed-text", "switchedOff": false, "storedChunks": 28}
```

- `chunks` and `indexedAt` count what the platform indexed since the hub started.
- `storedChunks` is what the store holds for your tenant; `null` on lumnik Open.
- `switchedOff` is `true` when [the AI is switched off](models.md#switching-the-ai-off).
- `provider` and `embeddingModel` are the live embedding model's; `"none"` when there is none.
- `reindex` rebuilds the **platform corpus** (manifests, API, hooks). It answers
  `202 {"status": "reindex_started"}` after the rebuild has run, so allow for the embedding time.
  `status` shows whether it indexed: `indexedAt` moves only when a store took the chunks, and
  stays unchanged with no embedding model. Every tenant shares that corpus, so a
  caller holding any `scope:*` role is refused: `403 {"error": "scope not granted"}`. Your workflows and
  your loaded files are not touched: apply or load them again to index them again.

## Metric (`GET /api/metrics/{name}`)

A [metric](../apps/metrics.md) answers with its rows and the definition they came from. A formula's
measure also carries `reads`: the measures it names, in its order. The demo's
[ABC metric](../apps/metrics-across.md), one row of eleven:

```json
{
  "name": "products_abc",
  "title": "Valeur commandée par produit",
  "definition": {
    "measures": [
      {
        "unit": "EUR",
        "column": "order_value",
        "definition": "sum(amount), by code",
        "expression": "sum(amount)"
      }
    ],
    "across": [
      {
        "entry": "weight",
        "columns": [
          {
            "role": "share",
            "unit": "%",
            "column": "weight",
            "meaning": "this group's share of the total"
          },
          {
            "role": "total",
            "unit": "EUR",
            "column": "weight_total",
            "meaning": "the total of order_value the share is taken of"
          }
        ],
        "definition": "share(order_value) over every group"
      },
      {
        "entry": "position",
        "columns": [
          {
            "role": "rank",
            "unit": null,
            "column": "position",
            "meaning": "this group's rank, 1 = largest, tie peers share a rank"
          },
          {
            "role": "ranked",
            "unit": null,
            "column": "position_population",
            "meaning": "groups ranked: the N of \"n of N\""
          }
        ],
        "definition": "rank(order_value) over every group, 1 = largest"
      },
      {
        "entry": "abc_class",
        "labels": ["A", "B", "C"],
        "columns": [
          {
            "role": "label",
            "unit": null,
            "column": "abc_class",
            "meaning": "this group's class; null when unclassified"
          },
          {
            "role": "before",
            "unit": "%",
            "column": "abc_class_before",
            "meaning": "share of order_value held by the groups before this one: what sets its class"
          },
          {
            "role": "class_count",
            "unit": null,
            "column": "abc_class_count",
            "meaning": "groups in this class"
          },
          {
            "role": "class_count_share",
            "unit": "%",
            "column": "abc_class_count_share",
            "meaning": "share of the classified groups in this class"
          },
          {
            "role": "class_share",
            "unit": "%",
            "column": "abc_class_share",
            "meaning": "share of order_value this class carries"
          },
          {
            "role": "classified",
            "unit": null,
            "column": "abc_class_population",
            "meaning": "groups classified"
          },
          {
            "role": "unclassified",
            "unit": null,
            "column": "abc_class_unclassified",
            "meaning": "groups left unclassified (order_value null or ≤ 0)"
          }
        ],
        "definition": "pareto(order_value, bounds [80, 95], labels [A, B, C]) over every group, prior mass, null and ≤ 0 unclassified"
      }
    ]
  },
  "columns": ["code", "order_value", "weight", "weight_total", "position", "position_population", "abc_class", "abc_class_before", "abc_class_count", "abc_class_count_share", "abc_class_share", "abc_class_population", "abc_class_unclassified", "_disputed"],
  "rows": [
    {
      "code": "P-1008",
      "order_value": 4100,
      "weight": 31.7135201697988280,
      "weight_total": 12928.24,
      "position": 1,
      "position_population": 11,
      "abc_class": "A",
      "abc_class_before": 0,
      "abc_class_count": 4,
      "abc_class_count_share": 36.3636363636363636,
      "abc_class_share": 86.5547050487924110,
      "abc_class_population": 11,
      "abc_class_unclassified": 0,
      "_disputed": 0
    }
  ],
  "truncated": false,
  "dataAsOf": "2026-12-11T18:15:24.562192Z",
  "dataAsOfHeldBy": {
    "connector": "acme-desk-orders-typed",
    "endpoint": "default"
  },
  "definitionVersion": 1
}
```

- `definition.measures` holds one entry per measure: `unit` (`null` for none), `column`, `definition` and `expression`.
- `definition.across` is there only when the metric declares `across`. It holds one entry per across entry, in the manifest's order, in its expanded form: a preset reads as the cut it is.
- Each entry has `entry`, `columns` and `definition`. `within` is there when the metric's `across` declares one, `labels` when the entry is a cut. Each column has `role`, `unit` (`null` for none), `column` and `meaning`.
- A metric without `across` has no `across` key.
- `rows` holds one `{column: value}` map per row, in the order of `columns`. A zero that would print with an exponent (`0E-24`) reads `0`. Other zeros keep their decimals (`0.00`). A timestamp reads as its UTC instant, `2026-07-01T14:30:00Z`, with its microseconds when it has some, whatever zone the hub runs in. A date reads as its day, `2026-07-01`. A `jsonb` value reads as its text, as PostgreSQL writes it.

### A measure over time

A metric with [`over_time`](../apps/metrics-over-time.md) also answers `definition.overTime`, one
entry per `over_time` entry in the manifest's order, and the coverage its result was cut at in
`materialization`. The demo's `weekly` entry:

```json
"overTime": [
  {
    "of": "order_value",
    "entry": "weekly",
    "period": { "unit": "week", "zone": "UTC", "column": "ordered_on" },
    "columns": [
      { "role": "statistic", "unit": "EUR", "column": "weekly_mean", "meaning": "the mean per period over the series of order_value" },
      { "role": "statistic", "unit": "EUR", "column": "weekly_stddev", "meaning": "the population standard deviation per period over the series of order_value" },
      { "role": "proof", "unit": null, "column": "weekly_period_start", "meaning": "the first day of this group's first period in the series" },
      { "role": "proof", "unit": null, "column": "weekly_period_end", "meaning": "the first day of the last complete period the sources' coverage attests" },
      { "role": "proof", "unit": null, "column": "weekly_period_count", "meaning": "the periods in this group's series" },
      { "role": "proof", "unit": null, "column": "weekly_coverage_as_of", "meaning": "the end of the sources' coverage the series was cut at" }
    ],
    "horizon": 20,
    "definition": "series of order_value by week of ordered_on (UTC): the 20 complete weeks before the sources' coverage, from the group's first week, a week with no row counting 0"
  }
]
```

```json
"materialization": {
  "state": "current",
  "computedAt": "2026-12-02T05:16:28.012636Z",
  "coverageAsOf": "2026-12-02T05:16:23.883777Z"
}
```

- `role` says what each column is:
    - `statistic`: a value computed over the series;
    - `proof`: what it was computed over;
    - `class`: a preset's class, as [XYZ](../apps/metrics-over-time.md#regularity-the-xyz-class). The entry
      then has `labels`, its classes in order.
- `"explainsUnclassified": true` marks a column its preset shows beside an empty class, to say why. For
  XYZ: `<entry>_negative_periods` and `<entry>_period_count`. An app shows the marked columns, whatever
  their names.

The demo's `xyz` entry ([`71-orders-xyz.yaml`](../apps/metrics-over-time.md#regularity-the-xyz-class)),
two of its nine columns shown:

```json
{
  "entry": "xyz",
  "labels": ["X", "Y", "Z"],
  "columns": [
    { "role": "class", "unit": null, "column": "xyz", "meaning": "the regularity of this group's demand: X, Y or Z, empty when its series allows no class" },
    { "role": "proof", "unit": null, "column": "xyz_negative_periods", "meaning": "the periods with a negative value in this group's series of order_value", "explainsUnclassified": true }
  ]
}
```

- `definition` states the rule. The instant is `coverageAsOf`, and each row's `<entry>_coverage_as_of`.
- `coverageAsOf` is absent when no source attested a period yet, and on a metric without `over_time`.
- A metric without `over_time` has no `overTime` key.
- `leftOut`, in `materialization`, counts what the entity left out of the figures, and is absent when it left nothing:
  `{"table": "connector.t_open_items", "rows": 3, "accepted": true}` for rows without a key,
  `{"column": "weight", "rows": 1, "accepted": false}` for a unit the hub does not know. A caller who may not know the
  table gets the count without its name. See [What the entity leaves out](../apps/lux-repairs.md#what-lux-does-not-see).

### The distribution of a cut

A metric with a cut (`pareto`, `preset: abc`, `quantile`) also answers `distributions`: one entry
per population (`within`), each cut in the manifest's order, each declared label in its order. The
demo's ABC, read from the same snapshot as the rows:

```json
"distributions": [
  {
    "within": {},
    "selector": {},
    "cuts": [
      {
        "entry": "abc_class",
        "measure": "order_value",
        "population": 11,
        "unclassified": 0,
        "classes": [
          { "label": "A", "count": 4, "countShare": 36.36363636363637, "share": 86.55470504879241 },
          { "label": "B", "count": 2, "countShare": 18.181818181818183, "share": 10.678096941269654 },
          { "label": "C", "count": 5, "countShare": 45.45454545454545, "share": 2.7671980099379345 }
        ]
      }
    ]
  }
],
"distributionTruncated": false
```

- A label no group holds is listed, `count` 0. Its `countShare` and `share` are `0`, or `null`
  when the population is empty or the cut's shares are (a `quantile` over a total of 0 or less).
- `measure` is the measure the cut reads.
- `unclassified` counts the groups the cut leaves out. They have no label.
- At most 500 class figures are returned: every declared label of every cut counts, for each
  population shown. As many whole populations as fit are kept, and `distributionTruncated` is
  `true` when one is left out: never a population in part. The demo's ABC (3 labels) and quartiles
  (4) cost 7 a population, so 71 populations fit.
- `within` gives each key's value, to show. `selector` gives each key's value to send back to open
  a class, as `within.<key>=<text>`; a `null` one as `withinNull=<key>`.
- A metric without a cut has neither key.
- An [XYZ class](../apps/metrics-over-time.md#regularity-the-xyz-class) is distributed too, after
  the cuts. `entry` is the over_time entry, `measure` the one its series follows.
- Its `share` is each class's part of the demand inside the window: each group's `<entry>_mean` times
  its `<entry>_period_count`. It is not the share of the measure over all history.
- Its figures come from the same snapshot as the rows.

  On the same demo, `xyz_daily` has no class open: every product's mean is 0 over its 104 days.

  ```json
  {
    "entry": "xyz_daily",
    "measure": "order_value",
    "population": 0,
    "unclassified": 11,
    "classes": [
      { "label": "X", "count": 0, "countShare": null, "share": null },
      { "label": "Y", "count": 0, "countShare": null, "share": null },
      { "label": "Z", "count": 0, "countShare": null, "share": null }
    ]
  }
  ```

**Open a class.** `?class=<cut>:<label>` narrows `rows` to that class, largest first. With
`within`, name every key of it: `within.<key>=<value>`, or `withinNull=<key>` for a null one. The
distributions stay those of the whole metric. `?unclassified=<cut>`, in place of `class`, opens the
groups the cut leaves out, with the same keys: they have no label to name. On the demo,
`GET /api/metrics/demand_xyz?unclassified=xyz_daily` answers its 11 products, each with
`xyz_daily` `null`, `xyz_daily_period_count` 104 and `xyz_daily_mean` 0.

```
GET /api/metrics/products_abc?class=abc_class:A
```

A cut or a label the metric does not declare, a missing, extra or repeated key, a key value its
type refuses: `400`, naming the parameter, never the value sent.

`GET /api/metrics` gives each metric's cuts, then its XYZ classes: `"cuts": ["abc_class", "xyz"]`,
`[]` for none.

## Errors

| Status | Body | When |
|---|---|---|
| `400` | `{"error": "question is required"}` (chat), `{"error": "query is required"}` (search), `{"error": "scope is required"}` (schema) | missing/blank required field |
| `400` | `{"error": "previous must be at most 1000 characters"}`, `{"error": "previous is only read in analytic mode"}` | a [follow-up](#follow-up-questions) `previous` over the bound, or sent without `mode: analytic` |
| `400` | no body | the request is not JSON, or a field has another type (`"topK": "x"`): nothing says which |
| `404` | `{"error": "Unable to find matching target resource method"}` under `/api/platform/rag/`, `{"error": "HTTP 404 Not Found"}` on `/api/rag/chat` | chat, search, scopes or corpora on lumnik Open: the hub has no such door. `lm` prints `this hub's build has no Ask: …` |
| `404` | no body | the same doors on lumnik Pro with the AI switched off. `lm` prints `this hub has the AI switched off (LUMNIK_AI_ENABLED=false): …` |
| `401` | plain text `authentication required` + `WWW-Authenticate: Bearer` header | no/invalid token on `/api/platform/*` — note: **not** JSON |
| `401` | `{"error": "no tenant in security context"}` | analytic ask/schema call whose token resolves no usable tenant |
| `403` | plain text `missing role lm_integrator` | authenticated but not an integrator, on `/api/platform/*` |
| `403` | `{"error": "scope not granted"}` | a scope-bound user asked outside their granted set — the [uniform refusal](scopes.md#binding-users-to-scopes-opt-in) across the whole read surface; on `reindex`, any scope-bound user |
| `404` | `{"error": "No schema card found for scope: ..."}` | `GET .../schema` on a scope with no discovered schema card yet |
| `409` | `{"error": "no schema discovered for scope '...' — apply an entity or run discovery first", "hint": "lm entity apply registers a schema for the scope; ask again after it lands"}` | analytic ask on a scope with no schema card at all — a fresh install, or a scope with no `kind: Entity` applied yet |
| `409` | `{"error": "the stored schema card for scope '...' cannot be read (...) — re-run discovery, or apply the entity again, to replace it"}` | a door that reads the scope's card (`GET .../schema`, the views, a workflow or process apply that reads it; the ask adds the `hint` above): the stored card was edited by hand, or written in a shape this hub does not know |
| `429` | `{"error": "rate limit exceeded"}` + `Retry-After: <seconds>` header | bucket exhausted — honor `Retry-After` before retrying |
| `503` | `{"error": "...", "hint": "..."}` | the model or embedding service is missing or unreachable — a deployment problem, not a caller problem. The error names the hub's port to the model, as `(ollama-analytic)`, never the runtime's address. A model that was never pulled reads the same as a runtime that is stopped: check `ollama list` too. The hint says what an operator checks. A reply that reached its output limit reads `the model's reply reached its output limit and was cut (…)`, and its hint names `ASK_SQL_NUM_PREDICT`. (An analytic ask whose SQL already ran is not a `503` when only the answer could not be written: it is a `200` with `abstained: true`, the rows and the SQL.) |
| `503` | `{"error": "metric not computed yet", "since": "<instant>"}` + `Retry-After: 60` header | `GET /api/metrics/{name}` on a [materialised metric](../apps/metrics.md#heavy-metrics) with no computed result yet for your tenant; `since` is when its computation was asked for, absent when none is pending — retry after `Retry-After` |
| `503` | `{"error": "analytic ask is unavailable: the readonly database role is not hardened", "hint": "an operator must harden the readonly database role: docs/security/rls.md#what-the-read-only-role-cannot-call"}` | analytic ask before the install step for the read-only role has run — [what to do](../security/rls.md#what-the-read-only-role-cannot-call) |

Rate limits are per **(bucket, tenant)** in a fixed 60-second window. The chat and search
endpoints ride three buckets — `user-chat`, `platform-chat`, `platform-search` — each
configurable via `lumnik.ratelimit.<bucket>.rpm` (fallback `lumnik.ratelimit.default.rpm`,
code default 60; `0` disables). See [rate limits](../operations/rate-limits.md).

## See also

- [Scopes](scopes.md) — what a scope is, and the opt-in per-user binding
- [When Ask refuses](../transparency/ask-honesty.md) — the refusal contract behind analytic mode
- [The PWA](../apps/pwa.md) — the first consumer of this API
- [Deploy](../deploy.md) — issuer, `lm login`, pointing `lm` at the hub
