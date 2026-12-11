-- V134__export_decisions_source.sql — an Export of a scope's open decisions (#2294, scenario 6)

-- The manifest: the source is an entity, a metric or the listed Processes' decisions, exactly one. Decisions run by
-- hand or on a cron, never on spec.on; the metric-only check (V113) stays metric-only.
ALTER TABLE connector.export_manifest
    ADD COLUMN source_decisions TEXT[];

ALTER TABLE connector.export_manifest DROP CONSTRAINT export_manifest_one_source_check;

ALTER TABLE connector.export_manifest
    ADD CONSTRAINT export_manifest_one_source_check
        CHECK (num_nonnulls(entity_name, source_metric, source_decisions) = 1),
    ADD CONSTRAINT export_manifest_decisions_listed_check
        CHECK (source_decisions IS NULL OR cardinality(source_decisions) > 0),
    ADD CONSTRAINT export_manifest_decisions_off_on_check
        CHECK (source_decisions IS NULL OR (on_workflow IS NULL AND on_metric IS NULL));

-- A decisions run: no generation, a cron or a hand, the address it compares within (known once it has read its
-- definition, so none while Queued or Running, nor when it failed first), and, when it sent nothing, the run whose
-- file has the same bytes. Every entity and metric rule of V113 holds as before.
ALTER TABLE connector.export_run
    ADD COLUMN decisions BOOLEAN NOT NULL DEFAULT false;

ALTER TABLE connector.export_run
    DROP CONSTRAINT export_run_one_source_check,
    DROP CONSTRAINT export_run_entity_fields_check,
    DROP CONSTRAINT export_run_unchanged_check;

ALTER TABLE connector.export_run
    ADD CONSTRAINT export_run_one_source_check CHECK (num_nonnulls(entity_name, metric, NULLIF(decisions, false)) = 1),
    ADD CONSTRAINT export_run_entity_fields_check
        CHECK (entity_name IS NULL OR (generation IS NULL AND destination_sha256 IS NULL AND same_as_run_id IS NULL)),
    ADD CONSTRAINT export_run_decisions_fields_check
        CHECK (NOT decisions OR (generation IS NULL AND trigger IN ('manual', 'schedule'))),
    ADD CONSTRAINT export_run_decisions_address_check
        CHECK (NOT decisions OR status NOT IN ('Completed', 'Unchanged') OR destination_sha256 IS NOT NULL),
    ADD CONSTRAINT export_run_unchanged_check CHECK (status <> 'Unchanged' OR (
        ((metric IS NOT NULL AND generation IS NOT NULL) OR decisions)
        AND destination_sha256 IS NOT NULL AND row_count IS NOT NULL AND byte_count IS NOT NULL AND sha256 IS NOT NULL
        AND same_as_run_id IS NOT NULL AND location IS NULL AND failure_code IS NULL));

-- The last decisions file at an address: what every decisions run asks before it writes. uq_export_run_generation_handled
-- holds metric runs only (a decisions run has no generation).
CREATE INDEX idx_export_run_decisions_delivered
    ON connector.export_run (tenant_id, export_name, destination_sha256, ended_at DESC)
    WHERE status = 'Completed' AND decisions;
