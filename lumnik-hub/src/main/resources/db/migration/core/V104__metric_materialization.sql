-- V104 — a materialised metric (#2156): the generations a build publishes, their points, the durable refresh
-- obligation and the order token that keeps a late build from overwriting a newer one. Under schema core, never
-- connector: there the prefix metric_ is reserved for metric views (V103).
-- A metric's delete cascades to its generations, their points and its refresh obligation; invalidation and
-- materialize: false still delete explicitly (the metric row stays).

ALTER TABLE core.metric_manifest ADD COLUMN materialize BOOLEAN NOT NULL DEFAULT false;

-- Monotonic across restarts and tenants: each event that makes a metric stale takes the next value.
CREATE SEQUENCE core.metric_request_seq;

CREATE TABLE core.metric_generation (
    id                 BIGINT      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id          BIGINT      NOT NULL,
    metric             TEXT        NOT NULL REFERENCES core.metric_manifest (name) ON DELETE CASCADE,
    definition_version INTEGER     NOT NULL,
    request_seq        BIGINT      NOT NULL,      -- the order token of the request this generation answered
    triggering_run_id  UUID,                      -- the run whose event asked for it, when one did
    watermark          JSONB       NOT NULL,      -- source table -> last landed run, or null
    as_of              TIMESTAMPTZ,               -- max ended_at in the watermark; null when no source landed
    computed_at        TIMESTAMPTZ NOT NULL,
    points             INTEGER     NOT NULL,
    current            BOOLEAN     NOT NULL DEFAULT false,
    UNIQUE (id, tenant_id)                        -- the target of the points' tenant-checked foreign key
);

-- At most one current generation per tenant and metric.
CREATE UNIQUE INDEX metric_generation_current_idx ON core.metric_generation (tenant_id, metric) WHERE current;

-- The partial unique index above leads with tenant_id and covers only current rows: the cascade (and any delete by
-- metric) would scan without this one.
CREATE INDEX metric_generation_metric_idx ON core.metric_generation (metric);

-- No unique index on group_key: one point per group is the build's GROUP BY, and a B-tree entry on a long text
-- dimension would pass PostgreSQL's index row limit and refuse the build.
CREATE TABLE core.metric_point (
    generation_id BIGINT NOT NULL,
    tenant_id     BIGINT NOT NULL,                -- repeated, so RLS reads one table
    group_key     JSONB  NOT NULL,                -- the dimension and grain values
    measures      JSONB  NOT NULL,                -- measure name -> value
    disputed      BIGINT NOT NULL,                -- the group's _disputed count
    FOREIGN KEY (generation_id, tenant_id) REFERENCES core.metric_generation (id, tenant_id) ON DELETE CASCADE
);

CREATE INDEX metric_point_generation_idx ON core.metric_point (generation_id);

-- The obligation: one row per tenant and metric, bumped by each event while pending.
CREATE TABLE core.metric_refresh (
    tenant_id          BIGINT      NOT NULL,
    metric             TEXT        NOT NULL REFERENCES core.metric_manifest (name) ON DELETE CASCADE,
    request_seq        BIGINT      NOT NULL,      -- nextval('core.metric_request_seq') of the latest event
    definition_version INTEGER     NOT NULL,      -- the version the latest event asked for
    reason             TEXT        NOT NULL,      -- run, apply, resolution, purge or sweep
    triggering_run_id  UUID,
    requested_at       TIMESTAMPTZ NOT NULL,      -- when the metric last became stale, kept across bumps while pending
    attempts           INTEGER     NOT NULL DEFAULT 0,
    next_attempt_at    TIMESTAMPTZ NOT NULL,
    last_error         TEXT,                      -- structural, never a value (#1090)
    PRIMARY KEY (tenant_id, metric)
);

-- The primary key leads with tenant_id: the cascade from a metric's delete needs its own index on metric.
CREATE INDEX metric_refresh_metric_idx ON core.metric_refresh (metric);

-- The policy of V56 and the t_* tables, with an explicit WITH CHECK; enabled, not forced, like every hub table (the
-- owner lumnik_admin has BYPASSRLS). The system sentinel '0' matches no row, on purpose: cross-tenant work runs on the
-- admin pool, filtering tenant_id by hand.
ALTER TABLE core.metric_generation ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON core.metric_generation
    USING      (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint);

ALTER TABLE core.metric_point ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON core.metric_point
    USING      (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint);

ALTER TABLE core.metric_refresh ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON core.metric_refresh
    USING      (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint);

-- lumnik_readonly reads the generations and points only: a materialised metric view is security_invoker and the chat
-- reads it as that role. The refresh obligation stays closed to it. Guarded on the roles' existence, like V56.
DO $$
BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'lumnik_app') THEN
    GRANT SELECT, INSERT, UPDATE, DELETE ON core.metric_generation, core.metric_point, core.metric_refresh
      TO lumnik_app;
    GRANT USAGE ON SEQUENCE core.metric_request_seq TO lumnik_app;
  END IF;
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'lumnik_readonly') THEN
    GRANT SELECT ON core.metric_generation, core.metric_point TO lumnik_readonly;
  END IF;
END $$;
