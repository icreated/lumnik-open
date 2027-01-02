# Observability

> Health probes and Prometheus metrics, live on every boot; OpenTelemetry tracing, off until
> you point it at a collector. No dashboards, alert rules or RAG/chat metrics ship with them.

## What's exposed out of the box

| Endpoint | What it answers | Where |
|---|---|---|
| `GET /q/health` | overall UP/DOWN, all checks (the database connections) | port 9000 |
| `GET /q/health/live` | "the process is alive" — watched by the selfhost compose healthcheck | port 9000 |
| `GET /q/health/ready` | "I can serve traffic" — the Helm chart's startup and readiness probe | port 9000 |
| `GET /q/metrics` | Prometheus text format: JVM, HTTP server, and the [domain metrics](#domain-metrics) below | port 9000 |
| `lm module list` | each installed module, its version and whether it is active | `lm_integrator` token |

```
$ lm module list
NAME      VERSION  SCHEMA              STATUS    REASON
core      0.1.0    Platform            ACTIVE
identity  0.1.0    Identity & Tenancy  ACTIVE
llm       0.1.0    Model provider      INACTIVE  disabled:lumnik.ai.enabled
rag       0.1.0    Platform RAG        INACTIVE  disabled:lumnik.ai.enabled
```

The `/q/*` endpoints answer on the hub's **management port, 9000**, and nowhere on 8080:

- **Nothing routes it.** The selfhost compose file does not publish it, the TLS proxy answers
  `/q/*` with 404, and the Helm chart creates no Service or route for it.
- **So they carry no authentication**, though `/q/metrics` names your connectors in its labels.
- **Read them from inside:** `./deploy/selfhost/health.sh` for the health,
  `docker compose -f docker-compose.selfhost.yml exec -T hub curl -s localhost:9000/q/metrics` for
  the metrics, or `kubectl port-forward deploy/<release>-hub 9000` on a cluster. A hub in dev mode
  serves them on 9002.

`GET /api/platform/health` returns the same module data, for a monitoring probe, plus:

- the state of the Search provider;
- `keys`: [the keys that are not the right ones](backup-restore.md#started-with-other-keys);
- `views`: [the views left to bring up to date](../recipes/analyze-the-database.md#views-left-after-an-upgrade) after an upgrade.

It needs an `lm_integrator` token. The exception is a Helm install set to
dev-bypass: there **every** endpoint answers without one
([Security](../security/index.md#before-you-expose-the-hub)).

## Scraping with Prometheus

Point a scrape job at `/q/metrics` on port 9000, from a Prometheus that runs in the same network
as the hub (the compose network, or the cluster):

```yaml
scrape_configs:
  - job_name: lumnik-hub
    metrics_path: /q/metrics
    static_configs:
      - targets: ["hub:9000"]
```

No push gateway, no agent.

On Helm, a NetworkPolicy keeps port 9000 closed to every pod. Name the pods that scrape it in
`hub.managementFrom`, as NetworkPolicy peers. This example opens it to every pod of the
`monitoring` namespace:

```yaml
hub:
  managementFrom:
    - namespaceSelector:
        matchLabels:
          kubernetes.io/metadata.name: monitoring
```

A `podSelector` alone matches pods of the hub's namespace only. The probes and
`kubectl port-forward` reach the port without it, on most network plugins. If yours also filters
traffic from the node (Cilium's host firewall, for example), add your nodes' range as an `ipBlock`.

## Domain metrics

Besides the JVM and HTTP meters, the hub emits:

| Metric | Tags | When it moves |
|---|---|---|
| `lumnik_runs_total` | `status` (`Completed`, `Partial`, `Failed`, `Cancelled`) | a connector run reaches a terminal status |
| `lumnik_rate_limited_total` | `bucket` | a request is refused `429` by [rate limiting](rate-limits.md); the tenant and the user are in the WARN log line |
| `lumnik_dead_letters_total` | `reason` | a row is quarantined to the DLQ — real losses only; benign skips (duplicates, policy-excluded) do not count |
| `csv_filesource_list_total` | `transport`, `connector` | files listed on a remote source |
| `csv_filesource_list_duration_seconds` | `transport`, `connector` | time spent listing |
| `csv_filesource_open_total` | `transport`, `connector`, `result` (`ok`/`error`) | a file open attempt |
| `csv_filesource_bytes_read_total` | `transport`, `connector` | bytes downloaded from a remote file |
| `csv_filesource_after_process_total` | `transport`, `action`, `result` | a post-ingest file action (move/delete/…) |
| `lumnik_event_consumer_lag_seconds` | `consumer` | every minute: the age of the first event this consumer has not read, `0` when it read all it may |
| `lumnik_events_held` | `cause` (`open_transaction`, `restored_database`) | every minute: the events no consumer may read yet. `open_transaction`: held for more than 2 minutes behind an older database transaction. `restored_database`: written on another PostgreSQL server, before a restore |
| `lumnik_events_check_age_seconds` | — | continuously: the time since the hub last read the two gauges above, or since it started. Normally about a minute |
| `lumnik_metric_materialize_total` | `outcome` (`published`, `superseded`, `ddl_preempted`, `timeout`, `error`, `skipped`) | a computation of a [materialised metric](../apps/metrics.md#heavy-metrics) ends. Watch `timeout` and `error`: the figure served is an older one |
| `lumnik_search_projection_lag_seconds` | — | age of the oldest change not yet in a search index |
| `lumnik_search_projection_lagging_indexes` | — | how many search indexes have a pending change |
| `lumnik_search_rebuild_total` | `outcome` | a search index rebuild ends |
| `lumnik_search_rebuild_duration_seconds` | `outcome` | how long that rebuild took |
| `lumnik_search_catchup_failures_total` | — | a search index catch-up attempt failed |

```
$ docker compose -f docker-compose.selfhost.yml exec -T hub curl -s localhost:9000/q/metrics | grep '^lumnik_'
lumnik_runs_total{status="Failed"} 1.0
lumnik_runs_total{status="Completed"} 5.0
lumnik_dead_letters_total{reason="MalformedSource"} 2.0
```

- **A meter appears once its event has happened** on this process: absence means "not yet", not
  "broken". The `lumnik_search_*` meters appear only on a hub built with a
  [Search provider](../search/search-indexes.md#choosing-a-provider).
- **The lag and the held events disappear when their check fails.** When the check hangs, on a
  database that no longer answers, they keep their last value: `lumnik_events_check_age_seconds`
  tells it. Every hub on the same database gives the same values: take the maximum, not the sum.
- **The run record (`lm run get`) is the reference.** A counter may count a run twice.
- **`csv_filesource_*` moves only for `lm csv ingest`.** Scheduled CSV connector runs do not emit
  it: watch `lumnik_runs_total` and the DLQ for them.

## What to alert on

- **`Partial` runs**, more than `Failed`. A failed run is loud. A partial one wrote what it read,
  but did not read everything. `lm run get <id>` says why, on its `• run partial:` line.
- **An event consumer that no longer moves**: `lumnik_event_consumer_lag_seconds` above a few minutes. Consumers feed
  the processes, the exports on an event, the webhooks and the emails: when one stops, they go silent
  and nothing else turns red.
- **Events held**: `lumnik_events_held` above `0`. The hub's log says what to do for each cause: end
  the database session left open, or restart the hub after a restore.
- **The check itself**: `lumnik_events_check_age_seconds` above 5 minutes. The two gauges above say
  nothing until it falls again.
- **Per-connector history** is in the run ledger, not in Prometheus:

```
$ lm run list --connector orders
ID        CONNECTOR  ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
1973013e  orders     default   Completed  9   9    0        0             2026-12-28 21:34  2026-12-28 21:34  2026-12-28 21:34
33a55e89  orders     default   Completed  10  10   0        0             2026-12-28 21:33  2026-12-28 21:33  2026-12-28 21:33
a6e64c89  orders     default   Completed  10  8    2        2             2026-12-28 21:32  2026-12-28 21:32  2026-12-28 21:32
```

## Scheduled background work

Each hub runs these jobs. A job still busy at its next turn skips that turn. A job with a property in the third column
runs at the cadence that property sets; the others are fixed.

| Job | Cadence | Property | What it does |
|---|---|---|---|
| Connector scheduler | every 1 min | | starts each connector whose `spec.schedule` is due; marks runs left `Running` by a dead process as `Failed`; logs a warning when a tenant's scheduled endpoints have waited 5 minutes for [its own runs](../connectors/index.md#several-runs-at-once) |
| Connector run queue | every 5 s | `lumnik.run-queue.poll-interval` | starts queued manual connector runs ([run queue](upgrade.md#turning-on-the-run-queue)) |
| Run cancels | every 2 s | `lumnik.run-cancel.every` | cancels the runs of this hub that another hub was asked to cancel |
| Expected deliveries | every 15 min | `lumnik.delivery.sweep.every` | judges each [expected delivery](../connectors/expected-delivery.md#a-file-that-did-not-come-an-expected-delivery): opens the decision of a file that did not come. The end of a run judges its own connector at once; this catches the rest |
| Metric builds | every 5 s | `lumnik.metric.materialize.drain-every` | computes the [materialised metrics](../apps/metrics.md) a run or an apply made due, one at a time |
| Metric sweep | every 1 min | `lumnik.metric.materialize.sweep-every` | checks each materialised metric of each tenant against what it reads: a build when a run changed it, a newer `data as of` when runs only landed. It catches what a run's own trigger missed |
| Process evaluation | every 5 s | | evaluates new events against each [`kind: Process`](../apps/processes.md) and writes its decisions |
| Processes on a metric | every 5 s | `lumnik.process.metric.every` | evaluates the Processes on a metric when it publishes |
| Process rechecks | every 30 s | `lumnik.process.metric.recheck-every` | finishes the rechecks of a Process on a metric that an apply left undone: a hub stopped right after it, a recheck that failed |
| Process baselines | every 2 s | `lumnik.process.baseline.every` | reads every row once for a new Process on rows, silently, a page at a time, before its changes count |
| Process clock | every 1 min | `lumnik.process.clock-sweep.every` | re-evaluates the Processes on rows whose result can change while the row does not: a condition that [reads the clock](../apps/processes-time.md#a-condition-that-reads-the-clock), a duration, `held by`, or an entity with [spans](../entities-readings.md#time-in-a-condition-spans). A row that enters this way raises its decision, though the row itself did not change |
| Process row sweep | every 10 min | `lumnik.process.subject-sweep.every` | forgets what a Process on rows holds of a row that is gone, so the row, back, enters again |
| Lookup fan-out | every 2 s | `lumnik.process.fanout.every` | evaluates again each row that a change in a lookup table reaches, a page at a time |
| Process indexes | every 1 min | | keeps built the indexes a Process on an Entity reads |
| Entity views after an upgrade | every 1 min | `lumnik.entity.view-upgrade.every` | after an upgrade, brings the views of the entities up to date. Nothing to do |
| Workflow dormancy sweep | every 15 min | `lumnik.workflow.sweep.every` | flags documents sitting unmoved past their [dormancy threshold](../apps/workflows.md#dormancy-the-memory-of-the-breathing) |
| Workflow due-date sweep | every 15 min | `lumnik.workflow.sweep.every` | flags documents whose [due date](../apps/workflows.md#due-date-a-deadline-the-data-carries) has passed in a due state |
| Workflow entries | every 5 s | `lumnik.workflow.entries.every` | evaluates each changed row against the entries of each Workflow on its table |
| Workflow entry baselines | every 10 s | `lumnik.workflow.entries.baseline-every` | starts an entry: records where each document stands, silently, before its changes count |
| Export scheduler | every 1 min | | starts each export whose schedule is due |
| Export run queue | every 5 s | `lumnik.run-queue.poll-interval` | starts queued on-demand export runs |
| Exports on an entry | every 5 s | `lumnik.export.entries.every` | reserves one delivery for each Export subscribed to a Workflow entry |
| Exports on a metric | every 5 s | `lumnik.export.metrics.every` | reserves one delivery of a metric's newest result for each subscribed Export, unless one already waits |
| Export deliveries | every 5 s | `lumnik.export.entries.drain-every` | delivers what the two above reserve, one at a time per Export, in order. A reservation and the end of a run also start it at once |
| Webhook delivery | every 5 s | | delivers new events to the tenant's integrations (`lm integration`) |
| Webhook retry | every 30 s | | re-attempts each failed delivery once per turn, three attempts in all — the failure journal (`lm outputs`) |
| Email delivery | every 5 s | | mails events matching notification rules (`lm notify`); mocked until the SMTP settings are set |
| Email retry | every 30 s | | sends a failed mail again, three attempts in all, then gives it up (`lm notify deliveries`) |
| Held events | every 1 min | | logs a warning when events have waited more than 2 minutes for an older database transaction ([a transaction left open](../outputs.md#events-arrive-late-or-not-at-all)) |
| Search projection | every 1 min | | brings search indexes up to date (Search provider builds only) |
| Search marks | every 1 min | | marks for the search projection the rows a run's own trigger missed (Search provider builds only) |
| Audit trail | every 2 s | | moves new audit entries into the audit trail |
| Event retention purge | daily 04:30 | | trims the event outbox — never past what the slowest consumer has seen |
| Audit retention purge | daily 04:45 | | trims the audit trail past its window (default 365 d; `0` disables) |
| Webhook journal purge | daily 05:00 | | trims the webhook delivery journal (default 90 d) |

Left out: the jobs that only tidy the hub's own memory. They close idle source connection pools, drop the cached
tokens and session cookies of REST sources, and refresh the hub's copy of the Entities.

The retention windows are in [sizing](sizing.md#storage-the-sizing-question-this-page-does-not-answer).

**Changing a cadence.** A property's environment variable is its name in capitals, with `_` for `.` and `-`:
`lumnik.delivery.sweep.every` is `LUMNIK_DELIVERY_SWEEP_EVERY`. A shorter cadence acts sooner and reads the database
more often.

- Self-host: `docker-compose.selfhost.yml` passes `LUMNIK_WORKFLOW_SWEEP_EVERY` and `LUMNIK_RUN_QUEUE_POLL_INTERVAL`
  from the root `.env`; recreate the hub after setting them. A line in `.env` does not reach the hub for
  any other one: put it in a small override file next to the compose file, for example every 5 minutes for
  expected deliveries:

  ```yaml
  # cadence.yml
  services:
    hub:
      environment:
        LUMNIK_DELIVERY_SWEEP_EVERY: 5m
  ```

  ```bash
  docker compose -f docker-compose.selfhost.yml -f cadence.yml up -d hub
  ```

  Also name every overlay file you started with (`-f docker-compose.tls.yml`), as in
  [Turning up the volume](../recipes/logs.md#turning-up-the-volume).

- Helm (cloud edition): `runQueue.pollInterval` for the run queues; any other one through `hub.extraEnv`, as in
  [rate limits](rate-limits.md#tuning).

## Traces to a collector

OpenTelemetry is off in the shipped stacks:

- The `dev` profile disables it.
- The selfhost compose file defaults `QUARKUS_OTEL_SDK_DISABLED` to `true` (no collector ships).
- The Helm chart (cloud edition) sets `QUARKUS_OTEL_SDK_DISABLED: "true"` in the hub ConfigMap, for the same reason.
  Check what your release renders:

  ```console
  $ helm template lumnik deploy/helm/lumnik -f my-values.yaml -s templates/hub-configmap.yaml | grep OTEL
    QUARKUS_OTEL_SDK_DISABLED: "true"
  ```

- Only traces are exported — no OTel metrics or logs.

To send traces, run a collector that takes OTLP over gRPC. Point the hub at the collector's gRPC port, 4317 by
default. Its HTTP port, 4318, does not take gRPC. Set on the hub container:

```bash
QUARKUS_OTEL_SDK_DISABLED=false
OTEL_EXPORTER_ENDPOINT=http://your-collector:4317   # default: http://localhost:4317
```

Self-host: set both in the root `.env` and recreate the hub. Helm (cloud edition): pass both through
`hub.extraEnv` — an entry there wins over the ConfigMap's default. Both gestures are in [rate limits](rate-limits.md#tuning).

## Logs

Every console line carries the tenant id (blank outside a tenant's request). The `prod` profile writes JSON lines, ready for your log
shipper. Recipes: [logs](../recipes/logs.md).

## What does not exist { #what-does-not-exist }

- **No dashboards or alert rules** — bring your own Grafana.
- **No per-connector tag on `lumnik_runs_total`** — use `lm run list --connector`.
- **No row-count or duration metric per run** — those are on the run record (`lm run get`).
- **No RAG/chat metrics** — token usage, ask-to-SQL verdicts and abstentions are not metered.
- **No OTel metrics or logs export** — traces only.

## Troubleshooting

| Symptom | Cause | Fix |
|---|---|---|
| `lumnik_runs_total` / `lumnik_dead_letters_total` absent from `/q/metrics` on a fresh boot | nothing has happened yet on this process | Trigger a run, or read the run record (`lm run get`). |
| A scheduled CSV connector shows nothing under `csv_filesource_*` | those meters move only for `lm csv ingest` | Watch `lumnik_runs_total` and the DLQ instead. |
| No traces reach the collector | OTel is disabled in the shipped stacks | See [Traces to a collector](#traces-to-a-collector). |
| `GET /api/platform/health` returns `401`/`403` | it needs an `lm_integrator` token | Use an `lm_integrator` account (then `lm module list`), or `/q/health` for up/down only. |
| Set `LUMNIK_WORKFLOW_SWEEP_EVERY` in `.env`, cadence unchanged | the hub reads it at startup only | Recreate the hub; see [Scheduled background work](#scheduled-background-work). |

## Three questions, three commands

| Your question | Ask |
|---|---|
| Is the hub up and ready? | `/q/health`, on the management port |
| Which modules does it carry, and do they run? | `lm module list` |
| Can I trust this business figure this morning? | `lm status` ([Vitals and Lux](../apps/lux.md)) |

