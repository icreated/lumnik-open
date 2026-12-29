-- V160 — A full refresh's stage no longer carries a second row hash (#2604).
-- v1.23 and v1.24 kept in each stage (connector_refresh.t_<name>) the hash a row had before #2552, to pair it with the
-- version stored under it. v1.25 retires that transition, so the column goes, and its partial index with it. No
-- reader ever reached it: the schema is the admin writer's alone (V117).
-- An older hub still running can fail a refresh it has under way; the next one gives the stage the column back, which
-- v1.25 never reads.

DO $$
DECLARE
    stage regclass;
BEGIN
    FOR stage IN SELECT a.attrelid::regclass FROM pg_attribute a JOIN pg_class r ON r.oid = a.attrelid
            WHERE r.relnamespace = 'connector_refresh'::regnamespace AND r.relkind = 'r'
              AND a.attname = '_row_hash_form_one' AND NOT a.attisdropped LOOP
        EXECUTE format('ALTER TABLE %s DROP COLUMN _row_hash_form_one', stage);
    END LOOP;
END
$$;
