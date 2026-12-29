# Workflows — entries

> A loading becomes ready to ship: tell the carrier's system at once. An entry is a fact for a system, not a decision for a
> person: nothing reaches the inbox.

Start with [Workflows](workflows.md) for the states.

## Ready to ship { #entries-a-document-enters-a-set-of-states }

An entry names a set of states that means something to the business: *ready to ship* is `READY` or
`SHIPPED`. A document that goes from outside the set to inside it is one event,
`workflow.entered.<workflow>.<entry>`. A webhook or n8n acts on it ([Outputs](../outputs.md#wire-a-webhook)).
Nothing reaches the Inbox: an entry is a fact for a system, not a decision for a person.

The demo below reads the loadings a warehouse exports every morning, one file. Copy the demo's data
files as the [demo desk](demo-desk.md#landing-the-sources) does, then land the loadings:

```bash
docker compose -f docker-compose.selfhost.yml exec hub mkdir -p /tmp/drop/1/acme-desk
docker compose -f docker-compose.selfhost.yml cp docs/apps/demo/data/. hub:/tmp/drop/1/acme-desk
```

```
$ lm apply -f docs/apps/demo/sources/95-loadings.yaml
Applied connector "acme-desk-loadings" — 1 endpoint
$ lm connector run acme-desk-loadings
run scheduled: 42bb5ccc-753b-464c-9404-4d386bd048f6
$ lm run list
ID        CONNECTOR           ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
42bb5ccc  acme-desk-loadings  default   Completed  4   4    0        0             2026-12-28 19:52  2026-12-28 19:52  2026-12-28 19:50
```

LD-0043's status is `Prët`, a misspelling no alias declares. The Workflow:

```yaml
--8<-- "docs/apps/demo/workflows/70-loading-entries.yaml"
```

```
$ lm workflow apply -f docs/apps/demo/workflows/70-loading-entries.yaml
Applied workflow "loading" → connector.t_acme_desk_loadings.status, scope logistics
  entry ready-to-ship [READY, SHIPPED]: unknown
  in the data, not declared: Prët (1 row)
  declared, not in the data: READY
warning: entry ready-to-ship: new definition — documents already inside are its starting point, not news
warning: entry ready-to-ship: a document holding a value no state declares enters only after it has been seen outside — declare it as an alias first
```

`unknown` means the entry has not yet read the documents already in the state. Those do not enter:
they are its starting point. A few seconds later:

```
$ lm workflow list
NAME     TABLE                           COLUMN  SCOPE      ENABLED  ENTRIES                    REASON
loading  connector.t_acme_desk_loadings  status  logistics  true     ready-to-ship (observing)
```

A webhook subscribes to the loading's entries:

```
$ echo -n "$SIGNING_SECRET" | lm integration add loading-feed \
    --url https://n8n.example.com/webhook/loadings --events 'workflow.entered.loading.*' --secret-stdin
registered: loading-feed (id 1000) — forwards subscribed events from now on
```

### What enters, and what does not

Day 2: LD-0042 goes from `PREPARING` to `READY`, LD-0045 appears directly in `READY`, LD-0043 goes
from `Prët` to `READY`. The day's file replaces the loadings file, and the source runs again:

```bash
docker compose -f docker-compose.selfhost.yml cp docs/apps/demo/data/loadings-day2.csv hub:/tmp/drop/1/acme-desk/loadings.csv
```

```
$ lm connector run acme-desk-loadings
run scheduled: ddebe54c-05dd-4e52-b194-453cf6ad9c07
```

The webhook receives two events:

```
$ lm outputs list
ID    INTEGRATION   EVENT                                   STATUS  WHEN              ERROR
1001  loading-feed  workflow.entered.loading.ready-to-ship  ok      2026-12-02 14:09
1000  loading-feed  workflow.entered.loading.ready-to-ship  ok      2026-12-02 14:09
```

```json
{
  "entry": "ready-to-ship",
  "state": "READY",
  "doc_key": "LD-0042",
  "workflow": "loading",
  "entry_seq": 1,
  "definition": "sha256:71a2cc2ef95457ad91a728a95a724f95e372b4054cb97fe8b72446de8f25cab3",
  "from_state": "PREPARING",
  "observed_at": "2026-12-02T13:09:30.028874Z",
  "source_event": 8
}
```

LD-0045's event says `"from_state": null`: it was never seen before. LD-0043 says nothing: its
status was undeclared when the entry started, so it may have been ready all along.

| A loading… | Event |
|---|---|
| `PREPARING` → `READY` | yes, `entry_seq` 1 |
| `PREPARING` → `SHIPPED` (READY happened between two runs) | yes |
| `READY` → `SHIPPED` | no: it was already inside |
| seen for the first time in `READY` | yes, `from_state` null |
| `READY` → `PREPARING` → `READY` | yes, again: `entry_seq` 2 |
| `READY` → a value no state declares → `READY` | no: an undeclared value is not an exit |
| inside, or undeclared, when the entry started | no: that is the starting point |
| deleted from the table, then loaded again | no: a missing row is not an exit |

- **Every version the hub writes counts, in order.** A loading written `READY` by one run and
  `PREPARING` by the next still enters once.
- **What the ERP did between two runs is never seen.** The hub reads what each run brings.
- **`entry_seq` counts the entries of one document**, and never starts again: not when the entry
  changes, not after `lm workflow rm`.
- **The event carries `doc_key`, a value of your data.** Every webhook of the tenant subscribed to
  this type receives it, whatever its scope.
- **An Export can deliver a file per entry**: a loading's parcels to its carrier, say
  ([Deliver when a document enters a state](exports-on-entry.md#deliver-when-a-document-enters-a-state)).

### Where an entry starts

An entry starts silently: what is already inside when it starts is not news.

- It starts when it is first applied, when its definition changes, and when the Workflow is
  enabled again. What happened while the Workflow was disabled was not observed.
- **Disabling the Workflow stops its entries at once**, in the same gesture: nothing is published after
  it. `lm workflow list` then shows `ready-to-ship (suspended: the workflow is disabled)`.
- **It counts from its starting point, a few seconds after the apply**, not from the apply itself.
- An identical re-apply keeps it as it is, and says nothing.
- Its definition is the table, the status column, the key, the set, and every alias of every
  state. Adding an alias, even to a state outside the set, starts the entry again.
- A run already writing the table when you apply is waited for first. A one-shot import that is
  writing at that very moment is not: a document it moves then may be read as the starting point.

### What an entry needs

- **`spec.on.key`, and a key that identifies a document for good.** An ERP that reuses a loading
  number makes the new loading look like the old one.
- **A table that sees a document come back.** A loading that returns to a status it already had
  must become a new row. A keyed table (JDBC, a REST endpoint) and a CSV read from one local file,
  or one remote file declared a snapshot, do. A glob, another remote file, a Kafka topic without a
  key or a table loaded with `lm csv ingest` do not. Here the
  loadings source is switched to one file per day, `path: acme-desk/loadings-*.csv`:

    ```
    $ sed 's|acme-desk/loadings.csv|acme-desk/loadings-*.csv|' docs/apps/demo/sources/95-loadings.yaml > loadings-glob.yaml
    $ lm apply -f loadings-glob.yaml
    Applied connector "acme-desk-loadings" — 1 endpoint
    $ lm workflow list
    NAME     TABLE                           COLUMN  SCOPE      ENABLED  ENTRIES
    loading  connector.t_acme_desk_loadings  status  logistics  true     ready-to-ship (suspended: spec.entries: endpoint 'acme-desk-loadings/default' writes connector.t_acme_desk_loadings without seeing a document come back (reads several files, or a remote one not declared a snapshot, without a key) — declare a key on it, read one local file, or declare one remote file refresh.snapshot (a full refresh))
    $ lm workflow apply -f docs/apps/demo/workflows/70-loading-entries.yaml
    Error: API error 400: spec.entries: endpoint 'acme-desk-loadings/default' writes connector.t_acme_desk_loadings without seeing a document come back (reads several files, or a remote one not declared a snapshot, without a key) — declare a key on it, read one local file, or declare one remote file refresh.snapshot (a full refresh)
    ```

    The entry is suspended within seconds, and an apply is refused, with the same sentence. Back to
    one file, it starts again, silently: moves may have gone unseen meanwhile.

    ```
    $ lm apply -f docs/apps/demo/sources/95-loadings.yaml
    Applied connector "acme-desk-loadings" — 1 endpoint
    $ lm workflow list
    NAME     TABLE                           COLUMN  SCOPE      ENABLED  ENTRIES
    loading  connector.t_acme_desk_loadings  status  logistics  true     ready-to-ship (observing)
    ```

- **Codes, not aliases**, in `states`:

    ```
    $ lm workflow apply -f docs/apps/demo/workflows/71-refused-entry-alias.yaml
    Error: API error 400: spec.entries[0].states names 'Prêt', an alias of READY — name the code
    ```

- **An ingest table or a REST table.** A fused view (`connector.v_*`) is not supported yet.
- **No `spec.on.order`.** A Workflow that orders its versions by a column cannot have entries yet.
- **At most 16 entries** per Workflow.
- **`workflow.entered.<workflow>.<entry>` fits in 120 characters.**

## See also

- [Exports — when a document enters a state](exports-on-entry.md) — send the document's file at that moment
- [Outputs](../outputs.md#wire-a-webhook) — wire the webhook
