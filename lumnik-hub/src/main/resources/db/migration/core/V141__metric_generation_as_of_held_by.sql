-- V141 — Which source holds a generation's « data as of » (#2400). The date is the oldest of what its sources attest
-- (#2343); the source whose instant that is was decided with it, then dropped: a reader saw a date two months old on
-- data from this week, and could not tell which feed to look at without reading every source's runs.
--
-- Written in the statement that writes as_of, by the build and by an advance, from the same probe: {"connector":
-- "<id>", "endpoint": "<id>"} (no endpoint for a writer whose runs carry none), or {"metric": "<id>"} for a joined
-- metric's result (#2349). Ids, never names: a reader is told the names as they are now, and only when it may read
-- that source; a connector, an endpoint or a metric deleted since is named to no one. NULL for a generation from
-- before, or with no date: its line reads « oldest source », as before.
--
-- A metric's name is reused after a delete, by any owner (V103), so a metric gets an id of its own: kept by every
-- re-apply (the upsert never sets it), new when the name is applied again after a delete. A holder frozen by name
-- would name whichever metric holds the name now.

ALTER TABLE core.metric_manifest ADD COLUMN id UUID NOT NULL DEFAULT gen_random_uuid();
ALTER TABLE core.metric_manifest ADD CONSTRAINT metric_manifest_id_key UNIQUE (id);

ALTER TABLE core.metric_generation ADD COLUMN as_of_held_by JSONB;
