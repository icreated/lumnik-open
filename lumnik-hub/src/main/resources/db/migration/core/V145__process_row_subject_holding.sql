-- V145 — a Process on rows may hold its condition for a duration before it decides (#2435): a subject seen inside that
-- has not held it long enough is HOLDING, with the instant the hub first saw it inside. Only a HOLDING subject has one.
-- No backfill: no subject held anything before this version.

ALTER TABLE core.process_row_subject ADD COLUMN since TIMESTAMPTZ;

ALTER TABLE core.process_row_subject DROP CONSTRAINT process_row_subject_state_check;
ALTER TABLE core.process_row_subject
    ADD CONSTRAINT process_row_subject_state_check CHECK (state IN ('INSIDE', 'UNKNOWN', 'HOLDING'));

ALTER TABLE core.process_row_subject
    ADD CONSTRAINT process_row_subject_since_check CHECK ((since IS NOT NULL) = (state = 'HOLDING'));
