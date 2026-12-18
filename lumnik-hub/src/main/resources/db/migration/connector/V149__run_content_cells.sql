-- V149__run_content_cells.sql — whether a run left cells of its stream emptied, which Lux reads (#2470).
--   content_cells
--     lost  — it wrote rows with cells not delivered as declared (cell_errors > 0): a value the source carried is
--             missing in the hub, whatever on-error let the run go on;
--     whole — a full refresh, it read its file whole from the first row with no such cell, and published it;
--     NULL  — it says nothing (an incremental read that emptied nothing ends no debt).
--   loss_accepted_at / loss_accepted_by — a person accepted that a lost run's values are missing (lm run accept-loss).
--     cell_errors is never cleared: the acceptance is written beside it.
-- A stream owes the values while, newest first, the first run that is whole or lost and not accepted is lost.
-- The runs that emptied cells before this column are lost (conservative); a whole read before it is not known.
-- The indexes are Lux's probe, by endpoint or by connector over the runs that carry none, holding only the runs the
-- probe reads: an accepted run leaves them. Plain CREATE INDEX, not CONCURRENTLY: Flyway runs each migration in a
-- transaction.

ALTER TABLE connector.connector_run ADD COLUMN content_cells text
    CONSTRAINT connector_run_content_cells CHECK (content_cells IN ('lost', 'whole'));
ALTER TABLE connector.connector_run ADD COLUMN loss_accepted_at timestamptz;
ALTER TABLE connector.connector_run ADD COLUMN loss_accepted_by bigint;
-- An acceptance is who and when together, on a lost run: neither half alone.
ALTER TABLE connector.connector_run ADD CONSTRAINT connector_run_loss_accepted
    CHECK ((loss_accepted_at IS NULL AND loss_accepted_by IS NULL)
        OR (content_cells = 'lost' AND loss_accepted_at IS NOT NULL AND loss_accepted_by IS NOT NULL));

UPDATE connector.connector_run SET content_cells = 'lost' WHERE cell_errors > 0 AND records_out > 0;

CREATE INDEX idx_run_endpoint_cells ON connector.connector_run (endpoint_id, started_at DESC)
    WHERE content_cells = 'whole' OR (content_cells = 'lost' AND loss_accepted_at IS NULL);

CREATE INDEX idx_run_writer_cells ON connector.connector_run (connector_id, started_at DESC)
    WHERE (content_cells = 'whole' OR (content_cells = 'lost' AND loss_accepted_at IS NULL)) AND endpoint_id IS NULL;
