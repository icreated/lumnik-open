# SOAP

> Ingest a legacy SOAP service (Siebel, SAP PI) by putting the `<soap:Body>` in the manifest —
> a request shape on the REST engine (`connector_type` stays `rest-generic`), with QueryPage
> pagination.

| | |
|---|---|
| **Type** | `rest-generic` (shape `soap`) |
| **Protocol** | SOAP 1.1 over POST |
| **Target** | `ext.*` hybrid |
| **Schedulable** | cron |
| **Edition** | Open |

Auth, retry, rate limiting and the hybrid JSONB + typed storage are all shared with
[REST](rest.md). This page covers what is different: the body template, QueryPage pagination,
and the error channel that is not the HTTP status.

## Quickstart

!!! note "Every screen on this page reads a demo service that ships with the repo"
    The same Python file the REST page uses answers SOAP on `POST /<service>/start.swe` — eight
    services over the same 2 400 fictional ACME partners, in XML. Start it in a terminal of its
    own, and put the credential these manifests need in the hub's registry:

    ```bash
    python3 docs/connectors/rest/demo/acme-api.py
    lm secret set ACME_BASIC_PW        # demo-pass
    lm secret scope ACME_BASIC_PW billing   # the demo connectors' scope
    ```

    The manifests point at `http://host.docker.internal:8099`, because the hub runs in a
    container and `localhost` inside it is that container. What each service imitates, and
    which ones misbehave on purpose: [The demo API](rest/demo-api.md).

```yaml
--8<-- "docs/connectors/rest/demo/90-soap-querypage.yaml"
```

```
$ lm validate -f docs/connectors/rest/demo/90-soap-querypage.yaml
✓ 90-soap-querypage.yaml — valid
$ lm apply -f docs/connectors/rest/demo/90-soap-querypage.yaml
Applied connector "acme-soap" — 1 endpoint
```

Before running anything, send the first request a run would send:

```
$ lm source rest test acme-soap
ENDPOINT  METHOD  STATUS  ITEMS  VERDICT
partners  POST    200     500    ok
```

The pre-flight sends the request a run sends — envelope, body template, `SOAPAction` — for one
page. Nothing is written.

```
$ lm connector run acme-soap
run scheduled: edd2d37c-7774-43ec-99d5-a4a43837e21d
$ lm run list --connector acme-soap
ID        CONNECTOR  ENDPOINT  STATUS     IN    OUT   SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
edd2d37c  acme-soap  partners  Completed  2400  2400  0        0             2026-12-28 21:28  2026-12-28 21:28  2026-12-28 21:28
```

What landed in `ext.acme_soap_partners` — the promoted columns, beside the whole payload:

```
lumnik=> SELECT external_id, name, city, credit_limit, updated_at
lumnik->   FROM ext.acme_soap_partners ORDER BY external_id LIMIT 3;
 external_id |           name            |   city    | credit_limit |       updated_at       
-------------+---------------------------+-----------+--------------+------------------------
 1000        | Hydraulique Lyon 1000     | Lyon      |          500 | 2026-01-01 00:00:00+00
 1001        | Roulements Bruxelles 1001 | Bruxelles |          637 | 2026-01-01 00:01:00+00
 1002        | Fixations Milano 1002     | Milano    |          774 | 2026-01-01 00:02:00+00
```

