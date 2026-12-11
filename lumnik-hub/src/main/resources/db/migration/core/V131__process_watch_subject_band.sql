-- V131 — a Process on a metric may declare a table of bands (#2301): a group inside keeps the band it is in, what the
-- next evaluation judges a rise or a descent from. Only an INSIDE group has a band; an UNKNOWN or OUTSIDE one has none.
-- No backfill: every group kept so far is a `when` Process's, a table of one band with no name, so its band is null.

ALTER TABLE core.process_watch_subject ADD COLUMN band TEXT;

ALTER TABLE core.process_watch_subject
    ADD CONSTRAINT process_watch_subject_band_check CHECK (band IS NULL OR state = 'INSIDE');
