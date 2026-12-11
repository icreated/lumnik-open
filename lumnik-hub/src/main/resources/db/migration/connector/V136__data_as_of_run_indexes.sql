-- V136 — What the data's date reads of a stream's runs (#2343), each from the head of its own index. Every « data as
-- of » — a chat answer, a view, a metric — asks each stream for its newest attested instant, once per read, and
-- connector_run is never purged: an index that is not the probe's own would walk a run history.
--
-- An endpoint's newest Partial run, its start. The endpoint's only index over its runs, (endpoint_id, started_at),
-- would walk every run of an endpoint that never ended Partial. V120's index already answers the Completed half,
-- max(source_coverage_at).
--
-- A writer with no endpoint: its runs carry none, and are probed by connector. The endpoint indexes do not lead with
-- it, and the connector's own, (connector_id, started_at), would walk every run of a writer whose endpoints were all
-- disabled. Runs without an endpoint predate endpoints, so these two stay nearly empty.
--
-- Plain CREATE INDEX, not CONCURRENTLY: Flyway runs each migration inside a transaction and CONCURRENTLY cannot run in
-- one (V36).
CREATE INDEX IF NOT EXISTS idx_run_endpoint_partial
    ON connector.connector_run (endpoint_id, started_at DESC)
    WHERE status = 'Partial';

CREATE INDEX IF NOT EXISTS idx_run_writer_last_file
    ON connector.connector_run (connector_id, source_coverage_at DESC)
    WHERE endpoint_id IS NULL AND status = 'Completed' AND source_coverage_at IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_run_writer_partial
    ON connector.connector_run (connector_id, started_at DESC)
    WHERE endpoint_id IS NULL AND status = 'Partial';
