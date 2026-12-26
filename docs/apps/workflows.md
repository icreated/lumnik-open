# kind: Workflow — declare

> A **declarative document lifecycle** over a status column that ingestion already landed. It
> declares:
>
> - the states, and aliases for the spellings the source really uses;
> - the transition graph;
> - a threshold past which a document that has not moved is a decision.

| | |
|---|---|
| **Kind** | `Workflow` — `apps.lumnik.io/v1` |
| **Over** | one column of one table: a raw `connector.t_*`, a REST connector's `ext.*`, or a fused `connector.v_*` (dormancy there needs `spec.on.order`) |
| **Declares** | states with aliases, transitions, `provenance: declared`; optionally a business key and a dormancy threshold |
| **Produces** | a report at apply on what the data holds, and after each import when asked (`workflow.undeclared.<name>`); answers in the chat (Pro); `decision.dormant.<name>` and `decision.overdue.<name>` alerts, and an observation tape, when watched |
| **Commands** | `lm workflow apply` · `list` · `get` · `disable` · `enable` · `rm` — `lm_integrator`, scope-bound; one lifecycle per column |
| **Edition** | Open |

Legacy exports carry dirty statuses — `En cours`, `encours`, `fini`, `TERMINE ` with a trailing
space. A workflow declares what they mean, so the chat answers lifecycle questions from a
declared graph instead of inventing one.

## Features

