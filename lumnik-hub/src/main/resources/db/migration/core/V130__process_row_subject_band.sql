-- V130 — a Process on rows may declare a table of bands (#2301): a subject inside keeps the band it is in, what the
-- next evaluation judges a rise or a descent from. Only an INSIDE subject has a band; an UNKNOWN one has none. No
-- backfill: every subject kept so far is a `when` Process's, a table of one band with no name, so its band is null.

ALTER TABLE core.process_row_subject ADD COLUMN band TEXT;

ALTER TABLE core.process_row_subject
    ADD CONSTRAINT process_row_subject_band_check CHECK (band IS NULL OR state = 'INSIDE');
