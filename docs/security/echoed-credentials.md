# Credentials a source writes back

> Some APIs repeat the credential they received: a `401` that quotes the `Authorization` header,
> a GraphQL error that prints it, a SOAP Fault, a debug page that shows its query string. This
> page states what lumnik hides from such a response, where, and what it cannot hide.

## Where it applies

Every request a REST, GraphQL or SOAP connector sends with its credential: the pages of a run,
`lm source rest test`, and `lm source rest probe`. The response is cleaned once, as it arrives, so
everything after it sees the same text: the sample `lm source rest test` returns, the retries, and
the rows written to the table. A run's failure message quotes none of it: it names the status, and
a code the protocol defines.

**What counts as a credential:** what your manifest declares as one, whatever its name (`appid`, `sig`, `X-Signature`):

- the header or the query parameter of the `auth:` block;
- a header of `headers:` that takes its value from `value_env`.

A header or a parameter whose name contains `key`, `token`, `secret`, `password`, `auth` or `cookie` is hidden too, even if you
wrote its value in the manifest.

The OAuth2 token request is not cleaned: its answer *is* the token, and lumnik never quotes it.

## The rules, and why

| Rule | Why |
|---|---|
| The whole `Authorization` value is replaced in every response: `Bearer eyJh…` becomes `Bearer <redacted>`. A credential sent in the URL becomes `apikey=<redacted>`, escaped or not. In an address, its name is recognised in any case: `?page=2&ApiKey=…`. A parameter with another name, such as `sort_apikey`, is left as it is. | No row writes `Bearer` followed by your token, or `apikey=` followed by your key. These forms are a credential wherever they appear, whatever their length. |
| A response that is **not ingested** loses the bare value too: an HTTP error, a GraphQL `errors` answer, a SOAP Fault. The value is replaced as sent, escaped as JSON or XML writes it (`\"`, `\u003d`, `&amp;`), or URL-encoded. The user and password of a Basic credential are replaced decoded as well, and each value of a `Cookie` header on its own. | This text only ever reaches a test sample, never your tables, so replacing too much costs nothing. |
| In that same response, a value shorter than 8 characters is replaced only where it stands alone, not inside a longer word or number. | A short value is often part of the error text itself. Replacing it inside every word would make the sample unreadable. |
| A link to the next page that repeats your key is followed without it, and the key is sent once, as on the first page. Every other parameter goes back as the source wrote it, `since_token` included. | Neither your rows nor the position a run resumes from hold the key. The next page may need the other parameters. |
| A link that holds `apikey=…` elsewhere stops the run: beside a `;` (`?page=2;apikey=…`), in the path, or inside another parameter's value. A parameter with another name, such as `sort_apikey`, stays as it is. The message says `it repeats the credential where the hub cannot take it out`. | Only the source knows what a `;` means there, and the next page may need the other parameter. A wrong guess would read other rows. |
| A response that **is ingested** never loses a bare value. | A token `12345678` and a `"customer_id": 12345678` are the same text. Rewriting it would change your data, and no length tells one from the other. |
| The sample of `lm source rest test` never shows a bare value, even on a `200`. | It is only shown, never written to a table. |
| An OAuth2 `access_token` shorter than 8 characters is refused before the first page. No other credential is refused for its length. | lumnik obtains that token itself, so it can refuse one too short to keep out of the source's responses. A static key is yours, and lumnik will not lock you out for its length. |
| In an XML or HTML response the marker is written `&lt;redacted&gt;`. A parser reads it back as `<redacted>`. | `<redacted>` is a tag in markup. Writing it raw would break the envelope: a SOAP page would fail to parse, and a Fault would no longer be reported as one. |

## What is not covered

| Case | What happens |
|---|---|
| A credential sent in the **request body**: a `{{secret:…}}` inside a SOAP envelope, a form or JSON login. | Only headers and query parameters are known as credentials. A source that echoes a body credential shows it in the pre-flight's `sample`. Prefer a header credential where the API offers one. |
| A credential written in clear in the manifest, outside `auth:`, under a name that says nothing: `headers: [{ name: X-Signature, value: … }]`, or `?appid=…` in a path. | lumnik cannot tell it is one, and an echo of it is not hidden. Use the `auth:` block, or `value_env`. |
| Your key without its parameter's name (`/KEY12345/items`), or under another one (`?u=KEY12345`), in a row or in a link to the next page. | The row keeps it. The link is followed, and the position a run resumes from holds it. lumnik cannot tell it from a business value: a tenant's name sent as a header may be in every path. |
| A credential escaped twice (a JSON error quoted inside another one), or a character written as an HTML name other than XML's five (`&eacute;`, `&sol;`). | The echo is not recognised, and the pre-flight's `sample` shows it. |
| A credential whose plain letters or digits are written as escapes: `k` as `\u006b`, `&#107;` or `%6B`. | The echo is not recognised, and the pre-flight's `sample` shows it. JSON, XML and URL encoders normally leave `a`–`z`, `A`–`Z` and `0`–`9` as they are. |
| A query credential URL-encoded inside another parameter's value (`cursor=page%3D2%26apikey%3D…`) in a response that is ingested. | It stays, in the rows when it is part of one, and in the position a run resumes from when it is in the next link: that parameter may be needed to read the next page. |
| An echo in a **response header** other than `Link`. | Nothing lumnik prints shows a response header in full. A redirect's failure message names its host only. |

## See also

- [REST connector — Auth](../connectors/rest/auth.md#auth)
- [SOAP connector](../connectors/soap.md)
