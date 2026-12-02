-- V116 — What a completed run attests of its source (#2248): the instant up to which it observed it, what a metric's
-- over_time series counts as observed. A queried source's run attests its start; a file's, when the newest version it
-- read to its end was written, never after its start. NULL: the run attested nothing — not Completed, a file found
-- as last read, no file. Rows from before stay NULL: a stream attests again on its next run.
-- Metadata-only (no default), no rewrite.

ALTER TABLE connector.connector_run ADD COLUMN IF NOT EXISTS source_coverage_at timestamptz;
