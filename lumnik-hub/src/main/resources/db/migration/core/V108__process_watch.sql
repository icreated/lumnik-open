-- V108 — Decision Watch (#2201, #2211): what a Process watching a materialised metric remembers between two
-- generations. One watch per Process; one subject row per group currently inside, or bridged across an unknown
-- (spec §7: a group without a row was definitely outside, or absent, at the watch's last generation). Nothing
-- references a generation by foreign key: a forget deletes generations (§12).

-- The tenant-checked target of the watch's foreign key, as V104 gave the points one.
ALTER TABLE core.process_manifest ADD CONSTRAINT uq_process_manifest_id_tenant UNIQUE (id, tenant_id);

CREATE TABLE core.process_watch (
    process_id          UUID        NOT NULL,
    tenant_id           BIGINT      NOT NULL,
    state               TEXT        NOT NULL,
    reason              TEXT,                  -- why SUSPENDED: structural, never a value (#1090)
    fingerprint         JSONB       NOT NULL,  -- readable, so a reset can say what changed (§10)
    baseline_generation BIGINT,                -- the generation the current baseline was taken on
    baseline_cause      TEXT,                  -- what changed to cause it; null for a first baseline
    last_generation     BIGINT,                -- the last generation evaluated under the fingerprint
    last_request_seq    BIGINT,                -- its order token (core.metric_generation.request_seq)
    recheck_due_at      TIMESTAMPTZ,           -- the durable recheck obligation (§8); null: none
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (process_id, tenant_id),
    FOREIGN KEY (process_id, tenant_id) REFERENCES core.process_manifest (id, tenant_id) ON DELETE CASCADE,
    CONSTRAINT process_watch_state_check CHECK (state IN ('UNKNOWN', 'OBSERVING', 'SUSPENDED')),
    CONSTRAINT process_watch_reason_check CHECK ((state = 'SUSPENDED') = (reason IS NOT NULL)),
    CONSTRAINT process_watch_last_check CHECK ((last_generation IS NULL) = (last_request_seq IS NULL)),
    CONSTRAINT process_watch_baseline_check CHECK ((baseline_generation IS NULL) = (last_generation IS NULL))
);

-- The sweep's scan of the obligations left open.
CREATE INDEX process_watch_recheck_idx ON core.process_watch (recheck_due_at) WHERE recheck_due_at IS NOT NULL;

CREATE TABLE core.process_watch_subject (
    process_id              UUID   NOT NULL,
    tenant_id               BIGINT NOT NULL,
    subject_digest          TEXT   NOT NULL,   -- SHA-256 hex of the canonical subject: bounded, whatever the keys
    subject                 JSONB  NOT NULL,   -- every key and its text value, whole
    -- INSIDE; UNKNOWN (unknown since the baseline, never seen outside); OUTSIDE only as a bridge across an unknown:
    -- the next definite outside, or an absence, deletes the row
    state                   TEXT   NOT NULL,
    last_outside_generation BIGINT,            -- the last evaluated generation it was definitely outside; null: never
    PRIMARY KEY (process_id, subject_digest),
    FOREIGN KEY (process_id, tenant_id) REFERENCES core.process_watch (process_id, tenant_id) ON DELETE CASCADE,
    CONSTRAINT process_watch_subject_state_check CHECK (state IN ('INSIDE', 'OUTSIDE', 'UNKNOWN')),
    CONSTRAINT process_watch_subject_outside_check CHECK (state <> 'OUTSIDE' OR last_outside_generation IS NOT NULL),
    CONSTRAINT process_watch_subject_unknown_check CHECK (state <> 'UNKNOWN' OR last_outside_generation IS NULL)
);

-- The policy of V104, with an explicit WITH CHECK; enabled, not forced, like every hub table (the owner lumnik_admin
-- has BYPASSRLS). The system sentinel '0' matches no row.
ALTER TABLE core.process_watch ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON core.process_watch
    USING      (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint);

ALTER TABLE core.process_watch_subject ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON core.process_watch_subject
    USING      (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint);

-- lumnik_app only: no view reads a watch, so lumnik_readonly is granted nothing. Guarded on the role's existence,
-- like V104.
DO $$
BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'lumnik_app') THEN
    GRANT SELECT, INSERT, UPDATE, DELETE ON core.process_watch, core.process_watch_subject TO lumnik_app;
  END IF;
END $$;
