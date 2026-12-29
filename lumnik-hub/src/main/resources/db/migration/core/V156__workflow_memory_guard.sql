-- V156 — whose memory a Workflow's ledgers are (#2743). They are keyed by its name, and a name outlives what it names:
-- removed and applied again, or pointed at another table, it found the memory of the documents of before.
-- guard_id says which manifest a background pass read: new when the Workflow is new, and whenever its manifest changes.
-- A sweep or a check writes only while the guard it read is still there.
ALTER TABLE core.workflow_manifest ADD COLUMN guard_id UUID NOT NULL DEFAULT gen_random_uuid();

-- What a sweep wrote back after a removal belongs to no Workflow, and no gesture removed it.
DELETE FROM core.workflow_observation l WHERE NOT EXISTS (
    SELECT 1 FROM core.workflow_manifest m WHERE m.tenant_id = l.tenant_id AND m.name = l.workflow_name);
DELETE FROM core.workflow_transition l WHERE NOT EXISTS (
    SELECT 1 FROM core.workflow_manifest m WHERE m.tenant_id = l.tenant_id AND m.name = l.workflow_name);
DELETE FROM core.workflow_due_alert l WHERE NOT EXISTS (
    SELECT 1 FROM core.workflow_manifest m WHERE m.tenant_id = l.tenant_id AND m.name = l.workflow_name);
DELETE FROM core.workflow_undeclared_value l WHERE NOT EXISTS (
    SELECT 1 FROM core.workflow_manifest m WHERE m.tenant_id = l.tenant_id AND m.name = l.workflow_name);