- **[Dirty values resolve to declared states.](#alias-semantics)** Alias matching is trim and
  case-insensitive.
- **[A data-truth report that never blocks.](#the-data-truth-report-never-blocks)** Apply
  compares the declaration with the column — undeclared values, unobserved codes, blanks — and
  stores the manifest either way.
- **[The same check after each import.](#after-each-import-speccheck)** `spec.check.trigger: ingestion`
  re-checks the column when a run writes it, and a value no report named raises
  `workflow.undeclared.<name>`.
- **[Grounded answers](#what-the-chat-answers-from-it) (Pro).** The chat answers lifecycle
  questions from the declared graph.
- **[Dormancy.](#dormancy-the-memory-of-the-breathing)** A key and a threshold turn the
  declaration into a watch: a document unmoved in a non-terminal state past the threshold is a
  `decision.dormant.*` in the inbox.
- **[A tape beside the alert.](#reading-the-tape)** Every watched document's state, since
  when, and whether it alerted.
- **[One column, one lifecycle.](#one-column-one-lifecycle)** A second lifecycle on the same
  column is refused, naming the first.
- **[Entries.](#entries-a-document-enters-a-set-of-states)** A named set of states: a document that enters
  it is one `workflow.entered.<workflow>.<entry>` event, with no human in the loop.

## Quickstart

!!! note "Every screen on this page reads the demo desk that ships with the repo"
    An order book whose `status` column carries seven spellings and one blank, under
    `docs/apps/demo/`. Land it first — [The demo desk](demo-desk.md#landing-the-sources) has the
    commands and the hand count. The screens below start on **day 1**.

```yaml
--8<-- "docs/apps/demo/workflows/10-order-lifecycle.yaml"
```

The same manifest, as the graph it declares:

```mermaid
stateDiagram-v2
  direction LR
  [*] --> BROUILLON
  BROUILLON --> EN_COURS
  BROUILLON --> ANNULE
  EN_COURS --> ANNULE
  EN_COURS --> TERMINE
  TERMINE --> [*]
  ANNULE --> [*]
  note right of EN_COURS
    «En préparation»
    aliases: "en cours", "encours"
    dormancy: unmoved 30d → alert
  end note
  note right of TERMINE
    alias: "fini" — terminal
  end note
```

`lm workflow apply` prints what it stored, then the report: one line per disagreement between the
declaration and the data. With `-o json`, the hub's answer: the report is under `dataTruth`.

```
$ lm workflow apply -f docs/apps/demo/workflows/10-order-lifecycle.yaml
Applied workflow "acme-order-lifecycle" → connector.t_acme_desk_orders.status, scope desk
  in the data, not declared: EN LITIGE (2 rows), Terminé (1 row)
  declared, not in the data: ANNULE
  status null or blank: 1 row
$ lm workflow list
NAME                  TABLE                         COLUMN  SCOPE  ENABLED
acme-order-lifecycle  connector.t_acme_desk_orders  status  desk   true
```

The manifest is stored. The report says where the declaration and the data disagree:

- `EN LITIGE` sits on two orders and nobody declared it; `Terminé` (with its accent) on one;
- `ANNULE` is declared and no order has reached it;
- one order has no status at all.

`EN LITIGE` is deliberately **not** in the graph: it stays visible in the report, and the
[dormancy sweep](#an-undeclared-value-can-never-be-terminal) still watches it.

## The manifest

| Field | Required | Meaning |
|---|---|---|
| `metadata.name` | yes | kebab-case identifier (`[a-z0-9-]+`) — the name `apply` updates under, and the alert's `decision.dormant.<name>` |
| `spec.scope` | yes | the business scope the lifecycle belongs to; must be a **discovered** scope — [below](#the-scope-must-exist-the-table-need-not) |
| `spec.provenance` | yes | **must be `declared`** — the only accepted value; the chat cites it |
| `spec.on.table` | yes | the table to watch — an ingest table (`connector.t_<table>`), a REST connector's table (`ext.<table>`) or a fused entity view (`connector.v_<entity>`, always lower-case) |
| `spec.on.column` | yes | the column whose values this taxonomy explains — **whatever the source called it** |
| `spec.on.key` | no (required by `dormancy` and `due`) | the business key linking a document's successive versions |
| `spec.on.order` | no (required by `dormancy` on a fused view) | the column ordering a document's versions: a date, a timestamp, a number, or ISO 8601 text with `Z` or an offset — requires `spec.on.key`, [below](#the-current-version-speconorder) |
| `spec.check.trigger` | no | `ingestion`: re-check the declaration after each completed run that writes `spec.on.table` — [below](#after-each-import-speccheck). The apply always checks; any other value is refused |
| `spec.dormancy.after` | no (required by `dormancy`) | the sweep threshold, `[0-9]+[mhd]` (`30d`) — requires `spec.on.key`, and `spec.on.order` on a fused view |
| `spec.dormancy.message` | no | the alert text, in the team's language: `{doc_key}`, `{state}`, `{state_label}`, `{since}`, `{first_observed_at}`, `{threshold}`, `{workflow}`; any other `{name}` is a column of `spec.on.table`, checked at apply when the table exists — [what a decision carries](#what-a-decision-carries). Absent: the English default [below](#the-alert-verbatim) |
| `spec.dormancy.fields` | no | columns of `spec.on.table` sent in the payload's `fields` and not in the sentence (`[owner_email]`) |
| `spec.due.column` | no (required by `due`) | the column whose date is the document's deadline — an ingest table or a fused view |
| `spec.due.states` | no (required by `due`) | the declared, **non-terminal** state codes in which a passed date makes the document overdue (`[CONFIRMED]`); an alias, an undeclared or a terminal state is refused |
| `spec.due.zone` | no | the time zone a date-only column is read in (`Europe/Paris`): due at the end of that day there. Absent: `UTC`. An unknown zone is refused |
| `spec.due.message` | no | the alert's sentence: `{doc_key}`, `{state}`, `{state_label}`, `{due}`, `{workflow}`; any other `{name}` is a column of `spec.on.table`, checked at apply when the table exists |
| `spec.due.fields` | no | columns of `spec.on.table` sent in the payload's `fields` and not in the sentence |
| `spec.states[]` | yes (≥ 1) | the declared states |
| `spec.transitions[]` | no | the allowed edges of the graph |
| `spec.entries[]` | no | `{name, states}`: a named set of declared state codes; a document entering it is one `workflow.entered.<workflow>.<name>` event — requires `spec.on.key`, [below](#entries-a-document-enters-a-set-of-states) |

**`states[]`** — `code` (required; unique, case- and trim-insensitive), `label`, `aliases[]` (the
dirty spellings that resolve to this code), `initial` (**exactly one** state must set it `true`),
`terminal` (a terminal state may carry no outgoing transition).

**`transitions[]`** — `from[]` (one edge can fan in from several states) and `to`.

An unknown key is refused, at every level:

```
$ lm workflow apply -f docs/apps/demo/workflows/67-refused-unknown-key.yaml
Error: API error 400: unknown key(s) in the manifest: spec.after — kind:Workflow honors root {apiVersion, kind, metadata, spec}, metadata {name}, spec {check, dormancy, due, on, provenance, scope, states, transitions}, spec.on {column, key, order, table}, spec.check {trigger}, spec.dormancy {after, fields, message}, spec.due {column, fields, message, states, zone}, states[] {aliases, code, initial, label, terminal}, transitions[] {from, to}
```

### The scope must exist, the table need not

`spec.scope` must be a discovered scope; an unknown one is a `404`, as for a process:

```
$ lm workflow apply -f docs/apps/demo/workflows/65-refused-unknown-scope.yaml
Error: API error 404: no schema for scope 'dsk' — run discovery first
```

The table need not exist: you may declare a lifecycle before ingesting the data. The report
then says `the table is not there yet`. A table that another scope's card carries, and yours does
not, is refused: `spec.on.table … belongs to another scope`.

An entity's view is different: its columns are the entity's. A status, key, order or due column
the entity does not hold is refused, `400`:

```text
$ lm workflow apply -f docs/apps/demo/workflows/30-customer-segment.yaml
Error: API error 400: spec: 'segment' is not a column of connector.v_acmecustomer — name a column the entity's rows hold
```

Here the entity `AcmeCustomer` had been applied without its `segment` column
(`entities/68-refused-customer-without-segment.yaml`).

### Names the source chose

`on.column` and `on.key` are the names **your source** uses, copied as they are — a Kafka
message's JSON keys become columns verbatim:

```yaml
on:
  table: connector.t_Commandes
  column: "Statut Commande"
  key: "N° Commande"
```

Quote them in the YAML if they contain spaces or punctuation; the hub adds the SQL quotes.

`on.table` must be a table ingestion owns — `connector.t_<table>` or `ext.<table>` — or a fused view,
`connector.v_<entity>`, spelled the way the hub created it (a connector's target keeps your capitals,
a fused view is lower case, none contains a space). Anything else is refused, the hub's own tables included:

```
$ lm workflow apply -f docs/apps/demo/workflows/66-refused-foreign-table.yaml
Error: API error 400: spec.on.table is required and must name a table ingestion owns (connector.t_<table> or ext.<table>) or a fused entity view (connector.v_<entity>, always lower-case), spelled the way the hub created it (letters, digits and underscores — a space is a typo): identity.app_user
```

An `ext.<table>` is a REST connector's table. A dormancy or a due date there works as on a
`connector.t_*` table, with one difference: a key's versions are ordered by the moment the row
last changed. A re-read that changes nothing does not move a document. The table exists after the
first ingest: apply the workflow after it, or let the apply report the table as missing.

```yaml
--8<-- "docs/apps/demo/workflows/40-rest-review.yaml"
```

```
$ lm workflow apply -f docs/apps/demo/workflows/40-rest-review.yaml
Applied workflow "lab-result-review" → ext.lab_results.review_state, scope lab
  the data matches the declaration
```

A fused view carries a **taxonomy** as it is. A `dormancy` on one needs `spec.on.order`, because a
view has no ingest order: [the current version](#the-current-version-speconorder).

### One column, one lifecycle

A *different* name declaring an already-declared `on.table` + `on.column` is refused, naming the
holder:

```
$ lm workflow apply -f docs/apps/demo/workflows/64-refused-same-column.yaml
Error: API error 400: column connector.t_acme_desk_orders.status already has a declared lifecycle: workflow 'acme-order-lifecycle' — a column has exactly one lifecycle; re-apply under the name 'acme-order-lifecycle' to update it
```

`apply` on the same name **is** the update. The rule is per tenant.

## Alias semantics

Alias and code matching is **trim + case-insensitive**: `"TERMINE "`, `"fini"`, `"En cours"` all
resolve. On the demo desk, day 1:

| Status as written | Rows | Resolves to |
|---|---|---|
| `En cours`, `encours` | 4 | `EN_COURS` |
| `fini`, `TERMINE ` | 2 | `TERMINE` |
| `BROUILLON` | 2 | `BROUILLON` |
| `EN LITIGE` | 2 | **undeclared** |
| `Terminé` | 1 | **undeclared** — an accent is not an alias anyone declared |
| *(empty)* | 1 | `nullOrBlank` |

Contradictions in the declaration are refused:

```
$ lm workflow apply -f docs/apps/demo/workflows/61-refused-alias-collision.yaml
Error: API error 400: alias 'en_cours' on state BROUILLON collides with state code
$ lm workflow apply -f docs/apps/demo/workflows/60-refused-two-initial.yaml
Error: API error 400: exactly one state must be initial: true (found 2)
$ lm workflow apply -f docs/apps/demo/workflows/62-refused-terminal-outgoing.yaml
Error: API error 400: terminal state 'TERMINE' has an outgoing transition
```

- an alias that **collides with a state code**;
- an alias **declared on two different states**;
- not **exactly one** `initial: true`;
- a `terminal: true` state with an outgoing transition.

## The data-truth report — never blocks

`apply` stores the manifest first, then compares it with what the column contains. The
comparison never becomes a refusal. Read three lines:

| Line | `-o json` field | Means | On the demo desk (day 1) |
|---|---|---|---|
| `in the data, not declared` | `undeclared` | values in the data that no state declares, each with its row count | `EN LITIGE` ×2, `Terminé` ×1 |
| `declared, not in the data` | `unobserved` | declared states never seen in the data | `ANNULE` |
| `<column> null or blank` | `nullOrBlank` | rows with no status | `status null or blank: 1 row` |

Nothing to report: `the data matches the declaration`.

??? note "The other lines"
    | Line | `-o json` field | Means |
    |---|---|---|
    | `the table is not there yet` | `tableMissing` | the table does not exist yet |
    | `spec.on.key: the table has no such column` | `keyColumnMissing` | `spec.on.key` names a column the table does not have |
    | `key null or blank` | `keyNullOrBlank` | rows with no key: the dormancy watch skips them |
    | `spec.due.column …` | `dueProblem` | why `spec.due.column` cannot give a deadline; `null` when it can |
    | `spec.on.order: N rows with no valid order, their documents are never watched` | `invalidOrderValues` | rows whose order value cannot place them; `null` without `spec.on.order` |
    | `N keys hold several rows: declare spec.on.order to pick one` | `keysWithSeveralRows` | a due date over a view without `spec.on.order`: the sweep reads every one of those rows |
    | `not verified until the table exists: …` | `columnsUnverified` | the declared columns an absent table left unchecked |
    | `the data could not be checked` | `checkUnavailable`, `unavailableReason` | the comparison could not run: the other fields are empty, **not** "the data agrees". Re-apply once fixed |

    The comparison reads the 200 most frequent values: a rare undeclared value can be missed.

## After each import — `spec.check`

The report above is computed when you apply. A spelling that the next night's export brings stays
unseen until someone re-applies. `spec.check.trigger: ingestion` runs the same comparison after
each completed run that writes `spec.on.table`, and after each `lm source ingest` of it:

```yaml
spec:
  on:
    table: connector.t_orders
    column: status
  check:
    trigger: ingestion
```

- A value that no earlier report named raises **one** `workflow.undeclared.<name>` event.
- What the last apply reported is not said again: you have read it. A value still undeclared on the
  next run is not said twice.
- A re-apply resets what is known to its own report. A value the new declaration covers is forgotten,
  and is news again if a later declaration drops it.
- A failed or cancelled run checks nothing. A fused view (`connector.v_*`) is checked after a run that
  writes a table its entity fuses or looks up. A REST table is checked after a run that writes it, like
  any other.
- A one-shot `lm source ingest` is an import too: its table is checked once the ingest has committed.
  A check that fails is logged; the ingest still succeeds.

The event reaches what you subscribe to it, like any other: `lm integration add --events 'workflow.undeclared.*'`
or an e-mail rule ([Outputs](../outputs.md)). It never appears in the inbox, which holds `decision.*` only.
Its payload:

| Field | Meaning |
|---|---|
| `message` | `1 new value of connector.t_orders.status matches no state of workflow orders-status — declare it as an alias, or correct the source`. It counts the values and never quotes them |
| `workflow`, `table`, `column` | what was checked |
| `values` | the new values, each `{value, rows}` |
| `undeclared` | how many undeclared values the column holds now, new or not |
| `null_or_blank` | rows with no status |
| `run_id` | the run that triggered the check; `null` after a one-shot `lm source ingest`, which is no run |

The check costs one aggregate query on the column per completed run of the table. On a large table
imported every minute, that is one aggregate a minute.

## What the chat answers from it

**lumnik Pro.** With [the AI switched off](../rag/models.md#switching-the-ai-off), the apply
stores the manifest and prints
`warning: not indexed for chat: the AI is switched off (LUMNIK_AI_ENABLED=false); apply it again once it is on`.

Two gestures, two kinds of answer:

| You ask with | It answers about |
|---|---|
| `lm chat`, then `:scope desk` | the **lifecycle**: states, aliases, transitions |
| `lm ask --scope desk "…"`, the PWA's Chat tab | the **rows**: a document's current status |

The lifecycle, asked in the chat:

```
$ lm chat
[corpus=* scope=default topK=10] > :scope desk
scope → desk

[corpus=* scope=desk topK=10] > quels sont les états d une commande et quelles transitions sont autorisées ?
Les états d'une commande sont :

* Brouillon
* En cours
* Terminée (ou finie)
* Annulée

 Les transitions autorisées entre ces états sont :

* Du brouillon vers l'état en cours ou l'état annulé
* De l'état en cours vers l'état annulé ou le terme
```

Every transition it names is declared. The wording varies from one run to the next; the states
and transitions must match the manifest. The chat does not know which state an order is in. `lm ask`
does:

```
$ lm ask --scope desk "Dans quel statut est la commande SO-000004 ?"
The command SO-000004 is in the "BROUILLON" status.
  data as of: 2026-12-11T18:00:34.936695Z (held by acme-desk-orders/default)

  STATUS
  BROUILLON
  1 row returned

  SQL: SELECT status FROM (SELECT "order_no", "code", "status", "amount", "ordered_on" FROM connector."t_acme_desk_orders") AS "t_acme_desk_orders" WHERE order_no = 'SO-000004'
LIMIT 500
```

## Dormancy — the memory of the breathing

A legacy status is overwritten in place: the raw table says an order *is* `EN_COURS`, not since
when. A scheduled sweep records each document's state from the moment lumnik starts watching,
and alerts when one has sat unmoved, in a non-terminal state, past the declared threshold.

- Two fields switch it on: `spec.on.key` (`order_no` — links a document's successive rows) and
  `spec.dormancy.after` (`30d`, any `[0-9]+[mhd]`).
- The sweep runs every 15 minutes (`lumnik.workflow.sweep.every`,
  [Observability](../operations/observability.md#scheduled-background-work)).
- **The clock starts at lumnik's first sighting**, not at the real stall: declare `after: 14d`
  today over orders stuck for weeks, and the earliest alert is in fourteen days.

```
$ lm workflow apply -f docs/apps/demo/workflows/63-refused-dormancy-no-key.yaml
Error: API error 400: spec.dormancy requires spec.on.key (dormancy is per-document; the key links a document's versions)
```

The tape after the first sweep that saw the desk (day 1):

```
$ lm observations list
WORKFLOW              DOC        STATE      SINCE             ALERTED
acme-order-lifecycle  SO-000001  EN_COURS   2026-10-19 01:51  
acme-order-lifecycle  SO-000002  TERMINE    2026-10-19 01:51  
acme-order-lifecycle  SO-000003  TERMINE    2026-10-19 01:51  
acme-order-lifecycle  SO-000004  BROUILLON  2026-10-19 01:51  
acme-order-lifecycle  SO-000005  EN_COURS   2026-10-19 01:51  
acme-order-lifecycle  SO-000006  EN LITIGE  2026-10-19 01:51  
acme-order-lifecycle  SO-000007  EN_COURS   2026-10-19 01:51  
acme-order-lifecycle  SO-000008  Terminé    2026-10-19 01:51  
acme-order-lifecycle  SO-000010  EN LITIGE  2026-10-19 01:51  
acme-order-lifecycle  SO-000011  BROUILLON  2026-10-19 01:51  
acme-order-lifecycle  SO-000012  EN_COURS   2026-10-19 01:51  
$ lm observations stats
WORKFLOW              WATCHED  DORMANT  MEDIAN_DETECTION_S
acme-order-lifecycle  11       0        -
```

SO-000009 is absent: it has no status, so there is no state to watch. The states are the
**resolved** codes where an alias matched (`fini` reads `TERMINE`), the raw value where none did.

For the next screens the threshold was shortened to `after: 1m` and the manifest re-applied
under the same name (the shipped file keeps `30d`). Then **day 2** was loaded:

```bash
docker compose -f docker-compose.selfhost.yml cp docs/apps/demo/data/acme-orders-day2.csv hub:/tmp/drop/1/acme-desk/acme-orders.csv
lm connector run acme-desk-orders
```

Two ticks later:

```
$ lm observations list
WORKFLOW              DOC        STATE      SINCE             ALERTED
acme-order-lifecycle  SO-000001  EN_COURS   2026-10-19 01:51  2026-10-19 02:06
acme-order-lifecycle  SO-000002  TERMINE    2026-10-19 01:51  
acme-order-lifecycle  SO-000003  TERMINE    2026-10-19 01:51  
acme-order-lifecycle  SO-000004  BROUILLON  2026-10-19 01:51  2026-10-19 02:06
acme-order-lifecycle  SO-000005  EN_COURS   2026-10-19 01:51  2026-10-19 02:06
acme-order-lifecycle  SO-000006  EN LITIGE  2026-10-19 01:51  2026-10-19 02:06
acme-order-lifecycle  SO-000007  EN_COURS   2026-10-19 01:51  2026-10-19 02:06
acme-order-lifecycle  SO-000008  Terminé    2026-10-19 01:51  2026-10-19 02:06
acme-order-lifecycle  SO-000010  EN LITIGE  2026-10-19 01:51  2026-10-19 02:06
acme-order-lifecycle  SO-000011  BROUILLON  2026-10-19 01:51  2026-10-19 02:06
acme-order-lifecycle  SO-000012  EN_COURS   2026-10-19 01:51  2026-10-19 02:06
acme-order-lifecycle  SO-000013  EN LITIGE  2026-10-19 02:06  2026-10-19 02:21
$ lm observations stats
WORKFLOW              WATCHED  DORMANT  MEDIAN_DETECTION_S
acme-order-lifecycle  12       10       900
```

- **Ten alerts**: nine at the first tick past the threshold, then `SO-000013` — new on day 2,
  first seen at 02:06 — one tick later.
- The two `TERMINE` orders never alert: a terminal state is excluded.
- `SO-000008` **does** alert: `Terminé`, with its accent, matched no alias, and [an undeclared
  value can never be terminal](#an-undeclared-value-can-never-be-terminal).
- The median detection delay is 900 s — one sweep interval, the floor.

What each alert says, in the inbox:

```
$ lm inbox --limit 3
ID  WHEN      PROCESS                        MESSAGE                                                                                                                                  ENTITY_KEY
47  just now  workflow:acme-order-lifecycle  SO-000013: observed unmoved in "EN LITIGE" since 2026-10-19 (first observed 2026-10-19) — declared threshold 1m in acme-order-lifecycle  SO-000013
46  15min     workflow:acme-order-lifecycle  SO-000012: observed unmoved in "EN_COURS" since 2026-10-18 (first observed 2026-10-18) — declared threshold 1m in acme-order-lifecycle   SO-000012
45  15min     workflow:acme-order-lifecycle  SO-000011: observed unmoved in "BROUILLON" since 2026-10-18 (first observed 2026-10-18) — declared threshold 1m in acme-order-lifecycle  SO-000011
note: result hit the limit of 3 — there may be more
```

`ENTITY_KEY` is the business key. The wording names the date lumnik started watching, the date
it first saw the document and the declared threshold — never how long the order sat in the ERP.
The message's dates are UTC, while `lm observations list` shows your terminal's time zone: the
01:51 (Paris) sighting was 23:51 UTC the day before.

## Due date — a deadline the data carries

Dormancy counts from the day lumnik first saw a document. A due date counts from a date the data
carries: a delivery promised for 20 October, still on the road on the 24th, is late.

The desk's carrier export holds a promised date per delivery:

```csv
--8<-- "docs/apps/demo/data/acme-deliveries.csv"
```

**Type the date at the door.** A CSV column is text, and a due date must be a date. The connector
types it with [`parse-date`](../connectors/transformers.md#parse-date-dates-are-31122019):

```yaml
  mapping:
    cell:
      - parse-date: { column: promised_on, formats: ["yyyy-MM-dd"] }
```

Without it, the apply says so, and no alert is ever raised:

```
  spec.due.column promised_on is text, not a date: no deadline can be read from it
```

The workflow declares the deadline:

```yaml
--8<-- "docs/apps/demo/workflows/20-delivery-lifecycle.yaml"
```

```
$ lm connector run acme-desk-deliveries
$ lm workflow apply -f docs/apps/demo/workflows/20-delivery-lifecycle.yaml -o json | jq -r .dataTruth.dueProblem
null
$ lm inbox --type decision.overdue.acme-delivery-lifecycle
ID  WHEN      PROCESS                           MESSAGE                                                       ENTITY_KEY
66  just now  workflow:acme-delivery-lifecycle  Livraison DL-1 promise pour le 2026-10-20, toujours en route  DL-1
```

- **DL-1** is late: promised for 20 October, still `EN_ROUTE`. `DL-2` is delivered. `DL-3` is
  promised for 2030. `DL-4` has no date. None of them alerts.
- The check runs every 15 minutes, like dormancy: the alert lands in the inbox within that time.
- **One alert per deadline.** A date moved to another past day alerts again; a date moved to the
  future waits.
- `zone` says where the deadline falls: a date passes at the end of that day in `zone`. Without
  `zone`, UTC.
- A fused entity view is accepted. With several rows per key, declare `spec.on.order`: without it the
  sweep reads every row, and the apply report counts the keys concerned.
- Files: `data/acme-deliveries.csv`, `sources/80-deliveries.yaml`,
  `workflows/20-delivery-lifecycle.yaml`, landed like the [demo desk](demo-desk.md#landing-the-sources).

## The current version — `spec.on.order`

A sweep needs one version per document. On an ingest table it takes the last one ingested.

- That is wrong when the source sends events out of order, as Kafka can.
- It is impossible on a fused view: a view has no ingest order, and may hold one row per event.

`spec.on.order` names the column that orders a document's versions:

```yaml
spec:
  on:
    table: connector.v_freezerdoorevent
    column: door_state
    key: door_incident_id
    order: occurred_at
  dormancy:
    after: 1m
```

| Watched | Without `order` | With `order` |
|---|---|---|
| `connector.t_*` | the last version ingested | the greatest `order` value; ingestion breaks a tie |
| a REST table (`ext.*`, or kept under `connector`) | the last version that changed | the greatest `order` value; the last change breaks a tie |
| `connector.v_*`, dormancy | refused at apply | the greatest `order` value; a tie follows the rule below |
| `connector.v_*`, due date | every row | the greatest `order` value; a tie follows the rule below |

**The column.** A date, a timestamp or a number orders as itself, when it is finite: `NaN` and
`infinity` are no position. Text must be an ISO 8601 instant with an explicit offset, and is
compared as an instant, never as text:

- read: `2026-10-26T10:00:00Z`, `2026-10-26T10:00:00.123Z`, `2026-10-26T11:00:00+01:00`;
- never read: `2026-10-26T10:00:00` (no zone), `2026-10-26` (a date, not an instant), `01/07/2026`, a blank.

`2026-10-26T12:00:00+03:00` is `09:00Z`: it comes before `2026-10-26T10:00:00Z`. Two offsets of one
instant are a tie.

**A tie on a view.** When the latest rows of one document disagree on the state, or on the deadline
for a due date, the document is ambiguous: nothing is decided about it. When they agree, one row is
picked by the view's canonical key. That pick is deterministic, not "the latest".

**Unreadable documents.** A document with one version whose order value is invalid or empty is not
watched: lumnik cannot tell which version is current.

- It raises nothing.
- Its `SINCE` restarts on every sweep while it stays unreadable.
- Its history stays on the tape.
- When it is readable again, its clock runs from there.

On an ingest table, a later valid version does not clear the bad one: the table keeps every version.

```text
OPEN    2026-10-26T10:00:00Z
CLOSED  not-a-date
CLOSED  2026-10-26T10:05:00Z     ← the document stays unreadable
```

Correct or remove the malformed source row, or rebuild the table from a corrected full export. The
hub log names the documents: `dormancy: 1 documents of tenant 1 workflow … are not watched: a version
has no valid spec.on.order value — correct or remove the malformed source rows (e.g. DOOR-17)`. It says
so again only when their number changes.

**What it costs.** At apply, the report reads the whole table to count the invalid values. On a fused
view, every sweep computes the view once and ranks it: about 2 seconds for 100,000 documents, on top of
the observations it writes.

## Entries — a document enters a set of states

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
run scheduled: eed6f52f-7932-4467-8b89-c9e76e862ece
$ lm run list
ID        CONNECTOR           ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED
eed6f52f  acme-desk-loadings  default   Completed  4   4    0        0             2026-12-02 14:09  2026-12-02 14:09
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
NAME     TABLE                           COLUMN  SCOPE      ENABLED  ENTRIES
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
  ([Deliver when a document enters a state](exports.md#deliver-when-a-document-enters-a-state)).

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

## What a decision carries

A dormancy or due decision can say where the document is and who must act. A `{name}` its message
does not reserve is a column of `spec.on.table`, read from the very version the decision is about;
on a fused view, that includes the columns its entity joins. `fields` lists columns the payload
carries and the sentence does not:

```yaml
spec:
  on:
    table: connector.v_freezerdoorevent
    column: door_state
    key: door_incident_id
    order: occurred_at
  dormancy:
    after: 1m
    message: "{freezer_id} ({laboratory}): door {state} since {since}. Owner: {owner}"
    fields: [owner_email]
```

```text
FZ-17 (Cryobiology Lab): door OPEN since 2026-10-26. Owner: Dr. Lina Moreau
```

The payload keeps its usual keys and gains `fields`: each cited or declared column, once, with its
value.

- **A reserved name wins in the sentence.** With `message: "{doc_key} is still {state}"` and
  `fields: [state]`, `{state}` is the workflow's resolved state (`OPEN`) and `fields.state` is the
  raw value of a source column named `state` (`open `). The two differ by design.
- An empty value renders as nothing in the sentence and stays `null` in `fields`. A timestamp is
  its UTC instant in both. A number loses its trailing zeros in the sentence (`-67.4`); `fields`
  keeps it as the column holds it (`-67.4000`). A [Process](processes.md) decision does the same.
- The order of the keys in `fields` is not guaranteed.
- Without a cited column or `fields`, the payload has no `fields` key.
- At apply, a cited or declared name the table lacks is refused, naming it. A sentence's refusal
  also lists the reserved names, in case one was misspelt (`{sinse}`). A table not ingested yet is
  not checked: the report says `not verified until the table exists`, with the names.
- A cited column the table no longer has, after an entity re-apply, renders empty. The alert still
  fires, and the hub log says so once: `… cites owner, which … no longer has: it renders empty`.

!!! warning "Who receives `fields`"
    Fields included in a decision payload can leave the hub through tenant-wide webhooks, e-mail
    rules and the administrative event stream. Declare only the columns those outputs may receive.
    The inbox shows a decision, its fields included, to whoever holds the workflow's scope
    (`lm inbox get`, the app's Décisions tab); the event itself carries no scope.

### Reading one decision

The payload also carries `evidence`, what the inbox shows. `lm inbox get` reads it, and so does the
decision's sheet in the PWA. A sentence may cite none of these facts: the detail always shows them.

A due date, on the [delivery above](#due-date-a-deadline-the-data-carries):

```text
$ lm inbox get 5
DECISION   5 · workflow:acme-delivery-lifecycle · 2026-12-04 02:14 · open
MESSAGE    Livraison DL-1 promise pour le 2026-10-20, toujours en route
KEY        DL-1
STATE      EN_ROUTE · en route
DUE        2026-10-20 · passed 2026-10-21 00:00 Europe/Paris
SOURCES    no delivery declared
```

A dormancy, on the order lifecycle shortened to `after: 1m` and declaring `fields: [code, amount]`:

```text
$ lm inbox get 6
DECISION   6 · workflow:acme-order-lifecycle · 2026-12-04 02:15 · open
MESSAGE    SO-000001: observed unmoved in "EN_COURS" since 2026-12-04 (first observed 2026-12-04) — declared threshold 1m in acme-order-lifecycle
KEY        SO-000001
STATE      EN_COURS · En préparation
UNMOVED    since 2026-12-04 01:14 UTC · first observed 2026-12-04 01:14 UTC · threshold 1m
FIELDS     amount: 1250.00
           code: P-1000
SOURCES    no delivery declared
```

- `STATE` is the resolved code, then its `label` when the state declares one.
- `DUE` is the date. `passed` is the end of that day in `spec.due.zone`, said in that zone. A
  timestamp column's deadline is its instant, shown once, in that zone.
- `UNMOVED` gives its times in UTC, as the message does.
- `FIELDS` lists every column the decision carries, sorted, each number as the column holds it
  (`1250.00`). An empty one reads `—`.
- `SOURCES` is the verdict on the sources feeding the table, [below](#when-a-source-did-not-deliver).
- In the PWA these are the sections État, Échéance, Immobile depuis (in UTC), Champs and Sources.
- A decision raised by an earlier hub has no `evidence`: its detail shows the message and the key only.

### When a source did not deliver

A document that does not move may not have moved in the source either — or its source may have stopped exporting.
A decision says which, as far as the hub can: `evidence.source_health` is the verdict on the connectors that wrote
the rows of `spec.on.table` (through every entity view between them), taken when the decision was made.

| `SOURCES` | `status` | When |
|---|---|---|
| `delivered as expected` | `healthy` | a writer declares an [expected delivery](../connectors/csv.md#a-file-that-did-not-come-an-expected-delivery), and every one delivered |
| `no delivery declared` | `undeclared` | no writer declares one: the hub cannot say |
| one line per source | `unhealthy` | a source missed its file (`MISSED`, since its first missed deadline, in its zone), no completed run has judged a deadline yet (`UNCHECKED`, since that deadline: a deadline is judged by the first `Completed` run that starts after it; a run still open, failed or cancelled judges nothing, and a `Partial` one only credits a file it read), or it is paused (`SUSPENDED`, and why) |
| `could not be checked` | `unavailable` | the writers or their deliveries could not be read; the hub log says why |

The deliveries connector above, declaring a file by 02:30 Paris time, read at 02:30 with no new file:

```text
$ lm connector get acme-desk-deliveries
• delivery default: MISSED since 2026-12-04 02:30 · last file 2026-12-04 02:26 · next deadline 2026-12-05 02:30
$ lm inbox get 8
DECISION   8 · workflow:acme-delivery-followup · 2026-12-04 02:30 · open
MESSAGE    Livraison DL-1 promise pour le 2026-10-20, toujours en route
KEY        DL-1
STATE      EN_ROUTE · en route
DUE        2026-10-20 · passed 2026-10-21 00:00 Europe/Paris
SOURCES    acme-desk-deliveries/default MISSED since 2026-12-04 02:30 Europe/Paris
```

- The decision is raised all the same: a real delay must never hide behind an outage. Its reader knows the source
  may hold what the table does not.
- It is the sources **when the decision was made**, never their state now: a source that delivers later leaves the
  decision as it was. `lm connector get` says where a source stands now.
- Only a source that declares `spec.expects` (a `csv-file` today) can be said late. The others are not counted.

## Applying it

```bash
lm workflow apply -f docs/apps/demo/workflows/10-order-lifecycle.yaml
lm workflow list
lm workflow get acme-order-lifecycle      # the stored manifest, verbatim, comments included
lm observations list                      # the tape: what has not moved, stillest first
lm observations stats                     # per workflow: watched, dormant, median detection delay
lm inbox                                  # where decision.dormant.<name> lands
```

Turn it off, or remove it:

```
$ lm workflow disable acme-order-lifecycle
workflow acme-order-lifecycle enabled=false
$ lm workflow list
NAME                  TABLE                         COLUMN  SCOPE  ENABLED
acme-order-lifecycle  connector.t_acme_desk_orders  status  desk   false
$ lm workflow enable acme-order-lifecycle
workflow acme-order-lifecycle enabled=true
$ lm workflow rm acme-order-lifecycle
workflow acme-order-lifecycle deleted
$ lm workflow rm acme-order-lifecycle
Error: API error 404: unknown workflow: acme-order-lifecycle
```

- `disable` stops the sweep (no new alerts) and removes the lifecycle from chat. It keeps the
  manifest and the tape. `enable` restores both.
- On an entity's view, `enable` is refused, `409`, when the entity now joins a column the workflow
  watches from a metric, or declares it as a formula. Apply the workflow again on a column the rows
  hold.
- `enable` is refused too when the entity no longer holds that column. Apply the workflow again on
  a column the rows hold, or enable it once the entity holds it again. `30-customer-segment.yaml`
  watches `segment`; the same entity without it:

  ```text
  $ lm workflow disable acme-customer-segment
  workflow acme-customer-segment enabled=false
  $ lm entity apply -f docs/apps/demo/entities/68-refused-customer-without-segment.yaml
  Applied entity "AcmeCustomer" → connector."v_acmecustomer"
  $ lm workflow enable acme-customer-segment
  Error: API error 409: workflow acme-customer-segment cannot be enabled: spec: 'segment' is not a column of connector.v_acmecustomer — apply it again on a column the entity's rows hold, or enable it once the entity holds it again
  $ lm entity apply -f docs/apps/demo/entities/10-customer.yaml
  Applied entity "AcmeCustomer" → connector."v_acmecustomer"
  $ lm workflow enable acme-customer-segment
  workflow acme-customer-segment enabled=true
  ```

- An entity apply that would do either to an enabled workflow is refused.
- On a shared entity, that apply disables another tenant's workflow instead, and `lm workflow list`
  gives the `REASON` ([Entities — metric joins](../entities-metric-joins.md#not-yet)). Applying the
  workflow again clears the reason. It stays disabled until you enable it.
- An entity whose stored definition the hub cannot read refuses the apply (`400`) and the enable
  (`409`): its owner applies it again first.
- `rm` removes it for good, with no prompt. Its tape goes too: `lm observations stats` no longer
  lists it.
- Each gesture, and every apply, is recorded in the [audit trail](../security/index.md#the-audit-trail).

| Command | Role | Scope-bound |
|---|---|---|
| `lm workflow apply`, `list`, `get`, `disable`, `enable`, `rm` | `lm_integrator` | yes — outside your grants, `403 scope not granted`; `list` shows only your scopes |
| `lm observations list`, `stats` | `lm_integrator` **and** `lm_admin` (or `lm_superadmin`) | yes — they list only the workflows of your scopes |

## How to…

### Declare the lifecycle a legacy status column already has

```bash
lm workflow apply -f docs/apps/demo/workflows/10-order-lifecycle.yaml
lm workflow get acme-order-lifecycle
```

**Result:** the manifest is stored, and the apply prints the data-truth report. The chat in that
scope (Pro) now answers transition questions from the declared graph.

### Get told when a document stops moving

The demo manifest already carries `spec.on.key` and `spec.dormancy.after`: applying it switches
the sweep on. Alerts land in `lm inbox` (and the PWA's *Inbox* tab) for users holding the
workflow's scope and for users with no `scope:` role. To push them to an external system,
`lm integration add` ([Processes](processes.md#delivery-is-opt-in)).

**Don't treat the inbox as a register of everything asleep.** A document alerts once per stall.
The alert stays in the inbox until someone acks it; an acked one ends up
[deleted](inbox.md#who-sees-which-decision). The tape keeps the trace: see
[Re-alert semantics](#re-alert-semantics).

### Add the value the report says nobody declared

The report named `EN LITIGE` (`in the data, not declared`). Add it as a state (or an alias of one) and re-apply
under the same name. **Result:**

- the report no longer lists it;
- the chat knows what it means;
- the sweep watches it as a declared state.

The documents the tape held as `EN LITIGE` read the declared code from the next tick. A meaning is
not a movement: their `SINCE`, their alert and the transition journal stay as they were.

### Get told when a new spelling arrives

Add `check: { trigger: ingestion }` under `spec` and re-apply. **Result:** the apply reports what is undeclared
today; each later run that brings a value nobody declared raises `workflow.undeclared.<name>`, once.

## From a proposal dossier

A business person can describe a problem on lumnik.fr and download a **proposal dossier**. Turning
it into a workflow, and checking it against your data: [Proposal dossiers](proposal-dossier.md).

## Troubleshooting

| Symptom | Cause | Gesture |
|---|---|---|
| `lm workflow list` says `ready-to-ship (suspended: …)` | an endpoint writing the table cannot see a document come back | read one local file, or declare a key on that endpoint; the entry starts again by itself |
| an entry never fires for a document already in the set | it was inside, or undeclared, when the entry started | expected: only an entry after its starting point is news; declare the undeclared value as an alias |
| apply refused: `spec.entries … an alias of …` | an entry names an alias | name the state's code |
| apply refused: `unknown key(s) in the manifest: …` | a misspelled or misplaced field | the message lists what `kind:Workflow` honors, level by level |
| apply refused `404`: `no schema for scope '…' — run discovery first` | `spec.scope` is not a discovered scope | `lm source rediscover --scope <tag>` (`lm_integrator` + `lm_admin`, a scope you hold), then re-apply |
| apply refused: `column … already has a declared lifecycle: workflow '…'` | a *different* name declares this `on.table` + `on.column` | re-apply under the existing name, or point at a different column |
| apply refused: `column … already has a declared lifecycle, in a scope you do not hold` | the same, in a scope you do not hold | ask the integrator who owns that scope |
| apply refused: `spec.dormancy requires spec.on.key …` | `spec.dormancy.after` without `spec.on.key` | add `spec.on.key` |
| apply refused: `spec.dormancy on a fused view needs spec.on.order …` | `on.table` is a `connector.v_*` view with `spec.dormancy` | add `spec.on.order`, the column that orders a document's versions |
| apply refused: `spec.on.order … is not a column of …` | the table exists and has no such column | name a column it has |
| apply refused: `spec.on.order … is boolean: a date, a timestamp, a number, or ISO 8601 text with an offset can order versions` | a column of another type | order by a date, a timestamp, a number or an ISO 8601 text column |
| apply refused: `spec.on.table is required and must name a table ingestion owns …` | another schema, or one of the hub's own tables | `connector.t_<the connector's target>` or `ext.<the REST target>` |
| apply refused: `alias '…' … collides with state code` / `exactly one state must be initial` / `terminal state '…' has an outgoing transition` | a contradiction in the declaration | fix the graph |
| apply refused: `spec.check.trigger must be 'ingestion' …` | another trigger, `apply` included: the apply always checks | write `ingestion`, or drop `spec.check` |
| apply refused: `spec.due requires spec.on.key …` | `spec.due` without `spec.on.key` | add `spec.on.key` |
| apply refused: `spec.due.states names …` | an alias, an undeclared or a terminal state, or one named twice | name the declared, non-terminal codes once |
| apply refused: `spec.due.zone has no effect on …` | a `zone` over a `timestamptz` column | drop `spec.due.zone` |
| due date declared, but no alert ever arrives | the column is missing or not a date | the apply report names it: `spec.due.column …` |
| dormancy declared, but no alert ever arrives | `spec.on.key` names a column the table does not have | the apply report says `spec.on.key: the table has no such column` |
| a document stuck for weeks does not alert on day one | the threshold counts from lumnik's first sighting | wait `after` from the apply date; `lm observations list` shows `SINCE` |
| a document is missing from `lm observations list` | its key or its status is `NULL` or blank | fix it at the source; the apply report counts them: `key null or blank`, `<column> null or blank` |
| with `spec.on.order`, a document's `SINCE` keeps restarting and it never alerts | one of its versions has no valid order, or its latest versions disagree | the hub log names it (`… are not watched: …`); correct or remove the source row |
| apply refused: `spec.dormancy.message references {…} — not a column of …` (or `spec.due.message`) | the message cites a column the table does not have | fix the name, or use a reserved one |
| apply refused: `spec.dormancy.fields names … — not a column of …` (or `spec.due.fields`) | a declared field the table does not have | fix the name, or drop it |
| a decision's sentence has an empty gap where a column was | the column left the table after apply | the hub log names it (`… cites …, which … no longer has`); re-ingest, or re-apply without it |
| apply refused: `spec.on.order requires spec.on.key …` | an order with no key | add `spec.on.key`: the order sorts the versions of the document the key names |
| a status value never shows up in chat answers | undeclared | the apply report lists it under `in the data, not declared`; add it, re-apply |
| `lm ask` abstains on a "why can't I close it" question | `lm ask` reads the rows, not the lifecycle | `lm chat` with the scope |
| `403 … scope not granted` | you do not hold the `spec.scope` role | ask for that `scope:` role |
| `API error 403 (forbidden): no details from the server` | you lack `lm_integrator`, or `lm_admin` for `lm observations` | ask your administrator; no `lm` command lists your roles (`GET /api/bff/v1/me` returns them under `roles`) |

## See also

- [The demo desk](demo-desk.md) — the order book every screen here reads
- [Processes](processes.md) — react to a row landing
- [Inbox](inbox.md) — where a `decision.dormant.<workflow>` alert surfaces
- [CLI & TUI reference](../cli/lm-reference.md) — `lm observations list` and the `:observations` screen
- [Ask & honesty](../transparency/ask-honesty.md) — the abstention contract a grounded answer serves

## Advanced: the sweep in detail

??? note "What the sweep skips, the alert's wording, re-alerts, the tape, and scale"

    ### What the sweep does not see

    A document with a `NULL` or blank **key**, or a `NULL` or blank **status**, is skipped —
    permanently: there is nothing to follow it by, or no state to watch (`SO-000009` on the demo
    desk). The apply report counts both: `key null or blank` and `status null or blank`.

    ### The alert, verbatim

    From the demo desk, with `dormancy.after` shortened to `1m`:

    ```
    SO-000004: observed unmoved in "BROUILLON" since 2026-10-18 (first observed 2026-10-18) — declared threshold 1m in acme-order-lifecycle
    ```

    The default shape — `<key>: observed unmoved in "<state>" since <date> (first observed <date>)
    — declared threshold <after> in <workflow>` — never asserts how long the document sat in the
    source. It is emitted as `decision.dormant.<workflow>` and appears in the [inbox](inbox.md) as
    `workflow:<workflow>`.

    A workflow writes the sentence in the team's language with `spec.dormancy.message`:

    ```yaml
    dormancy:
      after: 14d
      message: "{doc_key} : immobile en « {state_label} » depuis le {since} — seuil {threshold}"
    ```

    `{state_label}` is the state's declared `label` (its code when the state is undeclared); dates
    are the UTC day. Any other `{name}` is a column of the watched table:
    [what a decision carries](#what-a-decision-carries).

    ### Re-alert semantics

    A document alerts **once** per stall. It alerts again only after it moved (a new state resets
    its clock) and then sat unmoved past the threshold once more.

    | | |
    |---|---|
    | **A permanently stuck document** | alerts once; the alert stays in `lm inbox` until someone acks it |
    | **What to do** | copy the alert into your own tracker, then ack it: no second alert comes for the same stall |
    | **What stays** | the tape: `lm observations list` keeps `ALERTED` until the document moves |

    ### Reading the tape

    `lm observations list` — the watched documents of every workflow in your scopes, **stillest
    first** (`--workflow`, `--limit`: default 200, at most 1000). `SINCE` is when lumnik started observing that
    state; `ALERTED` is empty until the sweep alerts. `lm observations stats` sums it up per workflow. The TUI's
    `:observations` screen shows the same, with humanized ages.

    `lm observations transitions` reads the journal: every observed move, **newest first**
    (`--workflow`, `--doc`, `--limit`). `IN_FROM_S` is the seconds the document spent in `FROM`,
    from `ENTERED` — its previous move, or its first observation for its first one (a lower bound,
    like `SINCE`). Moves are seen at sweep granularity: a document that moved twice between two
    ticks shows one move.

    ### Scale

    - On a table with millions of documents, lengthen `lumnik.workflow.sweep.every` (15 minutes by
      default).
    - The tape is kept until `lm workflow rm`.
    - A workflow whose table is gone is skipped, and comes back by itself when the table returns.
      The other workflows are never affected. The hub log names the workflow.

    ### An undeclared value can never be terminal

    `EN LITIGE` is not declared, so it cannot be `terminal: true`: a document sitting in it is
    watched like any non-terminal state. The apply report names the value; the sweep names the
    documents asleep in it.
