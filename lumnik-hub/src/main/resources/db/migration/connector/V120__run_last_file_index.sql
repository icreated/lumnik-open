-- V120 — The newest file an endpoint's runs read to their end (#2281): what an expected delivery's decision and
-- `lm connector get` call its last file. connector_run is never purged, and its only endpoint index
-- (endpoint_id, started_at) would walk every run of the endpoint, reading each row for its status and coverage. This
-- partial index answers max(source_coverage_at) from its first entry.
CREATE INDEX IF NOT EXISTS idx_run_endpoint_last_file
    ON connector.connector_run (endpoint_id, source_coverage_at DESC)
    WHERE status = 'Completed' AND source_coverage_at IS NOT NULL;
