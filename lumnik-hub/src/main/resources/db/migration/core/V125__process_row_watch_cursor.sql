-- #2292: where a row Process's baseline read stopped — the last row a committed page read, as text: a table's row id,
-- or an Entity's match values in order — and the relation it was read from, as a claim found it. A claim resumes after
-- it, a door's pages are never read twice; a claim that finds another relation under the name (a table made again, an
-- Entity's view rebuilt) starts over; a reset and the flip clear both. Null: from the start.
ALTER TABLE core.process_row_watch ADD COLUMN baseline_after TEXT[], ADD COLUMN baseline_relation OID;
