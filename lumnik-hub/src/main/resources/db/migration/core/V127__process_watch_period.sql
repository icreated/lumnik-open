-- V127 — #2304: the period a Process watching a metric reads. Each periods entry it reads has a rule and an anchor,
-- the first day of its current window (<entry>_current_start). A new period moves the anchor forward and rolls the
-- watch: roll: rearm starts every subject outside, roll: continue lets the state cross. An anchor moving back (a
-- coverage reset), or a new rule, is a silent baseline. Arrays, in the Process's order: jsonb keeps an array's order,
-- never an object's keys'. A watch on no period keeps the columns null; the table's policy and grants (V108) cover them.
ALTER TABLE core.process_watch
    ADD COLUMN anchors           JSONB,    -- [{entry, rule, start: YYYY-MM-DD}], each entry read with its rule and its
                                           -- last known anchor; null: none
    ADD COLUMN period_generation BIGINT,   -- the generation of the last roll or baseline
    ADD COLUMN period_started    JSONB,    -- [{entry, start}], the entries that moved forward at period_generation,
                                           -- with their new anchors; null after a baseline
    ADD CONSTRAINT process_watch_period_check CHECK (period_started IS NULL OR period_generation IS NOT NULL);