The same partners as the [REST quickstart](rest.md#quickstart), in the same
[storage layout](rest.md#storage-layout). XML carries no types: `credit_limit` and
`updated_at` are typed by their `promote` entries.

## The manifest

| Field | Where | Required | Notes |
|---|---|---|---|
| `kind: soap` | endpoint | yes | Goes with `pagination.kind: soap` |
| `path` | endpoint | yes | The POST target, appended to `base_url` (e.g. `/eai_enu/start.swe`) |
| `body` | endpoint | yes | The **inner** `<soap:Body>` XML — the hub wraps the SOAP 1.1 envelope |
| `soap_action` | endpoint | no | Sent as the `SOAPAction` header (an empty quoted string when absent) |
| `header` | endpoint | no | The inner `<soap:Header>` XML — same substitution as `body` |
| `pagination.kind: soap` | endpoint | yes | Goes with `kind: soap` |
| `page_size` | pagination | yes | Rows per page, injected as `{{page_size}}` — **explicit, no default** |
| `response_path` | pagination | yes | A **plain dotted path** to the repeated element |
| `last_page_path` / `has_more_path` | pagination | no | One stop signal — see [Where the QueryPage loop stops](#where-the-querypage-loop-stops) |
| `target` | endpoint | yes | The same hybrid target as REST: `table`, `unique_key`, `promote` |

- The request is always a `POST` with `Content-Type: text/xml; charset=utf-8`.
- SOAP **1.1** envelopes only. A service that requires SOAP 1.2 (`application/soap+xml`) is not
  supported.
- Set `page_size` to the number of rows the service actually returns per page.

## How it reads

- Write every path **without namespace prefixes**: `Customer`, not `ns1:Customer`.
- `response_path` is a plain dotted path to the repeated element. A page holding a single element
  is still read.
- Accents need nothing from you when the service names its encoding, as in `<?xml version="1.0" encoding="ISO-8859-1"?>`.
  Without a name, the answer must be in UTF-8.
- A body with neither `{{cursor}}` nor `{{page}}` is sent once: there is no next page to ask for.

!!! warning "Nothing is written until the last page is read"
    The pages are held in the hub's memory until the end. Size `page_size` × the number of pages
    accordingly. A cancelled run writes nothing.

## Body templating

Five placeholders are resolved on every request — in `body:` **and** `header:` alike:

| Placeholder | Resolves to |
|---|---|
| `{{page_size}}` | `pagination.page_size`, verbatim |
| `{{cursor}}` | the row offset of the page being fetched |
| `{{page}}` | the page number of the page being fetched, from 1 |
| `{{secret:NAME}}` | the `lm secret` registry — see below |
| `{{env:NAME}}` | the same: an older name for `{{secret:NAME}}` |

- An **unresolved placeholder fails the run before any request is sent**. The error names the
  placeholder, never a value.
- Any other placeholder (`{{watermark}}`, a typo) is refused at `lm validate` and `lm apply`.
  The refusal names the placeholder and the key (`body` or `header`).

### A credential inside the envelope

`{{secret:NAME}}` reads the `lm secret` registry, like `password_env`. `{{env:NAME}}` reads it
too: the hub's environment is not read.

A session token inside the envelope goes in `header:`:

```yaml
--8<-- "docs/connectors/rest/demo/94-soap-session.yaml"
```

Without the secret, nothing is sent:

```
$ lm source rest test acme-soap-session
ENDPOINT  METHOD  STATUS  ITEMS  VERDICT
partners  POST    -       0      unresolved secret/env placeholder: ACME_SESSION_TOKEN
Error: 1 of 1 enabled endpoint(s) did not answer with readable data
```

`STATUS -`: no request was sent.

Store it, and the next run sends it; the manifest does not change:

```bash
lm secret set ACME_SESSION_TOKEN        # demo-session-42
lm secret scope ACME_SESSION_TOKEN billing
```

## Where the QueryPage loop stops

QueryPage has no total and no next link. The loop follows **one** signal: the first of these
you set.

| Set | The loop continues |
|---|---|
| `last_page_path` | only while the flag reads `false` or `0` |
| else `has_more_path` | only while the flag reads `true` or `1` |
| neither | until a page comes back shorter than `page_size` |

- **No flag in the answer, or an empty one:** the loop stops.
- **Any other value**, such as `Y` or `N`: the run fails and names the key. Set neither path, and the
  loop stops on the short page.

The quickstart uses `last_page_path`; here are the other two, plus a single-element last page:

```yaml
--8<-- "docs/connectors/rest/demo/91-soap-stop-signals.yaml"
```

```
$ lm run list --connector acme-soap-stops
ID        CONNECTOR        ENDPOINT             STATUS     IN    OUT   SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
c32b9ba4  acme-soap-stops  single-element-tail  Completed  201   201   0        0             2026-12-28 21:28  2026-12-28 21:28  2026-12-28 21:28
674b96b3  acme-soap-stops  short-page           Completed  2400  2400  0        0             2026-12-28 21:28  2026-12-28 21:28  2026-12-28 21:28
da3dbdde  acme-soap-stops  more-records         Completed  2400  2400  0        0             2026-12-28 21:28  2026-12-28 21:28  2026-12-28 21:28
```

**201, not 200**: `/tail` holds 201 rows at a page size of 100, so its last page carries one
`<Customer>`, and it is ingested. On a new SOAP source, compare the row count with the source's.

## When the service misbehaves

### A Fault fails the run — and is never retried

A `<soap:Fault>` fails the run, whether it arrives on HTTP 500 (SOAP 1.1) or on HTTP 200 (some
gateways):

```yaml
--8<-- "docs/connectors/rest/demo/92-soap-fault.yaml"
```

```
$ lm run list --connector acme-soap-fault
ID        CONNECTOR        ENDPOINT      STATUS  IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
11dc95a2  acme-soap-fault  fault-on-500  Failed  0   0    0        0             2026-12-25 22:29  2026-12-25 22:29  
7831fd16  acme-soap-fault  fault-on-200  Failed  0   0    0        0             2026-12-25 22:29  2026-12-25 22:29  

$ lm run get 11dc95a2
ID        CONNECTOR        ENDPOINT      STATUS  IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
11dc95a2  acme-soap-fault  fault-on-500  Failed  0   0    0        0             2026-12-25 22:29  2026-12-25 22:29  
✖ run failed: the SOAP service answered a Fault (code Server)
```

- The message names the Fault's SOAP code (`Client`, `Server`, or SOAP 1.2's `Sender`,
  `Receiver`…), never the service's `faultstring` or `detail`: they are its own words, and they
  can carry business data. A code the service made up is not named.
- Nothing is ingested or dead-lettered. Neither endpoint's `ext.*` table is created.
- A Fault is **never retried**: the demo API logs one request per endpoint.
- `lm source rest test` shows the same: its `VERDICT` reads `the SOAP service answered a Fault
  (code …)`. A 500 without a Fault (an HTML page) reads `HTTP 500`. With `-o json`, it shows the
  service's answer in `sample`: that is where to read the `faultstring`.

### The same 500, without a Fault, is retried

```yaml
--8<-- "docs/connectors/rest/demo/93-soap-retry.yaml"
```

The `/flaky` service answers 500 **without** a Fault twice per page before serving it. The
[REST retry policy](rest.md#retry-page-cap-rate-limit) applies unchanged.

```
$ lm run list --connector acme-soap-retry
ID        CONNECTOR        ENDPOINT  STATUS     IN    OUT   SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
b9befffb  acme-soap-retry  flaky     Completed  2400  2400  0        0             2026-12-28 21:28  2026-12-28 21:28  2026-12-28 21:28
```

The demo API's log shows three requests per page, with a growing pause between them:

```
19/Oct/2026 01:46:32  "POST /flaky/start.swe HTTP/1.1" 500 -
19/Oct/2026 01:46:33  "POST /flaky/start.swe HTTP/1.1" 500 -
19/Oct/2026 01:46:34  "POST /flaky/start.swe HTTP/1.1" 200 -
19/Oct/2026 01:46:34  "POST /flaky/start.swe HTTP/1.1" 500 -
19/Oct/2026 01:46:35  "POST /flaky/start.swe HTTP/1.1" 500 -
19/Oct/2026 01:46:37  "POST /flaky/start.swe HTTP/1.1" 200 -
```

Same status code as the Fault above, opposite handling: a 500 with a Fault fails at once, a 500
without one is retried.

!!! warning "Reset the counters before re-running"
    `curl http://127.0.0.1:8099/admin/reset`. Otherwise a second run finds the counters spent
    and retries nothing.

### A refusal that reads `I/O error`, tried five times

A CoreWCF service on Kestrel can lose its Fault over HTTP/2. The run then fails without the
Fault. It is retried like a network failure, 5 attempts in all:

```
$ lm source rest test scenario-wcf-probe
ENDPOINT     METHOD  STATUS  ITEMS  VERDICT
open-orders  POST    -       0      I/O error
```

Ask for HTTP/1.1 in the connector. The same answer then arrives whole:

```yaml
spec:
  base_url: https://wcf-orders:18443
  http_version: "1.1"        # "1.1" or "2"; absent, the hub negotiates
```

- The Fault is read, the run fails naming its SOAP code, and it is **not** retried.
- **Quote the value.** `http_version: 1.1` is a number to YAML, and `lm validate` refuses it.
- It is one setting for the connector, not for one endpoint.
- Successful calls do not show the problem: it appears on the first refusal, a rotated password for example.

### What `lm apply` refuses

- `kind: soap` without `pagination.kind: soap`, or the reverse.
- A `response_path` with `[*]` or `..`: write a plain dotted path.
- A missing `page_size`.

Each refusal names the key at fault, e.g. `spec.endpoints[0].pagination.page_size`.

## Incremental — the mark rides the URL, not the body

`incremental: { mode: watermark }` works on a SOAP endpoint:

- The stored mark goes out on every request of the run, under the query parameter `param` names.
- The new mark is the highest `watermark_path` over the rows read.
- As on REST, the run asks from a little before the mark:
  [a change during a run](rest.md#a-change-during-a-run).

```yaml
--8<-- "docs/connectors/rest/demo/95-soap-watermark.yaml"
```

Run 1 reads the 2 400 rows. Run 2 reads only the rows changed since the mark, and upserts them on
their key: the table stays at 2 400 rows.

**Nothing changed since the last run?** The service answers its list with no row in it. The run is
`Completed`, `IN 0`: see [an empty list](rest.md#an-empty-list-in-xml).

!!! warning "Know this before you promise a customer an incremental SOAP feed"
    The mark goes in the URL query string, not in the body: there is no `{{watermark}}`
    placeholder. The request reads `POST /siebel/start.swe?updated_since=…`.

    A service that expects the filter inside the body ignores it. Then filter in the body with a
    literal and leave `incremental` at `full`.

## Connector-level headers

[`spec.headers[]`](rest.md#request-headers) applies to every SOAP request, as for REST. Do not
redeclare `Content-Type` or `SOAPAction`: the engine sets them.

## How to…

### Point it at your own service

The TUI's `:new` picker hands you this manifest for `soap` — a Siebel EAI endpoint:

```yaml
--8<-- "docs/connectors/soap/10-siebel-querypage.yaml"
```

Change `base_url`, the `path` your EAI listener publishes, the operation names inside `body:`
and the `response_path`. Then:

```bash
lm apply -f siebel-customers.yaml
lm source rest test siebel-customers
```

### Read a custom service that pages by number

Custom business services often take a page number in the body and say on the page whether it is
the last one, in an attribute. Put `{{page}}` where the number goes; an attribute reads like an
element:

```yaml
      body: |
        <cus:getListOpportunity_Input xmlns:cus="http://siebel.com/CustomUI">
          <getOpportunity>
            <Opportunity>
              <refExtPersonne>40012345</refExtPersonne>
              <page>{{page}}</page>
            </Opportunity>
          </getOpportunity>
        </cus:getListOpportunity_Input>
      pagination:
        kind: soap
        page_size: 3            # the service's own page size: no placeholder sends it
        last_page_path: "$.Body.getListOpportunity_Output.getOpportunity.lastpage"
        response_path: "$.Body.getListOpportunity_Output.getOpportunity.Opportunity"
```

The pages asked are 1, 2, 3… until `lastpage` reads `true`.

### Read a service that does not page

A service that answers everything in one call (the actions of one case, say) needs no paging
placeholder. Leave `{{cursor}}` and `{{page}}` out of the body and header: the endpoint sends one
request per run, whatever the answer holds. `pagination.kind: soap`, `page_size` and
`response_path` are still required.

### Read a second collection from the same service

Add a second endpoint with its own `body:`, `response_path` and table. The ledger records one
run per endpoint, as the [stop-signals connector](#where-the-querypage-loop-stops) shows.

## Troubleshooting

| Symptom | Cause | Gesture |
|---|---|---|
| Run fails instantly with `unresolved secret/env placeholder` | the name is not in `lm secret` | `lm secret set NAME` |
| Run fails on HTTP 500 with no retry | a `<soap:Fault>` is never retried | read the `faultstring` in the `sample` of `lm source rest test <connector> -o json`; fix the request or the permission it needs |
| `I/O error` on a service that should answer a Fault, five POSTs per run in its log | the service resets its HTTP/2 stream after the answer | set `http_version: "1.1"` in the connector |
| Run failed on `pagination.response_path reads nothing on the first page` | `response_path` does not match the answer | write the path **without** namespace prefixes; `lm source rest test` shows the same message as its verdict. It fails only when nothing is new? See [an empty list](rest.md#an-empty-list-in-xml) |
| A run reads one row fewer than the source holds | an intermediate segment of `response_path` repeats in the answer | the last page holding a single element is where the loss shows; compare the row count with the source's |
| Run failed on `pagination.last_page_path must read true, false, 1 or 0` | the flag holds another value, such as `N` | check the path. If the service writes its flag so, remove the key and rely on the short page |
| Pagination stops after one page | the flag is missing or empty, which stops the loop | check `last_page_path` / `has_more_path` against the real answer, or set neither and rely on the short page |

## See also

- [REST](rest.md) — the engine underneath (auth providers, retry, rate limit, storage layout)
- [GraphQL](graphql.md) — the other request shape on that engine
- [The demo API](rest/demo-api.md) — the services these screens read
- [Overview](index.md)
- The WOW walkthrough ingests a fake Siebel over this connector — [see it end to end](../wow.md)
- [Diagnosing a failed run](../recipes/diagnose-a-run.md)
