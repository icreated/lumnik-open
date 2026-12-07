-- #2288: an Export over an Entity that joins a metric writes the metric's values; its run keeps which result of each
-- joined metric its rows were read from — the generation, its definition version and the data's as_of — read in the
-- statement that read the rows. A JSON array of {metric, generation, definitionVersion, asOf}; NULL when it read none
-- (it wrote and filtered on no joined column, kept no row, or ran before this column).
ALTER TABLE connector.export_run ADD COLUMN metrics_read JSONB;
