-- V144__dead_letter_stream_pending.sql — the rows a stream lost, one probe per stream (#2441).
--
-- Lux lowers the trust of a stream while a row one of its runs lost waits in the dead letters, neither replayed,
-- discarded nor erased: the debt is the stream's, whatever ran since. A stream is an endpoint, or a writer whose runs
-- carry none. V13 gave each dead letter an endpoint_id that no writer ever filled; the capture now writes its run's.
-- The rows still waiting get theirs from their run here. A resolved row is never read for this again: it keeps none.
-- The column keeps V13's ON DELETE CASCADE: the hub only soft-deletes an endpoint (deleted_at, V45), and deletes one
-- for good only with its connector, whose own cascade takes its dead letters anyway.
--
-- The index is that probe: a stream's waiting rows, by connector then endpoint (NULL for a writer whose runs carry
-- none), stopped at the first. Never the connector's waiting rows — a broken mapping dead-letters every row of a run,
-- and its connector's other endpoints would read them all on every answer — and never the history, which is never
-- purged. Its predicate is the reader's verbatim, which lets the planner prove the query implies it. Newest first
-- within a stream: `lm dlq list --endpoint` pages them in that order, never sorting the whole backlog.
--
-- Plain CREATE INDEX, not CONCURRENTLY: Flyway runs each migration inside a transaction (V36).

UPDATE connector.connector_dead_letter d SET endpoint_id = r.endpoint_id
  FROM connector.connector_run r
 WHERE r.id = d.run_id AND r.endpoint_id IS NOT NULL
   AND d.endpoint_id IS NULL AND d.resolution IS NULL AND d.deleted_at IS NULL;

CREATE INDEX idx_dlq_stream_pending ON connector.connector_dead_letter (connector_id, endpoint_id, captured_at DESC)
    WHERE resolution IS NULL AND deleted_at IS NULL;
