# Units

> A number means little without its unit. The hub knows a list of units. It recognises them,
> says when one looks mistyped or can be read two ways, and says when a unit contradicts what
> reads it. It converts where a manifest says a unit changes: an Entity, where each source says
> the unit it writes; a metric measure, which says the unit of its figure; an Export column, in
> the unit its receiver expects. A tenant's display shows figures in other units, and stores
> nothing.

## What the hub does with a unit

These units are looked up in the list below when a manifest is applied:

- the `unit` of an Entity column;
- the `unit` of an Entity formula;
- the `unit` of a Metric measure;
- the `unit` of a `periods` formula.

What happens next:

- **The unit is stored as written.** `m3/h` stays `m3/h`.
- **Two units are compared by their meaning.** `m3/h` and `m³/h` are one unit, so are `€` and
  `EUR`, `u` and `pièces`, `jours` and `d`. A formula may add `m3/h` to `m³/h`. A near miss is
  not its unit: `Kg` is not `kg`.
- **A near miss is warned about.** For example `Kg` instead of `kg`, or `M3/h` instead of `m³/h`.
  A space that does not show as one (a no-break one, two in a row, one at an edge) adds « (mind
  the spaces) »: `kg ` is `kg` but for its space.
- **A symbol that reads several ways is warned about, in any case.** For example `gal`, `Gal` or
  `GAL`: a US or a UK gallon. `Kb` and `KB` read as `kb`: a kilobyte or a kilobit.
- **Case tells milli from mega, so there the hub suggests nothing.** It names the readings
  instead: `mw` reads « MW or mW », `MG/L` « mg/L or Mg/L ». A suggestion would be 10⁶ to 10⁹
  times off once followed. One letter gets no suggestion either: `T` is a tesla, `k` a
  thousand.
- **A warning never refuses the manifest.** The apply is done, and `lm` exits with 0.
- **A unit the hub does not know says nothing.** For example `lots` or `pièces/semaine`. It is
  legitimate: it is compared as written, and never converted.
- **A unit read from the row** (`unit: "{column}"`) says nothing either. The column's name is
  no unit, and the values it holds are not read at apply.

Each warning is printed on its own `warning:` line, on stderr. It names the manifest's key, then
what the hub read:

```text
warning: spec.measures.weight.unit: unit "Kg" is not one the hub knows; did you mean "kg"? It is compared as written and will never be converted.
```

Fix the unit in the manifest and apply it again: the warning is gone.

## What the hub converts

An Entity's source may say the unit it writes each column in. The Entity's view then converts
that source's value into the column's unit, before it fuses the sources:

