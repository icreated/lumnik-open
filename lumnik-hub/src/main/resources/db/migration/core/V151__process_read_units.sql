-- V151 — #2484: the units a row Process's conditions were written against. A threshold (`weight>100`) carries no unit:
-- it was written in the unit its column held when the Process was applied. When an Entity's apply changes that unit
-- (kg to t), the Process would read the same numbers in another one, in silence. This records the unit of each column
-- its conditions read, as written: {"weight":"kg","reading":"{reading_unit}","limit":null}; null: none — the unit an
-- Entity's apply gives it later is filled in, so a move after it is judged too. The
-- Process's enable — and an Entity's apply over a stored definition it cannot read — compares it by meaning with the
-- units now (ProcessUnits): kg and kilogram are one. NULL: applied before this migration — enabled freely.

ALTER TABLE core.process_manifest ADD COLUMN IF NOT EXISTS read_units JSONB;
