-- V157 — What an Entity leaves out of a result (#2720): the rows of its sources without their key and the values in a
-- unit the hub does not know, counted by the build in the snapshot of its points and within the metric's own filters.
-- [{"table": "connector.t_a", "rows": 2, "accepted": true}, {"column": "weight", "rows": 1, "accepted": false}], [] for
-- none. NULL for a generation from before: nothing says what it leaves out, so Lux does not prove it, and every
-- materialised metric is computed once again after the upgrade.

ALTER TABLE core.metric_generation ADD COLUMN left_out JSONB;
