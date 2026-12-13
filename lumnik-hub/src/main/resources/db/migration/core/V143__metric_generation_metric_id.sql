-- V143 — A generation keeps its metric's id (#2427). #2400 names a joined metric by its id, and its readers read that
-- id from core.metric_manifest by the generation's name. They run on the reader's connection: on the readonly and ask
-- pools that is lumnik_readonly, which reads the generations (V104) but never the manifests, every tenant's (V93).
--
-- Written by the build in the statement that writes the generation, from the manifest row it read. A generation dies
-- with its manifest row and a row keeps its id for life (V141), so this is the id the name named. One foreign key on
-- both keeps it so and cascades a delete: V104's, on the name alone, says nothing more.

ALTER TABLE core.metric_manifest ADD CONSTRAINT metric_manifest_name_id_key UNIQUE (name, id);

ALTER TABLE core.metric_generation ADD COLUMN metric_id UUID;

UPDATE core.metric_generation g SET metric_id = m.id FROM core.metric_manifest m WHERE m.name = g.metric;

ALTER TABLE core.metric_generation
    ALTER COLUMN metric_id SET NOT NULL,
    DROP CONSTRAINT metric_generation_metric_fkey,
    ADD CONSTRAINT metric_generation_metric_id_fkey FOREIGN KEY (metric, metric_id)
        REFERENCES core.metric_manifest (name, id) ON DELETE CASCADE;
