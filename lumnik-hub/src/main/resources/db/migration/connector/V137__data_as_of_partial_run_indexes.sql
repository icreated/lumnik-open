-- V137 — A Partial run that read its source to the end attests what it read (#2351), so « data as of » reads a stream's
-- Partial runs as two kinds, each from the head of its own index, as V136 reads them:
--
-- - those that attest: their newest coverage, as V120 answers it for the Completed runs — never the coverage of the
--   newest by start, which a later run over an older file (a copy that kept its date) would move back;
-- - those that attest nothing (stopped short of their target, or from before #2351): their newest start.
--
-- They replace V136's Partial indexes, (…, started_at DESC) WHERE status = 'Partial': with the coverage outside its
-- predicate, the second probe would walk every Partial run that attests, and a source whose encoding is guessed ends
-- every run Partial. By endpoint, and by connector for a writer with no endpoint (V136).
--
-- Plain CREATE INDEX, not CONCURRENTLY: Flyway runs each migration inside a transaction and CONCURRENTLY cannot run in
-- one (V36).
DROP INDEX IF EXISTS connector.idx_run_endpoint_partial;
DROP INDEX IF EXISTS connector.idx_run_writer_partial;

CREATE INDEX IF NOT EXISTS idx_run_endpoint_partial_file
    ON connector.connector_run (endpoint_id, source_coverage_at DESC)
    WHERE status = 'Partial' AND source_coverage_at IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_run_endpoint_partial_short
    ON connector.connector_run (endpoint_id, started_at DESC)
    WHERE status = 'Partial' AND source_coverage_at IS NULL;

CREATE INDEX IF NOT EXISTS idx_run_writer_partial_file
    ON connector.connector_run (connector_id, source_coverage_at DESC)
    WHERE endpoint_id IS NULL AND status = 'Partial' AND source_coverage_at IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_run_writer_partial_short
    ON connector.connector_run (connector_id, started_at DESC)
    WHERE endpoint_id IS NULL AND status = 'Partial' AND source_coverage_at IS NULL;
