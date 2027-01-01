# Exports — a metric's result

> Send a partner the figures of a metric: by hand, or each time the hub has a new result. Never the same file twice.

Start with [Exports](exports.md) for the manifest and the destinations.

## Send the newest result { #deliver-a-metrics-newest-result }

An Export can send the newest result of a materialised [metric](metrics.md) to a partner: by hand
with `lm export run`, or [each time the metric is published](#on-each-publication). The partner
receives the result the hub holds now, never a backlog, and never the same file twice at one address.

The demo reads the typed orders: land them, apply the entity and the metric, as in
[Metrics](metrics.md#land-the-typed-orders).

```yaml
--8<-- "docs/apps/exports/60-weekly-orders.yaml"
```

- `spec.source.metric` names a metric with `materialize: true`.
- `spec.scope` is the metric's scope.
- `spec.columns`, `spec.order` and `spec.filter` name the metric's columns, as `lm metric get` shows
  them. `_disputed` is refused.
- The file name must carry `${generation}`, the id of the result it holds. `${date}` and
  `${timestamp}` are the result's `computed` date.
- `spec.schedule` is refused: a file leaves for a new result, not at a fixed time.
- Without `spec.on`, the Export is sent by hand only.

```
$ lm export apply -f docs/apps/exports/60-weekly-orders.yaml
Applied export "weekly-orders" → metric orders_by_week, scope desk
$ lm export list
NAME           SOURCE                 SCOPE  DESTINATION  ON  STATE
weekly-orders  metric orders_by_week  desk   sftp
$ lm export run weekly-orders --wait
• delivery a65972de accepted — waiting for the run that takes it
Run           0e1489eb-1982-4660-af06-a001f213cd5d
Export        weekly-orders
Metric        orders_by_week
Scope         desk
Destination   sftp
Status        Completed
Trigger       metric
Attempt       1
Started       2026-12-02 13:54:23
Ended         2026-12-02 13:54:24
Rows          3
Bytes         121
SHA-256       10f948d10bd76e75d21887b4ae9a7006e824b9c711b759329aa6269fb2c25810
Location      /inbound/orders-by-week-1.csv
Generation    1
```

`lm export run` reserves a delivery of the current result, and the hub sends it: `--wait` follows
that delivery to its run. Nothing leaves when the Export is applied.

### On each publication

`spec.on` sends the newest result each time the metric is published:

```yaml
--8<-- "docs/apps/exports/61-weekly-orders-on-publication.yaml"
```

- `spec.on.event` is `metric.published`, and `spec.on.metric` must be `spec.source.metric`.
- A result published before the apply does not leave. `lm export run` sends it.
- Re-applied without `spec.on`, the Export stops: a delivery a publication reserved ends as a `Failed`
  run, `definition`. One a person reserved with `lm export run` still leaves.

```
$ lm export apply -f docs/apps/exports/61-weekly-orders-on-publication.yaml
Applied export "weekly-orders" → metric orders_by_week, scope desk
$ lm export list
NAME           SOURCE                 SCOPE  DESTINATION  ON                               STATE
weekly-orders  metric orders_by_week  desk   sftp         newest result of orders_by_week
```

A connector run that changes the orders publishes a new result, and its file leaves. Here
`acme-orders-day2.csv` adds an order:

```bash
docker compose -f docker-compose.selfhost.yml cp docs/apps/demo/data/acme-orders-day2.csv hub:/tmp/drop/1/acme-desk/acme-orders.csv
```

```
$ lm connector run acme-desk-orders-typed
run scheduled: 955fc0ef-6680-4ef6-9de1-f7b87ead1134
$ lm export runs weekly-orders
ID        STATUS     TRIGGER  DOCUMENT  ATTEMPT  ROWS  BYTES  STARTED           ENDED             FAILURE
8309505b  Completed  metric   #2        1        3     121    2026-12-02 13:54  2026-12-02 13:54
0e1489eb  Completed  metric   #1        1        3     121    2026-12-02 13:54  2026-12-02 13:54
```

A run that changes no row publishes nothing, so nothing leaves. A re-apply of the metric publishes
the same numbers again: the run ends `Unchanged`, and the partner receives nothing.

**One delivery waits at most.** While a delivery waits, a new publication adds nothing. The delivery
reads the newest result when it leaves. Here the partner's server is down while two results are
published: #3 by a run of `acme-orders-day3.csv`, then #4 by a re-apply of the metric:

```
$ lm export list
NAME           SOURCE                 SCOPE  DESTINATION  ON                               STATE
weekly-orders  metric orders_by_week  desk   sftp         newest result of orders_by_week  paused: 1 waiting, next attempt 2026-12-02 13:56
$ lm export runs weekly-orders
ID        STATUS     TRIGGER  DOCUMENT  ATTEMPT  ROWS  BYTES  STARTED           ENDED             FAILURE
-         Pending    metric
0409b749  Failed     metric             1                     2026-12-02 13:55  2026-12-02 13:55  publication
8309505b  Completed  metric   #2        1        3     121    2026-12-02 13:54  2026-12-02 13:54
0e1489eb  Completed  metric   #1        1        3     121    2026-12-02 13:54  2026-12-02 13:54
```

Once the server answers, only #4 leaves. #3 never does:

```
$ lm export resume weekly-orders
export weekly-orders resumes: 1 delivery waiting, the oldest goes now.
$ lm export runs weekly-orders
ID        STATUS     TRIGGER  DOCUMENT  ATTEMPT  ROWS  BYTES  STARTED           ENDED             FAILURE
1e4051b1  Completed  metric   #4        2        3     122    2026-12-02 13:55  2026-12-02 13:55
0409b749  Failed     metric             1                     2026-12-02 13:55  2026-12-02 13:55  publication
8309505b  Completed  metric   #2        1        3     121    2026-12-02 13:54  2026-12-02 13:54
0e1489eb  Completed  metric   #1        1        3     121    2026-12-02 13:54  2026-12-02 13:54
```

A transfer already under way finishes with the result it read. A result published meanwhile leaves
right after it.

**When a publication cannot leave**, `lm export list` says why under `STATE`. Here the metric was
re-applied without its `weekly_orders` measure, which the Export reads:

```
$ lm metric apply -f orders-by-week-without-count.yaml
Applied metric "orders_by_week" (definition version 3)
$ lm export list
NAME           SOURCE                 SCOPE  DESTINATION  ON                               STATE
weekly-orders  metric orders_by_week  desk   sftp         newest result of orders_by_week  waiting: metric orders_by_week has no column weekly_orders
```

| `waiting:` | Fix |
|---|---|
| `metric M does not exist` | Apply the metric again, or point the Export at another one. Until then, nothing is published. |
| `scope S is not metric M's` | Give the Export the metric's scope, or the metric the Export's. |
| `metric M is not materialised` | Add `materialize: true` to the metric. |
| `metric M has no column C` | Put the column back in the metric, or remove it from the Export. |
| `metric M is not computed yet` | Wait for its first result, `lm metric get` shows it. |

While the scope, `materialize` or a column is wrong, each publication ends as a `Failed` run with
the reason `definition`. A metric not computed yet keeps the delivery waiting until its first result.
Once the metric is fixed, its next result leaves. When its bytes are the same as the last file, the run ends `Unchanged`:

```
$ lm metric apply -f docs/apps/demo/metrics/30-orders-by-week.yaml
Applied metric "orders_by_week" (definition version 4)
$ lm export runs weekly-orders
ID        STATUS     TRIGGER  DOCUMENT  ATTEMPT  ROWS  BYTES  STARTED           ENDED             FAILURE
8e38686b  Unchanged  metric   #6        1        3     122    2026-12-02 13:56  2026-12-02 13:56  same bytes as /inbound/orders-by-week-4.csv
de7788f2  Failed     metric             1                     2026-12-02 13:55  2026-12-02 13:55  definition
1e4051b1  Completed  metric   #4        2        3     122    2026-12-02 13:55  2026-12-02 13:55
…
```

### The same bytes are not sent again

The run renders the whole file first. When it has the same bytes as the last file this Export
delivered to the same address, nothing is written, and the run ends `Unchanged`. Result #6 above is
one: the metric came back with the numbers of #4.

```
$ lm export status weekly-orders 8e38686b
Run           8e38686b-6cbf-442a-b9bf-a4a9aac115ac
Export        weekly-orders
Metric        orders_by_week
Scope         desk
Destination   sftp
Status        Unchanged
Trigger       metric
Attempt       1
Started       2026-12-02 13:56:06
Ended         2026-12-02 13:56:06
Rows          3
Bytes         122
SHA-256       fbc575edadc6b34dc660a963026634067729547e47701436ec4c8a73dbc8538a
Generation    6
Same as       /inbound/orders-by-week-4.csv
```

- The comparison is on the bytes. A new measure the Export does not read changes nothing, so the run
  ends `Unchanged`. A column, an order or a formatter of the Export that changes the bytes sends the
  next result.
- The comparison is per address: the destination's host, port, user and path, or its endpoint,
  bucket, region and key. No `port` and `port: 22` are one address, and so are
  `https://s3.partner.test` and `https://s3.partner.test/`. A secret, the host key, a comment or
  the key order are not part of it.
- An address the Export never delivered to has nothing to compare with: its first file leaves. An
  address it comes back to compares with its own last file.
- An empty result sends a file with its header only. A second one in a row ends `Unchanged`.
- A sum or an average over a floating-point column may differ in its last digit between two results.
  Those bytes differ, so the file leaves.

### When the hand run is refused

The first `lm export run` was typed right after the metric's last apply, the second once result #6 had ended
`Unchanged`:

```
$ lm export run weekly-orders
Error: API error 409: metric orders_by_week is not computed yet
$ lm export run weekly-orders
Error: API error 409: already delivered: /inbound/orders-by-week-4.csv
```

- **`not computed yet`:** the metric has no result, right after its apply for instance. Run it again
  once `lm metric get` answers.
- **`already delivered`:** the current result was already handled at this address. The answer names
  where its bytes are. The next result can leave.
- **`already waiting`:** a delivery of this Export waits for its turn.
- **`is paused` or `is suspended`:** the partner's server failed ([below](#when-the-partners-server-fails)).
  Nothing leaves until `lm export resume`, so the hand run is refused rather than left waiting.

### When the partner's server fails

The queue behaves as for an Export on a Workflow entry
([When the destination fails](exports-on-entry.md#when-the-destination-fails)):

- **The server does not answer, or the hub stopped during the transfer:** the queue is paused, and tries again by itself.
- **The server refuses the configuration:** the queue is suspended, until you apply the Export again or run
  `lm export resume`.

The delivery that waits sends the newest result when it leaves, not the one that failed. `lm export retry <run>` sends the
current result. It is refused while a delivery waits or a run is in flight.

### What the partner can count on

- The newest result, once nothing is in flight. A transfer that already read its result may finish.
  A newer result leaves after it.
- One file per result at most, named by `${generation}`. The ids have gaps: above, the partner holds
  `orders-by-week-2.csv`, then `orders-by-week-4.csv`.
- A purge of the metric's source withdraws its result, and the hub computes it again over what
  remains. That result leaves: when nothing remains, a file with its header only.
- Not every result: a result that is replaced before it leaves never leaves.

## Not in this version

- By hand or on each publication, never on a cron.
- The newest result, never every result in order.
- No resend of bytes an address already holds.
- No file per group of the result: one Export per partner, each with its `spec.filter`.
