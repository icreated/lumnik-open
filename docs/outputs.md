# Outputs — the roads out

How to wire what leaves the hub: a webhook to n8n or Teams, a mail, a pull. Why and when:
[How lumnik breathes](respiration.md). In `lm ui`: `:integrations`, `:notify` and `:outputs`
([the terminal console](cli/tui.md)).

| Command | Roles needed |
|---|---|
| `lm integration`, `lm outputs` | `lm_integrator` **and** `lm_admin` |
| `lm notify add`, `list`, `rm` | `lm_admin` |
| `lm notify deliveries`, `replay` | `lm_integrator` **and** `lm_admin` |
| `lm inbox` | `lm_user` |

```
$ lm integration list          # as a user holding lm_admin but not lm_integrator
Error: API error 403: missing role lm_integrator
```

**Wiring is tenant-wide**: a webhook or an email rule receives every matching event of the tenant.
An admin holding any `scope:*` role is refused `lm integration`, `lm notify`, `lm outputs` and the
live event stream with `Error: access refused (403): scope not granted`.

## The three roads out

| Road | Carries | Command family |
|---|---|---|
| **Webhook** | every subscribed event, signed, retried, journaled, replayable | `lm integration` |
| **Email** | events matching a rule, one mail per rule and event, retried, journaled, replayable | `lm notify` |
| **Pull** | the decision pile and the delivery journal, when you come asking | `lm inbox` · `lm outputs` |

## Wire a webhook

```bash
echo -n "$SIGNING_SECRET" | lm integration add crm-bridge \
  --url https://n8n.example.com/webhook/lumnik \
  --events 'decision.*' \
  --secret-stdin
lm integration test <ID>          # fires a real POST at the target, result inline
```

