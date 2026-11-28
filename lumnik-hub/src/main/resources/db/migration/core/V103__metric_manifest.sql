-- V103 — kind:Metric (#2150): a declared number, compiled into the view connector.metric_<name> over its entity's
-- view. Its storage lives in core, so connector.metric_* only ever names metric views.
-- Global like connector.entity_manifest, no RLS: the manifest is shared, the rows beneath the view stay tenant-scoped
-- (the view is security_invoker). A metric belongs to the tenant it was applied from, as an entity does (V99):
-- owner_tenant_id NULL is shared. One scope per metric, the singular on purpose.

-- The prefix is reserved before anything is created: a relation already named connector.metric_* (a REST target, a
-- hand-made table or view) would later be taken for a metric view, so the migration stops here, naming it and, when
-- connector.hybrid_table records it, the connector that writes it. Every pg_class kind counts: an index, a sequence
-- a composite type or a standalone one (enum, domain, range) shares the schema's namespace with the views, so it takes a metric view's name too.
DO $$
DECLARE
  taken TEXT;
BEGIN
  SELECT string_agg(r.relation || coalesce(' (written by ' || r.writers || ')', ''), ', ' ORDER BY r.relation)
    INTO taken
    FROM (SELECT format('%I.%I', n.nspname, c.relname) AS relation,
                 (SELECT string_agg(DISTINCT format('connector %s of tenant %s', k.name, k.tenant_id), ', ')
                    FROM connector.hybrid_table h
                    -- A registration keeps the target's whole name, Postgres its first 63 characters (V98).
                    JOIN connector.dynamic_table d
                      ON d.table_schema = h.table_schema AND left(d.table_name, 63) = h.table_name
                     AND d.mapping_id = 'hybrid:' || d.table_schema || '.' || d.table_name
                    JOIN connector.connector k ON k.id = d.connector_id
                   WHERE h.table_schema = n.nspname AND h.table_name = c.relname) AS writers
            FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
           WHERE n.nspname = 'connector' AND c.relname LIKE 'metric\_%'
          UNION ALL
          -- A standalone type (enum, domain, range): the row type of a table or view is its relation's, caught above.
          SELECT format('%I.%I', n.nspname, t.typname), NULL
            FROM pg_catalog.pg_type t JOIN pg_catalog.pg_namespace n ON n.oid = t.typnamespace
           WHERE n.nspname = 'connector' AND t.typname LIKE 'metric\_%' AND t.typrelid = 0) r;
  IF taken IS NOT NULL THEN
    RAISE EXCEPTION USING MESSAGE = 'V103: ' || taken || ' already exists. A table a connector writes: point that '
      || 'connector''s target at another name, apply the connector again and run it, then drop the old table; any '
      || 'other: rename or drop it. Under schema connector the prefix metric_ is reserved for metric views (#2150)';
  END IF;
END $$;

CREATE TABLE core.metric_manifest (
    name               TEXT        PRIMARY KEY,
    yaml_text          TEXT        NOT NULL,
    entity             TEXT        NOT NULL,
    scope              TEXT        NOT NULL,
    owner_tenant_id    BIGINT,
    status             TEXT        NOT NULL DEFAULT 'valid',
    invalid_reason     TEXT,
    definition_version INTEGER     NOT NULL DEFAULT 1,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT metric_manifest_status_check CHECK (status IN ('valid', 'invalid')),
    CONSTRAINT metric_manifest_reason_check CHECK ((status = 'invalid') = (invalid_reason IS NOT NULL))
);

-- An entity event finds the metrics over it (#2150 lifecycle).
CREATE INDEX metric_manifest_entity_idx ON core.metric_manifest (lower(entity));

-- One row per successful compilation, in its transaction: what a citation of that version says. Append-only.
-- It outlives the metric's delete; owner_tenant_id is the manifest row's (V99 semantics), so a name another tenant
-- applies later continues the version count, never colliding, without reading the earlier owner's definitions.
CREATE TABLE core.metric_definition (
    name            TEXT        NOT NULL,
    version         INTEGER     NOT NULL,
    citation        JSONB       NOT NULL,
    owner_tenant_id BIGINT,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (name, version)
);

-- lumnik_app gets both tables from 01-roles.sh's default privileges (FOR ROLE lumnik_admin, every schema), as
-- connector.entity_manifest; metric_definition is append-only for it, the V55 posture. lumnik_readonly reads
-- neither: V15's default privilege, which V93 took back, only ever named schema connector.
DO $$
BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'lumnik_app') THEN
    GRANT SELECT, INSERT ON core.metric_definition TO lumnik_app;
    REVOKE UPDATE, DELETE, TRUNCATE ON core.metric_definition FROM lumnik_app;
  END IF;
END $$;
