# Kafka — when the topic misbehaves

> **lumnik Pro.** A bad message, a deletion, a missing topic, a log that moved, a broker that does
> not answer. Each case replays on [the demo broker](demo-broker.md).

## Poison messages — the per-message DLQ

`acme.partners-poison` holds 1 000 messages of which 143 are not a JSON object — a truncated
object, a JSON array, a JSON scalar:

```yaml
--8<-- "docs/connectors/kafka/demo/40-poison.yaml"
```

```
$ lm run get a60a0b76
ID        CONNECTOR          ENDPOINT  STATUS     IN    OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
a60a0b76  acme-kafka-poison  default   Completed  1000  857  143      143           2026-12-25 11:14  2026-12-25 11:14  2026-12-25 11:14
⚠ 143 rows quarantined — see: lm dlq list --run a60a0b76-3a97-4539-b9bb-2df7f48aa398
$ lm dlq list --run a60a0b76-3a97-4539-b9bb-2df7f48aa398
ID        CONNECTOR          RUN       REASON           ATTEMPTS  RESOLUTION  MESSAGE
847dde1c  acme-kafka-poison  a60a0b76  MalformedSource  1                     acme.partners-poison:0:997:997 — message value is not a JSON…
1da6bc66  acme-kafka-poison  a60a0b76  MalformedSource  1                     acme.partners-poison:0:990:990 — truncated JSON at column 12
c8e8c8e9  acme-kafka-poison  a60a0b76  MalformedSource  1                     acme.partners-poison:0:983:983 — message value is not a JSON…
$ lm dlq get 847dde1c-2e1a-425b-b412-51fef82560bd
ID:        847dde1c-2e1a-425b-b412-51fef82560bd
Connector: acme-kafka-poison (a5320769-61fa-4aa3-a3d5-41d715ba2b1d)
Run:       a60a0b76-3a97-4539-b9bb-2df7f48aa398
Reason:    MalformedSource
Attempts:  1
Message:   acme.partners-poison:0:997:997 — message value is not a JSON object
Detail:    {"file":"acme.partners-poison:0:997","line":997,"message":"message value is not a JSON object"}
Payload:   {"raw":["[1, 2, 3]"],"file":"acme.partners-poison:0:997","line":997}
Resolution: open
```

- `IN 1000 = OUT 857 + SKIPPED 143`, and the table holds 857 rows.
- Each entry names `topic:partition:offset` and keeps the raw value, cut after 8 192 characters.
- A message with the character `U+0000` in a text is set aside too. Remove it in the producer.
- A bad message is set aside once, and never read again.
- A long run of them stops the run early, `Partial`. The next run continues after them.
- The producer sent a fixed message? Once a run has read it, close the old entry:
  `lm dlq replayed <id> --new-run-id <run>`. Otherwise: `lm dlq discard <id>`.

## A value that does not enter its column

`credit_limit` holds numbers. One partner arrives with `"on request"`. That message is set aside, and the others land:

```
$ lm run get 99ab35ae
ID        CONNECTOR       ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
99ab35ae  acme-customers  default   Completed  2   1    1        1             2026-12-31 10:45  2026-12-31 10:45  2026-12-31 10:45
⚠ 1 rows quarantined — see: lm dlq list --run 99ab35ae-aeaf-4679-93df-cc95be17d040
$ lm dlq get 4b7110e5-0978-441a-a16a-1fdb27e0a981
ID:        4b7110e5-0978-441a-a16a-1fdb27e0a981
Connector: acme-customers (0d95abca-f0e6-4f52-9a52-4778c957ea79)
Run:       99ab35ae-aeaf-4679-93df-cc95be17d040
Reason:    ValidationFailed
Attempts:  1
Message:   field 'credit_limit' holds a string, and its column takes numbers
Detail:    {"violations":["field 'credit_limit' holds a string, and its column takes numbers"]}
Payload:   {"name":"Fixations Milano","partner_id":3,"credit_limit":"on request"}
Resolution: open
```

The message names the field. The payload shows what the producer sent.

