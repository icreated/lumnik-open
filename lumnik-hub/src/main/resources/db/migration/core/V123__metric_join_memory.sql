-- V123 — #2288: what an Entity's metric join remembers between two publications of the metric, per tenant. A
-- publication deletes the generation before it, so a change is judged against this memory: each group's key (the
-- point's join_key, V122), its key values as the metric stored them (what the reverse read of the Entity's sources
-- binds), and a digest of the values the join maps. The header holds the definition version and the generation it was
-- last filled from: a new version fills it silently.
CREATE TABLE core.metric_join_memory (
    tenant_id          BIGINT  NOT NULL,
    entity             TEXT    NOT NULL,   -- the joining Entity's name, lower case
    metric             TEXT    NOT NULL,
    definition_version INTEGER NOT NULL,
    generation_id      BIGINT  NOT NULL,
    PRIMARY KEY (tenant_id, entity, metric)
);

CREATE TABLE core.metric_join_group (
    tenant_id     BIGINT NOT NULL,
    entity        TEXT   NOT NULL,
    metric        TEXT   NOT NULL,
    join_key      BYTEA  NOT NULL,
    group_key     JSONB  NOT NULL,
    values_digest BYTEA  NOT NULL,
    PRIMARY KEY (tenant_id, entity, metric, join_key),
    FOREIGN KEY (tenant_id, entity, metric) REFERENCES core.metric_join_memory (tenant_id, entity, metric)
        ON DELETE CASCADE
);

-- The policy of V104 and V108, with an explicit WITH CHECK; enabled, not forced (the owner lumnik_admin has BYPASSRLS).
ALTER TABLE core.metric_join_memory ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON core.metric_join_memory
    USING      (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint);

ALTER TABLE core.metric_join_group ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON core.metric_join_group
    USING      (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint);

-- lumnik_app only, as V108: no view reads a memory. Guarded on the role's existence.
DO $$
BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'lumnik_app') THEN
    GRANT SELECT, INSERT, UPDATE, DELETE ON core.metric_join_memory, core.metric_join_group TO lumnik_app;
  END IF;
END $$;
