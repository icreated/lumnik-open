# Ask — the rules, in detail

> The rules behind [When Ask refuses](ask-honesty.md): every stage, every refusal, every case.
> For an auditor, or when an answer surprises you. **lumnik Pro.**

## The pipeline, in order

The main stages, in order. Other refusals and disclosures have their own section below: an
[incomplete question](#before-the-model-an-incomplete-question), [names a source chose](#names-the-source-chose),
[a date](#asking-about-a-date), [another unit](#asking-in-another-unit).

```mermaid
flowchart TB
  q(["your question"]) --> g1
  g1["1 · abstention floor"] --> gen["SQL generation"]
  gen --> g2["2 · abstention exit"]
  g2 --> g3["3 · SQL safety"]
  g3 --> g4["4 · leak guard"]
  g4 --> g5["5 · undocumented-column guard"]
  g5 --> g6["6 · domain guard"]
  g6 --> exec["read-only execution"]
  exec --> g7["7 · zero-row honesty"]
  g7 --> ans(["the answer — always with the SQL that ran"])
  g1 -.-> ref(["honest refusal,<br/>with what to do next"])
  g2 -.-> ref
  g3 -.-> ref
  g4 -.-> ref
  g5 -.-> ref
  g6 -.-> ref
```

- Stages 1 to 6 each stop the question with a refusal when they trigger.
- Stage 7 never refuses. An empty result comes with a caveat, never as a confident *"there are
  none"*.

### Before the model — an incomplete question

**Trigger:** the question asks for something near a place without a radius, for "recent" rows without
a period, for the "best" ones without a metric, or for "high" or "low" values without a threshold. French
or English.

```
$ lm ask --scope sales "Combien de clients autour de Lyon ?"
J'ai compris que vous cherchez ce qui se trouve autour de Lyon. Il manque un rayon, et je ne connais pas de coordonnées pour un nom de lieu. Vous pouvez demander « Combien de clients avec ville égale à Lyon ? » ou « Combien de clients à moins de [rayon] km de [latitude], [longitude] ? »
```

- The model is not asked. It would pick a radius, a period or a metric on its own.
- A suggestion uses only your words, the scope's column names and placeholders in brackets.
  It is offered only when the scope has what it names: a city column, a point, a date, a figure.
- A word the scope declares (a column, a value, a description) is its meaning, not a gap.
- Each gap has its own way out: a distance with its unit for a radius; a date, a number of days or "this
  month" for a period; `par`/`by` or a column for a metric; a number or "above" for a threshold.
- "The most recent" or "the highest" is an order, not a gap: it takes the normal path.
- "Near" counts as a place only when a name follows, as typed: "Lyon", not "la faillite".

### 1. Abstention floor — nothing declared yet

**Trigger:** the scope has no schema at all (no tables, or tables without columns).

> I have no data declared for this scope yet, so I can't answer that. Ingest a source for this scope first.

**Do next:** apply a connector with `metadata.scopes: [<your-scope>]` and run it.

A scope that has never been discovered answers before any of this:

```
Error: API error 409: no schema discovered for scope 'nowhere' — apply an entity or run discovery first
  hint: lm entity apply registers a schema for the scope; ask again after it lands
```

### 2. Abstention exit — the model's honest "I can't"

**Trigger:** the model finds that the question does not map to the declared schema, and declines
instead of guessing a query. A terse lookup such as `status SO-000004` is completed and tried once
more before it declines.

> I can't answer that from the data available for this scope — the question doesn't map to the declared schema.

**Do next:** rephrase using the columns the scope declares (`lm source schema --scope <tag>` lists them), or
ingest/declare the missing data.

The default model also declines some questions the schema does answer: "Quels sites sont à moins de 20 km d'un
autre site ?" is one. [Ask by distance](../entities-distance.md#ask-by-distance-points) shows the French wording it
answers; the English one tried got no SQL either.

Two questions abstain because the analytic door cannot read what answers them. The refusal adds a
sentence saying where the answer is:

| Question | The refusal adds | Where you go next |
|---|---|---|
| "why can't this document move on?" | this scope **does** declare a `kind: Workflow` lifecycle | `lm chat` (semantic chat reads the lifecycle) |
| "where do the ERP and the CRM disagree?" | the disagreement **is** recorded on each fused record | `lm conflicts list`, or the record's detail view in the PWA |

- The sentence appears only when the question is about a disagreement or a lifecycle (stages, a
  transition, a blocked document; in French or English). A plain status lookup does not get it.
- `lm ask` then prints a `try:` line naming `lm chat` or `lm conflicts list`.

!!! note "Sometimes the abstention fires before a more specific guard"
    Ask about a value outside a declared domain (a `segment` that doesn't exist) and the model may
    abstain before the domain guard names the mismatch. Re-ask with a declared value to see the
    specific hint.

### 3. SQL safety — read-only, bounded

**Trigger:** the generated SQL is anything but one clean read: not a single `SELECT`/`WITH`
statement, multiple statements, or a banned token (DML/DDL keywords, `pg_sleep`, `pg_catalog`,
`information_schema`, `dblink`, …), a name that starts with `pg_`, or a string written `E'…'`,
`U&'…'` or `$$…$$`, or a name written `U&"…"`.

> I couldn't translate that into a safe query.

An accepted query reads at most 500 rows, read-only.

### 4. Leak guard — the business-scope boundary

**Trigger:** the query reads a table that is not declared in this scope's card — the *scope*
boundary within a tenant. A [scope-bound user](../rag/scopes.md#binding-users-to-scopes-opt-in)
asking a scope they do not hold gets `Error: access refused (403): scope not granted` before any SQL is generated.

> I won't run this: '`<schema.table>`' is not a table in this scope (declared: …). The query may only read the tables this scope declares.

**Do next:** ask in the scope that holds the table (`lm source schema --scope <tag>`), or add this scope to the
connector's `metadata.scopes` and re-run it.

### 5. Undocumented-column guard

**Trigger:** the query filters a column that is declared in **no** table of the scope — an
invented column, or an internal one (`tenant_id`, `_row_hash`) the chat was never meant to
reason over.

> I won't run this: '`<column>`' is not a declared column of this scope (known: …). If it should exist, add it to the entity manifest.

### 6. Domain guard — the declared-values contract

**Trigger:** the query filters a column on a literal that is **not** in that column's declared
`values:` list (entity manifest). Without it, the query would return 0 rows for the wrong reason.

> I won't run this: '`<value>`' is not a declared value of `<column>` (known: …). If it should exist, add it to the entity manifest.

The values are those of the tables the query reads. When it reads two that share the column's name with different
values, the name is not checked.

**Do next:** if the value is legitimate, add it to the entity manifest's declared values and
re-apply; if it was a typo, re-ask with a declared value.

A metric's class column (an `across` cut's label) has its labels as its domain. A label it does
not have, a lower-case `a` for `A` for instance, is refused the same way, and the refusal says
where labels live:

> I won't run this: '`<value>`' is not a label of `<column>` (known: …). A metric's labels are declared in its across.

**Do next:** re-ask with a label the refusal lists; to have other classes, change the
metric's `across` labels and re-apply the metric. An entity manifest does not hold them.

### 7. Zero-row honesty — never a confident negative

**Trigger:** the query ran fine and returned 0 rows.

> The query returned no rows. That can mean there are genuinely none, or that the query did not capture your question — verify the SQL before reporting that there are none.

A count of 0 gets the same doubt. "How many customers are in Clermont-Ferrand?" shows the `0` it
counted, with:

> The query returned 0 or no value. That may be the true answer, or the query did not capture your question — verify the SQL before relying on it.

A total or a latest date with no value gets it too. Some counts are not checked: before you trust a
0, read its SQL.

The SQL that ran is always shown with the answer (`lm ask` prints it; the TUI yanks it with `y`).

Two more answers come from the query run itself, not from a guard:

- **A filter matches more than one row** — e.g. a customer name that isn't unique:

  > That filter matches `<N>` rows, so the question has no single answer. Matching `<column>`: `<id-1>`, `<id-2>`, …. Ask again naming one of them — for example by filtering on `<column>` instead of the name.


- **Any other read failure** (a syntax error, a permission or timeout issue):

  > I couldn't run that query — the database refused it: `<reason>` The SQL is below; if it looks
  > wrong for this scope, re-run discovery.

  When the database's message could reveal stored values, it is withheld; the hub log has it.

## A long result — what the answer is written from

A question can match hundreds of rows. The answer is written from the first rows only (about fifty
catalogue rows), and **its first sentence says so** — a sentence the hub writes, not the model:

```
$ lm ask --scope pwa-chat "Give me the references and descriptions of the items whose description does not contain Badu"
The answer summarises the first 48 of the 312 rows returned.
312 references do not mention Badu in their description; they are pumps and pool accessories.
  data as of: 2026-10-14T17:21:04Z (oldest source)

…
  312 rows returned

  SQL: SELECT "reference", "description" FROM "connector"."v_pwachatproduct" WHERE "description" NOT ILIKE '%Badu%'
LIMIT 500
```

- **Nothing is lost.** `lm ask` prints every row (cut at `…` above), then the count and the SQL;
  `lm ask -o json` gives the whole result ([see both](../cli/lm-reference.md#the-rows-under-the-answer)).
  The PWA chat shows the answer and the SQL, not the rows.
- **The summary does not count for you.** For an exact figure, ask for it: *"how many items do not
  contain Badu?"* is answered by a query.
- **A result cut at its limit says so.** When the query stops at 500 rows, the answer ends with a line:

```
$ lm ask --scope pwa-chat "List all the items"
The answer summarises the first 48 of at least 500 rows.
The catalogue holds pumps, filters, covers and chemical products.

The SQL query stops at 500 rows: there may be more.
```

- **The figures are still checked against the rows** (see below); the hub's own sentences are not.
- **If the answer could not be written** (the model was too slow, or failed), you get the rows and the
  SQL, and `abstained: true`. Ask again, or narrow the question.

Tune the size of the sample with `LUMNIK_ASK_ANSWER_BUDGET_CHARS` (default `6000`; see
[models](../rag/models.md#the-knobs)).

## Unbacked figures — the phrased answer checked against its rows

Every standalone number in the model's sentence must be backed. A figure is backed by:

- the row count;
- a cell;
- a numeric column's sum, minimum, maximum or average, at the precision written;
- a value the query compares a column against: *"orders over 15 000 euros"* restating
  `amount_eur > 15000`, or *"in 2025"* restating `order_date >= '2025-01-01'`.

Otherwise the sentence is withheld, never the rows:

> The phrased answer stated a figure these rows do not back, so it is withheld. The rows and the SQL below are the answer.

`lm ask` prints those rows in a table under that sentence, then the SQL. For a script, `lm ask -o json` marks the
result `"abstained": true` ([see both](../cli/lm-reference.md#the-rows-under-the-answer)).

- **Not checked:** a figure stuck to a letter, a hyphen, a slash or a colon (`9999kg`, `9999-10000`, `9999:`), and a number in words
  (*« une centaine »*). Read the rows.
- It catches a figure the model took from an ingested text that reads like an instruction.
- A figure the question wrote but the query did not use is not backed: *"50 cancelled orders?"*
  answered *"yes, 50"* over a count of 26 is withheld.
- A number the query does not compare a column against backs nothing: `LIMIT 500`, `ROUND(…, 2)`,
  `GROUP BY 1`, `WHERE 9999 = 9999`, `current_date = '2025-01-01'`.
- A column the check cannot read backs nothing either: a qualified one (`o.amount_eur`), or one
  inside a function.
- Of a date, only its year backs a figure.
- Not numbers: identifiers (`SO-000004`), dates, list markers. Grouped thousands (`1,250`,
  `312 480`) are one figure. A number quoted from a text cell with its words is a quote, not a claim.
- It cannot see a cell that already holds a false sentence: an answer repeating it passes.

## Disputed rows — a disclosure, not a veto

This one never stops an answer: it adds to one.

A fused entity keeps one value per column; the other sources' values are in its `_conflicts`
ledger. P-1008 is Lyon in the ERP and Villeurbanne in the CRM, so *"GOLD customers in Lyon"* counts
it and *"customers in Villeurbanne"* does not. The answer names such records, per filtered column:

- **counted** — a record the answer counted on a value its sources dispute;
- **not counted** — a record the filter left out although a source holds the filtered value.

```
  disputed — a source disagrees on a value this answer filtered on:
    P-1008  city = 'Villeurbanne'  not counted  t_acme_desk_erp: Lyon · t_acme_desk_crm: Villeurbanne
```

| | |
|---|---|
| **Appears on** | answered and zero-row results; never after a guard refusal or a read failure |
| **Query shapes** | one fused entity view, filtered with `col = 'v'` or `col IN (…)` joined by `AND` |
| **No disclosure for** | `OR`, `NOT`, `<>`, `!=`, `NOT IN`, ranges, `LIKE`, joins, subqueries, `UNION`/`INTERSECT`/`EXCEPT`, `resolution:` entities, a lookup that fails or takes over 5 s |
| **Counted entries** | only when the record demonstrably contributed: never with `HAVING`; on an aggregate-only query, not with `OFFSET`; otherwise not with `LIMIT`, `OFFSET`, `FETCH` or at the 500-row cap |
| **Cap** | 10 entries, not-counted first; `disputedTruncated` says when more exist |
| **Isolation** | your tenant only, read-only |

A missed disclosure is possible; a false one is not. The model's answer text is untouched. Each
door renders it: [`lm ask`](../cli/lm-reference.md#the-rows-under-the-answer), the
[analytic response](../rag/http-api.md#analytic-response-mode-analytic),
[the PWA chat](../apps/pwa.md#chat-ask-your-data-pro).

## What the guards do not see

The value, column and table guards read plain SQL shapes. A column inside a function
(`lower(col) = …`) or a name shared by two tables is not refused. Read the SQL.

## Names the source chose

A column keeps the name its source gave it: `c_bpartner.id`, `Partner Name`, `MONTANT_€`. The
schema card lists every column **quoted**, the generated SQL quotes them, and a refusal names one in
full (`montant_€_ht` stays `montant_€_ht`). Use the name exactly as `lm source schema` lists it.


## Asking for a name, asking for a text

A question pins a value in one of two ways; the SQL under the answer shows which.

| The question says | The SQL | Example |
|---|---|---|
| a name: a category, a status, a code | exact match | *« … de la catégorie Pompes ? »* → `"category_name" = 'Pompes'` (not `Pompes à chaleur`) |
| a text column **contains** a text | anywhere in the value, any case | *« dont la description contient Badu »* → `"description" ILIKE '%Badu%'` |
| both | the name exact, the text searched | *« … de la catégorie Pompes dont la description contient Badu »* |
| a negation | every other row, [empty cells included](#asking-for-what-is-not) | *« qui ne contient pas Badu »* → `("description" NOT ILIKE '%Badu%' OR "description" IS NULL)` |
| another wording | left to the model: it may abstain or miss `BADU` | *« Quels articles mentionnent Badu ? »* names no column and abstains |

- Search wordings name a text column (description, libellé, désignation, nom, texte, intitulé, titre,
  commentaire, or the English words) with *contient*, *inclut*, *mentionne* / *contains*, *includes*,
  *mentions*, or put the text in the column (*« Badu dans la description »*).
- A value named right after *catégorie*, *statut* or *code* (*category*, *status*, *code*) is always
  matched exactly: the hub turns an `ILIKE '%Pompes%'` on it back into `= 'Pompes'`, and the SQL shown
  is the one that ran.
- *« Combien d'articles contient la catégorie Pompes ? »* is not a text search: a category is not a
  text column.

A count that looks too high on a named value: check the SQL for `=` (a name) or `ILIKE` (a search).

## Asking for what is not

*« Combien de clients ne sont pas à Lyon ? »* counts the customer whose city is empty too: they are not in Lyon.

| You ask | The SQL |
|---|---|
| *« Combien de clients ne sont pas à Lyon ? »* | `"ville" IS DISTINCT FROM 'Lyon'` |
| *« Les commandes dont la note ne contient pas pompe »* | `("note" NOT ILIKE '%pompe%' OR "note" IS NULL)` |
| *« Combien de commandes ne sont pas livrées ? »* | `"statut" IS DISTINCT FROM 'LIVREE'`: every other status, and none |
| *« Quels clients n'ont aucune commande ? »* | `"code" NOT IN (SELECT "client" FROM … WHERE "client" IS NOT NULL)`: an order with no customer hides nobody |
| *« Les clients dont la ville est renseignée et n'est pas Lyon »*, *« … d'une autre ville que Lyon »* | the empty cities stay out |

- **The words:** *ne … pas*, *ne … plus*, *non*, *sauf*, *hors*; *not*, *n't*, *except*, *excluding*.
- **A list of values has no empty one:** *« Les 3 villes qui ont le plus de clients, hors Lyon »* ranks cities, so the
  customers without a city stay out.
- **Left as the model wrote it:** a query with a `LEFT JOIN`, a comparison with a number, and a question that already
  qualifies its rows with a word the entity does not declare (*« les commandes ouvertes qui ne sont pas livrées »*). Read
  the SQL.
- **Name the value as the entity declares it.** *"How many orders are not delivered?"* over `LIVREE`: the model may keep
  one status of the four, and that query is refused:

    > I won't run this: the question says what is not, and the query only keeps the rows whose statut is ANNULEE. Ask again with the value to leave out (known: EN_COURS, LIVREE, ANNULEE, FACTUREE).

## Asking which groups do not balance

A question can filter on a total. The hub then asks for one total per group, compared in `HAVING`.

| You ask | The SQL |
|---|---|
| *« Quelles écritures ne sont pas équilibrées ? »* | `GROUP BY "entry" HAVING SUM("debit") <> SUM("credit")` |
| *« … un total des débits différent du total des crédits ? »* | the same |
| *"Which customers have a total amount greater than 1000?"* | `GROUP BY` the customer, `HAVING SUM(…) > 1000` |
| *« Quel est le total des débits des lignes dont le débit est supérieur à 200 ? »* | one sum, the lines filtered in `WHERE` |

- The wording says so: *pas équilibré*, *do not balance*, *unbalanced*, or a *total* / *somme* / *sum* beside a
  comparison (*différent*, *supérieur*, *non nul*, *greater than*).
- A comparison alone (*« un débit différent du crédit »*) compares the values of one line.
- *« Quelles écritures sont déséquilibrées ? »* still abstains. Ask *« … ne sont pas équilibrées ? »* instead.
- The answer may be withheld when the model writes a difference the rows do not hold. The rows and the SQL stay:
  they are the answer.
- Two columns of one name both show: the second is `sum_2`, the third `sum_3`. A name the query already returns is
  skipped.

## Asking for a total over rows that have others

*« Quel est l'encours total des clients qui ont des commandes en cours ? »* One customer has two open orders. Their
credit limit must count once, not twice. When lumnik cannot show that each row counts once, it gives no total:

> I won't run this: it adds or averages 'encours' of 'Client', joined to 'Commande'. Nothing shows that a row of 'Client' meets only one row of 'Commande': the total may count some rows several times. Ask for the list of the rows of 'Client' with their 'encours'. To get the total, bring 'Commande' down to one row per row of 'Client' first, or declare the key of 'Commande' that the join uses.

| The total you ask for | The answer |
|---|---|
| the orders of the GOLD customers | given: an order has one customer |
| the lines, quantity × price of the article | given: a line has one article |
| the credit limits of the customers who have open orders | may be refused: a customer can have several orders |
| the orders of the customers who paid | may be refused: a customer can have several payments |
| anything over two [connector](../connectors/index.md) tables (`t_…`) joined together | usually refused: these tables have no key |

**What to do:**

- **Ask for the list:** *« Quels clients ont des commandes en cours, avec leur encours ? »*
- **You need this total often?** Declare it as a [metric](../apps/metrics.md). Ask then reads the figure.
- **Declare the key.** lumnik knows two: the `match` of an [entity](../entities.md) and the `by` of a metric. A company
  number that is unique, but declared nowhere, is not one.
- **The table comes from a connector?** Make an entity of it, with its key in `match`.

**Good to know:**

- A right total can be refused too. lumnik gives one only when it can show that each row counts once.
- An average follows the same rule. So does an amount you put in the question, *« 100 € par commande livrée »*: the
  message then says "a figure chosen by 'statut' of 'Commande'".
- A count is not checked. *« Combien de commandes ont un paiement ? »* may count an order twice: read the SQL.

## Asking which rows name something that does not exist

A row can name a row of another list that the list does not hold: an order naming a deleted customer, a stop time
naming a removed stop. Ask for it in plain words. The hub keeps the rows whose reference is missing from the other list.

| You ask | The SQL |
|---|---|
| *« Quels horaires citent un arrêt qui n'existe pas ? »* | `… FROM "connector"."v_horaire" r WHERE r."stop_id" IS NOT NULL AND NOT EXISTS (SELECT 1 FROM "connector"."v_arret" x WHERE x."stop_id" = r."stop_id")` |
| *« … un identifiant d'arrêt absent de la liste des arrêts ? »* | the same |
| *"Which stop times name a stop that does not exist?"* | the same |
| *« Quels arrêts ne sont desservis par aucun horaire ? »* | the reverse: the stops no stop time names |

- The wording says so: *n'existe pas*, *inexistant*, *introuvable*, *absent de la liste*, *pas dans la liste*,
  *orphelin*, an *identifiant inconnu*, *does not exist*, an *unknown id*, *orphan*.
- *« statut inconnu »*, *« code postal inconnu »* are values, not missing rows: they read no such rule.
- Both lists must be in the scope. A scope of one table abstains: there is nothing to check the reference against.
- A row with no reference at all is not counted: it names nothing. The SQL says it: `IS NOT NULL`.

## Asking about a date

A date the question writes is a filter, and the column's type decides how:

| The question says | On a date column | On a timestamp column |
|---|---|---|
| a day, *« … le 2026-07-02 »* | `= '2026-07-02'` | the whole day: `>= '2026-07-02' AND < '2026-07-03'` |
| a month, *« … en juillet 2026 »* | `>= '2026-07-01' AND < '2026-08-01'` | the same range |
| a day inside a month, *« … en juillet 2026 après le 4 »* | `>= '2026-07-05' AND < '2026-08-01'` | the same range |
| December, *« … en décembre 2026 après le 15 »* | `>= '2026-12-16' AND < '2027-01-01'` | the same range |
| since a month, *« depuis mars 2026 »* | `>= '2026-03-01'`, and no end | the same |
| after a month, *« après mars 2026 »* | `>= '2026-04-01'`, and no end | the same |
| before a month, *« avant octobre 2026 »* | `< '2026-10-01'`, and no start | the same |
| up to a month, *« jusqu'en juin 2026 »* | `< '2026-07-01'`, June included | the same |
| a day no row holds | no row, with the zero-row caveat — not a refusal | the same |

- Recognised: an ISO date (`2026-07-02`, a time after it allowed), or a month with its year
  (*juillet 2026*, *1er juillet 2026*, *July 2026*, *July 2, 2026*, *the 4th of July 2026*).
- A month written without a day (*juillet 2026*) has its bounds computed by the hub, the turn of the year included.
  *« après le 4 »* moves only the start: the month still ends on its last day.
- **A date open on one side keeps one bound.** The words: *depuis, à partir de, dès, après, avant, jusqu'à*; *since,
  starting, after, before, until, up to, from … onwards*. A query that adds another bound is refused, and the refusal says
  how to ask with both dates:

    > I won't run this: 'since March 2026' has a first day and no last one, and the query bounds the dates otherwise. Ask with both dates: 'from 2026-03-01 to [date]'.

- **Such a bound counts whole days, on a timestamp too.** When the model writes `> '2026-02-28'` or `<= '2026-09-30'`, the
  hub writes `>= '2026-03-01'` or `< '2026-10-01'` before it runs the query; a `BETWEEN` becomes the same two bounds. The
  SQL shows it. A bound at another hour, or at midnight elsewhere than in UTC, is refused.
- **A negation is read too.** `NOT (d >= '2026-03-01')` gives the rows before March: refused for *« depuis mars 2026 »*. So is
  a bound inside `NOT EXISTS`, `NOT IN` or `EXCEPT`, unless the question leaves rows out itself (*« qui n'ont pas commandé
  depuis mars 2026 »*, *« sauf ceux qui… »*).
- *orders from March 2026* are March's: *from* alone opens nothing.
- Left to the model: both sides of one date (*« avant et après mars 2026 »*), and a second date the hub does not read
  (*« depuis le 4 mars jusqu'au 10 juin 2026 »*). Write the year of each date.
- *« avant le 10 »* inside a month is left to the model. Check the end of the range in the SQL.
- Left to the model:
    - `01/07/2026` (first of July or seventh of January?);
    - *hier*, an abbreviated month (*juil. 2026*), a year alone;
    - a code built from a date (`SO-2026-07-02`, `SO/2026-07-02`), asked for by its exact value;
    - a day the calendar does not have (`2026-02-31`).
- A day starts at midnight UTC: Ask reads in UTC whatever zone the hub runs in. An entity's
  [`zone:`](../entities-types.md#the-businesss-day) does not change it.
- The column must carry a date type. A date a source landed as text (a CSV without
  [`parse-date`](../connectors/transformers.md#parse-date-dates-are-31122019)) is compared as text; on an entity, see
  [Dates across sources](../entities-types.md).
- The model may count where you asked for the list (*« Quelles commandes… »* answered with `COUNT(*)`): the range is
  right, the SQL shows the shape.

## Asking for the highest or the latest

A row with no value never comes first. *« La commande la plus chère »* is the highest amount there is, not the order whose
amount is missing, and the lowest is an amount too: the hub adds `NULLS LAST` to every descending order, writes it over a
`NULLS FIRST`, and the SQL shows it. To see the rows with no value, ask for them: *« les commandes sans montant »*. When the
question asks for them first (*« en mettant d'abord celles sans montant »*), a `NULLS FIRST` the model wrote is kept.

## Asking in another unit

The card the model reads says each column's unit after its meaning, `"weight" numeric  -- Poids (kg)`, as it says a
metric measure's and an Entity formula's. The model never converts it: lumnik converts units in one place only, its
[catalogue](../units.md). Measured on `qwen2.5-coder:7b`:

| You ask, over a column in `kg` | What happens |
|---|---|
| *« Quel est le poids total des colis ? »* | `SUM("weight") AS "total (kg)"` |
| *« Quel est le poids total des colis en tonnes ? »* | the same SQL, and *« Le poids total des colis est de 2000 kilogrammes. »* |
| *« Quel est le poids moyen d'un colis en grammes ? »* | the model still writes `AVG("weight") * 1000`: refused, below |

```text
Je n'exécuterai pas cette requête : « weight » est en kg, et elle le convertit avec un facteur qu'elle a écrit. lumnik ne convertit aucune unité dans le chat : posez la question en kg.
```

- **The prompt asks for it, a guard holds it.** A column of a unit the catalogue knows, multiplied or divided by
  one of the catalogue's factors from that unit to another (1000, 0.001, 2.2046, 0.4536, 1.8…), is refused before
  it runs. So is a temperature plus or minus one of its offsets: `+ 273.15` turns °C into K with no factor at all.
- **A unit the tenant defines counts too** ([its own units](../units.md#a-tenants-own-units-specunits)). A column in
  its `tonneau` multiplied by 900, or one in `L` divided by 900, is refused. Each table's unit is read as its owner
  wrote it: in an Entity every tenant shares, `tonneau` is a word.
- **The guard is coarse on purpose.** A number beside such a column that happens to equal a factor is refused too.
  Ask in the column's unit.
- **A unit the hub does not know** (`lots`), or none, is left to the model: there is nothing to check it against.
- **A unit read from each row** (`unit: "{currency}"`) is said as such on the card: « unit read from "currency"
  on each row ».

## A question that follows the previous one

*« Et HAWARD ? »* means nothing on its own. The PWA chat sends the previous question with it, and so
does `lm ask --previous "…"`. The hub rewrites the follow-up as one complete question and answers
**that** through every guard above.

The memory is one sentence — the previous question, never its rows or SQL:

```text
Donne-moi les références dont la description contient Badu.
Et HAWARD ?                                   → Donne-moi les références dont la description contient HAWARD.
Et PENTAIR ?                                  → Donne-moi les références dont la description contient PENTAIR.
Et seulement celles de la catégorie Pompes ?  → Donne-moi les références de la catégorie Pompes dont la description contient PENTAIR.
```

| The follow-up | Effect |
|---|---|
| *« Et X ? »*, *"And X?"* — a bare value | **replaces** a value: HAWARD then PENTAIR searches PENTAIR, never both |
| *« seulement »*, *« uniquement »*, *« parmi elles »*, *"only"*, *"among them"* | **narrows**: the earlier conditions stay, the new one is added |
| *« aussi »*, *« également »*, *"also"*, *"as well"* | **widens**: the new value is accepted beside the old one |
| a complete question | answered as asked |

A value is recognised when it is:

- written in capitals (*HAWARD*);
- written with a digit (*SO-000005*);
- between quotes;
- capitalised inside the sentence (*Pentair*).

All in lower case (as on a phone), it is recognised only when the previous question searched exactly
one text: one word, or a quoted text, ending its clause:

```text
Donne-moi les références dont la description contient badu.
et haward ?    → Donne-moi les références dont la description contient haward.
et pentair ?   → Donne-moi les références dont la description contient pentair.
```

- Words of conversation (*« et alors ? »*, *« Et Ensuite ? »*, *"and then?"*) are never taken as a
  value; a word not on that list is (*« et bof ? »* searches *bof*).
- When in doubt, write the value as the data spells it, or ask in full.

Every other follow-up is written by the model, and the hub checks it before using it. It is refused, not guessed, when:

- a value of your follow-up is not in it exactly as you wrote it (*HAWARD* corrected to *Hayward* would search
  something else);
- it names a value that is in neither sentence (an invented filter);
- it adds a value where *« Et X ? »* should replace one (*contient badu ou haward*);
- it searches a text when neither sentence asked for a text search
  ([above](#asking-for-a-name-asking-for-a-text): that is the asker's call, never the model's);
- the model says the follow-up points at something the previous question does not name.

A follow-up that points at a row of the answer (*« le deuxième »*, *« la première est… »*, *« celui-ci »*, *« ce
client-là »*, *"the second one"*, *"that one"*) is refused before the model is asked: the rows are never remembered.
An ordinal on a noun (*« le mois dernier »*, *« le premier trimestre »*) is not a row.

> I couldn't tie this question to the previous one. Ask it in full, with the value or the name it refers to.

**Do next:** ask the question in full.

The answer comes with the question it answers (`understoodAs`). Read it the way you read the SQL: it is what was
really asked.

A leading address to the chat is removed: *« lumnik, combien de clients ? »*, *« Dis lumnik … »*,
*"Hey lumnik …"* (followed by a comma, a colon or `!`, or after a greeting). *« lumnik a combien de
commandes ? »* keeps lumnik as a value.