- `--events` takes exact types or a prefix ending in `.*` (default `decision.*`). The
  [registry below](#the-event-registry) is the vocabulary. `decision.*` reaches `decision.` plus
  something. A `*` anywhere else, like `decision.cold-room-*`, is refused: it would never match.
- A type no event of the hub has, like `connector.run.fail`, is registered with a `warning:` line: nothing will arrive,
  unless a hook of yours publishes it.
- The signing secret goes in through **stdin, never as an argument**. It is stored encrypted and
  never returned by `list`/`describe`.
- `test` fires a sample event (`org.created`) at the target and prints the receiver's status, never
  its body:

    ```
    $ lm integration test 1000
    delivered in 4ms (HTTP 200)
    $ lm integration test 1001
    Error: delivery failed: connection failed
    ```

    A decision cannot be tested this way: make a process fire instead.

- The target is an `http` or `https` URL. The hub never posts to the cloud metadata address, and
  posts to `localhost` only where the operator allows it:
  [Where the hub connects](security/outbound-addresses.md).
- Forwarding starts **at registration** — nothing is delivered retroactively.
- `lm integration rm <ID>` removes the target. Its delivery history is kept; retries in flight
  give up.
- Without `--secret-stdin` the hub refuses the registration (`400`) and stores nothing.
- `list` and `describe` show the target's **scheme and host only**: a webhook URL's path
  and query are often its credential. `-o json` / `-o yaml` print the hub's body as it is,
  full URL included — that is the machine contract, and you asked for it.

```
$ echo -n "$SIGNING_SECRET" | lm integration add n8n \
    --url https://n8n.example.com/webhook/lumnik --events 'decision.*' --secret-stdin
registered: n8n (id 1001) — forwards subscribed events from now on
$ lm integration list
ID    NAME  URL                      EVENTS      ENABLED  WAITING
1001  n8n   https://n8n.example.com  decision.*  true     0
```

### What arrives, and how to verify it

One HTTP `POST` per event. The body is the event's JSON: a decision's, as n8n receives it, is on
[Processes](apps/processes.md#quickstart). With it come three headers:

```
X-Lumnik-Event: decision.commande-bloquee
X-Lumnik-Event-Id: 3639
X-Lumnik-Signature: sha256=<hex HMAC-SHA256 of the raw request body, keyed with your secret>
```

- **Verify:** recompute the HMAC over the **raw body bytes** and compare; reject on mismatch.
  n8n and Make have HMAC-verification nodes — give them the value after `sha256=`.
- **`X-Lumnik-Event-Id`** is the id `lm inbox` shows, and the `decision_id` a later
  `annotation.decision.acked` carries. A replay keeps it. It is **not** signed.

### Delivery semantics

- An event leaves within about 5 seconds.
- A failed delivery is tried 3 times in all, about 30 seconds apart. Then you replay it.
- A target that does not answer three times in a row rests: 60 seconds, then up to 10 minutes. `lm integration
  list` shows `resting until`. Its events wait, in order, and no other target is delayed.
- `lm integration test` and a replay wait for the delivery in flight, then go before the queue. They reach a target
  that rests, or an integration switched off. After 30 seconds without a turn, the hub answers `503`: nothing was
  sent, try again.
- An integration switched off keeps the events already waiting. Switched on again, it sends them, oldest first.
  Events that happen while it is off are not kept for it: they are never sent.
- **An event that waits is dropped after 90 days**, unsent, counted from the event or from its last try. The
  setting is `LUMNIK_WEBHOOKS_DELIVERY_RETENTION_DAYS`, below.
- **Before you switch an integration on, read `WAITING`**: how many events will leave, how old they are, and when
  the oldest is dropped.
- An event can arrive twice (a hub stopped mid-send): deduplicate on `X-Lumnik-Event-Id`. The test
  POST carries no event id.
- The hub reads the subscriptions as it writes each batch. If it cannot, for example when its
  database pool is full, it writes none of that batch: no row lands without its `data.row.changed`.
  The run stops there and fails: `the event subscriptions of <table> could not be read`. The rows it
  wrote before keep their events. Run the connector again: the rest lands with its events. Rows of a
  table nothing subscribes to are written without events.
- A one-shot `lm csv ingest` answers `503` the same way. The batches written before stay, with their
  events. Send the file again: it writes the rest with its events, and does not write the earlier
  rows twice. Those rows belong to the file's [dormant connector](connectors/csv-quick-look.md).

Every attempt lands in the journal:

```bash
lm outputs list                   # deliveries across every integration, failures first
lm integration describe <ID>      # one target's registration; :integrations adds its recent deliveries
```

```
$ lm outputs list
ID    INTEGRATION  EVENT                                     STATUS  WHEN              ERROR
1003  fake-n8n     decision.litige-ouvert                    ok      2026-10-24 23:38
1002  fake-n8n     decision.overdue.acme-delivery-lifecycle  ok      2026-10-24 23:33
```

Failures come first, with the reason in `ERROR` (`connection failed` for a
target that is down). Replay one, with `lm outputs replay ID` or `^R` on `:outputs` in `lm ui`:

```
$ lm outputs replay 1001
replayed: delivery 1001 — a new attempt is on record
```

| What | Kept | Setting | Purged |
|---|---|---|---|
| delivery journal (payload + receiver's response), events still waiting included | 90 days; `0` = forever | `LUMNIK_WEBHOOKS_DELIVERY_RETENTION_DAYS` | nightly — a purged delivery cannot be replayed |
| events | 30 days by default; an open decision until acked, an acked one that long after its ack | `LUMNIK_EVENTS_RETENTION_DAYS` | nightly |

## Route events to email

```
$ lm notify add --events 'decision.*' --to adv@example.com --template decision-alert
rule 1000: decision.* → adv@example.com
$ lm notify list
ID    EVENTS      RECIPIENT        TEMPLATE        ENABLED
1000  decision.*  adv@example.com  decision-alert  true
```

One mail per matching event, rendered through a template that can reach into the payload —
see [Email notifications](email.md). Mocked until the SMTP knobs are set. A failed send is tried
three times, then given up: `lm notify deliveries` shows it and `lm notify replay ID` sends it again.

## How to…

### Wire n8n in two minutes

In n8n, add a **Webhook** node and copy its production URL. Then:

```bash
echo -n "$SIGNING_SECRET" | lm integration add n8n \
  --url https://n8n.example.com/webhook/lumnik --events 'decision.*' --secret-stdin
lm integration test <ID>
```

**Result:** `delivered in …ms (HTTP 200)`, and the n8n execution list shows the POST, with
`X-Lumnik-Event` and the `sha256=` signature ready for an HMAC node.

### Replay a delivery that exhausted its attempts

```bash
lm outputs list                       # failures first — the ID column
lm outputs replay <ID>
```

**Result:** one fresh attempt at the same target with the same payload; the outcome lands
in the journal like any delivery.

### Nothing arrives — the four checks

1. **Registered after the event?** Forwarding starts at registration — nothing is
   retroactive. Trigger the event again.
2. **Expecting a process to fire on rows that existed before it was applied?** Only later inserts
   and source changes fire it ([named limits](respiration.md#named-limits-in-one-place)).
3. **Was anything subscribed at ingest time?** `data.row.changed` is only emitted when a
   subscription exists when the row lands — wire first, then re-run the ingestion.
4. **Is it the pipe or the event?** `lm integration test <ID>` proves the pipe;
   `lm outputs list` gives the journal's verdict on every real attempt.

## Events arrive late, or not at all

**What you see:** no new webhook, no mail and no new decision, for any tenant. Someone left a write open in the database, and
every later event waits for it.

- Nothing is lost: the events leave when that write ends.
- This includes another application's database on the same PostgreSQL server.
- After two minutes the hub log says so: `… event(s) have waited more than 2 minutes for an older
  database transaction to end`. Look for a database session left idle in transaction.

## The event registry

The hub's governed vocabulary — what `--events` patterns match against and what each
payload carries. `decision.<name>` types are **dynamic**: your processes mint them, and your
workflows mint `decision.dormant.<name>`, `decision.overdue.<name>`,
`workflow.undeclared.<name>` and `workflow.entered.<workflow>.<entry>`. A csv-file connector that declares `expects` mints
`decision.freshness.<connector>` when a file did not come ([an expected delivery](connectors/expected-delivery.md#a-file-that-did-not-come-an-expected-delivery)). A workflow decision carries `fields` like a Process's when its
message cites columns or it declares some, and `evidence`: its state, the deadline that passed or since
when it has not moved ([reading one decision](apps/workflows.md#reading-one-decision)).
A decision of a process on a metric also carries `evidence`: the result read, the group, the condition
and its values ([What a decision cites](apps/processes-metrics.md#what-a-decision-cites)).

??? note "Every event type, from the registry the hub ships (`events.yaml`)"

    ~~~~yaml
    --8<-- "lumnik-hub/src/main/resources/META-INF/events.yaml"
    ~~~~

Five emission rules worth planning around:

- **`data.row.changed`** is emitted only when an integration, rule or process subscribes to it,
  and only for jdbc, CSV, kafka and REST ingestion ([named limits](respiration.md#named-limits-in-one-place)).
- **`metric.published`** is emitted once per new result of a
  [materialised metric](apps/metrics.md#be-told-when-a-new-result-is-published), per tenant. It
  carries no value.
- **`workflow.entered.<workflow>.<entry>`** is emitted once per document entering a Workflow's
  [entry](apps/workflows-entries.md#entries-a-document-enters-a-set-of-states). It never reaches the Inbox.
  The type names the workflow and the entry, never the document: the document is `doc_key`, in the
  payload, a value of your data. Subscribe with `workflow.entered.<workflow>.*`, or name one entry.
  An [Export on an entry](apps/exports-on-entry.md#deliver-when-a-document-enters-a-state) can put `doc_key`
  in its file name, percent-encoded.
- **`notification.mail.given-up`** is emitted once for each [mail given up](email.md#delivery-what-to-expect).
  A webhook can carry it. A mail rule never receives it: a mail does not tell about mails.
- **`decision.*` is the business-event layer**: minted by [Processes](apps/processes.md) and
  [Workflows](apps/workflows.md) (dormancy, due dates), treated in the [Inbox](apps/inbox.md) —
  `annotation.decision.acked` closes the loop with who and when.

## See also

- [How lumnik breathes](respiration.md) — the story these roads serve
- [Processes — react](apps/processes.md) · [Workflows — declare](apps/workflows.md) · [Inbox — decide](apps/inbox.md)
- [Observability](operations/observability.md) — every consumer clock on one page
- [CLI reference](cli/lm-reference.md) — the full flag surface
