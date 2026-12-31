-- V169 — A connector's schedule counts from the day it was given (#2868, #2869), as an Export's does since V164.
--
-- The scheduler asked whether a slot came after the connector's last run, or its creation. A schedule moved to an hour
-- already past today was therefore owed that slot, and a run started at once.
--
-- scheduled_since is when the connector was given the schedule it has now. One already stored keeps its creation date:
-- nothing it owes changes.

ALTER TABLE connector.connector ADD COLUMN scheduled_since timestamptz;
UPDATE connector.connector SET scheduled_since = created_at;
ALTER TABLE connector.connector
    ALTER COLUMN scheduled_since SET DEFAULT now(),
    ALTER COLUMN scheduled_since SET NOT NULL;
