# Kafka

> **lumnik Pro.** Consume a Kafka-compatible topic — Apache Kafka, Redpanda, Azure Event Hubs —
> into a hub table. Each run reads from the stored position to the head the topic had when the
> run started, then completes. The hub keeps the offsets, and nothing is ever written back to
> the broker.

| | |
|---|---|
| **Type** | `kafka` |
| **Protocol** | Kafka wire, JSON messages |
| **Target** | `connector.t_<name>` |
| **Position** | kept by the hub, per partition — nothing to set up on the broker |
| **Delivery** | one row for each message; a message read twice lands once |
| **Schedulable** | cron |
| **Edition** | Pro — the type is absent from the open edition, where a `kafka` manifest is refused at validate |

## Quickstart

!!! note "Every screen on this page reads the demo broker that ships with the repo"

    ```bash
    docker compose -f docs/connectors/kafka/demo/docker-compose.yml up -d
    python3 docs/connectors/kafka/demo/acme-topics.py        # needs: pip install confluent-kafka
    ```

    The manifests point at `host.docker.internal:29092`: the hub runs in a container, where
    `localhost` is the hub itself. Topics and gestures: [The demo broker](kafka/demo-broker.md).

```yaml
--8<-- "docs/connectors/kafka/demo/10-quickstart.yaml"
```

```
$ lm validate -f docs/connectors/kafka/demo/10-quickstart.yaml
✓ 10-quickstart.yaml — valid
$ lm apply -f docs/connectors/kafka/demo/10-quickstart.yaml
Applied connector "acme-kafka-partners" — 1 endpoint
$ lm connector run acme-kafka-partners
run scheduled: 4a85c81a-207e-4fbb-be52-df9384d19f10
```

"Scheduled" is not "done": the run shows in `lm run list` a second or two later. Run it a
second time, then look:

```
$ lm connector run acme-kafka-partners
run scheduled: 4328d99d-bad7-4478-b2a0-645dfc645438
$ lm run list --connector acme-kafka-partners
ID        CONNECTOR            ENDPOINT  STATUS     IN    OUT   SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
4328d99d  acme-kafka-partners  default   Completed  0     0     0        0             2026-12-28 21:35  2026-12-28 21:35  2026-12-28 21:35
4a85c81a  acme-kafka-partners  default   Completed  2400  2400  0        0             2026-12-28 21:35  2026-12-28 21:35  2026-12-28 21:35
```

The first run read the whole topic. The second found nothing new. `STARTED` / `ENDED` print in
your terminal's time zone (these screens: Paris, UTC+1). `schedule` is evaluated in UTC.

What landed in `connector.t_acme_partners` — each top-level JSON field became a column:

```
 partner_id |           name            |   city    | credit_limit |      updated_at      
------------+---------------------------+-----------+--------------+----------------------
       1000 | Hydraulique Lyon 1000     | Lyon      |          500 | 2026-01-01T00:00:00Z
       1001 | Roulements Bruxelles 1001 | Bruxelles |          637 | 2026-01-01T00:01:00Z
       1002 | Fixations Milano 1002     | Milano    |          774 | 2026-01-01T00:02:00Z
       1003 | Pneumatique Porto 1003    | Porto     |          911 | 2026-01-01T00:03:00Z
(4 rows)
```

