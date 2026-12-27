# Sizing & load tests

## The short answer

| Measured on | Load | Result |
|---|---|---|
| a VPS, 4 vCPU / 16 GB / NVMe, self-host + TLS proxy | 50 concurrent users on the read surface | p95 ≈ 11 ms, 0 errors, ~112 requests/s |
| a laptop (Docker VM, 10 CPU / 7.6 GB), PostgreSQL Search provider | search alone, 50 000 rows per index | p95 87–140 ms |

- Not measured: `ask`, chat and RAG search. The model is the cost there: size its machine on its own.
- Not measured: ingestion. It is a batch; its cost shows in each run.
- Disk is your own question: see [Storage](#storage-the-sizing-question-this-page-does-not-answer).

## Memory — the hub's heap

The heap is the memory the hub keeps your data in while it loads it.

| You run | The heap is | To change it |
|---|---|---|
| the Helm chart | 60 % of `hub.resources.limits.memory` | raise the limit |
| `up.sh` | 25 % of the machine | `LUMNIK_JAVA_OPTIONS` in `.env` |
| the image alone | 60 % of the container's memory, or of the machine's when it has no limit | `JAVA_TOOL_OPTIONS` |

- **The value replaces both options.** Write them together:
  `-XX:MaxRAMPercentage=40 -XX:+ExitOnOutOfMemoryError`.
- **A hub out of memory stops**, and Docker or Kubernetes starts it again. The runs it was doing are
  `Failed`; start them again.
- **A REST answer is at most 1/16 of the heap**, and never more than `lumnik.outbound.max-response-mb` (64 MiB).
  Past it, the run says so: ask the source for smaller pages, or give the hub more memory.
- **Large REST answers wait for each other.** Two runs that each read an answer of tens of MiB take
  turns. The one that waits is `Running (waits its turn)` in `lm run list`; `lm run cancel` ends the wait.
- **A wait can be long.** A slow source may take up to 15 minutes to send one answer, and several runs in line add up.
  Give the hub more memory, or ask the sources for smaller pages.
- **One CSV row is at most 16 million characters.** Past it, the run is `Failed` and names the line. The rows
  before it are loaded; the file stays where it is. Most often a quote is opened there and never closed.

## Storage — the sizing question this page does NOT answer

The load tests below measure throughput and latency, not disk. What grows, and what is purged:

| Data | Purged? | When | Window | Setting |
|---|---|---|---|---|
| Ingested tables (`connector.t_*`), run history | never ([no retention policy](../security/gdpr.md#where-personal-data-can-live)) | when the connector is deleted, or by hand | — | — |
| Event outbox | yes, never past the slowest consumer | daily 04:30 | 30 days | `LUMNIK_EVENTS_RETENTION_DAYS` |
| Audit trail | yes | daily 04:45 | 365 days (`0` disables) | `LUMNIK_AUDIT_RETENTION_DAYS` |
| Webhook delivery journal (payloads and receiver responses) | yes | daily 05:00 | 90 days | `LUMNIK_WEBHOOKS_DELIVERY_RETENTION_DAYS` |

An open decision is never purged. A tenant that never acks keeps all its decisions, so the
outbox grows with them: ack what is done (`lm inbox ack`). An acked decision is deleted together
with its ack, one retention after the ack.

No disk metric ships ([observability](observability.md)): supervise the PostgreSQL disk yourself.
Check the database size from the repo root:

```
$ docker compose -f docker-compose.selfhost.yml exec postgres psql -U lumnik -d lumnik \
    -c "SELECT pg_size_pretty(pg_database_size('lumnik'))"
 pg_size_pretty
----------------
 11 MB
(1 row)
```

- **No growth multiplier is measured.** The mirror is roughly your declared source tables plus
  system columns. The chat's own content stays small: your workflows and one entry per loaded file,
  never a row.
- **[Backups](backup-restore.md) grow with the mirror**; `backup.sh --keep N` bounds how many
  dumps you keep.

## Throughput & latency — the measured part

--8<-- "loadtest/README.md"

---

The scenarios live in [`loadtest/`](https://github.com/icreated/lumnik-open/tree/main/loadtest);
deploy first ([self-host](../deploy.md)), then size.
