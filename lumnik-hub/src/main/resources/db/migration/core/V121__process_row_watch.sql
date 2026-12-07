-- V121 — a Process on rows decides on entry (#2287): what it keeps between two evaluations. One watch per row
-- Process; one subject row per subject inside, or unknown since the baseline and never seen outside (a subject without
-- a row was outside, or never seen); and, while a baseline runs, the subjects parked for the replay that ends it.

CREATE TABLE core.process_row_watch (
    process_id     UUID        NOT NULL,
    tenant_id      BIGINT      NOT NULL,
    phase          TEXT        NOT NULL,
    fingerprint    TEXT,                  -- what the baseline was taken under; null: seeded here, the next apply replaces it
    baseline_cause TEXT,                  -- what caused the baseline: an apply, an enable, the upgrade
    baseline_token UUID        NOT NULL,  -- the baseline run that may write; a reset or a claim mints a new one
    leased_until   TIMESTAMPTZ,           -- the claiming worker's lease, renewed by each batch; null: unclaimed
    reason         TEXT,                  -- why the last baseline run failed, structural; null: it has not
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (process_id, tenant_id),
    FOREIGN KEY (process_id, tenant_id) REFERENCES core.process_manifest (id, tenant_id) ON DELETE CASCADE,
    CONSTRAINT process_row_watch_phase_check CHECK (phase IN ('BASELINING', 'OBSERVING'))
);

-- The baseline worker's scan of the watches to claim.
CREATE INDEX process_row_watch_baselining_idx ON core.process_row_watch (leased_until) WHERE phase = 'BASELINING';

CREATE TABLE core.process_row_subject (
    process_id     UUID   NOT NULL,
    tenant_id      BIGINT NOT NULL,
    subject_digest TEXT   NOT NULL,   -- SHA-256 hex of the subject: bounded, whatever it holds
    subject        JSONB  NOT NULL,   -- {"match": [...]} on an Entity view, {"id": "..."} on a table: read back by a sweep
    state          TEXT   NOT NULL,
    PRIMARY KEY (process_id, subject_digest),
    FOREIGN KEY (process_id, tenant_id) REFERENCES core.process_row_watch (process_id, tenant_id) ON DELETE CASCADE,
    CONSTRAINT process_row_subject_state_check CHECK (state IN ('INSIDE', 'UNKNOWN'))
);

CREATE TABLE core.process_row_parked (
    id             BIGSERIAL PRIMARY KEY,
    process_id     UUID   NOT NULL,
    tenant_id      BIGINT NOT NULL,
    subject_digest TEXT   NOT NULL,
    subject        JSONB  NOT NULL,
    event_id       BIGINT NOT NULL,   -- the first event that touched it: the replay's dedup key
    -- one row per subject: a replay reads the subject as it is then, whatever the number of events that touched it
    CONSTRAINT process_row_parked_subject_uq UNIQUE (process_id, subject_digest),
    FOREIGN KEY (process_id, tenant_id) REFERENCES core.process_row_watch (process_id, tenant_id) ON DELETE CASCADE
);

-- A pre-drain's page and a flip's tail: one Process's parked subjects, oldest first.
CREATE INDEX process_row_parked_process_idx ON core.process_row_parked (process_id, id);

-- The policy of V108, with an explicit WITH CHECK; enabled, not forced, like every hub table (the owner lumnik_admin
-- has BYPASSRLS). The system sentinel '0' matches no row.
ALTER TABLE core.process_row_watch ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON core.process_row_watch
    USING      (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint);

ALTER TABLE core.process_row_subject ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON core.process_row_subject
    USING      (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint);

ALTER TABLE core.process_row_parked ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON core.process_row_parked
    USING      (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint);

-- lumnik_app only: no view reads them, so lumnik_readonly is granted nothing. Guarded on the role's existence, like V108.
DO $$
BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'lumnik_app') THEN
    GRANT SELECT, INSERT, UPDATE, DELETE ON core.process_row_watch, core.process_row_subject, core.process_row_parked
      TO lumnik_app;
    GRANT USAGE ON SEQUENCE core.process_row_parked_id_seq TO lumnik_app;
  END IF;
END $$;

-- The upgrade: every Process on rows takes a silent baseline. What is inside now is the starting point; nothing that
-- stays inside decides again.
INSERT INTO core.process_row_watch (process_id, tenant_id, phase, baseline_cause, baseline_token)
SELECT id, tenant_id, 'BASELINING', 'upgrade', gen_random_uuid() FROM core.process_manifest WHERE on_metric IS NULL;
