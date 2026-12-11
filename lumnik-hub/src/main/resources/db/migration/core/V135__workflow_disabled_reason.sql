-- V135 — why the hub disabled a Workflow (#2316): an apply of a shared Entity that makes a column the Workflow watches
-- a joined metric column or a formula disables another tenant's Workflow instead of refusing, as it does a row
-- Process (#2304). Its tenant reads the reason in its workflow list. NULL when it was not the hub; cleared at the enable.
ALTER TABLE core.workflow_manifest ADD COLUMN disabled_reason TEXT;
