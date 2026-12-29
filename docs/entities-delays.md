# Entities — delays

> A supplier's lead time, a customer's payment delay: two dates of a row, turned into a number of days you can read, filter and
> average.

Start with [Entities](entities.md) for the manifest.

## Declare the delay: `durations` { #a-delay-in-days-durations }

**Ask a lead time as a column of the row.** `durations` turns two dates of a row into a whole number
of days. The entity's view carries it as a column: `lm entity get` shows it, and the chat names it,
filters on it and averages it.

```yaml
--8<-- "docs/apps/demo/entities/97-purchase-lead-time.yaml"
```

- `durations` maps each name to `{ from, to }`, as a metric's
  [durations](apps/metrics-durations.md#the-manifest) do. `open: empty` may be written, so a
  metric's closed duration pastes as is; it changes nothing. Any other `open` is refused.
- `from` and `to` are two different date or timestamp columns the row holds: mapped by a source,
  or looked up by a join.
- The value is `to` minus `from`, in calendar days. It is negative when `to` comes first. A
  timestamp counts as its day in the entity's `zone`. The rule is the metric's:
  [A day, not a moment](apps/metrics-durations.md#a-day-not-a-moment).
- An empty `from` or `to` gives an empty duration. A line not delivered yet has no lead time.
- `columns.delai_livraison` labels and describes it, as any column. The chat reads both.

Run the connector as in [Set it up yourself](apps/metrics-durations.md#set-it-up-yourself), then
apply the entity:

```
$ lm entity apply -f docs/apps/demo/entities/97-purchase-lead-time.yaml
Applied entity "BuyLeadTime" → connector."v_buyleadtime"
$ lm entity get BuyLeadTime
LIGNE  FOURNISSEUR    COMMANDE_LE  PROMIS_LE   RECU_LE               DELAI_LIVRAISON  _CONFLICTS
A-01   Fournisseur A  2026-03-02   2026-03-09  2026-03-09T08:10:00Z  7                {}
A-02   Fournisseur A  2026-03-05   2026-03-12  2026-03-11T14:20:00Z  6                {}
A-03   Fournisseur A  2026-03-16   2026-03-23  2026-03-25T09:45:00Z  9                {}
A-04   Fournisseur A  2026-04-01   2026-04-08  2026-04-09T10:30:00Z  8                {}
A-05   Fournisseur A  2026-04-14   2026-04-21  2026-04-21T07:55:00Z  7                {}
B-01   Fournisseur B  2026-03-03   2026-03-10  2026-03-12T11:00:00Z  9                {}
B-02   Fournisseur B  2026-03-10   2026-03-17  2026-03-31T22:30:00Z  22               {}
B-03   Fournisseur B  2026-03-20   2026-03-27                                         {}
B-04   Fournisseur B  2026-04-02   2026-04-09  2026-04-15T15:10:00Z  13               {}
B-05   Fournisseur B  2026-04-07   2026-04-14                                         {}
B-06   Fournisseur B  2026-04-14   2026-04-21                                         {}
C-01   Fournisseur C  2026-03-04               2026-03-20T13:00:00Z  16               {}
C-02   Fournisseur C  2026-03-06   2026-03-13  2026-03-26T08:40:00Z  20               {}
C-03   Fournisseur C  2026-03-25   2026-03-18  2026-03-30T16:05:00Z  5                {}
C-04   Fournisseur C  2026-04-10   2026-04-17  2026-04-16T12:15:00Z  6                {}
C-05   Fournisseur C  2026-02-20   2026-02-27  2026-03-20T09:00:00Z  28               {}
C-06   Fournisseur C  2026-04-01   2026-04-08  2026-04-10T10:00:00Z  9                {}
```

- B-02 was received at 22:30 UTC on 31 March: 00:30 on 1 April in Paris. 22 days, not 21.
- B-03, B-05 and B-06 are not delivered: no lead time.

### Ask about it in the chat

**lumnik Pro.** The chat reads `delai_livraison` as a number of the row. Played with the
[default model](rag/models.md#which-model-does-what) (`qwen2.5-coder:7b`):

```
$ lm ask --scope buy "Quel est le délai de livraison moyen par fournisseur ?"
The phrased answer stated a figure these rows do not back, so it is withheld. The rows and the SQL below are the answer.
  data as of: 2026-04-28T07:00:00Z (held by acme-buy-purchase-lines/default)

  FOURNISSEUR    DELAI_MOYEN
  Fournisseur A  7.4000000000000000
  Fournisseur B  14.6666666666666667
  Fournisseur C  14.0000000000000000
  3 rows returned

  SQL: SELECT fournisseur, AVG(delai_livraison) AS delai_moyen
FROM (SELECT "ligne", "fournisseur", "commande_le", "promis_le", "recu_le", "delai_livraison" FROM connector."v_buyleadtime") AS "v_buyleadtime"
GROUP BY fournisseur
LIMIT 500
```

- The hub withheld the model's sentence: it stated a figure the rows do not back. The table is the
  answer: 37 days over A's 5 lines, 44 over B's 3 delivered ones, 84 over C's 6.
- `AVG` skips an empty lead time: B's open lines are not counted as 0.

A filter reads it too:

```
$ lm ask --scope buy "Quelles lignes ont un délai de livraison de plus de 20 jours ?"
There are 2 lines with a delivery lead time of more than 20 days. The lines are B-02 and C-05.
  data as of: 2026-04-28T07:00:00Z (held by acme-buy-purchase-lines/default)

  LIGNE
  B-02
  C-05
  2 rows returned

  SQL: SELECT ligne
FROM (SELECT "ligne", "fournisseur", "commande_le", "promis_le", "recu_le", "delai_livraison" FROM connector."v_buyleadtime") AS "v_buyleadtime"
WHERE delai_livraison > 20
LIMIT 500
```

- **The days are read, never counted again.** A query that subtracts the two dates —
  `recu_le::date - commande_le`, `EXTRACT(EPOCH FROM (recu_le - commande_le)) / 86400`,
  `age(recu_le, commande_le)`, in either order — is refused before it runs, and the answer names
  `'delai_livraison'`. Counted again, a reception at 22:30 UTC would fall on another day than the
  entity's zone gives it.

### What else reads it

- **A change of `durations`** (one added, removed or changed) raises no decision itself. The
  processes on the entity decide from the next change of a row.
- **A metric** over the entity does not read it. Declare the metric's own
  [durations](apps/metrics-durations.md), with the same `from` and `to`: it counts the same days.

### An open line stays a metric's

A line still open, counted up to the sources' date, is a metric's `open: coverage`; an entity
refuses it. `98-refused-open-duration.yaml` is the entity above with `open: coverage`:

```
$ lm entity apply -f docs/apps/demo/entities/98-refused-open-duration.yaml
Error: API error 400: durations.delai_livraison.open must be empty: an Entity's duration is empty while its to is empty; open: coverage is a metric's, which counts an open line to the sources' coverage
```

### Its refusals

Each names the duration and its field. Nothing is applied.

```
$ lm entity apply -f lead-time-on-text.yaml
Error: API error 400: durations.delai_livraison.to: fournisseur is a text column; a duration needs a date or a timestamp
$ lm entity apply -f lead-time-without-recu.yaml
Error: API error 400: durations.delai_livraison.to: 'recu_le' is not a column of the entity
```

`lead-time-on-text.yaml` is the entity above with `to: fournisseur`. `lead-time-without-recu.yaml`
drops `recu_le` from the source's `map`: a re-apply that removes a column a duration reads is
refused, and the entity stays as it was.

The others:

- `durations.<name>.from: '…' is computed by the entity; a duration reads two dates the row holds`:
  a formula, a joined metric's value or another duration.
- `durations.<name>: from and to are the same column`.
- `durations.<name>: '…' collides (case-insensitively) with another column of the entity`, or
  `… is a match column`.
- `durations: '…' is not a duration name (…)`: the metric's rule, lower-case letters, digits and
  `_`, from a letter.
- `durations.<name>.from is required`, `must be a string`, `must not be blank`, `must not start or
  end with spaces`.
- `durations.<name>.<key> is not a key of a duration (from, open, to)`; `durations: at most 16
  durations`.

## See also

- [Metrics — a delay in days](apps/metrics-durations.md) — the same delay over many rows, open lines included
