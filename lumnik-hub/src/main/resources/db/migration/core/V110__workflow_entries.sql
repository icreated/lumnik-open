-- V110 — Workflow entries (#2232, export-on-workflow-entry spec §6–§9): a document that goes from outside a named set
-- of states to inside it is one workflow.entered.<workflow>.<entry> fact. One watch per entry (its epoch: a fingerprint,
-- UNKNOWN until its baseline is taken — the durable obligation the sweep reads —, the snapshot it was read in); one row per document it has observed, OUTSIDE kept
-- for its position; and a counter per document that no epoch, no entry removal and no `lm workflow rm` ever deletes.

CREATE TABLE core.workflow_entry_watch (
    tenant_id         BIGINT      NOT NULL,
    workflow_name     TEXT        NOT NULL,
    entry_name        TEXT        NOT NULL,
    state             TEXT        NOT NULL,
    reason            TEXT,                    -- why SUSPENDED: structural, never a value (#1090)
    fingerprint       JSONB       NOT NULL,    -- what decides membership (spec §8), readable
    baseline_cause    TEXT,                    -- what started this epoch
    awaited_runs      UUID[],                  -- the runs the baseline waits for; null: not asked yet (the sweep asks)
    baseline_snapshot pg_snapshot,             -- the snapshot the baseline read; null until it is taken
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, workflow_name, entry_name),
    CONSTRAINT workflow_entry_watch_state_check CHECK (state IN ('UNKNOWN', 'OBSERVING', 'SUSPENDED')),
    CONSTRAINT workflow_entry_watch_reason_check CHECK ((state = 'SUSPENDED') = (reason IS NOT NULL))
);

CREATE TABLE core.workflow_entry_doc (
    tenant_id     BIGINT NOT NULL,
    workflow_name TEXT   NOT NULL,
    entry_name    TEXT   NOT NULL,
    doc_digest    TEXT   NOT NULL,             -- SHA-256 hex of the document key: bounded, whatever its length
    doc_key       TEXT   NOT NULL,             -- the key, whole
    state         TEXT   NOT NULL,
    last_state    TEXT,                        -- the canonical state last observed; null while UNKNOWN
    entered_at    TIMESTAMPTZ,
    last_xact_id  BIGINT,                      -- the position of the last event evaluated for it (spec §7)
    last_event_id BIGINT,
    PRIMARY KEY (tenant_id, workflow_name, entry_name, doc_digest),
    FOREIGN KEY (tenant_id, workflow_name, entry_name)
        REFERENCES core.workflow_entry_watch (tenant_id, workflow_name, entry_name) ON DELETE CASCADE,
    CONSTRAINT workflow_entry_doc_state_check CHECK (state IN ('INSIDE', 'OUTSIDE', 'UNKNOWN')),
    CONSTRAINT workflow_entry_doc_position_check CHECK ((last_xact_id IS NULL) = (last_event_id IS NULL))
);

-- No foreign key, never deleted: entry_seq names a delivered file and keys the event's dedup_key (spec §7).
CREATE TABLE core.workflow_entry_counter (
    tenant_id     BIGINT NOT NULL,
    workflow_name TEXT   NOT NULL,
    entry_name    TEXT   NOT NULL,
    doc_digest    TEXT   NOT NULL,
    last_seq      BIGINT NOT NULL,
    PRIMARY KEY (tenant_id, workflow_name, entry_name, doc_digest)
);

-- The key and status a Workflow entry reads, as PostgreSQL wrote them, beside the delivered payload: a data.row.changed
-- webhook body does not change (spec §9). Nullable, so adding it is a catalog change only.
ALTER TABLE core.event_outbox ADD COLUMN carried JSONB;

-- spec.on.key of a Workflow that declares entries, else null: what the row-event gate reads to know which columns to
-- carry, without parsing YAML per chunk.
ALTER TABLE core.workflow_manifest ADD COLUMN entries_key TEXT;
CREATE INDEX idx_workflow_manifest_entries ON core.workflow_manifest (tenant_id, on_table)
    WHERE enabled AND entries_key IS NOT NULL;

ALTER TABLE core.workflow_entry_watch ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON core.workflow_entry_watch
    USING      (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint);

ALTER TABLE core.workflow_entry_doc ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON core.workflow_entry_doc
    USING      (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint);

ALTER TABLE core.workflow_entry_counter ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON core.workflow_entry_counter
    USING      (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint);

-- lumnik_app only: no view reads an entry, so lumnik_readonly is granted nothing. Guarded on the role's existence,
-- like V108.
DO $$
BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'lumnik_app') THEN
    GRANT SELECT, INSERT, UPDATE, DELETE
        ON core.workflow_entry_watch, core.workflow_entry_doc, core.workflow_entry_counter TO lumnik_app;
  END IF;
END $$;

-- The consumer of the carried versions starts at the last DECIDED event, as process-metric does (V109): no Workflow
-- declared entries before this version, so nothing behind that point is its business.
INSERT INTO core.event_consumer (consumer_name) VALUES ('workflow-entries') ON CONFLICT (consumer_name) DO NOTHING;
UPDATE core.event_consumer c SET last_xact_id = d.xact_id, last_event_id = d.id, updated_at = now()
FROM (SELECT xact_id, id FROM core.event_outbox
      WHERE xact_id < pg_snapshot_xmin(pg_current_snapshot())::text::bigint
      ORDER BY xact_id DESC, id DESC LIMIT 1) d
WHERE c.consumer_name = 'workflow-entries';
