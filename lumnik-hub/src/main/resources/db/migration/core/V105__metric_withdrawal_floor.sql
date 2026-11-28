-- V105 — a materialised metric's withdrawal floor and the worker's indexes (#2156 PR 2, review).
-- The floor: the token a withdrawal drew for this tenant and metric. A generation built from a snapshot taken before a
-- withdrawal answers an older token, so it must never publish: the publish refuses any token below the floor while the
-- obligation is pending. NULL: never withdrawn. Raised only by a withdrawal (greatest), kept across the bumps of later
-- requests, gone with the obligation it rides.
-- The indexes: the drain's due scan, and the reads of one metric's generations tenant by tenant.
ALTER TABLE core.metric_refresh ADD COLUMN withdrawn_seq BIGINT;

-- MetricRefreshStore.due: WHERE next_attempt_at <= now() ORDER BY next_attempt_at.
CREATE INDEX metric_refresh_due_idx ON core.metric_refresh (next_attempt_at);

-- The publish's delete of one tenant's non-current generations, the sweep's reads by metric, the cascade by metric.
DROP INDEX core.metric_generation_metric_idx;
CREATE INDEX metric_generation_metric_tenant_idx ON core.metric_generation (metric, tenant_id);
