# Inbox — the human side of the decision

> The tenant's recent `decision.*` events, newest first: what needs a human.
> And the gesture that disposes of one: **ack**.

```bash
lm inbox                 # open decisions (ID, WHEN, PROCESS, MESSAGE, ENTITY_KEY)
lm inbox --limit 100     # 1..200, default 50
lm inbox --all           # include disposed ones, marked [acked]
lm inbox --process litige-ouvert         # one process's decisions (as PROCESS shows it)
lm inbox --type decision.litige-ouvert   # one decision type
lm inbox get 42          # one decision: why, since when, what would end it
lm inbox get 42 --explain --lang fr   # and the model's sentence about it (Pro, the AI on)
lm inbox ack 42          # dispose of decision 42
```

A scope's open decisions can also leave as a CSV file: see [Exports](exports.md#the-open-decisions-of-a-scope).

On the [demo desk](demo-desk.md) after **day 3** (see [Processes](processes.md#watch-a-second-condition-on-the-same-orders)),
two processes fired on the same order; a human disposes of one:

```
$ lm inbox
ID  WHEN      PROCESS          MESSAGE                                                 ENTITY_KEY
20  just now  grosse-commande  Grosse commande SO-000014 : 5000 € pour P-1003          SO-000014
19  just now  litige-ouvert    Commande SO-000014 du client P-1003 en litige — 5000 €  SO-000014
$ lm inbox ack 20
acked.
$ lm inbox
ID  WHEN      PROCESS        MESSAGE                                                 ENTITY_KEY
19  just now  litige-ouvert  Commande SO-000014 du client P-1003 en litige — 5000 €  SO-000014
$ lm inbox --all
ID  WHEN      PROCESS          MESSAGE                                                        ENTITY_KEY
20  just now  grosse-commande  Grosse commande SO-000014 : 5000 € pour P-1003 [acked]         SO-000014
19  just now  litige-ouvert    Commande SO-000014 du client P-1003 en litige — 5000 €         SO-000014
12  just now  litige-ouvert    Commande SO-000013 du client P-1007 en litige — 860 € [acked]  SO-000013
```

| Column | Reads |
|---|---|
| `WHEN` | a humanized age: `just now`, `2min`, `2h`, `yesterday`, `3d` |
| `PROCESS` | the process name, or `workflow:<name>` for a [dormancy](workflows.md#dormancy-the-memory-of-the-breathing) or [due-date](workflows.md#due-date-a-deadline-the-data-carries) alert |
| `ENTITY_KEY` | a process decision: its `emit.key` column (`SO-000014`), else an Entity's match key, else the row's content hash. A process on a metric: the group (`{"code":"P-1003"}`). A workflow alert: the document's business key (`SO-000014`) |
| `[acked]` | after the message: a disposed decision |

Narrow the list: `lm inbox --limit 5 --process litige-ouvert` gives that process's five newest
decisions. A workflow alert's process is `workflow:<name>`; `--type decision.overdue.<name>` keeps
one kind of alert.

A decision opened by a [process on a metric](processes.md#watch-a-metric) cites what made it true.
`lm inbox -o json` shows it under `evidence`: the result read, the group, the condition, and the
values with their units — [What a decision cites](processes.md#what-a-decision-cites).
`lm inbox get <id>` reads it for you: why, since when, and what would end it —
[The detail of one decision](processes.md#the-detail-of-one-decision). `--explain` adds the
model's sentence, checked against the evidence — [The model's explanation](processes.md#the-models-explanation).
A decision of a [table of bands](processes.md#a-table-of-bands) carries its band. `lm inbox get <id>`
shows it first, under the message: `BAND`, the band reached and where it came from, with each line
and its values. A descent adds `LEFT`, the band left with its lines read again. A descent into no
band adds `BANDS`: each band, in the table's order, with the subject out of it. The business app shows the same first in
the decision's detail, under « Palier » — [The decision](processes.md#the-decision). A table on a
metric: a rise is explained as an entry, and so is a descent, which `--explain` states by what it
left and reached: [A descent's explanation](processes.md#a-descents-explanation). A table on rows has no
model explanation, as any decision of a process on rows. The detail says whether a decision can be
explained: `explainable`, which `lm` and the app read.
For a workflow alert, `lm inbox get <id>` shows the state, the deadline that passed or since when the
document has not moved, and the columns it carries — [Reading one decision](workflows.md#reading-one-decision).

Over REST, `GET /api/inbox` and `GET /api/inbox/{id}` take an optional `scope=`: that scope's decisions
only, as an app's Décisions tab asks. A scope you do not hold answers `403 {"error":"scope not
granted"}`, a malformed one `400`.

Re-acking is harmless: it answers the same `acked.`. In the TUI, `:inbox` shows the same list
live — `a` acks, `A` toggles disposed entries. The inbox needs the `lm_user` role.

## Who sees which decision

Each decision belongs to the `scope` of the [`kind: Process`](processes.md) or
[`kind: Workflow`](workflows.md) that raised it, as the manifest stands now:

- a user with no `scope:*` role sees the whole tenant's decisions;
- a user holding `scope:<tag>` roles sees, and can ack, only decisions in those scopes — an id from
  another scope answers `404`, like an id that does not exist (or another tenant's);
- a business app's [Décisions tab](pwa.md#inbox-decisions) shows the app's scope only. `lm inbox`
  and `:inbox` belong to no app: they list every scope the user holds. A scope no app declares has
  its decisions there only;
- re-scope a manifest and its past decisions move with it; remove or rename it and they belong to
  no scope, so only users with no `scope:*` role still see them, in `lm inbox`.

Say `litige-ouvert` has since been removed (`lm process rm`). A user holding `scope:desk` then sees
only `grosse-commande`'s decision, and a `scope:stock` user sees none. This capture comes from an
earlier run of the desk, so its numbers and keys differ from those above:

```
$ lm inbox --all                      # as a scope:desk user
ID  WHEN  PROCESS          MESSAGE                                                    ENTITY_KEY
25  2min  grosse-commande  Grosse commande SO-000014 : 5000.00 € pour P-1003 [acked]  3a47cea8e762663021d4c5bba36b5a410ad0731a1271e17706ce6976ee8c138b
$ lm inbox ack 24                     # as a scope:stock user
Error: API error 404: no decision 24 in your inbox
```

!!! note "Retention"
    An open decision stays until someone acks it, however old it is. An acked decision is deleted
    one retention after the ack (`lumnik.events.retention-days`, default 30), not after the
    decision. The inbox is a work surface, not an archive.

    A decision keeps the scope it was born with. Removing, re-scoping or re-tagging its source
    (a process, a workflow, a connector) moves no decision already open: the same people still see
    it, and `lm inbox ack` still works for them. The source's next decisions are born under the
    new scope. A bound user sees a decision when it holds every scope the decision was born with.
    A decision whose source was already gone at upgrade is visible to unscoped users only, outside
    an app.

    A hook can raise a decision too (`ctx.event("decision.<name>", …)`). It is born without a
    scope: a hook runs around a hub action or a callout, and knows no connector, process or
    workflow to take one from. The decision is kept until acked, and visible to unscoped users
    only, outside an app. An unscoped user acks it (`lm inbox ack`).

## Decision sources

- **`decision.<process-name>`** — a [`kind: Process`](processes.md) reacting to a row landing
  (the end-to-end story: [How lumnik breathes](../respiration.md)), or to a group of a metric
  entering its condition ([Watch a metric](processes.md#watch-a-metric)).
- **`decision.dormant.<workflow-name>`** — a [`kind: Workflow`](workflows.md)'s dormancy sweep:
  a non-terminal document observed unchanged past its declared threshold. See
  [Dormancy](workflows.md#dormancy-the-memory-of-the-breathing) for its wording.
- **`decision.overdue.<workflow-name>`** — a workflow's due date: a document still in a watched
  state after the date its data carries. See [Due date](workflows.md#due-date-a-deadline-the-data-carries).

The ack is itself an event (`annotation.decision.acked`), so a webhook can react to it.

## See also

- [Processes](processes.md) — where decisions come from.
- [Workflows](workflows.md) — declares what the values behind a decision mean.
- [Admin API guide — Integration Hub](../admin-console-guide.md#send-events-out-to-another-system) — how a
  decision also reaches an external system.
- The [WOW walkthrough](../wow.md) — the whole ladder in one thread: see → react → decide,
  with [declare](workflows.md) underneath.
