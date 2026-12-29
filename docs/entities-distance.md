# Entities — distance

> Two columns hold a site's latitude and longitude. Declare them as a point, and the chat answers « which sites are within 20 km
> of … ».

Start with [Entities](entities.md) for the manifest.

## Declare the point: `points` { #ask-by-distance-points }

**lumnik Pro for the chat.** Declare which two columns are a GPS point. The chat can then answer
"which sites are within 20 km of …".

The delivery sites of [`parse-coordinates`](connectors/transformers.md#parse-coordinates-gps-points-typed-by-several-tools)
land with their coordinates as numbers. Declare the point on an Entity:

```yaml
--8<-- "docs/apps/demo/entities/70-delivery-site-point.yaml"
```

```
$ lm entity apply -f docs/apps/demo/entities/70-delivery-site-point.yaml
Applied entity "DeliverySite" → connector."v_deliverysite"
```

Ask from coordinates. Type them as a pair, latitude first:

```
$ lm ask --scope dispatch "Which sites are within 20 km of 45.764, 4.8357?"
There are 2 sites within 20 km of 45.764, 4.8357. The sites are S01 and S02.
  data as of: 2026-12-11T18:01:17.958392Z (held by delivery-sites/default)

  SITE
  S01
  S02
  2 rows returned

  SQL: SELECT "site"
FROM (SELECT "site", "city", "latitude", "longitude" FROM connector."v_deliverysite") AS "v_deliverysite"
WHERE connector.distance_m(45.764, 4.8357, "latitude", "longitude") <= 20000
LIMIT 500
```

Or from a row that has a point:

```
$ lm ask --scope dispatch "Quels sites sont à moins de 20 km du site S01 ?"
There are 2 sites within 20 km of S01. The sites are S01 and S02.
  data as of: 2026-12-11T18:01:17.958392Z (held by delivery-sites/default)

  SITE
  S01
  S02
  2 rows returned

  SQL: SELECT "site"
FROM (SELECT "site", "city", "latitude", "longitude" FROM connector."v_deliverysite") AS "v_deliverysite"
WHERE connector.distance_m("latitude", "longitude", (SELECT "latitude" FROM (SELECT "site", "city", "latitude", "longitude" FROM connector."v_deliverysite") AS "v_deliverysite" WHERE "site" = 'S01'), (SELECT "longitude" FROM (SELECT "site", "city", "latitude", "longitude" FROM connector."v_deliverysite") AS "v_deliverysite" WHERE "site" = 'S01')) <= 20000
LIMIT 500
```

A place name has no coordinates in the hub. Here the model looks for a site called Grenoble, finds
none, and the answer says so:

```
$ lm ask --scope dispatch "Which sites are within 20 km of Grenoble?"
The query returned no rows. That can mean there are genuinely none, or that the query did not capture your question — verify the SQL before reporting that there are none.
  data as of: 2026-12-11T18:01:17.958392Z (held by delivery-sites/default)

  no rows returned

  SQL: SELECT DISTINCT "site"
FROM (SELECT "site", "city", "latitude", "longitude" FROM connector."v_deliverysite") AS "v_deliverysite"
WHERE connector.distance_m("latitude", "longitude", (SELECT "latitude" FROM (SELECT "site", "city", "latitude", "longitude" FROM connector."v_deliverysite") AS "v_deliverysite" WHERE "site" = 'Grenoble'), (SELECT "longitude" FROM (SELECT "site", "city", "latitude", "longitude" FROM connector."v_deliverysite") AS "v_deliverysite" WHERE "site" = 'Grenoble')) <= 20000
LIMIT 500
```

If the model writes the coordinates of Grenoble itself, the query does not run. The answer is
"I can't measure from there: I know no coordinates for that place. Name a row that has a point, or
type the coordinates, latitude first: 45.764, 4.8357."

- **Before the query runs, the hub checks every distance.** It measures from a declared point, in
  `lat, lon` order, from one row's point, or from a pair the question typed. Anything else is
  refused.
- **A row's point is read from that row only.** A query that could take the latitude from one row
  and the longitude from another, or bring in coordinates from elsewhere, is refused.
- **A point's column next to a number is checked too, with or without a distance.** The number must
  be typed in the question, its sign with it:

```
$ lm ask --scope dispatch "Which sites are north of latitude 45.75?"
There are 4 sites north of latitude 45.75. The sites are S02, S03, S04, and S06.
  data as of: 2026-12-11T18:01:17.958392Z (held by delivery-sites/default)

  SITE
  S02
  S03
  S04
  S06
  4 rows returned

  SQL: SELECT "site" FROM (SELECT "site", "city", "latitude", "longitude" FROM connector."v_deliverysite") AS "v_deliverysite" WHERE "latitude" > 45.75
LIMIT 500
```

  A number the question did not type is refused. Here the question wrote it in words:

```
$ lm ask --scope dispatch "Which sites are north of latitude forty-six?"
I won't run this: the query compares a latitude or a longitude with a number your question does not contain. Type that number in the question (north of latitude 45.75), or ask for a distance from a row that has a point.

  no rows returned

  SQL: SELECT "site" FROM "connector"."v_deliverysite" WHERE "latitude" > 46
LIMIT 500
```

  0, 90 and 180 are always allowed: they mark the equator, the prime meridian, the poles and the date
  line, not a place.
  "Which sites are in the northern hemisphere?" runs `"latitude" > 0`.

- **This check catches the usual ways of writing a coordinate, not every one.** When an answer
  filters on a latitude or a longitude without `distance_m`, read its SQL before you trust it.
- **A typed pair is two numbers side by side**: `45.764, 4.8357`, `45.764; 4.8357` or `45.764 4.8357`.
  Decimals take a dot: `45,764` is not read as one number. A minus sign goes right before the number
  (`-33.8688`); `33.8688 S` is not read.
- **The distance is in metres**, on a sphere. Against the WGS84 ellipsoid it was within 0.3 % on
  five measured pairs: Paris–Lyon 391,499 m against 391,713 m, Paris–New York off by 0.27 %.
- **An entity without `points` cannot be measured**, whatever its columns are called.
- **A point needs two numbers.** A column of text is refused at apply. Parse it at the door first:

```
$ lm entity apply -f docs/apps/demo/entities/71-refused-point-on-text.yaml
Error: API error 400: points[0].lat: column 'city' is text, a point needs a number — parse it at the door (parse-coordinates)
```

- If a later run turns a point's column into text, the entity stays. The chat simply stops
  measuring from that point.
- The scope's raw connector tables have no point. When the model measures from one of them, the
  query is refused.
- **Each row against every other row depends on the wording** with the
  [default model](rag/models.md#which-model-does-what) (`qwen2.5-coder:7b`). "Near another site" gets no SQL:

```text
$ lm ask --scope dispatch "Quels sites sont à moins de 20 km d'un autre site ?"
I can't answer that from the data available for this scope — the question doesn't map to the declared schema.
```

  In French, "Pour chaque site, quels autres sites sont à moins de 20 km de lui ?" is answered. Here each pair
  comes back twice, once from each side:

```text
$ lm ask --scope dispatch "Pour chaque site, quels autres sites sont à moins de 20 km de lui ?"
There are 2 rows in the result. The key totals are:

- S01 is within 20 km of S02.
- S02 is within 20 km of S01.
  data as of: 2026-12-11T18:01:17.958392Z (held by delivery-sites/default)

  SITE1  SITE2
  S01    S02
  S02    S01
  2 rows returned

  SQL: SELECT 
    ds1."site" AS "site1",
    ds2."site" AS "site2"
FROM 
    (SELECT "site", "city", "latitude", "longitude" FROM connector."v_deliverysite") AS "ds1"
JOIN 
    (SELECT "site", "city", "latitude", "longitude" FROM connector."v_deliverysite") AS "ds2"
ON 
    ds1."site" <> ds2."site"
WHERE 
    connector.distance_m(ds1."latitude", ds1."longitude", ds2."latitude", ds2."longitude") <= 20000
LIMIT 500
```

  The English wording tried, "For each site, which other sites are within 20 km of it?", got no SQL either.
  When a wording gets no SQL, ask from one row at a time: "Quels sites sont à moins de 20 km du site S01 ?".
  That row comes back too, in its own answer.
