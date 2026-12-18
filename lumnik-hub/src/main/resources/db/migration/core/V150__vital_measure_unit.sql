-- V150 — #2483: the unit a vital's measure held when the vital was applied. A vital without spec.unit wrote its
-- thresholds in that unit: when the metric's measure moves to another one (kg to t), its thresholds would change meaning
-- in silence. VitalFit compares this with the measure's unit now, and Lux reads the vital as no longer fitting until it
-- is applied again. '' is a measure without a unit (a count); NULL is not recorded — a vital applied before this
-- migration, until the hub's startup records the unit its measure holds then (VitalStore.recordMeasureUnits).

ALTER TABLE core.vital_manifest ADD COLUMN IF NOT EXISTS measure_unit TEXT;
