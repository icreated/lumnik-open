# When Ask refuses — and what to do

!!! info "lumnik Pro"
    `lm ask`, the TUI's `:ask` and the PWA's Chat need the AI. On lumnik Open, or with the AI off,
    `lm ask` says so: `this hub's build has no Ask` on Open, `this hub has the AI switched off` with the AI off.

`lm ask` turns a question into SQL and runs it, read-only, in one scope. One rule decides every
case below: **a refusal is better than a confident wrong answer.** A refusal costs you a retry. A
wrong "there are none" costs a business decision.

The rules in full, for an auditor: [Ask — the rules, in detail](ask-rules.md).

## Read an answer

```
$ lm ask --scope desk "Combien de clients GOLD sont à Lyon ?"
2
  data as of: 2026-12-11T17:47:35.535303Z (held by acme-desk-crm/default)

  disputed — a source disagrees on a value this answer filtered on:
    P-1008  city = 'Lyon'  counted  t_acme_desk_erp: Lyon · t_acme_desk_crm: Villeurbanne

  COUNT
  2
  1 row returned

  SQL: SELECT COUNT(*) FROM (SELECT "code", "name", "city", "segment", "credit_limit", "email" FROM connector."v_acmecustomer") AS "v_acmecustomer" WHERE "segment" = 'GOLD' AND "city" = 'Lyon'
LIMIT 500

  try: lm conflicts list  — where this scope has source conflicts or lookup ambiguities, row by row
```

