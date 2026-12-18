-- V153 — #2516 review: how many times a unit moved under this Export (V152), never lowered. Each suspension adds one, and
-- a re-apply that lifts it leaves it as it is. A run carries the revision of the row it was claimed against, and
-- delivers nothing once it moved: a suspension lifted since by a re-apply — perhaps to another destination — is the
-- acknowledgement of the new definition, never of a run claimed against the old one (a NULL suspension alone cannot
-- say it existed).
ALTER TABLE connector.export_manifest ADD COLUMN IF NOT EXISTS unit_revision bigint NOT NULL DEFAULT 0;
