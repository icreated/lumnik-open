-- V111__export_on_entry.sql — an Export that delivers when a document enters a Workflow entry (#2233)

-- The subscription, which excludes a cron. on_xact is the apply's transaction id, in the order outbox consumers read
-- (xact_id, id): a fact is owed when its event comes after it, never by a clock.
ALTER TABLE connector.export_manifest
    ADD COLUMN on_workflow TEXT,
    ADD COLUMN on_entry    TEXT,
    ADD COLUMN on_xact     BIGINT,
    ADD CONSTRAINT export_manifest_on_check CHECK (
        (on_workflow IS NULL) = (on_entry IS NULL) AND (on_workflow IS NULL) = (on_xact IS NULL)
        AND (on_workflow IS NULL OR schedule IS NULL));
CREATE INDEX idx_export_manifest_on
    ON connector.export_manifest (tenant_id, on_workflow, on_entry) WHERE on_workflow IS NOT NULL;

-- An entry run carries its event, the document and its entry_seq, and is delivered at most once per event (the mirror
-- of uq_export_run_occurrence_delivered). A document that has no row fails `empty`.
ALTER TABLE connector.export_run DROP CONSTRAINT export_run_trigger_check;
ALTER TABLE connector.export_run ADD CONSTRAINT export_run_trigger_check
    CHECK (trigger IN ('manual', 'schedule', 'entry'));
ALTER TABLE connector.export_run DROP CONSTRAINT export_run_failure_code_check;
ALTER TABLE connector.export_run ADD CONSTRAINT export_run_failure_code_check
    CHECK (failure_code IN ('definition', 'generation', 'publication', 'collision', 'interrupted', 'empty'));
ALTER TABLE connector.export_run
    ADD COLUMN event_id  BIGINT,
    ADD COLUMN doc_key   TEXT,
    ADD COLUMN entry_seq BIGINT,
    ADD CONSTRAINT export_run_entry_event_check CHECK ((trigger = 'entry') = (event_id IS NOT NULL)),
    ADD CONSTRAINT export_run_entry_subject_check
        CHECK (event_id IS NULL OR (doc_key IS NOT NULL AND entry_seq IS NOT NULL));
CREATE UNIQUE INDEX uq_export_run_event_delivered
    ON connector.export_run (tenant_id, export_name, event_id) WHERE status = 'Completed' AND event_id IS NOT NULL;

-- One delivery owed per Export and fact. It holds the fact and the subscription it was reserved under, never the
-- Export's definition: a run freezes that when it takes the delivery. Pending waits; Taken names the run that took it
-- last, whose status says whether it was delivered, failed or is in flight. A retry puts it back to Pending.
CREATE TABLE connector.export_obligation (
    id          UUID        PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id   BIGINT      NOT NULL,
    export_name TEXT        NOT NULL,
    event_id    BIGINT      NOT NULL,   -- the workflow.entered event
    event_xact  BIGINT      NOT NULL,   -- its xact_id: with event_id, the order the deliveries leave in
    doc_key     TEXT        NOT NULL,
    entry_seq   BIGINT      NOT NULL,
    observed_at TIMESTAMPTZ NOT NULL,   -- the fact's: the date and timestamp name tokens resolve against it
    workflow    TEXT        NOT NULL,   -- the subscription it was reserved under, compared when it is taken
    entry       TEXT        NOT NULL,
    entity_name TEXT        NOT NULL,
    scope       TEXT        NOT NULL,
    status      TEXT        NOT NULL CHECK (status IN ('Pending', 'Taken')),
    run_id      UUID        REFERENCES connector.export_run(id),
    attempts    INT         NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    reserved_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (tenant_id, export_name, event_id),
    CONSTRAINT export_obligation_taken_check CHECK (status = 'Pending' OR run_id IS NOT NULL)
);
CREATE INDEX idx_export_obligation_pending
    ON connector.export_obligation (tenant_id, export_name, event_xact, event_id) WHERE status = 'Pending';
-- the drainer's head, across tenants, in the order of the facts: LIMIT 1 stops at the first that can go
CREATE INDEX idx_export_obligation_next
    ON connector.export_obligation (event_xact, event_id) WHERE status = 'Pending';

ALTER TABLE connector.export_obligation ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON connector.export_obligation
    USING      (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint);

-- lumnik_app reads the waiting deliveries and puts a failed one back (lm export retry); the consumer and the drainer
-- write on the admin datasource. lumnik_readonly is granted nothing. Guarded on the role's existence, like V110.
DO $$
BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'lumnik_app') THEN
    GRANT SELECT, UPDATE ON connector.export_obligation TO lumnik_app;
  END IF;
END $$;

-- The consumer of workflow.entered starts at the last DECIDED event, as workflow-entries does (V110): no Export
-- subscribed to an entry before this version, so nothing behind that point is owed.
INSERT INTO core.event_consumer (consumer_name) VALUES ('export-entries') ON CONFLICT (consumer_name) DO NOTHING;
UPDATE core.event_consumer c SET last_xact_id = d.xact_id, last_event_id = d.id, updated_at = now()
FROM (SELECT xact_id, id FROM core.event_outbox
      WHERE xact_id < pg_snapshot_xmin(pg_current_snapshot())::text::bigint
      ORDER BY xact_id DESC, id DESC LIMIT 1) d
WHERE c.consumer_name = 'export-entries';
