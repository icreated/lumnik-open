-- V152 — #2485: an Export suspended because an Entity's apply moved the unit of a column it delivers or filters on: the
-- cause, null while it is not. Its receiver expects the old unit, so nothing more is delivered — no entry, no metric,
-- no scheduled run nor one by hand — until the Export is applied again: its re-apply rewrites this row and clears it
-- (lm export resume does not acknowledge a new contract). Every start reads it where it claims a run (the share lock
-- of ExportManifestStore.standing). A destination's hold (V112) stays its own: a delivery neither sets nor clears this.
ALTER TABLE connector.export_manifest ADD COLUMN IF NOT EXISTS unit_suspended text;
