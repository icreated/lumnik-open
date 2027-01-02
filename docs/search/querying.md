# Querying Search

> Ask the index you declared: one query, optional filters, ranked hits. `lm search query` is
> the terminal door; `GET /api/search` is the one an application calls.

| | |
|---|---|
| **Command** | `lm search query "TEXT" [--entity E] [--facet field=value]… [--limit N] [--cursor C]` |
| **Door** | `GET /api/search` |
| **Who** | `lm_user`, bounded by the entity's scopes |
| **Needs** | a [Search provider built into the hub](search-indexes.md#choosing-a-provider), and a declared **and built** [`kind: SearchIndex`](search-indexes.md) |
| **Not to be confused with** | `lm ask`: that one takes a *question* and counts or aggregates (and shows the SQL it ran). This one takes *keywords* and finds records, the same answer every time, with no model |

## Quickstart — declare, build, ask

Every screen on this page reads the customers of the [demo desk](../apps/demo-desk.md): fourteen
fictional customers fused from an ERP export and a CRM export. Land the sources first
([Landing the sources](../apps/demo-desk.md#landing-the-sources)), then apply the entity, then
declare the index. Search needs a provider in the hub — the published image has none, see
[Choosing a provider](search-indexes.md#choosing-a-provider).

The index is the one from [the declaration page](search-indexes.md#quickstart): the customer's
name matched with tolerance for typos, the code matched exactly, the city as words and as a filter,
the segment as a filter.

```yaml
--8<-- "docs/search/search-indexes/10-customers.yaml"
```

From the repository root:

```
$ lm entity apply -f docs/apps/demo/entities/10-customer.yaml
Applied entity "AcmeCustomer" → connector."v_acmecustomer"
```

```
$ lm search apply -f docs/search/search-indexes/10-customers.yaml
Applied search index "customers" → entity AcmeCustomer (valid)
```

```
$ lm search rebuild customers --wait
Name              customers
Status            ready
Live generation   19
Documents         14
Lag               0s
Last rebuild      aa7b5014-3dbe-4f0d-8960-133950183b7c (ready)
```

The hub builds a new index on its own, within a minute. `rebuild --wait` builds it now, and returns
when it answers. Without `--wait`, a query right away may get the
[answer for an index that is not built yet](#when-the-answer-is-not-no-results).

`lm search status customers` prints the same card at any time: status, documents, `Lag` behind the
data, and the last error if the build failed. If the error shows only `SQLSTATE …`, the hub log has
the full message, on the line naming the index.

Now ask. `--entity` narrows the search to one entity; without it, every entity you may read is
searched and the hits of several entities come back mixed (the first column says which is which).

```
$ lm search query "hydraulique lyon" --entity AcmeCustomer
ENTITY        KEY          SCORE  MATCH
AcmeCustomer  code=P-1000  0.89   city=*Lyon* | code=P-1000 | name=Hydraulique Lyon 1000 | segment=GOLD
AcmeCustomer  code=P-1010  0.56   city=Milano | code=P-1010 | name=Hydraulique Milano 1010 | segment=SILVER

facets:
city      Lyon (1)  Milano (1)
segment   GOLD (1)  SILVER (1)

2 hits shown · as of 2026-12-30 10:38
```

## Reading a hit

| Column | Meaning |
|---|---|
| `ENTITY`, `KEY` | what the hit is. The key is the entity's own — read the full record with it (`lm entity get AcmeCustomer --filter code=P-1000`) |
| `SCORE` | how close the hit is. **Compare scores inside one answer only**: they rank this answer, they do not measure anything across queries or indexes |
| `MATCH` | the fields the index declares for this hit — the fields that matched first, then the others alphabetically; an empty field is left out. Words found in a `text` field are between `*stars*` |
| `facets:` | for each filterable field, the values among **all** the matches and how many — not only the ones on this page |
| `as of` | how fresh the index is: it shows the data as of that moment. Trust it, not your clock |

## What a query is

It is **one argument**, 1 to 200 characters, put in quotes when it contains spaces. The quotes are for your
shell; they do not make a phrase search (there is none). Without them the shell hands over several
arguments, and the command refuses rather than drop words:

```
$ lm search query hydraulique lyon --entity AcmeCustomer
Error: search query takes ONE argument — quote it when it has spaces, e.g. lm search query "hydraulique lyon" (got 2 arguments)
```

What a word does depends on the **match mode** the index gives the field it lands in (see
[Fields](search-indexes.md#fields-searchable-returned-faceted)):

| Mode | What you can type | Seen above |
|---|---|---|
| `fuzzy` | a name with a typo, a missing accent, a spelling variant, or one word of a long name | `Hydrolique` finds *Hydraulique*, `etancheite` finds *Étanchéité* |
| `exact` | the whole code. Blanks around it do not count | `P-1008` — and the exact match scores highest |
| `text` | words, understood in the index's `language` (plurals, accents) | `Lyon` on the city, shown between stars |
| `prefix` | the first characters of a code or of a word | not used by this index: [an example](#the-first-characters-of-a-code) |

A typo is absorbed by a `fuzzy` field:

```
$ lm search query Hydrolique --entity AcmeCustomer
ENTITY        KEY          SCORE  MATCH
AcmeCustomer  code=P-1000  0.43   city=Lyon | code=P-1000 | name=Hydraulique Lyon 1000 | segment=GOLD

facets:
city      Lyon (1)
segment   GOLD (1)

1 hit shown · as of 2026-12-30 10:38
```

and so is a missing accent:

```
$ lm search query etancheite --entity AcmeCustomer
ENTITY        KEY          SCORE  MATCH
AcmeCustomer  code=P-1004  0.74   city=Kraków | code=P-1004 | name=Étanchéité Kraków 1004 | segment=SILVER

facets:
city      Kraków (1)
segment   SILVER (1)

1 hit shown · as of 2026-12-30 10:38
```

A code that matches exactly comes first:

```
$ lm search query P-1008 --entity AcmeCustomer
ENTITY        KEY          SCORE  MATCH
AcmeCustomer  code=P-1008  1.47   city=Lyon | code=P-1008 | name=Filtration Lyon 1008 | segment=GOLD

facets:
city      Lyon (1)
segment   GOLD (1)

1 hit shown · as of 2026-12-30 10:38
```

### The first characters of a code

A user often types the start of a code only. The index above answers `0 hits` to `P-101`: `code` is `exact`.
Declare it with `match: prefix`, re-apply, rebuild, and ask again:

```yaml
    - name: code
      match: prefix
```

```
$ lm search query P-101 --entity AcmeCustomer
ENTITY        KEY          SCORE  MATCH
AcmeCustomer  code=P-1011  1.06   city=Porto | code=P-1011 | name=Roulements Porto 1011
AcmeCustomer  code=P-1012  1.04   city=Aarhus | code=P-1012 | name=Levage Aarhus 1012
AcmeCustomer  code=P-1010  1.03   city=Milano | code=P-1010 | name=Hydraulique Milano 1010 | segment=SILVER
AcmeCustomer  code=P-1013  1.03   city=Valencia | code=P-1013 | name=Filtration Valencia 1013

facets:
city      Aarhus (1)  Milano (1)  Porto (1)  Valencia (1)
segment   SILVER (1)

4 hits shown · as of 2026-12-31 11:26
```

On a name, `prefix` finds a word by its start: `hydrauliq` finds *Société Hydraulique*. When you type several words,
each one must start a word of the name.

### Several words

**A `fuzzy` field ranks by resemblance; it does not demand every word.** The first screen of this page asked for
`"hydraulique lyon"` and got two customers: the one that matches the name *and* the city first, and the
other *Hydraulique* second. Read the score, not only the presence.

How several words combine **depends on the provider**:

- **PostgreSQL** (these screens): on a `text` field, every word must be present. A word added narrows.
- **OpenSearch**: any word may match. A word added can widen.

Check a query on the provider you run before relying on it. On PostgreSQL, two cities cannot both be
a customer's city:

```
$ lm search query "lyon porto" --entity AcmeCustomer
0 hits
```

```
$ lm search query xyzzy --entity AcmeCustomer
0 hits
```

**What a query does not have**: no `AND`, `OR` or `NOT`, no phrase search, no `field:value`. A `-`
or a quote is only punctuation. Here `-hydraulique` excludes nothing — the answer is the same two
customers as above:

```
$ lm search query "lyon -hydraulique" --entity AcmeCustomer
ENTITY        KEY          SCORE  MATCH
AcmeCustomer  code=P-1000  0.89   city=*Lyon* | code=P-1000 | name=Hydraulique Lyon 1000 | segment=GOLD
AcmeCustomer  code=P-1010  0.56   city=Milano | code=P-1010 | name=Hydraulique Milano 1010 | segment=SILVER

facets:
city      Lyon (1)  Milano (1)
segment   GOLD (1)  SILVER (1)

2 hits shown · as of 2026-12-30 10:38
```

## Narrow with filters

`--facet field=value` keeps only the hits whose field has that value. It works on the fields the index
declares `facet: true` (here `city` and `segment`) and can be repeated, one value per field.

```
$ lm search query hydraulique --entity AcmeCustomer --facet segment=GOLD
ENTITY        KEY          SCORE  MATCH
AcmeCustomer  code=P-1000  0.77   city=Lyon | code=P-1000 | name=Hydraulique Lyon 1000 | segment=GOLD

facets:
city      Lyon (1)
segment   GOLD (1)

1 hit shown · as of 2026-12-30 10:38
```

```
$ lm search query hydraulique --entity AcmeCustomer --facet segment=BRONZE
0 hits
```

A filter on a field the index does not declare as a facet is refused, naming the field:

```
$ lm search query hydraulique --entity AcmeCustomer --facet code=P-1000
Error: API error 400: filters key 'code' is not a facet field on any eligible SearchIndex
```

## Pages and the cursor

`--limit` is 1 to 100 (the hub's default is 20). Outside that range the hub refuses and says so —
the command never quietly changes the number you typed:

```
$ lm search query hydraulique --entity AcmeCustomer --limit 0
Error: API error 400: limit must be between 1 and 100
```

When there is more, the answer ends with the exact command for the next page. Here with `--limit 1`
(note that the facets still count the whole match, not the page):

```
$ lm search query hydraulique --entity AcmeCustomer --limit 1
ENTITY        KEY          SCORE  MATCH
AcmeCustomer  code=P-1000  0.77   city=Lyon | code=P-1000 | name=Hydraulique Lyon 1000 | segment=GOLD

facets:
city      Lyon (1)  Milano (1)
segment   GOLD (1)  SILVER (1)

1 hit shown · as of 2026-12-30 10:38
more: lm search query hydraulique --entity AcmeCustomer --limit 1 --cursor eyJzY29yZSI6MC43NzI3MjcyNTEwNTI4NTY0LCJzZWFyY2hJbmRleCI6ImN1c3RvbWVycyIsImRvY3VtZW50SWQiOiIxfDY6UC0xMDAwIiwiZmluZ2VycHJpbnQiOiJzaGEyNTY6NmE4OTk1ZDhkZDM0ZTkxNDU0MzYwYmJkMGMyNGI0Mzg4MzFhMjhhMTc1NTZlMjlmYWIzZGQxOThhYTFmN2NiMSIsImVsaWdpYmxlIjp7ImN1c3RvbWVycyI6MTB9fQ
```

Paste that line — it carries the cursor — to get the next page:

```
$ lm search query hydraulique --entity AcmeCustomer --limit 1 --cursor <cursor>
ENTITY        KEY          SCORE  MATCH
AcmeCustomer  code=P-1010  0.75   city=Milano | code=P-1010 | name=Hydraulique Milano 1010 | segment=SILVER

facets:
city      Lyon (1)  Milano (1)
segment   GOLD (1)  SILVER (1)

1 hit shown · as of 2026-12-30 10:38
```

(The cursor is long; it is shortened to `<cursor>` here, nothing else is changed.)

**A cursor is not a snapshot.** If the indexes being searched change between two pages — one is rebuilt,
one finishes building, one is removed — the hub refuses the old cursor rather than mix two states in one
list. Run the search again without `--cursor`; the refusal says so:

```
$ lm search query hydraulique --entity AcmeCustomer --limit 1 --cursor <cursor>
Error: API error 400: eligible SearchIndex set changed since this cursor was issued; run the search again without cursor
```

A malformed cursor, or one from another search, gets the same advice.

## In a script

`-o json` (or `-o yaml`) prints the hub's answer. Standard output stays clean for the next tool: when
the answer is empty, the explanation of why goes to standard error.

```
$ lm search query hydraulique --entity AcmeCustomer -o json | jq '{hits: [.hits[] | {code: .key.code, score}], facets, asOf}'
{
  "hits": [
    {
      "code": "P-1000",
      "score": 0.7727272510528564
    },
    {
      "code": "P-1010",
      "score": 0.75
    }
  ],
  "facets": {
    "city": [
      {
        "value": "Lyon",
        "count": 1
      },
      {
        "value": "Milano",
        "count": 1
      }
    ],
    "segment": [
      {
        "value": "GOLD",
        "count": 1
      },
      {
        "value": "SILVER",
        "count": 1
      }
    ]
  },
  "asOf": "2026-12-30T09:38:00.054889Z"
}
```

## When the answer is not "no results"

Several situations look like an empty answer and are not. `lm search query` tells them apart from a
real "nothing matches" (which is a plain `0 hits`, as for `xyzzy` above) and says what to do.

**The index was deleted a moment ago.** The old documents may still answer until the
[purge](search-indexes.md#deleting-and-the-purge-it-leaves-behind) completes. Once it has:

```
$ lm search rm customers
Type 'delete' to delete search index customers over entity AcmeCustomer — its projected documents are purged: delete
search index customers deleted
```

```
$ lm search query hydraulique --entity AcmeCustomer
0 hits
no SearchIndex is declared over AcmeCustomer (that your scopes can read) — there is nothing to search. Declare one: lm search apply -f <manifest>
```

**Nothing is declared over that entity** — what the screen above says: declare an index
(`lm search apply -f`).

**The index is declared but not built.** Declaring stores the declaration; building makes it answer:

```
$ lm search apply -f docs/search/search-indexes/10-customers.yaml
Applied search index "customers" → entity AcmeCustomer (valid)
```

```
$ lm search query hydraulique --entity AcmeCustomer
0 hits
SearchIndex "customers" over AcmeCustomer is declared but not built yet: lm search rebuild customers --wait
```

**The build failed.** `lm search status NAME` names the error, and the query says the last build
failed rather than "not built yet". Quoted (`…` stands for the cause):

```
SearchIndex "customers" over AcmeCustomer has nothing built: its last build failed: entity 'AcmeCustomer' cannot be indexed: … — read it with `lm search status customers`, fix the cause, then lm search rebuild customers --wait
```

Three more answers:

| You see | It means | Do |
|---|---|---|
| `search is not installed on this hub — no Search provider is built into it …` | the hub has no Search provider; this is **not** an empty result | build the hub with one: `deploy/selfhost/up.sh --search` (PostgreSQL) or `--search-cluster` (OpenSearch), closed edition |
| `search is degraded: <reason> — retry in 60s` | the provider is installed but failing; the reason says how | fix the backend; ingestion goes on meanwhile |
| `SearchIndex "NAME" over ENTITY is invalid: <reason>` | an entity was re-applied without a column the index declares | fix the manifest and apply it again |

Only an integrator is told *not built*, *being built* or *its last build failed*. Any user is told
the other cases.

## Over HTTP

For an application. The CLI sends one request:

| Parameter | Meaning |
|---|---|
| `q` | the query, 1 to 200 characters (required) |
| `entity` | one entity name; absent means every entity you may read |
| `limit` | 1 to 100, default 20; outside the range is refused with `400`, and a text that is no number with `404 {"error":"HTTP 404 Not Found"}` |
| `cursor` | the `nextCursor` of the previous page |
| `facet.<field>` | a filter on a declared facet field; at most 10 fields, each once |
| `scope` | a business scope: keep only the entities that carry it, among those you may read (what the PWA sends). See below |

`scope=` in detail:

- absent: no narrowing; hits and facets are narrowed together when present;
- empty, padded, repeated or not a lowercase identifier: `400`;
- a scope-bound user who does not hold it: `403 {"error":"scope not granted"}`; an unbound user may
  name any scope and is narrowed to it;
- with `entity`, the entity must carry the scope, else the same `403`.

```
$ curl -s -H "Authorization: Bearer $TOKEN" \
    "$LUMNIK_URL/api/search?q=hydraulique&entity=AcmeCustomer&limit=1&scope=desk" | jq
{
  "hits": [
    {
      "entity": "AcmeCustomer",
      "title": null,
      "titleField": null,
      "key": {
        "code": "P-1000"
      },
      "score": 0.7727272510528564,
      "fields": {
        "city": "Lyon",
        "name": "Hydraulique Lyon 1000",
        "code": "P-1000",
        "segment": "GOLD"
      },
      "highlights": {
        "city": [
          "Lyon"
        ]
      },
      "canonicalLink": "/api/entities/AcmeCustomer?code=P-1000"
    }
  ],
  "fieldLabels": {
    "AcmeCustomer": {
      "code": "Code client",
      "name": "Raison sociale",
      "city": "Ville",
      "segment": "Segment",
      "credit_limit": "Encours autorisé",
      "email": "Email"
    }
  },
  "facets": {
    "city": [
      {
        "value": "Lyon",
        "count": 1
      },
      {
        "value": "Milano",
        "count": 1
      }
    ],
    "segment": [
      {
        "value": "GOLD",
        "count": 1
      },
      {
        "value": "SILVER",
        "count": 1
      }
    ]
  },
  "nextCursor": "eyJzY29yZSI6MC43NzI3MjcyNTEwNTI4NTY0LCJzZWFyY2hJbmRleCI6ImN1c3RvbWVycyIsImRvY3VtZW50SWQiOiIxfDY6UC0xMDAwIiwiZmluZ2VycHJpbnQiOiJzaGEyNTY6NmE4OTk1ZDhkZDM0ZTkxNDU0MzYwYmJkMGMyNGI0Mzg4MzFhMjhhMTc1NTZlMjlmYWIzZGQxOThhYTFmN2NiMSIsImVsaWdpYmxlIjp7ImN1c3RvbWVycyI6MTB9fQ",
  "asOf": "2026-12-30T09:38:00.054889Z"
}
```

| Field | Meaning | When absent or `null` |
|---|---|---|
| `hits[].key`, `score`, `fields`, `highlights` | the hit, as the CLI prints it | — |
| `hits[].canonicalLink` | the record's address | — |
| `hits[].title`, `titleField` | the business title and its field | `null` unless the index [declares one](search-indexes.md#choosing-a-title) |
| `hits[].links` | `field` and `url` templates | absent unless the index [links to your ERP](search-indexes.md#linking-a-result-to-your-erp) |
| `fieldLabels` | `{entity: {column: label}}`, the [human names](search-indexes.md#human-names-for-fields) | absent when none is labelled |
| `fieldUnits` | `{entity: {column: unit}}`, each column's [unit](../units.md) as its Entity declares it; `{column}` when each row says its own there, which a client reads from the hit's own fields | absent when none declares a unit |
| `facets` | per facet field, values and counts over the whole match | — |
| `nextCursor` | the next page's cursor | `null` on the last page |
| `asOf` | the index's freshness | — |

**`highlights` is not safe HTML.** The matched words are between `<b>` and `</b>` (`<em>` and `</em>` on a cluster), and the
rest is the source's own text, as it is: a value that holds `<img src=x onerror=…>` comes out whole. Show it as text, or
escape everything but those tags. The PWA and `lm` do.

An Entity whose `weight` is in `kg` and whose `amount` is in the currency each row names:

```json
"fieldUnits": {
  "Parcel": { "weight": "kg", "amount": "{currency}" }
}
```

The PWA shows `12.5 kg`, and `40 EUR` when the hit returns the `currency` column.

| Status | Meaning |
|---|---|
| `400` | what you sent is wrong; the message says what |
| `403 {"error":"scope not granted"}` | an entity or scope you may not read |
| `501` | no provider installed |
| `503` with a `reason` | the provider is degraded |

To check the engine without searching, ask for its capability (no `lm` command prints it):

```
$ curl -s -H "Authorization: Bearer $TOKEN" "$LUMNIK_URL/api/search/capability"
{"state":"available","provider":"postgres","reason":null,"version":null}
```

## Who sees which hits

A hit is shown to whoever may read its entity: the index inherits the entity's scopes and they are
checked when you ask, not when the index was built. A user bound to some scopes sees the entities where
they hold at least one of them. An entity that does not exist and one you may not read answer the same
`403` on purpose:

```
$ lm search query hydraulique --entity Unknown
Error: access refused (403): scope not granted
```

An app narrows this further: the PWA sends the app's own scope (`scope=`, [above](#over-http)), so a search opened from
the `stock` app only ever shows the entities that carry `stock`, even to a user who holds other scopes too.

## In the PWA

The [PWA](../apps/pwa.md#search) has a Search tab that calls this endpoint for the app's scope and shows the results to people who never open a terminal.

## See also

- [Search indexes — declaring them](search-indexes.md): the manifest, the match modes, the purge, choosing a provider.
- [CLI reference](../cli/lm-reference.md): every `lm search` command.
- [Ask your data](../rag/http-api.md): the other way in, for questions rather than keywords.
