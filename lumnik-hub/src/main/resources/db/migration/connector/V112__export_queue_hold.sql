-- #2234 (spec 2026-11-30 §10): an Export's queue of entry deliveries held by a destination failure. A row exists only
-- while the queue is held: Paused while the destination cannot be reached (its head is tried again at
-- next_attempt_at, 1 minute after the first failure, then twice as long after each, up to 1 hour), Suspended while
-- the destination refuses the configuration (nothing is tried until a re-apply of the Export or lm export resume).
-- The head delivery stays Pending at its turn; the other Exports go on.
CREATE TABLE connector.export_queue_hold (
    tenant_id       bigint      NOT NULL,
    export_name     text        NOT NULL,
    state           text        NOT NULL CHECK (state IN ('Paused', 'Suspended')),
    -- the attempt that held the queue: its failure_reason is the cause the screens show
    run_id          uuid        NOT NULL,
    -- the destination failures in a row, for the backoff
    failures        int         NOT NULL CHECK (failures > 0),
    next_attempt_at timestamptz,
    since           timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, export_name),
    CONSTRAINT export_queue_hold_next_attempt_check CHECK ((state = 'Paused') = (next_attempt_at IS NOT NULL))
);

ALTER TABLE connector.export_queue_hold ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON connector.export_queue_hold
    USING      (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint);

-- lumnik_app holds a queue when a run ends (the run's own transaction), and releases it at an apply or a resume; the
-- drainer reads it on the admin datasource. lumnik_readonly is granted nothing. Guarded on the role's existence, like
-- V111.
DO $$
BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'lumnik_app') THEN
    GRANT SELECT, INSERT, UPDATE, DELETE ON connector.export_queue_hold TO lumnik_app;
  END IF;
END $$;
