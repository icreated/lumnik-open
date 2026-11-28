-- V107 — The mutation state a generation was built over (#2168): what the ledger of connector.run_table_mutation said
-- of the tables the metric reads. A generation from before has NULL, which never equals a live state, so every
-- materialised metric rebuilds once after the upgrade.

ALTER TABLE core.metric_generation ADD COLUMN mutations JSONB;
