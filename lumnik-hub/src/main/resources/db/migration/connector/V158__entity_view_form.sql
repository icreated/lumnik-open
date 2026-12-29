-- V158 — The form an Entity's view was compiled in (#2789). A view is compiled when its Entity is applied, and keeps that
-- SQL: a rule the compiler changes would reach a stored Entity at its next apply only. Here a key of spaces, which is no
-- key any more. The hub compiles again, from its start, each view of an earlier form (StoredViewUpgrade).
-- 1: before V158; 0: replaced, its tenants not all told yet. The hub writes its own at each apply, with the updated_at it
-- wrote it for: a hub from before, still serving while this one starts, moves updated_at alone, and is found by it.

ALTER TABLE connector.entity_manifest ADD COLUMN view_form INT NOT NULL DEFAULT 1;
ALTER TABLE connector.entity_manifest ADD COLUMN view_form_at TIMESTAMPTZ;

-- An identity of spaces is none either: its crosswalk row addresses no row of the view, and must not wait for a person's
-- decision. One a person decided on stays (its assertion holds it), and addresses nothing.
DELETE FROM core.entity_identity i WHERE btrim(i.source_id) = '' AND NOT EXISTS (
    SELECT 1 FROM core.entity_assertion a WHERE a.left_identity_ref = i.identity_ref OR a.right_identity_ref = i.identity_ref);
