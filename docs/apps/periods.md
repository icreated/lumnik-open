# Periods — close

> **Close a period** and keep it. On the day you close it, each subject has its figures and its tier. lumnik writes
> that down once, and reads it back months later, as it was. Late pieces and a new definition do not change it.

| | |
|---|---|
| **What it closes** | every subject of one source: the rows of an [Entity](../entities-metric-joins.md)'s view, or the groups of a [materialised metric](metrics.md) |
| **Tiers** | named, in priority order, each one a [Process](processes.md)'s condition; a default tier for a subject in none. Or the bands of one [table of bands](processes-bands.md#a-table-of-bands) |
| **Commands** | `lm period close` (`lm_integrator`) · `lm period get` · `lm period list` (`lm_user`, scope-bound) |
| **HTTP** | `POST /api/periods` · `GET /api/periods` · `GET /api/periods/{name}` |
| **Edition** | Open |

A bonus quarter, a supplier review, a month-end: a person validates a fact on a given day. A Process says *when* a
subject entered a condition. A period says *where it stood* on the day you closed it. Both are true, and they can
differ.

Not to be confused with a metric's [`periods:` entries](metrics-periods.md): a moving window of a metric, computed again
as the calendar moves.

## Features

- **[Evaluated at the close.](#how-a-tier-is-decided)** Each tier's condition is evaluated on the row read at the
  cut. Never the Process's remembered state.
- **[Every figure, with its definition.](#what-a-close-keeps)** The figures the tiers read and show, their unit, and the
  definition of each metric figure, written out.
- **[One instant.](#a-cut-not-a-completeness-claim)** Figures and tiers come from one consistent state of the
  database. The close says where each source stood at that cut.
- **[Never changed.](#correct-a-close)** No door updates or deletes a close. A correction is a new close that names the
  one it replaces. Both stay readable.
- **[Refused, never half-written.](#refusals)** A metric with no result, a disabled Process, a name taken: the close
  is refused, and nothing is written.

## Quickstart

The desk demo watches what each customer still has on order: `CustomerExposure`, the ERP's customer joined to the
metric `open_by_customer` (see [Entities joined to a metric](../entities-metric-joins.md)). One Process already says
when a customer passes 1 500 €. Add a second one, at 500 €.

From the [demo desk](demo-desk.md#landing-the-sources), land the typed orders:

```console
$ lm apply -f docs/apps/demo/sources/31-orders-typed.yaml
Applied connector "acme-desk-orders-typed" — 1 endpoint
$ lm connector run acme-desk-orders-typed
run scheduled: dc8d08b2-537b-4701-85bc-3064d7cfbbdb
```

`lm connector run` does not wait for the run to end. **Wait until it reads `Completed`:** the next command needs its table.

```console
$ lm run list --connector acme-desk-orders-typed
ID        CONNECTOR               ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
dc8d08b2  acme-desk-orders-typed  default   Completed  12  12   0        0             2026-12-28 20:54  2026-12-28 20:54  2026-12-28 20:54
```

Then apply the metric and the entity:

```console
$ lm entity apply -f docs/apps/demo/entities/56-order.yaml
Applied entity "DeskOrder" → connector."v_deskorder"
$ lm metric apply -f docs/apps/demo/metrics/15-open-by-customer.yaml
Applied metric "open_by_customer" (definition version 1)
$ lm entity apply -f docs/apps/demo/entities/15-customer-exposure.yaml
Applied entity "CustomerExposure" → connector."v_customerexposure"
```

Then the two Processes:

```console
$ lm process apply -f docs/apps/demo/processes/15-exposure-over-1500.yaml
Applied process "encours-au-dela-de-1500" → table connector.v_customerexposure, emits decision.encours-au-dela-de-1500
$ lm process apply -f docs/apps/demo/periods/10-exposure-over-500.yaml
Applied process "encours-au-dela-de-500" → table connector.v_customerexposure, emits decision.encours-au-dela-de-500
```

**Before you close, wait until the metric has a result.** The hub computes it within seconds. Until then, this command says
`not computed yet`, and the close is refused:

```console
$ lm metric get open_by_customer
En cours par client

CODE    OPEN_AMOUNT  OPEN_ORDERS  _DISPUTED
P-1000  1890         2            0
P-1005  15.75        1            0
P-1011  55           1            0

  open_amount: EUR
  open_amount = sum(amount) where status~cours, by code
  open_orders = count(rows) where status~cours, by code
  data as of: 2026-12-28T19:54:23.667335Z (held by acme-desk-orders-typed/default)
  computed 2026-12-28T19:54:33.022934Z
```

Close the month. The first tier whose condition holds wins:

```console
$ lm period close desk-encours-2026-11 --tier over-1500=encours-au-dela-de-1500 --tier over-500=encours-au-dela-de-500 --default under-500
Closed period desk-encours-2026-11: 12 subjects — over-1500 1 · over-500 0 · under-500 11
```

Read it back:

```console
$ lm period get desk-encours-2026-11
PERIOD     desk-encours-2026-11
SCOPE      desk
SOURCE     entity customerexposure
CLOSED     2026-12-06 22:19 by 1
TIERS      over-1500=encours-au-dela-de-1500 > over-500=encours-au-dela-de-500 > under-500
METRIC     En cours par client · result 2 · definition 1 · as of 2026-12-06 22:17
SOURCES    connector.t_acme_desk_erp: last run ended 2026-12-06 22:19, covered to 2026-12-06 22:19

SUBJECT  TIER       OVER-1500  OVER-500  OPEN_AMOUNT  NAME
P-1000   over-1500  in         in        1890 EUR     Hydraulique Lyon 1000
P-1001   under-500  out        out       0 EUR        Roulements Bruxelles 1001
P-1002   under-500  out        out       0 EUR        Fixations Milano 1002
P-1003   under-500  out        out       0 EUR        Pneumatique Porto 1003
P-1004   under-500  out        out       0 EUR        Étanchéité Kraków 1004
P-1005   under-500  out        out       15.75 EUR    Transmission Aarhus 1005
P-1006   under-500  out        out       0 EUR        Outillage Valencia 1006
P-1007   under-500  out        out       0 EUR        Levage Bristol 1007
P-1008   under-500  out        out       0 EUR        Filtration Lyon 1008
P-1009   under-500  out        out       0 EUR        Soudure Bruxelles 1009
P-1010   under-500  out        out       0 EUR        Hydraulique Milano 1010
P-1011   under-500  out        out       55 EUR       Roulements Porto 1011
```

Each row is one subject: its key, its tier, whether it is `in` or `out` of each tier, then each figure the tiers read
or show.

## How a tier is decided

At the close, each tier's condition — its Process's `when`, unchanged — is evaluated on the row read at the cut. A
line of a condition can hold, fail, or say nothing: its value is empty, or cannot be compared (text where a number is
expected). So a subject is, for each tier:

| Shown | Means |
|---|---|
| `in` | every line holds |
| `out` | a line fails |
| `?` | no line fails, one says nothing |

The tier is the first one the subject is `in`. A `?` met before any `in` leaves the tier `unresolved`: a missing
figure never becomes a tier. The default tier goes only to a subject that is `out` of every tier.

A Process remembers who entered its condition. A close does not read that memory. A customer the 1 500 € Process still
holds, whose figure is now empty, closes `?` in that tier, not `in`.

## Close by a table of bands

A Process that declares a [table of bands](processes-bands.md#a-table-of-bands) already holds the tiers:
its bands, highest first, and its default. Name it with `--process`, in place of `--tier` and
`--default`:

```text
lm period close bonus-t4-2026 --process bonus-commercial
```

- The bands become the tiers, in their order. The table's `default` becomes the default tier.
- The close reads each band as a tier: on the row at the cut, never the Process's remembered
  band. A `?` before the first `in` leaves the subject `unresolved`, as above.
- The close keeps the table's exact revision, once per tier.
- `--process` is exclusive with `--tier` and `--default`. `--replaces` works as usual.
- A table on a metric closes the same way: each group is read in its band at the cut. The close
  cites every column the bands, their messages and the default read.

The salespeople of [A table of bands](processes-bands.md#a-table-of-bands), closed after their fourth
evening. V-04's turnover is empty: `?` in `palier-1`, so `unresolved`. It is `out` of `palier-2`,
whose margin line fails:

```console
$ lm period close bonus-t4-2026 --process bonus-commercial
Closed period bonus-t4-2026: 4 subjects — palier-2 0 · palier-1 2 · hors-palier 1 · unresolved 1
$ lm period get bonus-t4-2026
PERIOD     bonus-t4-2026
SCOPE      desk
SOURCE     entity desksalesperson
CLOSED     2026-12-10 22:51 by 1
TIERS      palier-2=bonus-commercial > palier-1=bonus-commercial > hors-palier
SOURCES    connector.t_acme_desk_salespeople: last run ended 2026-12-10 22:51, covered to 2026-12-10 22:51

SUBJECT  TIER         PALIER-2  PALIER-1  CA     TAUX_MARGE  TAUX_AVOIRS  TAUX_ENCAISSE
V-01     hors-palier  out       out       50000  10          10           10
V-02     palier-1     out       in        90000  23          4            75
V-03     palier-1     out       in        95000  24          4            80
V-04     unresolved   out       ?         —      24          3            80
```

Over HTTP, `POST /api/periods` takes `{"name", "process", "replaces"?}` in place of `tiers` and
`default`.

## What a close keeps

`lm period get NAME -o json` prints the whole close. For each subject:

```json
{
  "subject": {
    "code": "P-1009"
  },
  "tier": "over-500",
  "membership": {
    "over-500": "INSIDE",
    "over-1500": "OUTSIDE"
  },
  "values": [
    {
      "unit": "EUR",
      "value": 800,
      "column": "open_amount",
      "metric": "open_by_customer",
      "measure": "open_amount",
      "definition": "sum(amount) where status~cours, by code"
    },
    {
      "unit": null,
      "value": "Soudure Bruxelles 1009",
      "column": "name",
      "metric": null,
      "definition": null
    }
  ]
}
```

The keys come in the order the database stores them, not the manifest's. With more than one key, `lm period get`
names each one in the SUBJECT column.

- **The figures** are those the tiers' Processes read or show: their conditions, their messages, their
  `emit.fields`. Each keeps its exact value and unit. A metric figure keeps its definition, written out, as a
  [decision](inbox.md) cites it. A [formula](../entities-metric-joins.md#compose-a-figure-from-several-metrics) of
  the Entity keeps its definition unfolded to each metric it reads, with `metric` empty.
- **Each metric read**, a formula's included, keeps its result number (`generation`), its definition version, `as_of`
  and `computed_at`.
- **The close** keeps its name, its scope, its source, its tiers with each Process's revision, its default, when it
  was closed and by whom.

Nothing in it points to data a later run or a new definition can change. A close reads the same a year later.

## A cut, not a completeness claim

A close reads one consistent state of the database. That state may hold part of a run still in progress. So a close
never says ingestion was complete. It says where each source stood:

- `METRIC`: the result it read, and the instant that result was computed `as of`;
- `SOURCES`: for each table under the Entity, the end of its last run, whether a run was `running at the cut`, and
  how far its data is `covered to`.

The person who closes the period takes that cut on.

## Correct a close

A late order arrives: customer P-1009 now has 800 € on order. The close does not move:

```console
$ lm period get desk-encours-2026-11
…
P-1009   under-500  out        out       0 EUR        Soudure Bruxelles 1009
```

To correct it, close again and name the close it replaces:

```console
$ lm period close desk-encours-2026-11-v2 --tier over-1500=encours-au-dela-de-1500 --tier over-500=encours-au-dela-de-500 --default under-500 --replaces desk-encours-2026-11
Closed period desk-encours-2026-11-v2: 12 subjects — over-1500 1 · over-500 1 · under-500 10
$ lm period list
NAME                     CLOSED            SCOPE  SOURCE                   SUBJECTS  REPLACES              REPLACED BY
desk-encours-2026-11-v2  2026-12-06 22:20  desk   entity customerexposure  12        desk-encours-2026-11  -
desk-encours-2026-11     2026-12-06 22:19  desk   entity customerexposure  12        -                     desk-encours-2026-11-v2
```

Both stay readable. `lm period get` on the old one says `REPLACED   by desk-encours-2026-11-v2`. A close is replaced
once; correct the newest of a chain:

```console
$ lm period close desk-encours-2026-11-v3 --tier over-1500=encours-au-dela-de-1500 --default under-500 --replaces desk-encours-2026-11
Error: API error 409: period desk-encours-2026-11 was already replaced by desk-encours-2026-11-v2
```

A correction keeps the scope of the close it replaces. Its tiers and its source may change: that is what it corrects.

## Close, then switch off

A close reads enabled Processes only. A rule the business withdrew is never reused in silence:

```console
$ lm period close desk-encours-2026-12 --tier over-1500=encours-au-dela-de-1500 --tier over-500=encours-au-dela-de-500 --default under-500
Error: API error 409: process encours-au-dela-de-500 is disabled; a period reads enabled rules
```

So a bonus quarter closes first, then disables its bands (`lm process disable`).

## Refusals

A refused close writes nothing.

| Status | When |
|---|---|
| `400` | a request malformed: a tier without `NAME=PROCESS`, a tier named twice, one Process for two tiers, the default named as a tier (`lm` refuses the first two before sending) |
| `400` | the tiers watch different sources or different scopes; a Process watches a plain table, not an Entity's view or a metric |
| `400` | `process X declares bands: close it with process`: a `--tier` names a table of bands |
| `400` | `process X declares when, not bands: name its tiers`: `--process` names a Process with `when:` |
| `400` | `process: the tiers and the default come from its bands; leave tiers and default out`: a request with `process` and `tiers` or `default` (`lm` refuses it before sending) |
| `404` | `no process X`: absent, or of a scope you do not hold |
| `404` | `no period X`: the close to replace is absent, or of a scope you do not hold |
| `409` | the name is taken (names are unique per tenant); the close to replace was already replaced |
| `409` | a Process is disabled; a Process does not fit the metric it watches (its message names why) |
| `409` | `not ready`: a metric the source reads has no result yet, or is invalid (the message says why); its definition cannot be found; the Entity's view cannot be read |
| `409` | the source has more than 50 000 subjects |
| `400` | `lm period get` with a name outside the rule (lower-case letters, digits, `-` and `_`, up to 63) |

A figure that is empty is not a refusal: it reads `?` in the tiers that read it.

## Reference

```text
lm period close NAME --tier NAME=PROCESS [--tier NAME=PROCESS]... --default NAME [--replaces NAME]
lm period close NAME --process NAME [--replaces NAME]
lm period get NAME
lm period list
```

| Flag | Meaning |
|---|---|
| `--tier NAME=PROCESS` | a tier and the Process whose condition defines it; repeated, in priority order; at least one |
| `--default NAME` | the tier of a subject that is `out` of every tier |
| `--process NAME` | a [table of bands](processes-bands.md#a-table-of-bands): its bands are the tiers, its default the default tier. Exclusive with `--tier` and `--default` |
| `--replaces NAME` | the close this one corrects; it stays readable |
| `-o json\|yaml` | the hub's body, as written |

Every close is recorded in the audit log (`period`, `close`).

See also: [Processes](processes.md) — the conditions a tier reuses; [Inbox](inbox.md) — what a decision cites.
