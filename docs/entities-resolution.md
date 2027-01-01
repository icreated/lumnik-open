# kind: Entity — resolve

> When two systems share no key, `resolution:` gives each real customer one identity. It matches
> rows rule by rule, keeps what it cannot decide for you to review, and takes your correction
> over any rule.

| | |
|---|---|
| **Kind** | `Entity`, with a `resolution:` block instead of `match:` |
| **Apply** | `lm entity apply` — `lm_admin` |
| **Resolve, correct** | `lm entity resolve`, `lm entity assert-same`, `lm entity assert-distinct` — `lm_admin` |
| **Review** | `lm entity ambiguous`, `lm entity history` — `lm_user`, scope-bound |
| **Edition** | Open |

Use [`match:`](entities.md) when every system carries the same customer code. Use `resolution:`
when they don't: the ERP knows `C-003`, the CRM knows contact `9003`, and only the email
address ties them together.

## Quickstart — land, apply, resolve

Two small exports. The ERP has four customers. Two of them share one mailbox
(`compta@groupe-rhone.example`). The CRM has five contacts with no ERP code, and one of them has no
email at all.

```text
--8<-- "docs/entities-resolution/erp-customers.csv"
```

```text
--8<-- "docs/entities-resolution/crm-contacts.csv"
```

The manifests read the files from `acme-resolution/` in your tenant's folder of the hub's
[local root](connectors/csv.md#local-the-hubs-disk-not-yours), on the hub's filesystem: `/tmp/drop/1/`
on the self-host stack, once `LUMNIK_CSV_LOCAL_ROOT=/tmp/drop` is set in `.env` and
`deploy/selfhost/up.sh` run again (with `--build` if the stack runs from source). No `lm` command places a file there. Copy them in, then land both sources:

```bash
docker compose -f docker-compose.selfhost.yml exec hub mkdir -p /tmp/drop/1/acme-resolution
docker compose -f docker-compose.selfhost.yml cp docs/entities-resolution/. hub:/tmp/drop/1/acme-resolution
lm apply -f docs/entities-resolution/10-erp.yaml
lm apply -f docs/entities-resolution/20-crm.yaml
lm connector run res-erp
lm connector run res-crm
```

```
$ lm run list --connector res-crm
ID        CONNECTOR  ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
e77a88cc  res-crm    default   Completed  5   5    0        0             2026-12-28 19:52  2026-12-28 19:52  2026-12-28 19:52
```

The entity declares one rule: same email address, compared in lower case.

```yaml
--8<-- "docs/entities-resolution/30-customer.yaml"
```

Apply it, then resolve it once. After that, every source run that ends `Completed` or `Partial`
resolves the rows it wrote. A `Failed` or `Cancelled` run is covered by the next `lm entity resolve`.

```
$ lm entity apply -f docs/entities-resolution/30-customer.yaml
Applied entity "Customer" → connector."v_customer"
```

```
$ lm entity resolve Customer
rows seen: 9
resolved: 7
ambiguous: 1
unresolved (no rule): 1
unresolved (provider): 0
newly minted: 5
provider calls: 0
provider failures: 0
rule hits:
  customer:email: 8
```

```
$ lm entity get Customer
CODE   NAME                 EMAIL                             CRM_ID  _CONFLICTS
C-001  Hydraulique Lyon     contact@hydraulique-lyon.example  9001    {"name": [{"src": "t_res_erp", "value": "Hydraulique Lyon"}, {"src": "t_res_crm", "value": "HYDRAULIQUE LYON"}], "email": [{"src": "t_res_erp", "value": "contact@hydraulique-lyon.example"}, {"src": "t_res_crm", "value": "Contact@Hydraulique-Lyon.example"}]}
C-002  Fixations Milano     ventes@fixations-milano.example   9002    {}
C-003  Filtration Lyon      compta@groupe-rhone.example               {}
C-004  Levage Lyon          compta@groupe-rhone.example               {}
       Groupe Rhône         compta@groupe-rhone.example       9003    {}
       Pneumatique Porto    geral@pneumatique-porto.example   9005    {}
       Transmission Aarhus                                    9004    {}
```

- **`9001` joined `C-001`** even though the CRM writes the address in capitals: the rule compares in
  lower case. Where the two systems still disagree on a value, the row says so in `_conflicts`,
  exactly as with [`match:`](entities.md#the-_conflicts-ledger).
- **`9003` stayed on its own.** Its address belongs to two ERP customers, and the rule cannot
  choose between them. It is *ambiguous*, and an ambiguous row is never merged.
- **`9004` stayed on its own.** It has no email, so no rule could even try. Nothing is lost: the row
  is still there, waiting for a better rule or a correction.
- **`9005` is a new customer** known only to the CRM. It gets an identity of its own.

**A row already resolved is never moved silently.** If a later pass would join it to a different
customer (the data changed, or so did a rule), the row becomes *ambiguous* and waits for you. Only
a [correction](#correct-it) moves it.

## When a row leaves its source

The CRM deletes contact `9001` and creates it again as `9101`, with the same email. After the next run, `9101` has taken
its place on the customer:

```
$ lm entity get Customer --filter code=C-001
CODE   NAME              EMAIL                             CRM_ID  _CONFLICTS
C-001  Hydraulique Lyon  contact@hydraulique-lyon.example  9101    {"name": [{"src": "t_res_erp", "value": "Hydraulique Lyon"}, {"src": "t_res_crm", "value": "HYDRAULIQUE LYON"}], "email": [{"src": "t_res_erp", "value": "contact@hydraulique-lyon.example"}, {"src": "t_res_crm", "value": "Contact@Hydraulique-Lyon.example"}]}
```

The history of `9001` ends with `GONE`:

```
$ lm entity history Customer t_res_crm 9001
OCCURRED_AT          OUTCOME   RULE   PROVIDER  CANDIDATES                            SET_ASIDE  DECIDED_BY  RUN_ID                                ASSERTED_BY  REASON
2026-12-31 10:44:24  RESOLVED  email            88826444-46c3-4970-8951-1c344ddd4b74             automatic
2026-12-31 10:44:25  GONE                       88826444-46c3-4970-8951-1c344ddd4b74             automatic   f1b464d0-66b3-4b6c-b835-d03574727369
```

- **The row comes back as it was?** It finds its customer again, and the corrections you made on it.
- **It comes back changed?** The rules decide again. If its external id now names another customer, it becomes *ambiguous* and
  waits for you.
- **Two contacts share one email, and the one on the customer is deleted?** The other one becomes *ambiguous*, because it
  already has an identity of its own. It waits for you.
- **The table kept the row?** Then nothing is freed. A one-file connector removes the rows its file no longer holds; a
  folder never does ([full refresh](connectors/csv.md#one-file-is-the-table-full-refresh)).
- **The row left the table another way?** Run `lm entity resolve NAME`: it checks every source.
- **You delete the entity, then apply it again under the same name?** Its identities, corrections and history are still
  there. Run `lm entity resolve NAME` after the apply.

## Review what it could not decide

```
$ lm entity ambiguous Customer
IDENTITY_REF                          SOURCE     SOURCE_ID  CANDIDATES                                                                 DECIDED_BY  OCCURRED_AT
410ca39f-f788-4696-b9c4-82ef9a21e774  t_res_crm  9003       8b2d2706-be5c-44d3-a70f-14523d9a68df,a653a6a7-6d2f-488e-99f0-772d5b462d7b  automatic   2026-10-24 23:12
```

The two candidates are the identities of `C-003` (`8b2d2706…`) and `C-004` (`a653a6a7…`).

`lm entity history NAME SOURCE ID` explains any decision, one line per pass:

```
$ lm entity history Customer t_res_crm 9003
OCCURRED_AT          OUTCOME    RULE   PROVIDER  CANDIDATES                                                                 SET_ASIDE  DECIDED_BY  RUN_ID  ASSERTED_BY  REASON
2026-10-24 23:12:05  AMBIGUOUS  email            8b2d2706-be5c-44d3-a70f-14523d9a68df,a653a6a7-6d2f-488e-99f0-772d5b462d7b             automatic
```

`C-004` shares `C-003`'s mailbox but comes from the same ERP. One customer never holds two rows of
the same source, so `C-004` got its own identity, and its history shows the one it was set aside
from:

```
$ lm entity history Customer t_res_erp C-004
OCCURRED_AT          OUTCOME   RULE  PROVIDER  CANDIDATES                            SET_ASIDE                             DECIDED_BY  RUN_ID  ASSERTED_BY  REASON
2026-10-24 23:12:05  RESOLVED                  a653a6a7-6d2f-488e-99f0-772d5b462d7b  8b2d2706-be5c-44d3-a70f-14523d9a68df  automatic
```

## Correct it

You know that *Groupe Rhône* is the billing name of *Filtration Lyon*. Say so, naming each row as
`SOURCE:ID`, then resolve:

```
$ lm entity assert-same Customer --left t_res_crm:9003 --right t_res_erp:C-003 --reason "Groupe Rhône is Filtration Lyon's billing name"
recorded: t_res_crm:9003 and t_res_erp:C-003 are same
```

```
$ lm entity resolve Customer
rows seen: 9
resolved: 8
ambiguous: 0
unresolved (no rule): 1
unresolved (provider): 0
newly minted: 0
provider calls: 0
provider failures: 0
rule hits:
  customer:email: 7
```

```
$ lm entity get Customer --filter crm_id=9003
CODE   NAME             EMAIL                        CRM_ID  _CONFLICTS
C-003  Filtration Lyon  compta@groupe-rhone.example  9003    {"name": [{"src": "t_res_erp", "value": "Filtration Lyon"}, {"src": "t_res_crm", "value": "Groupe Rhône"}]}
```

The history records the correction as `asserted`, with who made it and why:

```
$ lm entity history Customer t_res_crm 9003
OCCURRED_AT          OUTCOME    RULE   PROVIDER  CANDIDATES                                                                 SET_ASIDE  DECIDED_BY  RUN_ID  ASSERTED_BY  REASON
2026-10-24 23:12:05  AMBIGUOUS  email            8b2d2706-be5c-44d3-a70f-14523d9a68df,a653a6a7-6d2f-488e-99f0-772d5b462d7b             automatic
2026-10-24 23:12:05  RESOLVED                    8b2d2706-be5c-44d3-a70f-14523d9a68df                                                  asserted            integrator   Groupe Rhône is Filtration Lyon's billing name
```

- **A correction outranks every rule** and survives every later run and resolve.
- **It takes effect at the next resolve**: a run of one of the sources, or `lm entity resolve`.
- **Two rows of the same source can't be the same customer**: such an assertion is refused (`400`).

**To undo it**, assert the opposite, then resolve. `C-003` stops being a candidate for `9003`; only
`C-004` is left, so the pass joins `9003` to `C-004`:

```
$ lm entity assert-distinct Customer --left t_res_crm:9003 --right t_res_erp:C-003
recorded: t_res_crm:9003 and t_res_erp:C-003 are distinct
$ lm entity resolve Customer
…
$ lm entity get Customer --filter crm_id=9003
CODE   NAME         EMAIL                        CRM_ID  _CONFLICTS
C-004  Levage Lyon  compta@groupe-rhone.example  9003    {"name": [{"src": "t_res_erp", "value": "Levage Lyon"}, {"src": "t_res_crm", "value": "Groupe Rhône"}]}
```

If that is wrong too, assert it distinct as well.

A row is named as the history names it. A mistyped one is refused:

```
$ lm entity assert-same Customer --left t_res_crm:9030 --right t_res_erp:C-003
Error: API error 404: entity 'Customer' has no row t_res_crm:9030 — check it with lm entity history Customer t_res_crm 9030, or run lm entity resolve Customer if the row is new
```

## Every run resolves on its own

Add `C-005,Pneumatique Porto,geral@pneumatique-porto.example` to the ERP file and run the ERP
again. The new row joins the CRM's `9005` with no other gesture:

```
$ lm connector run res-erp
run scheduled: ada9937e-9dc1-4444-adae-fda4c29b9afb
```

```
$ lm entity get Customer --filter crm_id=9005
CODE   NAME               EMAIL                            CRM_ID  _CONFLICTS
C-005  Pneumatique Porto  geral@pneumatique-porto.example  9005    {}
```

```
$ lm entity history Customer t_res_erp C-005
OCCURRED_AT          OUTCOME   RULE   PROVIDER  CANDIDATES                            SET_ASIDE  DECIDED_BY  RUN_ID                                ASSERTED_BY  REASON
2026-10-24 23:12:13  RESOLVED  email            643566ff-d862-4748-95bf-61dca428bcd1             automatic   ada9937e-9dc1-4444-adae-fda4c29b9afb
```

Two sources can run at the same time. Your rules still decide whether two rows are the same customer:

- They match: one entity, whichever row is decided first.
- They do not match, or no rule can try: the rows stay separate.
- One row matches several customers: it is [ambiguous](#review-what-it-could-not-decide) and waits for you.

Run `lm entity resolve NAME` yourself after applying the entity, after changing its rules, and after
a correction.

## In the TUI

Type `:ambiguous`, then the entity name and `Enter`: the screen lists the same rows as
`lm entity ambiguous`.

- `Enter` on a row loads its history.
- `Ctrl-R` resolves the entity again.
- `r` refreshes the list.

Corrections are made in `:entities`: `Enter` on the entity, `m` marks a row, `=` (same) or `!`
(distinct) on another, then `Ctrl-R` to resolve — see [The TUI](cli/tui.md#entities-and-ambiguous).

## With joins and Search

- **[`joins[]`](entities-joins.md) work on a `resolution:` entity too.** They are read on top
  of the resolved customers: each row gets the lookup's value. A key that the lookup holds more than once
  leaves the joined column empty, and lists those rows in `_conflicts`. It never picks one.
- **A [SearchIndex](search/search-indexes.md#columns-joined-from-a-lookup-table) finds a customer
  once it is resolved.** A row still ambiguous, or with no rule, is not searchable yet.

## The manifest

| Key | What it says |
|---|---|
| `resolution.identity` | for each source table, the column that identifies one of its rows. Every source is listed, once. Write the column's **name in the entity** (the right side of the source's `map`): `t_res_crm: crm_id`, although the CRM file calls it `contact_id` |
| `resolution.cascade` | the rules, tried in order — at least one |
| `cascade[].id` | the rule's name, shown in the history |
| `cascade[].exact.fields` | canonical columns that must be equal — several fields must all be equal |
| `cascade[].exact.normalize` | how values are compared: `lower`, `upper`, `remove-diacritics`, `strip-invisible`, `fix-mojibake`, `replace-smart-quotes`, `decode-html-entities`, `titlecase`, `clean`. Here `clean` only removes a leading byte-order mark: it does not trim spaces |
| `cascade[].propose` | reserved: no candidate provider ships today. Such a rule leaves its rows *unresolved (provider)* |

Rules run in order, and a later rule can settle what an earlier one left ambiguous. Add a second
rule on the name: a CRM contact named *Levage Lyon* at the shared mailbox is ambiguous by email,
then resolved to `C-004` by name. Its history then shows two lines: `AMBIGUOUS` under `email`,
then `RESOLVED` under `name`.

```yaml
cascade:
  - id: email
    exact: { fields: [email], normalize: [lower] }
  - id: name
    exact: { fields: [name], normalize: [lower] }
```

- `match:` and `resolution:` are two ways to fuse; an entity declares one or the other.
- `_entity_id`, `_resolution`, `_source_id`, `_handle` and `_canonical_key` are reserved column names.
- A resolved entity is read like any other: [`lm entity get`](entities.md#read-api), `lm view`,
  `lm ask`, an [export](apps/exports.md), a [SearchIndex](search/search-indexes.md).

## Operating it

- **`LUMNIK_ENTITY_RESOLUTION_HMAC_SECRET` is required**: the hub does not start without it. It is
  at least 16 characters.
    - `deploy/selfhost/up.sh` generates it. With Helm, set `secrets.entityResolutionHmacSecret`.
    - Keep it stable for as long as the entity holds resolved data, and back it up with your other
      secrets. **Rotating it in place is not supported.**
    - **Under another secret, the hub resolves nothing.** Your customers stay as they are. The rows loaded meanwhile
      wait, with no entity id. The hub's log says so at startup, `GET /api/platform/health` names the key under `keys`,
      and the command refuses:

        ```
        $ lm entity resolve Customer
        Error: API error 409: LUMNIK_ENTITY_RESOLUTION_HMAC_SECRET is not the secret this database resolves customers with, so nothing is resolved: put the old secret back, restart the hub, then run lm entity resolve. If it is lost, see docs/entities-resolution.md#operating-it
        ```

    - **Do this:** put the old secret back, restart the hub, then run `lm entity resolve NAME` on each `resolution:`
      entity. The rows that waited join their customers.
    - **You lost the old secret?** Set a new `LUMNIK_ENTITY_RESOLUTION_HMAC_KEY_ID` (`k2`) with the new secret, in `.env`
      or in Helm's `hub.extraEnv`. The hub resolves again. With no customer resolved yet, that is all.
    - **With customers already resolved, this cannot be undone.** Every row an `exact` rule had linked becomes
      **ambiguous**, with no entity id. Resolving again does not mend them, nor does `lm entity assert-same`, nor the old
      secret. Only the pairs you had declared with `lm entity assert-same` keep their link.
    - **Several hubs on one database share the secret.** The first one started decides: the others resolve nothing under
      another secret.
    - **After the upgrade to v1.28.0**, the hub takes the secret it starts with as the right one. So does a hub restored
      from [an older backup](operations/backup-restore.md#started-with-other-keys): start it with the `.env` of that time.
    - Every open view page link stops working: it answers
      `this page link is no longer valid — reload the view from its first page`.
    - If the secret leaked and you must rotate anyway, plan it as a rebuild of that entity's links.
      No command does it for you yet.
- **After upgrading the hub**, apply each `resolution:` entity again with the same manifest, then run
  `lm entity resolve NAME` ([Upgrade](operations/upgrade.md#the-short-version)).

## See also

- [kind: Entity — fuse](entities.md) — `match:`, the `_conflicts` ledger, `joins[]`
- [Querying an entity](entities.md#read-api)
- [The two editions](editions.md)