| The dead letter says | Do this |
|---|---|
| `field 'credit_limit' holds a string, and its column takes numbers` | correct the producer. If the change is meant to stay, start again [with a second connector](../kafka.md#before-you-delete-a-kafka-connector) |
| `not UTF-8 text: a letter would be lost …` | the producer writes another encoding. Make it write UTF-8, then send the message again |
| `a field has no name` | the message has an empty key, `"": …`. Correct the producer |
| `field 'ctid' has a name PostgreSQL keeps for itself`, `field 'id' has a name the hub keeps` | rename the field in the producer |
| `field '…' begins with the same 63 bytes as another` | the two names are too long to tell apart. Shorten one in the producer |
| `it brings 900 new fields, and its table can take 700 more columns …` | a table takes 1,600 columns at most. Codes or dates sent as field names fill it: send them as a list of values |
| `its table cannot take it (SQLSTATE 54000)` | the message fills too many fields for one row, about a thousand numbers. Send fewer fields, or a list |

## Tombstones — a deletion is not garbage

On a compacted topic, a record with a **null value** is how a producer says *"this key is
deleted"*; log compaction keeps it as the deletion marker. `acme.partners-compacted` holds 1 000
partners, then 300 tombstones:

```yaml
--8<-- "docs/connectors/kafka/demo/45-compacted.yaml"
```

```
$ lm run get da316d97
ID        CONNECTOR             ENDPOINT  STATUS     IN    OUT   SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
da316d97  acme-kafka-compacted  default   Completed  1300  1000  300      300           2026-12-28 22:16  2026-12-28 22:16  2026-12-28 22:16
⚠ 300 rows quarantined — see: lm dlq list --run da316d97-4ceb-405c-9ec1-4abba2e509df
$ lm dlq get bbd9a2ab-c2c3-4f9a-b0c7-eefe74d21fbc
ID:        bbd9a2ab-c2c3-4f9a-b0c7-eefe74d21fbc
Connector: acme-kafka-compacted (697659ed-3113-4a18-8455-19acc52cd869)
Run:       da316d97-4ceb-405c-9ec1-4abba2e509df
Reason:    MalformedSource
Attempts:  1
Message:   acme.partners-compacted:0:1299:1299 — Kafka tombstone (key '1299'): the message value is null — the producer deleted that key, and append-only ingestion dead-letters the marker rather than applying it as a delete
Detail:    {"file":"acme.partners-compacted:0:1299","line":1299,"message":"Kafka tombstone (key '1299'): the message value is null — the producer deleted that key, and append-only ingestion dead-letters the marker rather than applying it as a delete"}
Payload:   {"raw":[],"file":"acme.partners-compacted:0:1299","line":1299}
Resolution: open
```

- A tombstone does not delete the row. It becomes a dead letter naming the deleted **key**.
- A deletion that must reach the table travels **as data**: a field the producer sets, such as
  `deleted: true`.

## A topic that does not exist

```yaml
--8<-- "docs/connectors/kafka/demo/60-absent.yaml"
```

```
$ lm run get 2210035a
ID        CONNECTOR          ENDPOINT  STATUS  IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
2210035a  acme-kafka-absent  default   Failed  0   0    0        0             2026-12-28 21:35  2026-12-28 21:35
✖ run failed: kafka topic 'acme.absent' does not exist on the broker: it reports no partition for that name, so there is nothing to read. Check spec.topic for a typo, or create the topic on the broker. The hub never creates one (an ingestion run must not write to its source).
```

- The hub never creates a topic, even on a broker that allows automatic creation.
- On an endpoint that already has a stored position, the message says the topic was read before:
  it was deleted or renamed on the broker, or the manifest's topic was edited.

## A log that moved under the cursor

Retention, compaction or a trim moves a partition's log start forward, past a stored position.
Replay it on the demo broker:

```yaml
--8<-- "docs/connectors/kafka/demo/70-trimmed.yaml"
```

```
$ lm connector run acme-kafka-trimmed                                    # run 1
$ python3 docs/connectors/kafka/demo/acme-topics.py feed --topic acme.partners-trimmed --rate 500 --seconds 2
  ▪ fed 587 messages at 500.0/s into acme.partners-trimmed
$ python3 docs/connectors/kafka/demo/acme-topics.py trim 5500
  ✓ acme.partners-trimmed now starts at offset 5500 (high watermark 5587): offsets 0..5499 are gone
$ lm connector run acme-kafka-trimmed                                    # run 2
$ lm run list --connector acme-kafka-trimmed
ID        CONNECTOR           ENDPOINT  STATUS     IN    OUT   SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
33244a00  acme-kafka-trimmed  default   Partial    87    87    0        0             2026-12-28 21:36  2026-12-28 21:36  2026-12-28 21:36
69e1e0dc  acme-kafka-trimmed  default   Completed  5000  5000  0        0             2026-12-28 21:36  2026-12-28 21:36  2026-12-28 21:36
$ lm run get 33244a00 > /dev/null
• run partial: acme.partners-trimmed[0]: the stored position is offset 5000 but the broker's log now starts at 5500 — offsets 5000..5499 are no longer on the broker (retention, compaction or a trim removed them) and can never be read; resuming at 5500
```

- Run 2 read the 87 messages left and ended **`Partial`**, naming the lost range (5000..5499).
  Those messages cannot be recovered.
- A **first** run on a topic whose start moved completes normally, and so does a run after
  `lm endpoint reset-cursor`: nothing was lost for this connector.
- When it repeats: raise the topic's retention, or run more often.

## A topic created again

A topic deleted and created again under the same name has new messages, numbered from 0. The next run reads it from its first
message. It ends **`Partial`** once, and says why:

```text
• run partial: acme.partners: the topic was deleted and created again since the last run — it is read from its first message. A message of the former topic that was not read yet is gone
```

- The rows of the former topic stay in the table, and the new messages land beside them. To have the new ones
  alone, read them [with a second connector](../kafka.md#before-you-delete-a-kafka-connector): the history stays.
- **Your broker must give its topics an id:** Kafka 2.8 or later does. Without it, the hub sees only a topic that holds fewer
  messages than it had read. For any other, read the topic
  [with a second connector](../kafka.md#before-you-delete-a-kafka-connector).

### Created again just before an upgrade to v1.29.0 or later

An older hub kept no id of the topic, so nothing proves it. The first run goes on from its position. When the first message is
more recent than the last reading, the run ends `Partial` once, and names the offsets it did not read:

```
$ lm run get 2d5aec9a
ID        CONNECTOR      ENDPOINT  STATUS   IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
2d5aec9a  acme-partners  default   Partial  4   4    0        0             2027-01-02 09:11  2027-01-02 09:11  2027-01-02 09:11
• run partial: acme.partners: its first message is more recent than the last reading before the upgrade. If the topic was deleted and created again in between, these offsets were never read: [0] 0..3. Delete nothing: read the topic with a second connector, under another name, and keep this one for its history. A reset of this one would miss each new message that holds the same as an older row. If it was not, there is nothing to do
```

**The topic was not created again?** There is nothing to do.

**It was created again?** Delete nothing: the rows already there may be the only ones left of the former topic.

1. Read the topic [with a second connector](../kafka.md#before-you-delete-a-kafka-connector). Its own table holds every message
   Kafka still has.
2. Keep the first connector for its history, and stop it: `lm endpoint disable <connector>/default`.

- **Do not add the two tables up.** The first one also holds the new messages it read since the topic was created again.
- **Do not reset the first connector.** A new message that holds the same as an older row would be taken for it: the run ends
  `Completed`, with one event too few.

**You do not know?** Ask who runs the broker. You may read the topic with a second connector meanwhile: it changes nothing in
the first one's table.

**No such line, and you know the topic was created again?** Do the same. A producer that writes dates of its own hides it.

## An empty poll, and what it does not prove

A run ends when a poll returns nothing. On a slow link with a short `poll_timeout_ms`, a poll can
time out before the first fetch. The run then ends with less than the topic holds.

The run stays **`Completed`**. The hub log names the topic in a warning:
`<topic>: the poll returned no record within <poll_timeout_ms> ms and the position is below the
head …`. A green run that read less than expected: raise `poll_timeout_ms`.

An empty topic logs no such warning:

```
$ lm run list --connector acme-kafka-empty
ID        CONNECTOR         ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
cf0e9efd  acme-kafka-empty  default   Completed  0   0    0        0             2026-12-28 21:35  2026-12-28 21:35  2026-12-28 21:35
```

## A broker that does not answer

An address that does not answer, or refuses the connection, fails the run after about **60 s** —
here `brokers: 10.255.255.1:9092`. The message names the topic, never the address — a `brokers_env`
secret can hold it:

```
$ lm run get ff4135ac
ID        CONNECTOR        ENDPOINT  STATUS  IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
ff4135ac  acme-kafka-down  default   Failed  0   0    0        0             2026-12-26 07:22  2026-12-26 07:23  
✖ run failed: the kafka broker did not answer within the client's metadata timeout (topic acme.partners) — check the brokers the connector names are up and reachable from the hub
```

A broker that comes back is picked up by the next scheduled slot.

A host name the hub cannot resolve (`brokers: no-such-host:9092`) fails at once, and every slot
repeats it until the manifest is fixed:

```
$ lm run get 78f4abfc
ID        CONNECTOR          ENDPOINT  STATUS  IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
78f4abfc  acme-kafka-nohost  default   Failed  0   0    0        0             2026-12-26 07:22  2026-12-26 07:22  
✖ run failed: host not resolved: the hub checks where a source leads before it connects, and this one leads nowhere yet
```