- **No schema to declare.** Each column takes its type from the first messages that carry the field:

    | JSON value | Column type |
    |---|---|
    | whole number | `bigint` |
    | number with a decimal point | `numeric` |
    | string (timestamps included) | `text` |
    | boolean | `boolean` |
    | object, array | `jsonb` |

    A field added later: [Schema evolution](#schema-evolution).

- **Nothing to provision on the broker.** No consumer group; the position is stored by the hub —
  [Partitions and the cursor](#partitions-and-the-cursor).
- **Each message is one row**, and a message read twice is still one — [Storage layout](#storage-layout).

## The manifest

```yaml
spec:
  name: erp_events                  # required — the table: connector.t_erp_events
  brokers: broker-1:9092,broker-2:9092   # bootstrap servers, literal…
  # brokers_env: KAFKA_BROKERS      # …or by name, resolved at run time in lm secret
  topic: erp.events                 # required — one topic per connector
  format: json                      # the only value in v1: one JSON object per message
  poll_timeout_ms: 2000             # optional, [100, 60000]; what one poll may wait for the broker
  max_poll_records: 500             # optional; leave it at its default
  auth:                             # optional; omitted = no SASL handshake
    kind: sasl-plain                # none | sasl-plain
    username_env: KAFKA_USER        # a name — or `username: <the user>`, as written
    password_env: KAFKA_PW
    security_protocol: SASL_SSL     # or SASL_PLAINTEXT for a SASL broker without TLS
  schedule: "*/5 * * * *"           # optional cron, evaluated in UTC by the hub scheduler
  window: "06:00-22:00"             # optional fence for the scheduled slots, UTC, end exclusive
  promote:                          # optional; a nested value as a typed column
    - { name: temperature_c, path: $.object.temperature, type: decimal }
```

There is no `target` and no `mapping` block: the table is `connector.t_<name>`, and messages land
as they are. `promote` only adds columns: see
[A value nested in the message](#a-value-nested-in-the-message-promote).

Three more keys belong to the [Event Hubs preset](#azure-event-hubs-the-event-hubs-preset):
`preset`, `namespace`, `connection_string_env`.

### Configuration reference

`lm describe connector-type kafka` prints every key with its meaning. The rules:

| Key | Default | Rule |
|---|---|---|
| `name` | — | a plain identifier: letters, digits, underscore, not starting with a digit, at most 61 characters — it becomes `connector.t_<name>` |
| `brokers` / `brokers_env` | — | at least one is required; when both are set, `brokers` is used. `brokers_env` is a name the hub resolves when the run starts |
| `topic` | — | must match `[a-zA-Z0-9._-]+` |
| `format` | `json` | the only accepted value; Avro and Protobuf are [not yet supported](#limitations) |
| `poll_timeout_ms` | `2000` | integer in `[100, 60000]` |
| `max_poll_records` | `500` | integer ≥ 1; leave it at its default |
| `auth.kind` | `none` | `none` or `sasl-plain`; `sasl-plain` requires `username` or `username_env` (not both), and `password_env`, and refuses a blank one |
| `auth.security_protocol` | `SASL_SSL` | `SASL_SSL` or `SASL_PLAINTEXT`, in any case. `lm validate` names any other value; it is read only with `sasl-plain` |
| `schedule` | — | five-field cron, validated at apply, evaluated in UTC |
| `window` | — | `HH:MM-HH:MM`, UTC, end exclusive, may cross midnight; a manual run ignores it |
| `promote` | — | a list of `{ name, path, type, transform? }`, rest's grammar: `path` a JSONPath, `type` one of `text`, `bigint`, `integer`, `decimal`, `boolean`, `date`, `timestamptz` (not `jsonb`); a name used once, never a [reserved one](#seven-column-names-are-reserved) |
| `metadata.scopes` | — | the business scope(s) the table is askable in; the validator warns when none is declared |

`lm validate` and `lm apply` enforce these rules. Five mistakes in one file, all named at once:

```yaml
--8<-- "docs/connectors/kafka/demo/90-refused.yaml"
```

```
$ lm validate -f docs/connectors/kafka/demo/90-refused.yaml
✗ 90-refused.yaml — 5 error(s), 1 warning(s)

  ERROR    spec.name
          must be a plain identifier (letters, digits, underscore; not starting with a digit) — it becomes the hub table connector.t_<name>

  ERROR    spec.topic
          topic must match [a-zA-Z0-9._-]+

  ERROR    spec.format
          format v1 supports only 'json'
          → Use: format: json

  ERROR    spec.max_poll_records
          max_poll_records must be a positive integer (1..2147483647)

  ERROR    spec.auth.kind
          auth.kind must be 'none' or 'sasl-plain'

  WARN     spec.poll_timeout
          unknown key — ignored by the runtime
          → Remove it, or check the spelling

Fix errors above before running 'lm apply -f docs/connectors/kafka/demo/90-refused.yaml'.
Error: validation failed: 5 error(s)
```

Read the warning: **the key list is closed**, inside `auth` too.

- A misspelled key (`poll_timeout`), or a `target` copied from another manifest, is named and
  ignored. The manifest still applies.
- A `mapping` block is **refused**: a check declared there would never run.
- A misspelled `security_protocol` key is named and ignored too. The default `SASL_SSL` then
  stays, and a plaintext SASL broker fails in the TLS handshake.

## How a run reads a topic

### Partitions and the cursor

A topic has one or more partitions, each with its own **offsets**. The hub stores one position
per partition. `acme.orders` is keyed by partner over six partitions:

```yaml
--8<-- "docs/connectors/kafka/demo/20-six-partitions.yaml"
```

```
$ lm run list --connector acme-kafka-orders
ID        CONNECTOR          ENDPOINT  STATUS     IN     OUT    SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
8ec1e27e  acme-kafka-orders  default   Completed  24000  24000  0        0             2026-12-28 21:35  2026-12-28 21:35  2026-12-28 21:35
```

- Each partition keeps its own position. The next run starts where each one stopped.
- The first run reads everything the topic still retains. A partition added later is read
  from its beginning.
- Nothing is set up on the broker: no consumer group, and each connector keeps its own position.
- **Change `topic`, `brokers` or `name`, and the next run reads from the beginning.** `lm apply` tells you. The rows
  already in the hub table stay.

### The head is the target

When a run starts, it reads the **head** of every partition (its last committed message), reads up to
it, then completes. A message produced while the run reads belongs to the **next** run:

```yaml
--8<-- "docs/connectors/kafka/demo/75-live.yaml"
```

The feeder wrote 200 messages a second for 30 seconds; the run was started 10 seconds in:

```
$ python3 docs/connectors/kafka/demo/acme-topics.py feed --rate 200 --seconds 30 &
$ sleep 10; lm connector run acme-kafka-live
run scheduled: d65e5304-0507-4102-b527-f29c3b612263
  ▪ fed 3922 messages at 200.0/s into acme.live
$ lm connector run acme-kafka-live
run scheduled: 70a37705-5fd3-4ad1-9e6f-12471f62b899
$ lm run list --connector acme-kafka-live
ID        CONNECTOR        ENDPOINT  STATUS     IN    OUT   SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
70a37705  acme-kafka-live  default   Completed  2602  2602  0        0             2026-12-28 21:36  2026-12-28 21:36  2026-12-28 21:36
d65e5304  acme-kafka-live  default   Completed  1320  1320  0        0             2026-12-28 21:35  2026-12-28 21:35  2026-12-28 21:35
```

The first run read the 1 320 messages present at its start, and completed while the feeder was
still writing. The second read the 2 602 that arrived since. Together 3 922, the feeder's count.

**When the producer writes in transactions**, a message lands once its transaction is committed. The messages of an aborted
one never land. An open one holds back everything behind it in its partition, until it ends.

Your runs stay `Completed` with `IN 0` while the topic fills? Look on the broker for a transaction left open:
`kafka-transactions.sh find-hanging`.

A run is reported **`Partial`** in three cases only:

- the broker had already deleted offsets the stored position pointed to
  ([A log that moved under the cursor](kafka/when-the-topic-misbehaves.md#a-log-that-moved-under-the-cursor));
- the topic was deleted and created again
  ([A topic created again](kafka/when-the-topic-misbehaves.md#a-topic-created-again));
- a long run of unreadable messages stopped the run early. The next run continues after them
  ([Poison messages](kafka/when-the-topic-misbehaves.md#poison-messages-the-per-message-dlq)).

A run that simply ends below the head stays `Completed`:
[An empty poll](kafka/when-the-topic-misbehaves.md#an-empty-poll-and-what-it-does-not-prove).

`Partial` is the status to alert on — see [Observability](../operations/observability.md).

A run on a topic that has not moved completes at once with `IN 0`.

### Continuous consumption

To keep the table current, declare a `schedule`. Each slot is a fresh catch-up from the stored
cursor to the head of that moment:

```yaml
--8<-- "docs/connectors/kafka/demo/30-cadence.yaml"
```

```
$ lm apply -f docs/connectors/kafka/demo/30-cadence.yaml
Applied connector "acme-kafka-cadence" — 1 endpoint
$ lm connector list
NAME                TYPE   TENANT  SCHED        WINDOW       STATUS  LAST RUN
acme-kafka-cadence  kafka  1       */5 * * * *  06:00-22:00
```

- **Evaluated in UTC** by the hub's scheduler. A re-apply without `schedule` unschedules the
  connector.
- **No overlap.** A slot that fires while a run is active is skipped and recorded as `Cancelled`
  with the reason.
- **`window` fences the slots.** A slot due outside `"06:00-22:00"` is skipped; the next slot inside it runs.
  The end is exclusive, and the range may cross midnight (`"22:00-06:00"`). It gates the *start*
  only. A manual `lm connector run` ignores it.
- An external trigger works too: your own cron plus `lm connector run <name>`.

**One connector reads one topic**, with no key or header filtering. To land the same messages
twice, apply a second connector on the same topic with a different `name`: each keeps its own
position and its own table. Useful when two teams need the same events under two scopes.

## Storage layout

Nothing to set up: the first run with a row to write creates `connector.t_<name>`.

- Each top-level JSON field is a column, in the message's order.
- **Each message is one row.** Three messages that hold the same are three rows, and a sum counts each of them.
- **A message read twice is one row**, as after `lm endpoint reset-cursor`. Processes and webhooks fire for new rows only.
- **A producer that sends a message again makes a new one:** it has its own offset, so it is a new row. To send once, set
  `enable.idempotence=true` on the producer.
- Each tenant sees only its own rows.

`OUT` counts every message read, even one the table already held. Re-read the whole topic, then
compare with the table's row count:

```
$ lm endpoint reset-cursor acme-kafka-partners/default
$ lm connector run acme-kafka-partners
$ lm run list --connector acme-kafka-partners
ID        CONNECTOR            ENDPOINT  STATUS     IN    OUT   SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
f4b8f09f  acme-kafka-partners  default   Completed  2400  2400  0        0             2026-12-28 21:35  2026-12-28 21:35  2026-12-28 21:35
4328d99d  acme-kafka-partners  default   Completed  0     0     0        0             2026-12-28 21:35  2026-12-28 21:35  2026-12-28 21:35
4a85c81a  acme-kafka-partners  default   Completed  2400  2400  0        0             2026-12-28 21:35  2026-12-28 21:35  2026-12-28 21:35
$ lm data tables
MAPPING                               SCHEMA     TABLE                      ROWS
kafka:acme_partners                   connector  t_acme_partners            2400
```

`OUT 2400` twice, and the table still holds 2 400 rows.

### Before you delete a kafka connector

!!! warning "Deleting a kafka connector deletes its data"
    - `lm connector delete` removes the connector's rows from `connector.t_<name>`, its cursor
      and its run history. The table goes with the last connector writing into it.
    - **Kafka gives back only the messages it still holds.** Rows older than the topic's retention are lost.
    - An entity built on the table blocks the delete, until you delete the entity.

Look first at what would go:

```bash
lm connector delete <connector> --dry-run
```

**To start again and keep the history**, leave the connector in place. Apply a second one on the same topic, with another
`metadata.name` and another `spec.name`. It fills a table of its own with the messages Kafka still holds. Compare the two
tables, then point your entity at the one you keep. Delete the other only when you no longer need its rows.

`lm endpoint purge` refuses a kafka endpoint:

```
$ lm endpoint purge acme-kafka-partners/default
Error: API error 400: This endpoint writes to a connector table whose rows are not tracked per endpoint, so it cannot be purged on its own. Deleting the connector removes its data, along with its run history.
```

## Schema evolution

The producer changed its mind at message 1 201 and added two fields. `acme.partners-drift`:

```yaml
--8<-- "docs/connectors/kafka/demo/50-drift.yaml"
```

```
$ lm run list --connector acme-kafka-drift
ID        CONNECTOR         ENDPOINT  STATUS     IN    OUT   SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
863292dd  acme-kafka-drift  default   Completed  2400  2400  0        0             2026-12-28 21:35  2026-12-28 21:35  2026-12-28 21:35
```

```
 column_name  | data_type
--------------+-----------
 partner_id   | bigint
 name         | text
 city         | text
 country      | text
 credit_limit | bigint
 updated_at   | text
 vat_number   | text
 segment      | text

 rows | with_vat_number | with_segment
------+-----------------+--------------
 2400 |            1200 |         1200
```

- **A new field becomes a new column** during the run. Rows written before it hold `NULL`.
- A field that disappears leaves its column `NULL` for later rows.
- **The new column takes its type from the first messages that carry it.** If they all hold
  `null`, it lands as text.
- **A column keeps its type**, with one exception: [a whole number that receives a
  decimal](#a-whole-number-column-that-receives-a-decimal). A message that brings another type is
  [set aside](kafka/when-the-topic-misbehaves.md#a-value-that-does-not-enter-its-column), and the others land.
- **A column you promote later stays `NULL` on the rows already there**, even when they are read again. To fill it, start again
  [with a second connector](#before-you-delete-a-kafka-connector).
- **To change the type**, start again the same way: the new table takes its types from the messages the topic still holds.
- The chat knows the new column after the run (Pro).

### A whole-number column that receives a decimal

A column whose first messages held whole numbers is `bigint`. The first message with a decimal
value, or a whole number too big for `bigint`, widens it to `numeric`:

- Earlier values do not change: `1000` stays `1000`.
- The column then reads `NUMERIC` in the schema cards, as a decimal column from the start does.
- **Under an entity, nothing to do.** The entity's view is rebuilt with the widened column, in the
  same step.
- **Under a view you made** (a report, a BI view), the run fails and names it:

    ```text
    connector.t_orders_x: amount cannot widen — view connector.v_sales_report reads it and the hub did not make it. Drop it, then run the connector again.
    ```

    Drop the view, run the connector again, then create the view again. The next run reads again
    the messages that did not land: no row is lost.

### Names the producer chose stay — and stay askable

A kafka manifest has **no `mapping` block**: the field names on the topic are the column names.
`acme.partners-raw` carries typical ERP names:

```yaml
--8<-- "docs/connectors/kafka/demo/55-raw.yaml"
```

```
 column_name  | data_type
--------------+-----------
 partner_id   | bigint
 Partner Name | text
 credit.limit | bigint
 MONTANT_€    | numeric
 address      | jsonb
 tags         | jsonb

 partner_id |       Partner Name        | credit.limit | MONTANT_€ |                    address                     |             tags
------------+---------------------------+--------------+-----------+------------------------------------------------+-------------------------------
       1000 | Hydraulique Lyon 1000     |          500 |    0.0000 | {"city": "Lyon", "street": "0 rue de l'Usine"} | ["erp", "partner", "batch-0"]
       1001 | Roulements Bruxelles 1001 |          637 |    1.5000 | {"city": "Bruxelles", "street": "1 rue de l'Usine"} | ["erp", "partner", "batch-1"]
```

A space, a dot, a currency sign or a capital is kept. The hub and the chat quote the name in SQL:

```
$ lm ask --scope billing "How many rows are in connector.t_acme_partners_raw and what is the largest MONTANT_€?"
There are 500 rows in connector.t_acme_partners_raw. The largest MONTANT_€ is 748.5.
  data as of: 2026-12-10T09:35:56.490840Z (oldest source)

  COUNT  LARGEST_AMOUNT
  500    748.5
  1 row returned

  SQL: SELECT COUNT(*), MAX("MONTANT_€") AS largest_amount FROM (SELECT "partner_id", "Partner Name", "credit.limit", "MONTANT_€", "address", "tags" FROM connector."t_acme_partners_raw") AS "t_acme_partners_raw"
LIMIT 500
```

`address` and `tags` landed as `jsonb`, values intact. The order of an object's keys is not
kept: `{"street", "city"}` comes back `{"city", "street"}`.

### A value nested in the message: `promote`

A LoRaWAN network server nests what a sensor measured. ChirpStack's Kafka integration publishes
each uplink with the decoded reading under `object`, and every event type on the same topic.
`acme.probes` carries 500 such events from a store's cold-room probes:

```json
{"deduplicationId": "00000000-0000-4000-8000-000000000248", "time": "2026-01-01T04:08:00Z",
 "deviceInfo": {"deviceName": "PROBE-04", "devEui": "a84041000181c004", …},
 "fCnt": 49, "fPort": 2, "data": "AH0=", "object": {"temperature": -19.4}, …}
```

Without `promote`, `object` lands as one `jsonb` column. An entity or a Process `when:` compares
columns, so the temperature is out of their reach. `promote` reads it into a typed column:

```yaml
--8<-- "docs/connectors/kafka/demo/56-promote.yaml"
```

```
$ lm apply -f docs/connectors/kafka/demo/56-promote.yaml
Applied connector "acme-kafka-probes" — 1 endpoint
$ lm connector run acme-kafka-probes
run scheduled: 8cf5834e-7601-4a0e-8468-d5c6f6118564
$ lm run get 8cf5834e
ID        CONNECTOR          ENDPOINT  STATUS     IN   OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             EVALUATED
8cf5834e  acme-kafka-probes  default   Completed  500  500  0        0             2026-11-03 18:41  2026-11-03 18:41  yes
⚠ 1 cell(s) not delivered as declared (a hook, or a promoted value of the wrong type) — the rows were still written
```

The three promoted columns sit beside the top-level fields, with the declared types:

```
     column_name     |        data_type
---------------------+--------------------------
 deduplicationId     | text
 time                | text
 deviceInfo          | jsonb
 …
 object              | jsonb
 rxInfo              | jsonb
 txInfo              | jsonb
 temperature_c       | numeric
 device              | text
 measured_at         | timestamp with time zone
 margin              | bigint
 externalPowerSource | boolean
 batteryLevel        | numeric

  device  |      measured_at       | temperature_c |             object
----------+------------------------+---------------+---------------------------------
 PROBE-04 | 2026-01-01 04:08:00+00 |      -19.4000 | {"temperature": -19.4}
 PROBE-05 | 2026-01-01 04:09:00+00 |               |
 PROBE-01 | 2026-01-01 04:10:00+00 |               | {"temperature": "sensor-fault"}
 PROBE-02 | 2026-01-01 04:11:00+00 |      -20.3000 | {"temperature": -20.3}
```

- **A message without the value gets NULL**, and that is not an error. `PROBE-05` at 04:09 is a
  `status` event, which carries a battery level and no `object`.
- **A value that does not read as its type is NULL and one cell error.** The run's warning above
  is uplink 250, whose codec sent `"sensor-fault"` where a number should be. The row is written
  and `object` keeps what was sent.
- **The column is typed from the first run**, even when its first messages have no value: the
  declared type is used.
- **A promoted column named like a top-level field replaces it.** `{ name: time, path: $.time,
  type: timestamptz }` turns the text `time` into a timestamp. Do it before the first run: a
  column keeps its type.
- `transform:` works as on rest, e.g. `from_epoch` for a number of seconds.

The two mistakes `lm validate` names:

```yaml
--8<-- "docs/connectors/kafka/demo/57-promote-refused.yaml"
```

```
$ lm validate -f docs/connectors/kafka/demo/57-promote-refused.yaml
✗ 57-promote-refused.yaml — 2 error(s), 0 warning(s)

  ERROR    spec.promote[0].type
          kafka promotes a scalar — a nested value already lands as jsonb under its top-level field
          → Promote the value inside it, e.g. path: $.object.temperature, type: decimal

  ERROR    spec.promote[1].name
          'id' is a hub system column (_ingested_at, _mapping_version, _row_hash, _run_id, _source, id, tenant_id)
          → Name the promoted column otherwise

Fix errors above before running 'lm apply -f docs/connectors/kafka/demo/57-promote-refused.yaml'.
Error: validation failed: 2 error(s)
```

### Seven column names are reserved

`id`, `_row_hash`, `_ingested_at`, `_source`, `_run_id`, `_mapping_version`, `tenant_id` are the
hub's. A topic whose messages all carry one of these names fails the run. `id` is the usual one:

```yaml
--8<-- "docs/connectors/kafka/demo/58-reserved.yaml"
```

```
$ lm run get 06a8692d
ID        CONNECTOR            ENDPOINT  STATUS  IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
06a8692d  acme-kafka-reserved  default   Failed  0   0    0        0             2026-12-28 21:35  2026-12-28 21:35
✖ run failed: source column 'id' collides with a hub system column (_ingested_at, _mapping_version, _row_hash, _run_id, _source, id, tenant_id); it must reach the hub under another name — jdbc: source.tables[].rename; csv: a map-columns row hook under spec.mapping; kafka: no rename exists, the field must be renamed in the topic payload
```

There is **no rename on kafka**: the producer must send the field under another name.

If only some messages carry the name, they are
[set aside](kafka/when-the-topic-misbehaves.md#a-value-that-does-not-enter-its-column), and the others land.

`_file`, `_file_at`, `_file_run` and `_file_before` are reserved too.

## When the topic misbehaves

A bad message, a deletion, a missing topic, a log that moved, a broker that does not answer:
each case, as `lm` shows it, in [When the topic misbehaves](kafka/when-the-topic-misbehaves.md).

## Auth and secrets

| `auth.kind` | Config | Wire |
|---|---|---|
| `none` | nothing — the default when `auth:` is omitted | plaintext, no SASL handshake |
| `sasl-plain` | `username` (as written) or `username_env`, + `password_env`; optional `security_protocol` | SASL/PLAIN over `SASL_SSL` (default) or `SASL_PLAINTEXT` |

`username` is written as itself: a username is not a secret. `brokers_env`, `username_env` and
`password_env` are **names**, resolved when the run starts in the
[`lm secret`](../cli/lm-reference.md#data-runs-answers) registry of your tenant.

```yaml
--8<-- "docs/connectors/kafka/demo/62-brokers-env.yaml"
```

Run before the name resolves, the refusal names where it looked:

```
$ lm run get 9d94ad4f
ID        CONNECTOR               ENDPOINT  STATUS  IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
9d94ad4f  acme-kafka-brokers-env  default   Failed  0   0    0        0             2026-12-28 21:35  2026-12-28 21:35
✖ run failed: 'ACME_KAFKA_BROKERS' (brokers_env) resolves to nothing — no 'lm secret' entry of that name for this tenant
$ lm secret set ACME_KAFKA_BROKERS          # prompts at the keyboard; what you type is not shown
Created secret "ACME_KAFKA_BROKERS"
$ lm secret scope ACME_KAFKA_BROKERS billing   # the connector's scope
scopes: billing
$ lm connector run acme-kafka-brokers-env
$ lm run list --connector acme-kafka-brokers-env
ID        CONNECTOR               ENDPOINT  STATUS     IN    OUT   SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
a28b14c6  acme-kafka-brokers-env  default   Completed  2400  2400  0        0             2026-12-28 21:35  2026-12-28 21:35  2026-12-28 21:35
9d94ad4f  acme-kafka-brokers-env  default   Failed     0     0     0        0             2026-12-28 21:35  2026-12-28 21:35
```

`sasl-plain` refuses, before connecting, a credential name that resolves to nothing or to a blank:

```yaml
--8<-- "docs/connectors/kafka/demo/65-sasl.yaml"
```

```
$ lm run get 323b5d34
ID        CONNECTOR        ENDPOINT  STATUS  IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
323b5d34  acme-kafka-sasl  default   Failed  0   0    0        0             2026-12-28 21:35  2026-12-28 21:35
✖ run failed: 'ACME_KAFKA_USER' (username_env) resolves to nothing — no 'lm secret' entry of that name for this tenant
```

Once both names resolve, a listener that does not speak SASL/PLAIN (the demo broker) refuses:

```
$ lm run get 9e962b07 > /dev/null
✖ run failed: the kafka broker refused the connector's credentials — check its sasl settings and the secret they name
```

- `SASL_SSL` is the default `security_protocol`. A SASL listener without TLS needs
  `SASL_PLAINTEXT`.
- SASL/SCRAM, mTLS and OAuth are [not yet supported](#limitations).

## The broker addresses the hub checks

The hub checks only the addresses written in `brokers` (or `brokers_env`). After the first
connection, the cluster names its other brokers itself, and the hub connects to them unchecked.

Before you apply the connector, ask the Kafka administrator to make sure every broker's
`advertised.listeners` names an address the hub is allowed to reach.

On a hub several tenants share: [Kafka on a shared hub](../security/outbound-addresses.md#kafka-on-a-shared-hub).

## Azure Event Hubs — the `event-hubs` preset

Event Hubs speaks Kafka with SASL/PLAIN: the username is the literal `$ConnectionString`, the
password the namespace connection string. `preset: event-hubs` writes that config at apply.
`connector_type` stays `kafka`.

```yaml
--8<-- "docs/connectors/kafka/20-event-hubs.yaml"
```

```
$ lm apply -f docs/connectors/kafka/20-event-hubs.yaml
Applied connector "event-hubs-telemetry" — 1 endpoint
$ lm connector get event-hubs-telemetry
id: c7516b62-a172-4ab9-9529-08faae8000a3
tenantId: 1
name: event-hubs-telemetry
typeId: kafka
enabled: true
config:
    auth:
        kind: sasl-plain
        password_env: EVENTHUBS_CONN_STR
        security_protocol: SASL_SSL
        username: $ConnectionString
    brokers: my-namespace.servicebus.windows.net:9093
    format: json
    kind: kafka
    name: telemetry_events
    topic: telemetry
tags:
    - demo
    - azure
```

The stored config is plain kafka: `preset`, `namespace` and `connection_string_env` are gone.
Besides what the preset writes, it keeps `name`, `topic`, `format`, `promote`,
`poll_timeout_ms` and `max_poll_records`. The two poll keys are checked as for plain kafka.

Set the one secret the config names. The username is Azure's fixed `$ConnectionString`, written as
itself:

```bash
lm secret set EVENTHUBS_CONN_STR          # the namespace Primary Connection String, Endpoint=sb://…
lm secret scope EVENTHUBS_CONN_STR demo,azure   # the connector's scopes
```

`lm validate` refuses an unknown preset (`unknown source preset 'event-hubbs'`) and names each
missing input (`preset 'event-hubs' requires 'namespace'`).

## Limitations

- **JSON only.** One JSON object per message value. Avro, Protobuf and a Schema Registry are not
  yet supported; `format` accepts only `json`.
- **One topic per connector**, and no filtering by message key or header: whatever the topic
  carries lands in the table. Message keys, headers and timestamps are not stored as columns.
- **No mapping block.** No hooks run at ingestion — no rename, no filter, no lookup. A nested value
  reaches a column through [`promote`](#a-value-nested-in-the-message-promote); anything else must
  reach the hub under the name and shape it should land with.
- **No pre-flight.** There is no `lm source kafka test`; the first run is the test. A missing
  topic or an unresolved secret fails it at once.
- **Append-only.** A tombstone is set aside, never applied as a delete. A deletion that must reach
  the table has to travel as data.
- **`sasl-plain` only.** No SASL/SCRAM, no mTLS, no OAuth.
- **Object key order** inside a nested value does not survive `jsonb`.

## CLI

```bash
lm validate -f <file.yaml>
lm apply -f <file.yaml>
lm describe connector-type kafka                    # the configuration reference, from the validator itself
lm connector run <connector>
lm connector get <connector>                        # the stored config, presets expanded
lm endpoint reset-cursor <connector>/default        # forget the position: the next run reads from the beginning
lm run list --connector <connector>
lm dlq list --run <run-id> · lm dlq get <id>
```

## TUI

- `:sources` — the `KIND` column reads `kafka`; Enter opens the connector's `:runs`
- `:runs` — one row per run, `Partial` in its own colour beside `Completed` and `Failed`
- `:dlq` — the quarantined messages, with coordinates

Full reference: [CLI & TUI](../cli/lm-reference.md).

## How to…

### Read a topic again from the beginning

```bash
lm endpoint reset-cursor <connector>/default
lm connector run <connector>
```

**Result:** `reset-cursor` prints nothing and exits 0; the run reads everything the topic retains.
Rows already in the table are not duplicated but are counted in `OUT`.

### Get back equal messages that were merged

A hub before v1.29.0 kept one row for messages that held the same. They come back when the topic is read again:

```bash
lm endpoint reset-cursor <connector>/default
lm connector run <connector>
```

**Result:** each message has its row, and none is there twice. You may run it again, or after a run that stopped.

**Only the messages Kafka still holds come back.** Those past the topic's retention stay merged. Look at the retention
before you read again: `kafka-configs.sh --describe --topic <topic>`, `retention.ms`.

**A run stopped by the upgrade may leave its last messages twice**, 500 at most. The hub had written the rows, and not yet
noted that it had read them. It keeps both, rather than lose a new message that holds the same. To avoid it, let the Kafka
runs end before you upgrade: `lm run list` shows none `Running`.

**The topic was deleted and created again before the upgrade?** Do not reset: a new message that holds the same as an older row
would be missed. See [what to do](kafka/when-the-topic-misbehaves.md#created-again-just-before-an-upgrade-to-v1290-or-later).

**You changed `promote` since those rows were written?** Do not reset: their messages would land a second time. Start again
[with a second connector](#before-you-delete-a-kafka-connector).

### Inspect the messages that did not land

```bash
lm run get <run-id>                 # the ⚠ line says how many, and the exact command to list them
lm dlq list --run <run-id>
lm dlq get <id>                     # coordinates, reason, raw value
```

**Result:** one entry per message, reason `MalformedSource`, coordinate `topic:partition:offset`.
A tombstone's entry names the deleted key; a poison message's entry carries the raw value.

### Move to Event Hubs

Replace `brokers` and `auth` with `preset: event-hubs`, `namespace` and `connection_string_env`,
and set the two secrets. **Result:** the same run ledger, the same table; see
[the preset](#azure-event-hubs-the-event-hubs-preset).

## Troubleshooting

| Symptom | Cause | Gesture |
|---|---|---|
| first run ingests far more than expected | no stored position yet — a full-retention read, by design | let it complete; later runs are incremental |
| a green run read less than expected | the broker answered slowly | raise `poll_timeout_ms` |
| a run ends `Partial` | the broker deleted messages before they were read, or a long run of unreadable messages stopped the run | `lm run get` names which. Deleted messages cannot be recovered: raise the topic's retention, or run more often |
| run fails: `kafka topic '…' does not exist on the broker` | no partition reported under that name, and the hub never creates one | first read: check `spec.topic` or create the topic; stored position: the topic was deleted or renamed on the broker |
| run fails: `'NAME' (brokers_env) resolves to nothing` | the tenant's `lm secret` does not hold it | `lm secret set NAME` |
| run fails: `the kafka broker refused the connector's credentials` | a wrong username or password; or the listener does not speak SASL/PLAIN — wrong port, or `auth` on a plaintext broker | check the two secrets, then the broker's listener; drop `auth` for a plaintext one |
| run fails after ~60 s: `the kafka broker did not answer within the client's metadata timeout` | the bootstrap address answers nothing — wrong host, wrong listener, or a broker that is down | from the hub's container, prove the address; on Docker, `host.docker.internal`, not `localhost` |
| run fails at once: `host not resolved: the hub checks where a source leads before it connects, and this one leads nowhere yet` | the hub cannot resolve the broker host name (e.g. `host.docker.internal` on a hub not running in Docker) | use a host name the hub resolves |
| run fails: `connector.t_… is already written by connector '…'` | another connector of the tenant already writes `connector.t_<name>` | give this endpoint another `name` — see [JDBC](jdbc.md#two-connectors-reading-a-table-of-the-same-name) |
| run fails: `source column 'id' collides with a hub system column` | a top-level field shares a reserved name (`id`, `tenant_id`…) | the producer must emit it under another name — no rename exists on kafka |
| messages missing from the table, `DEAD-LETTERS` > 0 | not a JSON object — dead-lettered per message, offsets advance | `lm dlq list --run <id>`; fix the producer and re-send, then `lm dlq replayed ID --new-run-id RUN` (the run that read it again) or `discard` |
| rows missing, `lm dlq get` says `a Kafka tombstone (key '…')` | the producer deleted that key; ingestion is append-only | nothing to repair — if deletions must reach the table, send them as data |
| a scheduled slot shows `Cancelled: skipped: another run is already active` | the previous catch-up was still running | nothing — the next slot catches up; widen the cadence if it repeats |
| a column is `NULL` for the first N rows and filled after | the producer added the field mid-topic — [schema evolution](#schema-evolution) | expected: the early messages never carried it |
| `lm validate` warns `unknown key` on `target` | copied from a jdbc or csv manifest; kafka has none | remove the block |
| `lm validate` refuses `spec.mapping`: `kafka has no mapping block` | copied from a csv manifest; no hook runs on kafka | remove the block; rename the field in the topic's payload |
| `unknown connector type: kafka` | the hub is the open edition | Kafka is a Pro connector |

## See also

- [The demo broker](kafka/demo-broker.md) — the source every screen here reads
- [Overview](index.md) — apply/validate flow shared by all connectors
- [Transformers](transformers.md) — the hooks other connectors run at ingestion, and that kafka does not
- [Scopes](../rag/scopes.md) — how `metadata.scopes` decides who can ask about the rows, with `lm ask`
- [Processes — react](../apps/processes.md) — `data.row.changed` on the rows a run writes
- [Observability](../operations/observability.md) — `Partial` as the status to alert on
- [Diagnosing a failed run](../recipes/diagnose-a-run.md)
