-- V109 — a Process may watch a materialised metric instead of a table (#2201, #2212): on_metric names it, on_table
-- is then null, and exactly one of the two is set. Every reader of row events matches on_table, so none sees one.
ALTER TABLE core.process_manifest ADD COLUMN on_metric TEXT;
ALTER TABLE core.process_manifest ALTER COLUMN on_table DROP NOT NULL;
ALTER TABLE core.process_manifest ADD CONSTRAINT process_manifest_on_check
    CHECK ((on_table IS NULL) <> (on_metric IS NULL));
-- The metric consumer's lookup (one metric, one tenant) and a metric change's (one metric, every tenant).
CREATE INDEX idx_process_manifest_on_metric ON core.process_manifest (on_metric, tenant_id)
    WHERE enabled AND on_metric IS NOT NULL;
-- The consumer of metric.published starts at the last DECIDED event: no Process watched a metric before this version,
-- so nothing behind that point is its business, and a hub with weeks of retained row events would otherwise make its
-- first publications wait for the whole backlog to be paged through. Decided, as the consumer reads (EventOutboxRow.DECIDED,
-- #1570): an event a transaction still open is writing has a lower xact_id than a newer one already committed, and a
-- cursor placed past it would never read it. Its row first, at the default position (the origin) the sweeper would give
-- it; then moved, only if a decided event exists.
INSERT INTO core.event_consumer (consumer_name) VALUES ('process-metric') ON CONFLICT (consumer_name) DO NOTHING;
UPDATE core.event_consumer c SET last_xact_id = d.xact_id, last_event_id = d.id, updated_at = now()
FROM (SELECT xact_id, id FROM core.event_outbox
      WHERE xact_id < pg_snapshot_xmin(pg_current_snapshot())::text::bigint
      ORDER BY xact_id DESC, id DESC LIMIT 1) d
WHERE c.consumer_name = 'process-metric';
