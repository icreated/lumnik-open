-- V146__run_content_encoding.sql — what a run left its stream's content as, which Lux reads (#2442).
--   guessed  — it wrote rows of a file whose encoding it only guessed (#1885);
--   declared — a full refresh, it read its file whole from the first row under a declared parser.encoding and
--              published it;
--   NULL     — it says nothing (a file found unchanged read nothing again).
-- The stream's newest marked run decides: guessed is content.encoding-unproven. The runs that guessed before this
-- column said so in their Partial sentence: they are marked. A Failed or Cancelled run kept no note, and a re-read
-- before this column is not known to be declared: such a stream asks the gesture once more (conservative).
-- The indexes are Lux's probe, by endpoint or by connector over the runs that carry none. Plain CREATE INDEX, not
-- CONCURRENTLY: Flyway runs each migration in a transaction.

ALTER TABLE connector.connector_run ADD COLUMN content_encoding text
    CONSTRAINT connector_run_content_encoding CHECK (content_encoding IN ('guessed', 'declared'));

UPDATE connector.connector_run SET content_encoding = 'guessed'
 WHERE status = 'Partial' AND records_out > 0 AND error_message LIKE '%encoding was guessed as%';

CREATE INDEX idx_run_endpoint_encoding ON connector.connector_run (endpoint_id, started_at DESC)
    WHERE content_encoding IS NOT NULL;

CREATE INDEX idx_run_writer_encoding ON connector.connector_run (connector_id, started_at DESC)
    WHERE content_encoding IS NOT NULL AND endpoint_id IS NULL;
