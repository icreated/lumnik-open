-- V164 — an Export's schedule counts from the day it was given (#2868).
--
-- The scheduler asked whether a slot came after the Export was created, a date an apply does not move. A schedule changed
-- or put back was therefore owed the slot already past, and a second file of the day left at once.
--
-- scheduled_since is the time of the apply that gave the schedule it has now: ExportManifestStore.upsert moves it when
-- the schedule changes and keeps it otherwise. An Export already stored keeps its creation date: nothing it owes changes.
-- The clock's time, not now(), the start of the transaction: an apply that waits for a lock may write its row after a slot.

ALTER TABLE connector.export_manifest ADD COLUMN scheduled_since timestamptz;
UPDATE connector.export_manifest SET scheduled_since = created_at;
ALTER TABLE connector.export_manifest
    ALTER COLUMN scheduled_since SET DEFAULT clock_timestamp(),
    ALTER COLUMN scheduled_since SET NOT NULL;
