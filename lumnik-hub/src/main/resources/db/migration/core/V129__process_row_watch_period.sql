-- V129 — #2304: the period a row Process reads through its Entity's joined windows. Its watch keeps the anchor of each
-- window, the first day of its current window (windows.<entry>.current_start of the generation read), in the order the
-- Process cites them: jsonb keeps an array's order, never an object's keys'. A window moving forward rolls the watch
-- (roll: rearm forgets the subjects and decides every row again, roll: continue lets the state cross); one moving back
-- is a silent baseline. A run that decides is keyed on the event that started it; a replay asked for during a run is
-- owed to its end. The tables' policies and grants (V121, V123) cover the new columns.
ALTER TABLE core.process_row_watch
    ADD COLUMN anchors      JSONB,    -- [{metric, entry, start: YYYY-MM-DD}], each window read at its last known
                                      -- anchor; null: none
    ADD COLUMN run_event    BIGINT,   -- the event whose publication started a deciding run: its decisions' key; null:
                                      -- a silent baseline
    ADD COLUMN replay_event BIGINT;   -- the first event that asked for a replay while a run was in progress; null:
                                      -- none owed

-- What a row with no group reads, per window column the join maps (the Entity's name): computed from the generation's
-- windows by the SQL of the view's absent case. A publication that changes it for a column a Process's condition reads
-- replays that Process. Null when the join maps no window column.
ALTER TABLE core.metric_join_memory ADD COLUMN absent JSONB;
