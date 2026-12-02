-- V113__export_metric_source.sql — an Export of a materialised metric's newest result, sent by hand (#2242,
-- spec 2026-12-01-export-on-metric-published-design §9)

-- The source: an entity or a metric, exactly one. A metric is sent by hand in this version: no cron, no spec.on.
ALTER TABLE connector.export_manifest
    ADD COLUMN source_metric TEXT,
    ALTER COLUMN entity_name DROP NOT NULL,
    ADD CONSTRAINT export_manifest_one_source_check CHECK ((entity_name IS NULL) <> (source_metric IS NULL)),
    ADD CONSTRAINT export_manifest_metric_by_hand_check
        CHECK (source_metric IS NULL OR (schedule IS NULL AND on_workflow IS NULL));

-- A metric run: the metric it read, the generation it read (known once read), the destination address it compares
-- within (from its claim; a run failed before any address, an Export gone, has none), and, when it sent nothing, the
-- run whose file has the same bytes. An entity run has none of them.
ALTER TABLE connector.export_run
    ADD COLUMN metric             TEXT,
    ADD COLUMN generation         BIGINT,
    ADD COLUMN destination_sha256 TEXT,
    ADD COLUMN same_as_run_id     UUID REFERENCES connector.export_run(id),
    ALTER COLUMN entity_name DROP NOT NULL;

ALTER TABLE connector.export_run DROP CONSTRAINT export_run_status_check;
ALTER TABLE connector.export_run ADD CONSTRAINT export_run_status_check
    CHECK (status IN ('Queued', 'Running', 'Completed', 'Unchanged', 'Failed'));
ALTER TABLE connector.export_run DROP CONSTRAINT export_run_trigger_check;
ALTER TABLE connector.export_run ADD CONSTRAINT export_run_trigger_check
    CHECK (trigger IN ('manual', 'schedule', 'entry', 'metric'));
ALTER TABLE connector.export_run
    ADD CONSTRAINT export_run_metric_trigger_check CHECK ((trigger = 'metric') = (metric IS NOT NULL)),
    ADD CONSTRAINT export_run_one_source_check CHECK ((entity_name IS NULL) = (metric IS NOT NULL)),
    ADD CONSTRAINT export_run_entity_fields_check
        CHECK (metric IS NOT NULL OR (generation IS NULL AND destination_sha256 IS NULL AND same_as_run_id IS NULL)),
    ADD CONSTRAINT export_run_metric_address_check
        CHECK (metric IS NULL OR status = 'Failed' OR destination_sha256 IS NOT NULL),
    ADD CONSTRAINT export_run_metric_completed_check
        CHECK (status <> 'Completed' OR metric IS NULL OR (generation IS NOT NULL AND destination_sha256 IS NOT NULL)),
    ADD CONSTRAINT export_run_unchanged_check CHECK (status <> 'Unchanged' OR (metric IS NOT NULL
        AND destination_sha256 IS NOT NULL AND generation IS NOT NULL AND row_count IS NOT NULL
        AND byte_count IS NOT NULL AND sha256 IS NOT NULL AND same_as_run_id IS NOT NULL
        AND location IS NULL AND failure_code IS NULL));

-- One result handled once per Export and destination address: delivered, or found the same as the last file there.
CREATE UNIQUE INDEX uq_export_run_generation_handled
    ON connector.export_run (tenant_id, export_name, destination_sha256, generation)
    WHERE status IN ('Completed', 'Unchanged') AND generation IS NOT NULL;

-- A metric delivery carries no document. Pending waits (its run_id, when set, is the run its next attempt retries);
-- Taken names the run that took it; Closed had nothing to send and names the run that had already handled that
-- result at this address. At most one waits per Export.
ALTER TABLE connector.export_obligation
    ADD COLUMN metric TEXT,
    ALTER COLUMN event_id DROP NOT NULL,
    ALTER COLUMN doc_key DROP NOT NULL,
    ALTER COLUMN entry_seq DROP NOT NULL,
    ALTER COLUMN observed_at DROP NOT NULL,
    ALTER COLUMN workflow DROP NOT NULL,
    ALTER COLUMN entry DROP NOT NULL,
    ALTER COLUMN entity_name DROP NOT NULL;

DO $$
DECLARE c record;
BEGIN
  FOR c IN SELECT conname FROM pg_constraint
            WHERE conrelid = 'connector.export_obligation'::regclass AND contype = 'c'
              AND pg_get_constraintdef(oid) LIKE '%Pending%' AND pg_get_constraintdef(oid) NOT LIKE '%run_id%'
  LOOP
    EXECUTE format('ALTER TABLE connector.export_obligation DROP CONSTRAINT %I', c.conname);
  END LOOP;
END $$;

ALTER TABLE connector.export_obligation
    ADD CONSTRAINT export_obligation_status_check CHECK (status IN ('Pending', 'Taken', 'Closed')),
    ADD CONSTRAINT export_obligation_kind_check CHECK (
        (metric IS NULL AND event_id IS NOT NULL AND doc_key IS NOT NULL AND entry_seq IS NOT NULL
            AND observed_at IS NOT NULL AND workflow IS NOT NULL AND entry IS NOT NULL AND entity_name IS NOT NULL)
        OR (metric IS NOT NULL AND doc_key IS NULL AND entry_seq IS NULL AND workflow IS NULL AND entry IS NULL
            AND entity_name IS NULL));

CREATE UNIQUE INDEX uq_export_obligation_metric_pending
    ON connector.export_obligation (tenant_id, export_name) WHERE status = 'Pending' AND metric IS NOT NULL;
