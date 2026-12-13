# Load tests — sizing the hub with k6

Measure what a lumnik deployment can serve, find the knee of the curve, and turn it into an
infrastructure sizing decision. Scenarios are [k6](https://k6.io) scripts; nothing to install —
the runner uses the `grafana/k6` Docker image.

## Quickstart (against a running self-host stack)

```bash
lm login                                  # once: lm holds your session (lm 1.10.0 or later)
./loadtest/run.sh smoke.js                # prove the harness: auth + routes, ~10 s
MAX_VUS=25 ./loadtest/run.sh read-mix.js  # the sizing ramp, ~2.5 min
```

The shipped clients take no password: `run.sh` takes its token from `lm token --fresh`, renewed
when the run starts, so the run gets its whole 5 minutes. `K6_TOKEN` passes one of your own. On a
throwaway realm (the Search sizing stack, a kind cluster), `K6_USER` / `K6_PASSWORD` / `KC_URL` mint
one by password on `lumnik-smoke`, a client only those realms carry. Set `BASE_URL` for another hub.

## What is measured — and what is not

**Measured:** the hub's read surface, weighted like integrator usage — `/api/platform/version`,
`/api/platform/connectors`, `/api/platform/runs`, `/api/views`, `/api/workflows`, `/api/inbox`,
`/api/entities/conflicts`. Every one answers `200` even on an empty stack, and every request is
authenticated and tenant-scoped.

**Not measured:**

- **`ask` / chat / RAG search** — the model dominates their cost. Size the model on its own hardware.
- **Ingestion** — a scheduled batch, not concurrent users; its cost is in the run reports.

## The sizing method

1. Run `smoke.js` first, twice (the first run warms the JVM). A failing smoke means the harness
   is wrong, not the hub.
2. Ramp `read-mix.js` at increasing `MAX_VUS` (25 → 50 → 100 …) until p95 bends sharply upward
   or `http_req_failed` leaves zero. The last clean step is this deployment's capacity.
3. Watch `docker stats` on the hub and PostgreSQL during the ramp. **The knee is usually the
   database**: pool saturation shows as latency, not errors.
4. Record one line per run in the sizing table:

| date | hardware (CPU/RAM) | stack | MAX_VUS | p95 worst endpoint | failed | verdict |
|---|---|---|---|---|---|---|
| 2026-08-17 | M1 Max / 64 GB | selfhost compose (image 2026-07-12, `ONLY` 5 surfaces¹) | 25 | runs: 210 ms | 0.00% | clean |
| 2026-08-17 | M1 Max / 64 GB | selfhost compose, full 7-surface mix | 25 | connectors: 50 ms | 0.00% | clean — ~51 rps |
| 2026-08-17 | M1 Max / 64 GB | selfhost compose, full 7-surface mix | 50 | runs: 50 ms | 0.00% | clean — ~101 rps, p95 flat vs 25 VUs |
| 2026-08-18 | VPS, 4 vCPU / 16 GB / NVMe | selfhost + TLS façade, via https² | 25 | runs: 10.6 ms | 0.00% | clean — ~56 rps |
| 2026-08-18 | VPS, 4 vCPU / 16 GB / NVMe | selfhost + TLS façade, via https² | 50 | connectors: 10.9 ms | 0.00% | clean — ~112 rps, p95 flat vs 25 VUs |

¹ that image did not have the `workflows` surface, hence `ONLY`.

² through the full public path (Caddy, TLS, the façade issuer), k6 running on the VM itself:
client network excluded, TLS included.

## Search (PostgreSQL provider)

With the PostgreSQL Search provider, the index shares the database with ingestion. This scenario
measures query latency per matching mode, ingestion speed, index catch-up time, and what each does
to the other. It runs on its own throwaway stack (ports 18080/18180, own volumes, a hub built with
`-Psearch`):

```bash
bash loadtest/search/stack.sh up                              # builds the hub with the provider the first time (slow); REBUILD=1 forces a rebuild
MIN_FREE_MB=8000 bash loadtest/search-sizing.sh --tiers 10000 # writes loadtest/search/results/<stamp>/summary.md
bash loadtest/search/stack.sh down                            # removes the stack and its volumes
```

The script refuses a tier when the Docker VM has less than `MIN_FREE_MB` free (default 15000); the
image needs about 0.6 GB plus the database.

**What a tier does.** Four entities (`sz_exact`, `sz_text`, `sz_fuzzy`, `sz_prefix`) carry the
same generated rows and differ only in their matching mode. `N` is rows **per entity**. Three
phases run from the same starting point:

| phase | what runs | what it answers |
|---|---|---|
| A | the query mix at 20 requests/s for 60 s | latency with nothing else running |
| B | ingestion of N/10 more rows per entity, no search load | ingestion speed and catch-up on their own |
| C | the same ingestion while the query mix keeps its rate, until the index has caught up | what sharing the database costs both sides |

- B and C each start from the same saved copy of the database, so the comparison is contention,
  not extra volume.
- The corpus comes from a fixed seed: 70 % canonical values, 15 % one-letter typos,
  10 % abbreviations, 5 % phonetic variants.
- **Caught up** means: for all four indexes, lag 0, document count equal to the rows ingested,
  and that count fresh. Lag 0 alone proves nothing — it reads 0 before projection starts.
- Catch-up pace is set by `LUMNIK_SEARCH_PROJECTION_CATCHUP_BUDGET` (default 30 s per minute; see
  [How fast an index catches up](../search/search-indexes.md#how-fast-an-index-catches-up)).

### Observed on one machine — an envelope, not a capacity

MacBook Pro M1 Max, 64 GB; Docker Desktop VM with 10 CPUs and 7.6 GB; hub and PostgreSQL in
containers next to Keycloak; 2026-10-01. Rate 20 requests/s, catch-up budget 30 s. Each cell is
**run 1 / run 2**, each on a fresh stack.

**N = 10 000 rows per entity** (40 000 in total, plus one seed row each):

| phase | exact p95 ms | text p95 ms | fuzzy p95 ms | prefix p95 ms | ingestion, rows/s (4 entities) | catch-up s | max lag during the load, s | max lag to convergence, s |
|---|---|---|---|---|---|---|---|---|
| A — search alone | 61 / 71 | 34 / 39 | 60 / 77 | 35 / 39 | — | — | — | — |
| B — ingestion alone | — | — | — | — | 5 063 / 4 938 | 40 / 38 | 0 / 0 | 38 / 32 |
| C — search during ingestion | 70 / 72 | 46 / 41 | 70 / 79 | 44 / 39 | 3 540 / 4 444 | 52 / 47 | 0 / 0 | 47 / 41 |

**N = 50 000 rows per entity** (200 000 in total, plus one seed row each):

| phase | exact p95 ms | text p95 ms | fuzzy p95 ms | prefix p95 ms | ingestion, rows/s (4 entities) | catch-up s | max lag during the load, s | max lag to convergence, s |
|---|---|---|---|---|---|---|---|---|
| A — search alone | 121 / 108 | 94 / 87 | 118 / 108 | 140 / 114 | — | — | — | — |
| B — ingestion alone | — | — | — | — | 13 699 / 18 018 | 54 / 66 | 0 / 0 | 38 / 43 |
| C — search during ingestion | **3 653 / 349** | **2 222 / 195** | **4 213 / 381** | **2 031 / 195** | 3 311 / 6 623 | 42 / 57 | 0 / 1 | 44 / 58 |

| Finding | Figures |
|---|---|
| Search alone holds a 500 ms budget | p95 87–140 ms at 50 000 rows (p99 ≤ 188 ms); runs agree within 25 % |
| Search during ingestion at 50 000 rows is **not settled** | run 2: 195–381 ms; run 1: 2.0–4.2 s (p50 ~100 ms in both) — no figure is claimed |
| Contention at 10 000 rows is small | p95 ≤ 79 ms; ingestion 10–30 % slower than alone |
| Catch-up | 1 000-row delta: 38–52 s; 5 000-row delta: 42–66 s, with or without search load |
| Disk after phase B / C | 10 000 rows: 79–81 / 51–52 MB; 50 000 rows: 271–273 / 195–199 MB (from 12 MB) |

- Ingestion lasts 0.8–6.0 s, timed from the hub's run reports: its rows/s is the least precise
  figure.
- Lag during the load is 0 by construction (ingestion ends before projection drains); the
  figure that moves is the lag to convergence.
- **Not measured:** 200 000 or 1 million rows per entity, the cluster provider, other hardware.

### Deciding for your own installation

Replay this scenario on your hardware at the volume and rate you expect, then apply
[Choosing a provider](../search/search-indexes.md#choosing-a-provider). Rows per tenant is not a
trigger: decide on the contention you observe and on your latency and freshness budgets.

## Metric views

A metric is a plain view, computed at read. This bench reads one at growing volumes, as an Ask does: as
`lumnik_readonly`, under RLS. It runs on its own throwaway PostgreSQL, in memory, removed by name at the end:

```bash
./loadtest/metric-bench.sh                     # 100 000, 1 000 000 and 3 000 000 rows, about 50 min
TIERS=100000 ./loadtest/metric-bench.sh        # one tier, ~2 min
```

Each row of the table is one metric read: `count` and `sum` over an entity, one source or two fused on
`order_no`. The arms:

| arm | the metric's `where` |
|---|---|
| open | `status~cours`: a column that is not a match column |
| probe | the Ask's second statement on the same view: is any group disputed? |
| match <= | `order_no<=1000` |
| match = | `order_no=500` |

### Observed on one machine

MacBook Pro M1 Max, Docker VM with 10 CPUs, PostgreSQL 16 defaults (`work_mem` 4 MB), 2026-11-23. Every row
belongs to one tenant. p95 in ms, 20 reads per arm (10 at 3 M):

| rows | one-source open | one-source probe | fused open | fused probe | fused match <=, index | fused match =, index |
|---|---|---|---|---|---|---|
| 100 000 | 890 | 822 | 1 138 | 1 086 | 52 | 1 |
| 1 000 000 | 7 888 | 7 237 | **9 801** | 9 227 | 349 | 1 |
| 3 000 000 | 23 346 | 21 374 | 29 748 | 28 122 | 1 080 | 6 |

- **The time is the entity's, not the metric's.** The entity view groups every row by its match columns and
  builds `_conflicts`, even with one source. A filter on another column applies after that, so the whole
  tenant is read.
- **A filter on a match column is applied before the grouping.** An index `(tenant_id, order_no)` serves
  `=` only. An ordering (`<=`) compares the column as text, so no index serves it.
- **The probe costs a second read.** It reads the same view again.
- Above about 500 000 rows (fused) or 600 000 (one source), the open read passes the hub's 5 s statement timeout.

## Lux

`GET /api/platform/lux` answers every vital of the tenant at once: the read a monitoring tool polls. Its budget is
50 vitals over 200 endpoints in under a second. Seed an isolated hub, never a live one, then measure:

```bash
DROP=/path/to/local-root/1 ./loadtest/lux-seed.sh              # 200 csv-file connectors, 50 metrics, 50 vitals
K6_TENANT=1 BASE_URL=http://127.0.0.1:18080 ./loadtest/run.sh lux.js    # a dev-bypass hub: no token
```

`DROP` is the tenant's folder of the hub's `LUMNIK_CSV_LOCAL_ROOT`, on the machine the hub reads it from. On a hub
with Keycloak, leave `K6_TENANT` out: `run.sh` takes a token as for the other scenarios. `MAX_VUS` (default 5),
`DURATION` (default 60s) and `P95_MS` (default 1000) tune the run.

### Observed on one machine

MacBook Pro M1 Max, 64 GB; the hub's jar on the host, PostgreSQL 18 in Docker (10 CPUs, tmpfs), one round trip
between them 0.45 ms; 2026-12-12, the machine busy besides (load average 9 to 19). The 50 seeded vitals over 200
csv-file endpoints. Before: the first Lux build (`e171f832b`, two sessions where two values are given). After: the
same data, the build that reads the trust of every result together and the business reads side by side.

| run | VUs | duration | trust reasons shown | p95 before | p95 after | median after |
|---|---|---|---|---|---|---|
| every vital attested | 5 | 60 s | 0 | 776 / 912 ms | 167 ms | 126 ms |
| every vital attested | 1 | 30 s | 0 | 677 / 849 ms | 164 ms | 140 ms |
| 50 connectors paused, 10 last runs failed | 5 | 30 s | 60 | 786 ms | 197 ms | 127 ms |
| every vital attested, 4 000 runs per endpoint | 5 | 30 s | 0 | **2 000 ms** | 210 ms | 170 ms |

One answer with no other reader, by phase, in ms (20 answers each, the mean):

| phase | before | after | before, 4 000 runs per endpoint | after, 4 000 runs per endpoint |
|---|---|---|---|---|
| the business reads, one per metric | 303 | 63 | 293 | 66 |
| the trust, one snapshot | 286 | 45 | 1 218 | 82 |
| ↳ what each entity reads | 38 | 26 | 55 | 23 |
| ↳ the newest landed run of each writer (not used) | 88 | — | 894 | — |
| ↳ the count of mutating runs per table | 35 | 6 | 97 | 42 |
| ↳ the streams beneath, their expected deliveries, the results' rows | 113 | 10 | 149 | 14 |
| the answer | 592 | 112 | 1 516 | 150 |

- **The trust is read per answer, not per vital.** In one snapshot, which the reader checks first (one more round
  trip, not in the table above): one statement for every result's row; one per
  entity read, and one per metric those entities join; one for the counts of every table beneath them all; one for
  the streams beneath those tables; one for the deliveries they expect. A joined result that is followed adds its
  row, its metric and its last error, and reads what was not read with the others. Deliveries are judged with one
  clock per batch of connectors read together, not one per answer.
- **The business reads run side by side.** Each is its own transaction on the readonly pool, as before. Every Lux
  answer of the hub together holds at most half that pool (6 of its 12 connections); the rest stays for views,
  exports and checks.
- **What grows with history.** The count of mutating runs per table, which a result is compared by: linear in that
  ledger, about 0.05 µs a row (6 ms at 200 rows, 42 ms at 800 000). Before, each answer also sorted every landed run
  of each writer: over the budget from about 1 800 runs per endpoint. Every other read takes the head of an index
  and does not grow.
- **Most of what is left is round trips.** Here a round trip costs 0.45 ms (Docker's port forward). A hub next to
  its database pays less for each.
- **Not measured:** a caller bound to scopes (the hub then checks, for each reason, which parts of its path the
  caller may know), more vitals, other hardware.

## Caveats

- **Localhost numbers size only localhost.** Size on the target hardware, over the users' network.
- **Tokens from the bundled realm live 5 minutes** (`accessTokenLifespan: 300`), and `run.sh` mints
  one per run: keep a run under 5 minutes (read-mix's default stages take under 3; a larger `STAGE`
  ends in 401s). The Search sizing stack runs its own throwaway realm with one-hour tokens; its
  orchestrator renews every 25 minutes (`SZ_TOKEN_REFRESH_S` lowers it), and phase C's k6 load does
  not, so a catch-up over an hour ends in 401s and the phase is reported failed. No token-refresh
  loop ships for other soak tests.
- **Thresholds** (`P95_MS`, default 500 ms, 1000 for lux.js) are regression gates, not SLOs; tune them per environment.
- **`ONLY=name,name`** narrows the mix explicitly; the default is always the full mix, so a missing
  endpoint goes red.

## Files

| file | role |
|---|---|
| `run.sh` | token minting + dockerised k6 invocation |
| `k6/lib.js` | endpoints, weights, auth params |
| `k6/smoke.js` | 1-VU harness check, CI-able |
| `k6/read-mix.js` | the ramping sizing scenario |
| `k6/search-mix.js` | the Search query mix at a constant arrival rate, per mode |
| `search-sizing.sh` | the Search sizing orchestrator (phases A, B and C per tier) |
| `search/stack.sh` | the throwaway `-Psearch` stack (`up`, `down`, `token`, `psql`, `pgdump`/`pgrestore`) |
| `search/snapshot.sh` | save and restore the stack's database, with a counts proof |
| `search/gen_corpus.py` | the deterministic corpus and query generator |
| `metric-bench.sh` | the metric-view read bench: a throwaway in-memory PostgreSQL, then `MetricViewBench` |
| `lux-seed.sh` | seeds a hub for Lux's budget: 200 csv-file connectors, 50 one-row metrics, 50 vitals |
| `k6/lux.js` | `GET /api/platform/lux` at constant VUs, its p95 against `P95_MS` (default 1000) |
