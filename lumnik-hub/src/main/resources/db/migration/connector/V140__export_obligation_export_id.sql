-- V140__export_obligation_export_id.sql — an Export is its id, not its name (#2394)
--
-- An Export can be removed (lm export rm) and applied again under the same name: the new one is another row, with
-- another id, and nothing of the removed one counts against it — its history, what it delivered, what waited for it.
-- A delivery names the Export it is owed by, as a run already does (export_run.export_id): the doors read only the
-- stored Export's, and the drainer drops one the stored Export does not owe.
ALTER TABLE connector.export_obligation ADD COLUMN export_id UUID;

UPDATE connector.export_obligation o SET export_id = m.id
  FROM connector.export_manifest m
 WHERE m.tenant_id = o.tenant_id AND m.name = o.export_name;

-- A waiting delivery no Export owes has no one to deliver it (none should exist: no door removed an Export before).
-- From here on a waiting delivery always names its Export: an insert that forgets it fails, never waits for nothing.
DELETE FROM connector.export_obligation WHERE status = 'Pending' AND export_id IS NULL;
ALTER TABLE connector.export_obligation
    ADD CONSTRAINT export_obligation_pending_export_check CHECK (status <> 'Pending' OR export_id IS NOT NULL);

-- One metric delivery waits per Export (V113), not per name: one the removed Export left never holds the place of the
-- Export applied again under its name.
DROP INDEX connector.uq_export_obligation_metric_pending;
CREATE UNIQUE INDEX uq_export_obligation_metric_pending
    ON connector.export_obligation (tenant_id, export_id) WHERE status = 'Pending' AND metric IS NOT NULL;

-- What decides "already claimed" and "already delivered" is one Export's runs (V54, V111, V113), never a name's: an
-- Export applied again after a removal owes again a cron slot or a metric result the removed one delivered. A fact of
-- a Workflow entry from before its apply is still not owed to it (export_manifest.on_xact). One run in flight per name
-- stays (uq_export_run_in_flight): a removal is refused while a run is in flight, so two Exports of one name never
-- have one at once.
DROP INDEX connector.uq_export_run_occurrence_attempt;
CREATE UNIQUE INDEX uq_export_run_occurrence_attempt
    ON connector.export_run (tenant_id, export_id, occurrence, attempt) WHERE occurrence IS NOT NULL;
DROP INDEX connector.uq_export_run_occurrence_delivered;
CREATE UNIQUE INDEX uq_export_run_occurrence_delivered
    ON connector.export_run (tenant_id, export_id, occurrence) WHERE status = 'Completed';
DROP INDEX connector.uq_export_run_event_delivered;
CREATE UNIQUE INDEX uq_export_run_event_delivered
    ON connector.export_run (tenant_id, export_id, event_id) WHERE status = 'Completed' AND event_id IS NOT NULL;
DROP INDEX connector.uq_export_run_generation_handled;
CREATE UNIQUE INDEX uq_export_run_generation_handled
    ON connector.export_run (tenant_id, export_id, destination_sha256, generation)
    WHERE status IN ('Completed', 'Unchanged') AND generation IS NOT NULL;
