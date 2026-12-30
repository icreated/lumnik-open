-- V161 (#2832): which source and hub table a stored position belongs to, one hash per part, under the manifest's word
-- for it ({"url": "3f…", "target": "a1…"}). A run that finds another place starts from the beginning.
-- NULL: stored before this column, it cannot tell, and the next chunk names it.
ALTER TABLE connector.connector_cursor ADD COLUMN place jsonb;
