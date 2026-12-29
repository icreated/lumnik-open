# REST — auth

> Declare how the API knows you: a token, a login, a key, OAuth2, or a form. The manifest names a secret, never its value.

Start with [REST](../rest.md) for the manifest. The screens read [the demo API](demo-api.md).

## The six kinds { #auth }

| Kind | Config |
|---|---|
| `bearer` | `token_env: VAR_NAME` (preferred), or `token_value: "..."` (dev only); optional `scheme` (`Bearer`) |
| `basic` | `username` + `password_env: VAR_NAME` |
| `api-key` | `in: header\|query`, `name`, `value_env: VAR_NAME` |
| `oauth2` | `token_url`, `client_id`, `client_secret_env: VAR_NAME`; optional `scope`, `client_auth: basic\|post` — [below](#oauth2-client-credentials) |
| `session` | `login_url`, `username`, `password_env: VAR_NAME`; optional `prime_url`, `username_field`, `password_field`, `csrf_field` — [below](#a-form-login-session) |
| `none` | no credentials (the default when `auth:` is omitted) |

Every auth `*_env` field names an [`lm secret`](../../cli/lm-reference.md#data-runs-answers) entry of
your tenant. The hub's environment is not read. Set the value before `lm apply`:

```bash
lm secret set ACME_BASIC_PW     # prompts at the keyboard; what you type is not shown
lm secret scope ACME_BASIC_PW billing
```

A connector reads a secret only when it carries every scope of the secret
([secret scopes](../../admin-console-guide.md#which-connectors-may-read-a-secret-its-scopes)).

- `scheme` is the word before a bearer token. An API on Django REST Framework's token
  authentication, NetBox for one, wants `Authorization: Token <key>` and refuses `Bearer`:
  `auth: { kind: bearer, scheme: Token, token_env: NETBOX_TOKEN }`. One word that starts with a letter,
  then letters, digits, `-` or `_`, at most 32 characters.
- `basic`, `api-key` and `session` have **no inline field**: the value comes from `password_env` /
  `value_env`, or not at all.
- `bearer`: when both are set, `token_env` wins and `token_value` is ignored, even if nothing
  resolves under `token_env`. Declare one or the other.

If the API writes your credential back into a response — an error that repeats the token it
received, for instance — lumnik hides it as `<redacted>` in the sample of `lm source rest test`. In the rows you ingest,
only `Bearer <token>` and `<parameter>=<key>` are replaced: nothing else is rewritten.
[Credentials a source writes back](../../security/echoed-credentials.md)

A credential that does not resolve is named before any run:

```
$ lm source rest test acme-badauth
ENDPOINT  METHOD  STATUS  ITEMS  VERDICT
partners  GET     -       0      Basic password unavailable (env=ACME_NOT_SET_PW)
Error: 1 of 1 enabled endpoint(s) did not answer with readable data
```

### OAuth2 client credentials

A SaaS that hands out a client id and a secret, and wants a short-lived token on every call:

```yaml
auth:
  kind: oauth2
  token_url: https://auth.saas.example/oauth/token
  client_id: lumnik-orders
  client_secret_env: SAAS_CLIENT_SECRET
  scope: orders.read            # optional, space-separated
  client_auth: basic            # optional: basic (the default) or post
```

- lumnik asks `token_url` for a token, keeps it as long as it is valid, and asks for a new one
  shortly before it expires.
- If the API refuses a token during a run (for example after rotating its keys), lumnik asks for
  a new one once and repeats the request.
- `client_auth: basic` works with almost every server; use `post` only if the server's
  documentation asks for it.

With the secret set and the grant accepted, the pre-flight reads the first page:

```
$ lm source rest test saas-orders
ENDPOINT  METHOD  STATUS  ITEMS  VERDICT
orders    GET     200     25     ok
```

Once the SaaS has revoked that secret, the same command and the next run both say so:

```
$ lm source rest test saas-orders
ENDPOINT  METHOD  STATUS  ITEMS  VERDICT
orders    GET     -       0      OAuth2 token refused by the authorization server: HTTP 401 invalid_client
Error: 1 of 1 enabled endpoint(s) did not answer with readable data
```

What `lm source rest test` and a failed run say:

| Cause | Verdict |
|---|---|
| `client_secret_env` resolves to nothing | `OAuth2 client secret unavailable (env=SAAS_CLIENT_SECRET)` |
| The server refuses the grant | `OAuth2 token refused by the authorization server: HTTP 401 invalid_client` |
| `token_url` cannot be reached | `OAuth2 token request failed: host not resolved` |
| The answer carries no token | `OAuth2 token response carries no access_token` |

`invalid_client` and the other codes OAuth 2.0 defines come from the authorization server. A code
outside them, the server's description, the secret and the token are never shown.

### A form login (session)

An older web application often has no API token: a user logs in through a form, and the server
keeps a session cookie (`JSESSIONID`). Spring MVC behind Spring Security works this way, and so does
Struts or any servlet application behind the container's own login (`j_security_check`).

Behind the container's login (Tomcat, WebLogic, …):

```yaml
auth:
  kind: session
  login_url: http://clinic.internal/petclinic/j_security_check
  prime_url: http://clinic.internal/petclinic/vets.json   # a protected page
  username: lumnik
  password_env: CLINIC_PASSWORD
  username_field: j_username
  password_field: j_password
```

Behind Spring Security's login form:

```yaml
auth:
  kind: session
  login_url: https://app.internal/login
  username: lumnik
  password_env: APP_PASSWORD
  csrf_field: _csrf             # the hidden input of the login page
```

- lumnik first reads `prime_url` (by default `login_url`) to get a session cookie. With
  `csrf_field`, it also reads the token from the page's hidden input of that name.
- Then it posts `username_field` and `password_field` (by default `username` and `password`) to
  `login_url`, and keeps the session cookie the login sets.
- The container's login wants a protected page as `prime_url`: it remembers that page, then
  accepts the form.
- lumnik keeps the session for the connector, run after run, while the hub runs. It logs in again when the
  application stops accepting it, and repeats the request once.
- The cookie is sent only to the origin of `login_url` (scheme, host, port), as a browser does. An
  endpoint on another host is refused. `prime_url` must be on the same origin.

With the password set and the login accepted, the pre-flight reads the first page:

```
$ lm source rest test clinic-vets
ENDPOINT  METHOD  STATUS  ITEMS  VERDICT
vets      GET     200     6      ok
```

With a password the application no longer accepts:

```
$ lm source rest test clinic-vets-old
ENDPOINT  METHOD  STATUS  ITEMS  VERDICT
vets      GET     -       0      session login set no new cookie (HTTP 200): the credentials or the form's field names are refused
Error: 1 of 1 enabled endpoint(s) did not answer with readable data
```

A login that works sets a new session cookie, which is how lumnik tells it from a refused one: the
container answers a wrong password with its error page, not with an error status.

| Cause | Verdict |
|---|---|
| `password_env` resolves to nothing | `session password unavailable (env=CLINIC_PASSWORD)` |
| Wrong password or wrong field names | `session login set no new cookie (HTTP 200): the credentials or the form's field names are refused` |
| No hidden input named `csrf_field` | `session prime_url page has no input named '_csrf'` |
| The login answers an error | `session login answered HTTP 500` |
| Refused again right after a new login | `session refused: the source still answers HTTP 302 after a fresh login` |
| An endpoint on another origin | `session cookie stays with the login's origin (http://clinic.internal:80): a request to another origin is refused` |

The password and the session cookie are never shown.

Not covered: logins that need JavaScript, a second factor, or a redirect to SAML or CAS.

## See also

- [An internal CA](../rest.md#an-internal-ca) — an API whose certificate your company signed
- [Request headers](../rest.md#request-headers) — a header that is not a credential
