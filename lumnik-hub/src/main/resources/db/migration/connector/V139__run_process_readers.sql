-- V139 — A run is judged against the Processes that read what it writes (#2391).
--
-- V76's process_set was the fingerprint of every row Process of the tenant: one applied, re-applied, enabled,
-- disabled or removed on any table, while a run was in flight, made that run's evaluation unknowable for good.
--
-- process_readers is the list of tables whose Processes read the run's table, taken when the run starts: the table
-- its endpoint's config names, and the view of each Entity that fuses it. process_set is now the fingerprint of the
-- row Processes on those tables. Every read compares it over the same stored list, never one rebuilt from the
-- Entities as they stand later: a final answer stays final, and a Process on another table changes nothing.
--
-- NULL for a run from before this migration, and for a run whose config names no table: its process_set covers every
-- row Process of the tenant, as before. No rewrite of connector_run.

ALTER TABLE connector.connector_run ADD COLUMN IF NOT EXISTS process_readers TEXT[];
