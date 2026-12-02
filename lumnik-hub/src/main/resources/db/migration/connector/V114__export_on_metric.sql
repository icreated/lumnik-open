-- #2243 (spec 2026-12-01 §9): an Export of a metric subscribed to its publication. on_metric is the metric named in
-- spec.on.metric, always the source metric; on_xact is the apply's transaction id, from which a publication is owed,
-- as for a Workflow entry (V111). An Export subscribes to an entry or to a metric, never both, never with a cron.

ALTER TABLE connector.export_manifest ADD COLUMN on_metric TEXT;

ALTER TABLE connector.export_manifest DROP CONSTRAINT export_manifest_on_check;
ALTER TABLE connector.export_manifest
    ADD CONSTRAINT export_manifest_on_check CHECK (
        (on_workflow IS NULL) = (on_entry IS NULL)
        AND (on_workflow IS NULL OR on_metric IS NULL)
        AND ((on_workflow IS NULL AND on_metric IS NULL) = (on_xact IS NULL))
        AND (on_xact IS NULL OR schedule IS NULL)),
    -- source_metric IS NOT NULL spelled out: NULL = 'coverage' is UNKNOWN, which a CHECK lets through
    ADD CONSTRAINT export_manifest_on_metric_source_check
        CHECK (on_metric IS NULL OR (source_metric IS NOT NULL AND on_metric = source_metric));

-- A publication finds its subscribers by tenant and metric.
CREATE INDEX ix_export_manifest_on_metric ON connector.export_manifest (tenant_id, on_metric)
    WHERE on_metric IS NOT NULL;

-- The consumer of metric.published starts at the last DECIDED event, as export-entries does (V111): no Export
-- subscribed to a metric before this version, so nothing behind that point is owed.
INSERT INTO core.event_consumer (consumer_name) VALUES ('export-metrics') ON CONFLICT (consumer_name) DO NOTHING;
UPDATE core.event_consumer c SET last_xact_id = d.xact_id, last_event_id = d.id, updated_at = now()
FROM (SELECT xact_id, id FROM core.event_outbox
      WHERE xact_id < pg_snapshot_xmin(pg_current_snapshot())::text::bigint
      ORDER BY xact_id DESC, id DESC LIMIT 1) d
WHERE c.consumer_name = 'export-metrics';
