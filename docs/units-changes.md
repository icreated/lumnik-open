# Units — when a unit changes

> A column moves from kg to t, or from EUR to USD. The hub never lets a figure be read under the wrong unit: what it cannot
> convert waits, or is refused, until you say what the new unit means.

| What reads the column | What happens | Your gesture |
|---|---|---|
| a metric, two units that convert (kg, t) | its figure is converted | nothing |
| a metric, two units that do not (EUR, USD) | it waits, invalid | apply it in the new unit |
| an enabled Process on rows | the change is refused, and names it | disable it, change the unit, apply it with new thresholds, enable it |
| a Process on a metric | the change passes, the Process is suspended | apply it again with new thresholds |
| an Export of an entity | suspended: nothing more is delivered | tell the receiver, then apply it again |
| an Export column [in its receiver's unit](apps/exports.md#in-its-receivers-unit), two units that convert | still delivered in that unit | nothing |

Start with [Units](units.md) for what the hub converts.

## Change a column's unit

A metric keeps the unit it declares. When its column moves from `kg` to `t`, a metric in `kg` stays
valid: the hub now converts its figure from `t`. Nothing to apply again, and a Vital on it keeps
its thresholds in `kg`.

A metric whose two units do not convert into each other is not refused: it waits, invalid. That is
how a column moves from `EUR` to `USD` without a figure in one currency ever served under the other.
The two applies may come in either order:

- **The metric first.** Apply it in `USD`. Its answer says `status: invalid` and why: « the measure
  declares USD, and its column amount holds EUR — EUR and USD are two currencies ». Nothing serves
  it. Then apply the Entity in `USD`: its apply compiles the metric, valid.
- **The Entity first.** Apply it in `USD`. The metrics over it still in `EUR` turn invalid, with the
  reason, whatever tenant owns them. Then apply each metric in `USD`: valid.

Between the two applies, a Vital on that metric reads `unknown`: no figure is known.
Once the metric is valid in `USD`, the Vital still reads `unknown` (`policy.invalid`): its
thresholds were written in `EUR`. Apply it again with thresholds in `USD`.

A metric an Entity joins waits the same way. Between the two applies, the Entity reads nothing from
it, whichever comes first, and its own apply is refused with the metric's reason.

A Process's thresholds carry no unit: `montant > 100` was written in the unit `montant` held when
the Process was applied. The hub records it then, for every column its conditions compare. A
formula's `unit` counts as a column's.

- **An enabled Process of your tenant** compares the column: the Entity's apply is refused, 409,
  and names it. Disable it, apply the Entity, apply the Process again with its thresholds in the
  new unit, then enable it.
- **A Process disabled before the change** is refused at its enable, until it is applied again.
- **Another tenant's Process, on a shared Entity:** the hub's apply disables it, and its tenant
  reads why in `lm process list`.
- **Another name of the same unit** (`lb` and `lbs`), or a unit given to a column that had none,
  changes nothing. Changing that unit afterwards does.
- **Two columns compared with each other** (`poids > {poids_max}`) that move together, from kg to
  t, change nothing: the Process holds no number in either unit.
- **A Process applied by an earlier version of the hub** recorded nothing. The Entity's apply still
  judges it if it is enabled; once disabled, its enable is not judged. Apply it again to record its
  units.

```text
Error: API error 409: entity PraLecture would change the unit of a column a row process compares: process pra-window compares montant: written against EUR, now USD — disable it, apply the entity, apply it again with its thresholds in the new unit, then enable it
```

An Export delivering or filtering on the column is suspended, whichever tenant's: nothing more
reaches its receiver until the Export is applied again
([When a unit changes under it](#when-a-unit-changes-under-it)).

### A column joined from a metric

A column an Entity joins from a metric (`joins:`) holds the unit of its measure. A Process
comparing it records that unit. A condition comparing it with another column is judged by it.

- **The metric applied again with that measure in another unit** is judged as an Entity's apply
  is. An enabled Process of your tenant refuses it, 409, and is named. Disable it, apply the
  metric, apply the Process again with its thresholds in the new unit, then enable it.
- **A disabled Process** is refused at its enable, until it is applied again.
- **Another tenant's Process, on a shared metric:** the hub's apply disables it, and its tenant
  reads why in `lm process list`.
- **The Entity joining that column from another measure** moves its unit too: the Entity's apply
  is judged the same way.
- **A Process applied by an earlier version of the hub** recorded no unit for a joined column. The
  metric's apply judges it against the definition it replaces, and records that unit.
- **An Export delivering or filtering on the column** is suspended by the metric's apply, whichever
  tenant's, as by an Entity's.

```text
Error: API error 409: metric pra_echu would change the unit of a column a row process compares: process pra-window compares echu: written against EUR, now USD — disable it, apply the metric, apply it again with its thresholds in the new unit, then enable it
```

### A Process watching a metric

A Process watching a metric compares a measure the same way. Its apply records the unit of each
measure its conditions compare.

- **The metric applied again with that measure in another unit:** the Process's next evaluation
  suspends it, and `lm process list` says why. A period of that metric is not captured either: the
  capture names the Process.
- **Apply the Process again with its thresholds in the new unit:** it watches again at once, from a
  new baseline. It never compares figures across the two units.
- **Nothing moves** for another name of the same unit (`u` and `pcs`), for a unit given to a measure
  that had none (it is recorded then), or for a Process applied by an earlier version of the hub,
  which recorded nothing.

```text
spec.on.metric: watch2212 changed the unit of a column the Process compares: stock: written against u, now kg — apply the Process again with its thresholds in the new unit
```

## An Export and its units { #when-a-unit-changes-under-it }

An Export delivers numbers in the unit their column holds, and its receiver expects that unit. If
an Entity's apply moves the unit of a column an Export delivers or filters on, from `kg` to `t`, the
Export is **suspended**. A column delivered [in its receiver's unit](apps/exports.md#in-its-receivers-unit) is the
exception (below). Nothing more is delivered: no entry, no scheduled run, no run by hand, no
retry. Then you tell the receiver.

- **Your tenant's Export:** the Entity's apply still passes, and its answer names the Export:

    ```text
    warning: export 'carrier-weights' is suspended: the unit of weight changed, from kg to t — apply it again once its receiver expects the new unit
    ```

- **Another tenant's Export, on a shared Entity:** suspended too. Its tenant reads why in `lm export
  list` and in its audit trail:

    ```text
    NAME             SOURCE  SCOPE      DESTINATION  ON  STATE
    carrier-weights  Parcel  logistics  sftp             suspended: the unit of weight changed, from kg to t — apply it again
    ```

- **Only applying the Export again releases it.** `lm export resume` and a run by hand are refused,
  because neither changes what the Export delivers:

    ```text
    Error: API error 409: export 'carrier-weights' is suspended: the unit of weight changed, from kg to t — apply it again once its receiver expects the new unit
    ```

- **A column the Entity joins from a metric** (`joins:`) holds the unit of its measure. The metric
  applied again with that measure in another unit suspends the Export the same way, and so does the
  Entity joining the column from another measure. The metric's answer names your tenant's Export:

    ```text
    warning: export 'euj-out' is suspended: the unit of echu changed, from EUR to USD — apply it again once its receiver expects the new unit
    ```

- **No number moves:** the same unit, another name of it (`lb` and `lbs`), or a unit given to a
  column that had none.
- **A column delivered in its receiver's unit** stays delivered in it when the hub still converts
  the column's new unit: from `kg` to `t`, the receiver still gets `lb`, and the Export runs on. A
  move it cannot convert suspends it as any: `kg` to `m`, or the unit dropped. A column the Export
  filters on is judged as any, since the filter's values are written in the column's unit.
- **An Entity deleted, then applied again:** its Exports stay, but the hub has no earlier definition
  to compare units with. Every Export over it is suspended, whatever it delivers. The same happens
  when the stored definition is one the hub cannot read:

    ```text
    warning: export 'carrier-weights' is suspended: entity Parcel was applied with no stored definition to compare its units with (deleted before, or one this hub cannot read) — apply it again once its receiver expects the new unit
    ```

- **A run already started** waits for the Entity's apply before it reads its data, then delivers
  nothing. Its reason is the suspension, or, when the Export was applied again meanwhile:

    ```text
    entity Parcel was applied while this run started: run it again
    ```

- **An Export of a metric is not suspended:** it delivers the metric's figures, in the unit the metric
  declares. When its column moves to another unit, the hub converts the figure into it, or the metric
  itself waits, invalid ([Change a column's unit](#change-a-columns-unit)).