| Line | Tells you |
|---|---|
| the first line | the answer: a figure, or a sentence written from the rows below |
| `data as of` | what the oldest source of the rows the query read attests (the newest file a run read, or a run's start for a database): the answer is as fresh as that ([the rule](../apps/metrics.md#what-data-as-of-tells-you)). The parenthesis names that source to an integrator who holds every scope of its connector; anyone else reads `(oldest source)` ([which source](../apps/metrics.md#which-source-holds-the-date)) |
| `disputed` | a record counted on a value its sources disagree on: here, P-1008 is Lyon in the ERP and Villeurbanne in the CRM |
| `metric` | the answer read a declared [metric](../apps/metrics.md): its title, how each measure read is computed, and its unit, all from the manifest |
| the rows | what the query returned. Always shown |
| `SQL` | the query that ran. **Read it**: it is what was really asked |

## You see → it means → you do

| You see | It means | Do this |
|---|---|---|
| `Error: API error 409: no schema discovered for scope '…' — apply an entity or run discovery first`, then `  hint: lm entity apply registers a schema for the scope; ask again after it lands` | Ask knows no table in this scope yet | Run a connector of that scope, or apply an entity. Then `lm source rediscover --scope <tag>` |
| *I have no data declared for this scope yet…* | the scope exists, with no table | Same |
| *I can't answer that from the data available for this scope — the question doesn't map to the declared schema.* | the question names nothing the scope holds | Rephrase with the words of the columns: `lm source schema --scope <tag>` lists them |
| *… not a declared value of segment (known: GOLD, SILVER, BRONZE)* | you asked about a value the entity does not declare | A typo: ask again. A real value: add it to the entity's `values`, re-apply |
| *… the query only keeps the rows whose statut is ANNULEE…* | you asked for what is *not* something, and the query kept one other value | Ask again with the value to leave out, as the message lists it ([what is not](ask-rules.md#asking-for-what-is-not)) |
| *… the total may count some rows several times…* | a customer with two orders could count twice | Ask for the list with the figure, or declare the total as a [metric](../apps/metrics.md) ([why](ask-rules.md#asking-for-a-total-over-rows-that-have-others)) |
| *… not a label of abc_class (known: A, B, C)* | you asked about a class the metric does not have | Ask again with a label it lists (`A`, not `a`). Another class: change the metric's `across` labels, re-apply the metric |
| *… not a declared column of this scope* | the question needs a column nobody declared | Add it to the entity, or ask with an existing column |
| *… not a table in this scope* | the answer would read a table outside the selected scope | Ask in that scope, or add this scope to the connector |
| *I couldn't translate that into a safe query.* | the model wrote something that is not one plain read | Ask a simpler question |
| *The query returned no rows. That can mean there are genuinely none…* | zero rows. Maybe none exist; maybe the query missed the question | Read the SQL before saying "there are none" |
| *The query returned 0 or no value. That may be the true answer…* | a count of 0, or a total with no value. The same doubt | Same |
| *… is a declared metric that already holds its figures in one row: counting that row does not count the records…* | the query counted the rows of a [metric](../apps/metrics.md) with no `by`. That metric is one row: counting that row does not count the records | Ask for the measure the message names: "What is open_orders?" |
| No `metric` line, though the SQL reads a [metric](../apps/metrics.md) | the answer is not the metric's own figures, as the metric holds them: the chat computed something else (a share, a total, a count of the metric's rows), mixed in another table, or showed the metric's keys without a measure. See [There is no line](../apps/metrics.md#there-is-no-line) | Read the SQL. For the metric's own figure, ask for the measure as it is |
| `metric: <name> (disputed)`, with no definition and no unit | when the answer holds a value, a disputed metric the query read is always named, even when its line cannot cite a measure: the answer did not show the metric's figure as it is, or the hub could not check it. Rows behind the metric may have sources that disagree | Read the SQL, and the conflicts the answer points to. Ask again for the measure as it is; if the line stays, `lm metric list` shows whether the metric is still valid |
| *That filter matches N rows, so the question has no single answer…* | a name shared by several records | Ask again with the code the message lists |
| *The answer summarises the first 48 of the 312 rows returned.* | the sentence is written from a sample; every row is still printed | For an exact figure, ask for the count |
| *The SQL query stops at 500 rows: there may be more.* | the result was cut at the query's limit, 500 at most | Narrow the question |
| *The phrased answer stated a figure these rows do not back, so it is withheld.* | the model wrote a number the rows do not support | The rows and the SQL are the answer |
| *I understood that you are looking for what lies near Lyon. A radius is missing…* | the question lacks a radius, a period, a metric or a threshold. Ask does not choose one | Send one of the questions it offers, with the brackets filled in |
| *I couldn't tie this question to the previous one…* | a follow-up lumnik could not resolve | Ask the question in full |
| *I couldn't run that query — the database refused it* | the query failed | Read the SQL; if it names a missing table, `lm source rediscover --scope <tag>` |

An answer is in the language of `--lang`, else of your terminal's locale (`LC_ALL`, then
`LC_MESSAGES`, then `LANG`; `en_US` above). With none of them set, the answer follows the
question's language. The hub's own sentences follow the same language.

## A zero-row answer is not a "no"

```
$ lm ask --scope desk "Quels clients sont à Villeurbanne ?"
The query returned no rows. That can mean there are genuinely none, or that the query did not capture your question — verify the SQL before reporting that there are none.
  data as of: 2026-12-11T17:47:35.535303Z (held by acme-desk-crm/default)

  disputed — a source disagrees on a value this answer filtered on:
    P-1008  city = 'Villeurbanne'  not counted  t_acme_desk_erp: Lyon · t_acme_desk_crm: Villeurbanne

  no rows returned

  SQL: SELECT "name" FROM (SELECT "code", "name", "city", "segment", "credit_limit", "email" FROM connector."v_acmecustomer") AS "v_acmecustomer" WHERE "city" = 'Villeurbanne'
LIMIT 500

  try: lm conflicts list  — where this scope has source conflicts or lookup ambiguities, row by row
```

No customer reads Villeurbanne in the fused view. But the CRM places P-1008 there: `not counted`
says so. The disagreement is yours to settle: `lm conflicts list` lists every one.

## Ask questions that work

- **Use the words of the data.** *« Quels articles sont en rupture de stock ? »* is declined: no
  column says "rupture". *« Quels articles ont une quantité à zéro ? »* names the column, and works.
- **A name or a text.** *« de la catégorie Pompes »* matches the name exactly. *« dont la
  description contient Badu »* searches the text. Check which one the SQL used: `=` or `ILIKE`.
- **Dates:** write `2026-07-02`, or a month with its year: *juillet 2026*. `01/07/2026` is
  ambiguous and left to the model. The day is read in UTC, even on an entity that declares a
  `zone:`.
- **Say how much.** *« autour de Lyon »*, *« récentes »*, *« meilleurs »* or *« faible »* alone are
  not answered. Give a radius and coordinates, a date, the column to rank by, or a number.
- **An identifier:** a terse lookup such as `status SO-000004` works when the identifier column
  declares an `example` in the entity.

## A question that follows the previous one

Pass the previous question with `--previous`. The PWA's Chat does it for you:

```
$ lm ask --scope desk --previous "Combien de clients GOLD sont à Lyon ?" "Et à Paris ?"
The query returned 0 or no value. That may be the true answer, or the query did not capture your question — verify the SQL before relying on it.
  understood as: Combien de clients GOLD sont à Paris ?
  data as of: 2026-12-11T17:47:35.535303Z (held by acme-desk-crm/default)

  COUNT
  0
  1 row returned

  SQL: SELECT COUNT(*) FROM (SELECT "code", "name", "city", "segment", "credit_limit", "email" FROM connector."v_acmecustomer") AS "v_acmecustomer" WHERE "segment" = 'GOLD' AND "city" = 'Paris'
LIMIT 500
```

- `understood as` is the question really answered. Read it before trusting the figure.
- A count of 0 comes with this doubt, not as "there are none". Some counts are not checked: before
  you trust a 0, read its SQL.
- *« Et X ? »* replaces a value; *« seulement … »* narrows; *« aussi … »* widens.
- Only the previous **question** is remembered, never its rows: *« le deuxième »* is refused.
- How a follow-up is resolved, case by case:
  [the rules](ask-rules.md#a-question-that-follows-the-previous-one).

## When an answer looks wrong

The guards lower the odds of a wrong answer. They do not remove it.

1. **Read the SQL** that came with the answer.
2. **Fix the grounding:** a value or a column Ask should have known goes into the entity manifest;
   re-apply it. `lm source rediscover --scope <tag>` refreshes what Ask knows.
3. **Ask again:** the same question gives a SQL you can compare.
4. **Report it** to contact@lumnik.fr, with the question, the SQL and the scope.

## See also

- [Ask — the rules, in detail](ask-rules.md): every stage and every refusal.
- [Reading a run](ingestion-honesty.md): the same principle on the way in.
- [Scopes](../rag/scopes.md): the boundary every question stays in.