- One source weighs in `lb`, another in `kg`: the view holds `kg`, whichever source a row comes
  from ([Two sources, two units](entities.md#two-sources-two-units-units)).
- A sensor gives its unit in each row: the view reads that unit, row by row.
- A quantity typed with its unit in one cell, `12,5 kg`: split it at the door with
  [`parse-quantity`](connectors/transformers.md#parse-quantity-a-number-and-its-unit-in-one-cell-125-kg),
  then the view reads the unit column row by row. No script.
- Everything that reads the view reads one unit per column: the fusion and `_conflicts`, a
  reading before (`previous`), a formula, a metric, a process, the chat.
- The source table keeps what the source wrote. Only the view converts.
- The view does not round the converted value: `150 lb` is `68.0388555 kg`. A display rounds
  it.

### A measure in another unit

A Metric measure's `unit` is the unit of its figure. When its column holds another unit of the
same kind, the hub converts the figure:

```yaml
  measures:
    tonnes: { sum: weight, unit: t }     # weight holds kg: 1500 + 500 kg is 2 t
    warmth: { avg: temp, unit: °F }      # temp holds °C: 25 °C on average is 77 °F
```

- **The result is converted, not the column.** The expression is computed in the column's unit,
  then its result is converted. A number written in the expression is in the column's unit, as in
  a `where` and a Process threshold.
- **`sum`, `avg`, `min` and `max` convert,** a temperature's offset included.
- **A `sum` of temperatures does not.** `°C` and `°F` do not start at the same zero, so a sum in
  one is no sum in the other.
- **A unit read from each row** (`unit: "{column}"`) converts when a `where` holds it to one unit
  the hub knows.
- **An expression with arithmetic** (`weight * price`, `weight * 0.001`) holds no unit the hub
  can read. The measure's unit is taken as written: that is how a formula converts by hand.
- **Its definition says so:** `sum(weight) converted from kg to t`. That is what the chat cites,
  and what a Process watching the metric compares: a figure a unit moved starts a new baseline.

An Export may convert a column into the unit its receiver expects
([In its receiver's unit](apps/exports.md#in-its-receivers-unit)). A Process and a Vital convert
nothing: they read the unit of what they compare, and warn when theirs contradicts it.

## Two units the hub knows, that differ

A Process and a Vital compare numbers as they are. So when two units the hub knows differ — `t` and
`kg`, `°F` and `°C`, `USD` and `EUR` — they would judge one unit under another's label. A metric
measure converts, unless the two units do not convert into each other. The hub does not let any of
them serve a figure under the wrong label:

| Where | What happens |
|---|---|
| A Metric measure declares a known unit that its column's unit does not convert into: another kind, another currency, or a temperature under a `sum` | the metric is stored **invalid**, served by nothing, until they agree |
| A Process condition compares two columns of known, different units | the apply is **refused** |
| A Vital's `spec.unit` is a known unit its measure does not hold | the apply is **refused**; a stored vital whose metric moved reads « the rule no longer fits » |

```text
Error: API error 400: when: 'temp_c>{temp_f}' compares temp_c (°C) with temp_f (°F); the hub converts no condition: compare two columns of one unit
```

A metric that waits says why in its answer:

```text
Applied metric "stock" (definition version 2), stored invalid: spec.measures.length.unit: the measure declares m, and its column weight holds kg — kg is a mass and m a length: one cannot become the other; the metric waits, invalid, until they agree
```

### Change a column's unit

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
([When a unit changes under it](apps/exports.md#when-a-unit-changes-under-it)).

#### A column joined from a metric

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

#### A Process watching a metric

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

## What the hub warns about

The hub reads the units it knows against what reads them, and warns about what it can see but not
judge. A warning never refuses: the apply is done. Each warning names the manifest's key, says what
the hub does, and the gesture that fixes it. The hub sees only the units that are declared: a
column with no `unit` says nothing.

### A measure in a unit the hub does not know

A measure declares `u`, and its column holds `lots`: two names the hub cannot compare. The warning
names both. Declare the measure in its column's unit if they are one thing.

### A unit read from each row, and held to none

The column's unit is `unit: "{column}"`: each row says its own. A `sum`, an `avg`, a `min` or a
`max` over it then mixes the units:

```text
warning: spec.measures.c.sum: chlore's unit is read from each row (chlore_unite), and a sum adds the numbers whatever their unit. Pin it with where: [chlore_unite=…], or add chlore_unite to by. Or let the Entity convert it: one unit in columns.chlore.unit, each source's in its units.
```

Hold the unit to one value with `where: [chlore_unite=mg/L]`, on the metric or on the measure.
Or group by it, `by: [chlore_unite]`: each group then has one unit.

A unit the hub knows that you hold it to is then the figure's unit, and the rules above judge it.
With `where: [chlore_unite=g/L]` and `unit: mg/L`, the metric converts its figure from `g/L` to
`mg/L`. A Process condition
`free_chlorine_unit=g/L` beside `free_chlorine<{chlorine_min}` (mg/L) is refused. A value the hub
does not know, such as a code as your ERP writes it, only holds the unit to one value.

A Process condition reads the column the same way:

```text
warning: when: 'free_chlorine<{chlorine_min}' compares free_chlorine as a number, whatever its unit, read from each row (free_chlorine_unit). Add the condition free_chlorine_unit=mg/L. Or let the Entity convert it: one unit in columns.free_chlorine.unit, each source's in its units.
```

The warning names the other side's unit when it declares one, here `chlorine_min` in `mg/L`. Add
the condition to the same `when`. The Process then judges the readings in `mg/L` only. A reading
in another unit is not judged by it.

### A sum of temperatures

`°C` and `°F` read a temperature, and `0 °C` is not « no temperature ». A `sum` of readings means
nothing. `K` starts at absolute zero, so the hub says nothing of it:

```text
warning: spec.measures.t.sum: °C has no « none » at its zero: a sum of readings means nothing. avg, min and max do.
```

Use `avg`, `min` or `max`.

### Two columns of units the hub does not know, in one condition

When one of them is no unit of the list, the warning says the numbers are compared as they are.
Compare two columns of one unit.

### A vital read in a unit the hub cannot judge

A Vital may say which unit its thresholds are written in, `unit:` in its `spec`. When that unit or
the measure's is not one the hub knows, or the measure has none (a count), the warning says the
thresholds are compared with the measure's number:

```text
warning: spec.unit: the vital reads %, and the measure holds no unit. The thresholds are compared with the measure's number.
```

### A unit written for a column joined from a metric

A joined column holds its measure's unit. A `unit` the Entity writes for it in `columns:` is not
read, by a Process or by an Export. When it names another unit, or the measure has none, the
Entity's apply says so:

```text
warning: columns.echu.unit: USD, but echu is joined from measure echu of metric pra_echu, in EUR: the column holds EUR — remove the unit, or write EUR
```

### Where the warnings show

- `lm entity apply`, `lm metric apply`, `lm process apply` and `lm vital apply` print each one on
  its own `warning:` line, on stderr. `lm` exits with 0.
- Under `-o json`, they are the answer's `warnings`.

## How a tenant reads figures — `kind: Units`

A tenant says once how its people read figures: the locale numbers are written in, a unit system,
and a unit for a dimension when it wants another one.

```yaml
apiVersion: apps.lumnik.io/v1
kind: Units
metadata:
  name: us-office
spec:
  display:
    locale: en-US          # 1,200.5 — fr-FR writes 1 200,5; en-us reads as en-US
    system: us             # metric, us or uk; left out, every figure stays as stored
    length: mi             # a dimension, the unit it is shown in
    mass: lb
```

- **The display is presentation only.** Nothing stored, recomputed or compared reads it. Changing
  it moves no threshold and no figure. A currency is never converted; a count and a ratio have no unit to pick.
- **One per tenant.** Its name is a label: applying another name replaces it.
- **`lm units apply -f` applies it, `lm units rm` deletes it.** An integrator does, and on a hub
  serving several tenants `lm_superadmin`, as for every manifest a tenant owns. Over HTTP:
  `POST /api/units/apply` and `DELETE /api/units`.
- **Without one**, a tenant reads the hub's shared one, applied from `hubadmin`, else the default:
  numbers in `fr-FR`, every figure as stored.
- **Without a `system`**, every figure stays in the unit it is stored in. `metric` is not that: it is
  a choice, which converts, as `us` and `uk` do. A display that changes only the locale changes no
  unit.
- **Refused at apply,** `400`: a locale the hub does not write numbers for, a system other than the
  three, a unit the hub does not know, and a unit of another dimension than the one it is named for:

    ```json
    {"error": "spec.display.length: a unit of a mass, not of a length"}
    ```

`lm units get` shows it, over `GET /api/units`. A user bound to a scope is refused. The PWA reads it
for every user.

```text
$ lm units get
NAME       LOCALE  SYSTEM  UNITS               SOURCE  REVISION
us-office  en-US   us      length=mi, mass=lb  own     2
```

`SOURCE` says whose display it is: the tenant's `own`, the hub's `shared` one, or the `default`,
which has no name and keeps every figure `as stored`. A display this hub no longer reads is passed
over: the tenant reads the shared one, else the default.

### What a system shows

A `system` shows each unit in its counterpart of the same order of magnitude. A unit already in the
system stays, and so does one with no counterpart. A dimension the display names wins: with
`length: km`, every length is in km, whatever the system.

| System | Shown |
|---|---|
| `us` | m→ft, km→mi, cm and mm→in, kg→lb, g→oz av, t→short ton, L→US gal, mL→US fl oz, °C and K→°F, km/h→mph, bar and kPa→psi, m²→ft², ha→acre |
| `uk` | as `us`, except L→UK gal and t→long ton; mL stays mL |
| `metric` | ft and yd→m, mi→km, in→cm, lb→kg, oz av→g, short and long ton→t, °F→°C, US and UK gal→L, US fl oz→mL, mph→km/h, psi→bar, ft²→m², acre→ha |

The hub computes a figure exactly, then rounds it once, to the significant digits of the stored
value, at least 3 and at most 6: `12.5 kg` is `27.6 lb`, `2000 kg` is `4409 lb`, an average written
with 17 digits keeps 6.

A temperature in °C, °F or K moves only when it is a reading: a metric's average, minimum or
maximum of one column. A gap between two readings, or a sum of them, stays as stored: 10 °C apart is
18 °F apart, not 50 °F.

### Where figures are shown converted

A figure the display converts is shown in the unit shown. The figure as stored stays at hand.

- **The PWA** shows it with the unit shown, and the value as stored, with its unit, in the tooltip:
  a metric's groups, a search hit, a record, a view and one record of a view. It writes every
  number and date in the display's `locale`, and in `fr-FR` without one. Its words stay French,
  and each date keeps its own time zone.
- **`lm`** prints it in the unit shown, and says so under the table: `lm metric get`,
  `lm entity get` and `lm view` (a list or one record), and in the TUI the entities, the search
  hits and the views. `-o json` and `-o yaml` keep the stored figures, beside the display's.

Two warehouses' stock, stored in kg and °C, read under `system: us`:

```text
$ lm metric get scenario_useu_stock_a
Stock des deux entrepôts

SKU    ON_HAND     WARMEST_ROOM  _DISPUTED
P-100  4850.55 lb  -2.00000 °F   0
P-200  3306.94 lb  -5.80 °F      0
P-300  1984.16 lb  0.50 °F       0
P-400              -4.00 °F      0

  on_hand: lb (stored in kg)
  warmest_room: °F (stored in °C)
  figures in the tenant's display (lm units get); -o json keeps the stored ones
  on_hand = sum(on_hand_weight), by sku
  warmest_room = max(cold_room), by sku
  data as of: 2026-12-16T21:38:15Z (held by scenario-useu-dallas-a/default)
```

A figure keeps the stored one's digits, 3 to 6: P-100's warmest room is stored as
-18.8888888888888889 °C, so it reads `-2.00000 °F`. P-400's weight is unknown: one line read
`300 Lb`, a unit the hub does not know, and no figure is guessed.

What stays as stored, in the PWA and in `lm`:

- A currency, a unit the hub does not know, and a value that is not a number, such as `12,5`.
- A decision. Its value, threshold and margin were compared in the unit it holds, and its
  explanation cites those figures.
- In °C, °F or K, anything but a reading. A reading is a metric's average, minimum or maximum of
  one column, or a column the row holds: mapped by a source, looked up through a join, or kept as a
  previous reading. A formula, a sum and a figure joined from a metric stay as stored.
- A periods entry's days, bounds and coverage, and where an Entity joins them: they are the
  window's length and edges, not figures.
- Any value the display does not move keeps its stored unit. A unit read from each row is that
  row's.

#### In the API

Each answer keeps its figures and units as stored. The display adds the figures it moves beside
them, and adds nothing when it moves none:

- **A metric,** `GET /api/metrics/{name}`: a `display` block, beside `rows` and `definition`. It
  holds each column the display moves, with the unit shown, and the rows in the same order, each
  with the figures of those columns only.
- **A search hit,** `GET /api/search`: a `display` key, beside `fields` and the answer's
  `fieldUnits`. The moved fields are under `values`, the unit each is shown in under `units`. A
  unit read from each row is read from the hit's own fields.
- **An Entity's rows,** `GET /api/entities/{name}`: a `_display` key per row, of the same shape. A
  column joined from a metric moves in its measure's unit. No source may map a column to
  `_display`.
- **A view,** `POST /api/views/render`, over an Entity or a metric: each column says the unit it is
  stored in, under `unit`, and each row gets a `_display` key, by the rules of the Entity's read or
  of the metric's. A unit read from each row moves only when the view shows the column it is read
  from.
- **One record of a view,** `POST /api/views/detail`: each field says the unit it is stored in,
  under `unit`, and gets a `display` key, `{value, unit}`, when the display moves it. For a unit
  read from each row, the field says its row's: `g/L`, never `{chlore_unite}`.

## A tenant's own units — `spec.units`

A tenant that counts in a unit of its trade names it in its `kind: Units`, as a factor of a unit
the hub knows:

```yaml
apiVersion: apps.lumnik.io/v1
kind: Units
metadata:
  name: cellar
spec:
  units:
    tonneau: { is: 900 L, aliases: [tonneaux] }
    barrique: { is: 225 L }
```

- **A factor of a unit the hub knows.** `is` is a number, a space, then a unit of
  [the list](#the-units-the-hub-knows). The new unit measures what that one measures: a `tonneau` is
  a volume. A unit whose zero is shifted (`°C`, `°F`), a currency, and another unit of the manifest
  are refused as a base.
- **Names of its own.** A name or an alias the hub already reads is refused: a unit of the list, a
  symbol that reads several ways, or one that differs from a unit only by its case. `L` stays the
  litre. A name is a letter, then letters, digits and `. _ / -`, at most 32.
- **Its Entities read them.** A source may say it writes `tonneau`, or give `tonneau` row by row; the
  view converts it into the column's unit as it converts a unit of the list. A column may be held in
  `tonneau` too. A row that wrote `tonneau` before the unit was named holds no value until the
  `kind: Units` apply that names it. From then on, the row converts. The Entity is not applied
  again.
- **What was computed before is computed again.** A stored metric over such an Entity, or over an Entity that reads
  it, gives no figure for the time of one computation, a minute or so, and a vital over it is `unknown`: the old figure is
  not said again. A process reads every row again, and decides on those that now meet its condition. It takes a row it
  had already seen without a value when it started as it is, with no decision. A row an export has sent is not sent
  again until it changes.
- **The tenant's only.** In another tenant's Entity, `tonneau` is a unit the hub does not know. An
  Entity every tenant shares reads the list only, and the shared `kind: Units`, applied from
  `hubadmin`, defines no units.
- **Kept once applied.** A unit is never redefined nor removed: an apply that leaves one out or
  changes it is refused, `409`, and so is a delete of the manifest. A new name is always free. Data
  written in `tonneau` keeps its meaning, even if a later version of the hub's list comes to read
  the name.

    ```json
    {"error": "spec.units.tonneau: a unit once applied keeps its name and definition; apply it again as it was"}
    ```

- **`spec.display` is optional** when the manifest defines units.
- **Read wherever the tenant writes a unit.** Its metrics, vitals, processes and exports may name
  `tonneau`. So may its `parse-quantity` hooks: `12 tonneaux` is 12 of its `tonneau`. Its display may
  show volumes in it: `display: { volume: tonneau }`.
- **The chat does not convert into it either.** A query that multiplies a figure in `tonneau` by 900
  to give litres is refused, as one that turns kg into t is.

## Names are exact

- **Case matters.** `mm` is a millimetre and `Mm` is not in the list. Case is set aside only to
  suggest a unit, never to accept one.
- **Each unit has one symbol and may have aliases.** `m3/h` is an alias of `m³/h`, and `jours` is
  an alias of `d`.
- **The aliases are French and English.** That is the vocabulary shipped with the hub, not a
  rule.
- **`µ` and `μ` name one unit.** The micro sign (U+00B5) and the Greek letter mu (U+03BC) look the
  same: `µm` and `μm` are both the micrometre.

## The units the hub knows

**Currencies:** every ISO 4217 code is a unit, and `€` is `EUR`. Two currencies never convert
into each other: see [Several currencies](#several-currencies).

**Other units**, then the symbols the hub warns about because they read several ways:

<!-- units:begin -->
| Measures | Base | Other units |
|---|---|---|
| length | `m` | `mm`, `cm`, `km`, `µm` (`um`, `μm`), `in`, `ft`, `yd`, `mi`, `nmi` |
| mass | `kg` | `g`, `mg`, `µg` (`ug`, `μg`), `t` (`tonne`), `lb` (`lbs`), `oz av`, `short ton`, `long ton` |
| temperature | `K` | `°C` (`degC`, `℃`, `ºC`), `°F` (`degF`, `℉`, `ºF`) |
| volume | `m³` (`m3`) | `L` (`l`), `mL` (`ml`), `cL` (`cl`), `hL` (`hl`), `US gal`, `UK gal`, `US fl oz` |
| area | `m²` (`m2`) | `km²` (`km2`), `ha`, `ft²` (`ft2`), `acre` |
| pressure | `Pa` | `hPa`, `kPa`, `MPa`, `bar`, `mbar`, `psi`, `atm` |
| duration | `s` | `ms`, `min`, `h`, `d` (`day`, `days`, `j`, `jour`, `jours`), `wk` (`week`, `weeks`, `semaine`, `semaines`) |
| flow | `m³/s` (`m3/s`) | `m³/h` (`m3/h`), `L/s`, `L/min`, `L/h` |
| concentration | `kg/m³` (`kg/m3`) | `g/L`, `mg/L` (`mg/l`), `µg/m³` (`ug/m3`, `μg/m³`) |
| speed | `m/s` | `km/h`, `mph`, `kn` |
| energy | `J` | `cal`, `kcal`, `kJ`, `MJ`, `Wh`, `kWh`, `MWh` |
| power | `W` | `kW`, `MW` |
| data | `B` | `kB`, `MB`, `GB`, `TB`, `KiB`, `MiB`, `GiB`, `TiB` |
| ratio | `1` | `%`, `‰`, `ppm`, `ppb` |
| count | `pcs` (`u`, `pièce`, `pièces`, `piece`, `pieces`) | — |

| Written | Reads as |
|---|---|
| `gal` | US gal or UK gal |
| `fl oz` | US fl oz or a UK fluid ounce |
| `oz` | oz av (mass) or US fl oz (volume) |
| `ton` | t (the metric tonne), a short ton or a long ton |
| `qt` | a US or a UK quart |
| `pt` | a US or a UK pint |
| `bbl` | an oil barrel, a US beer barrel or a UK barrel |
| `Cal` | a food kilocalorie or a calorie |
| `mb` | mbar (millibar) or MB (megabyte) |
| `kb` | kB (kilobyte) or a kilobit |
| `Mb` | MB (megabyte) or a megabit |
| `Gb` | GB (gigabyte) or a gigabit |
| `Tb` | TB (terabyte) or a terabit |
| `$` | USD, CAD, AUD or another ISO 4217 code |
| `£` | GBP, GIP, FKP or another ISO 4217 code |
<!-- units:end -->

## Several currencies

The hub never converts one currency into another. A rate changes every day. Your bank or your
bookkeeping converted each amount once, at that day's rate.

- **One figure per currency.** When each row names its currency (`unit: "{currency}"`), sum it
  per currency with `by: [currency]` on the metric. Or keep one currency: `where: [currency=EUR]`.
- **The amount your source already converted.** A bank statement is in its account's currency. A
  ledger books every amount in the company's currency. In a French ledger export (FEC), `Debit` and
  `Credit` are in euros, and the original amount is in `Montantdevise` and `Idevise`. Read `Debit`
  and `Credit`, and declare their currency: `debit: { unit: EUR }`.
- **A document stays in its own currency.** An order or an invoice is in its transaction's
  currency. A total across currencies comes from the ledger, not from the documents.

An Entity's source, a metric's measure and an export's column that would turn one currency into
another give the same remedy: « read the amount your source already converted, or keep each
currency apart ».

## Left out on purpose

- **month and year:** their length depends on the calendar, so neither is a number of days.
- **lots, cartons and pallets:** how much they hold depends on the product.
- **ppm and mg/L:** they are two different things, a ratio and a concentration. The hub never
  turns one into the other, even though they match for water.
