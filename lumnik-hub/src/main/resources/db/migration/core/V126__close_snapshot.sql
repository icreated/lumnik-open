-- V126 — #2302: a closed period. At a declared close, the attested state of every subject — its figures, their
-- generation and definition, its tier — kept so that nothing applied or ingested after it changes what it says. A close
-- is a human attestation, never a cache: lumnik_app may read and insert one, never update or delete it. A correction is
-- a new close that names the one it replaces (`replaces`); the replaced row is never touched, its successor is found by
-- a reverse lookup. « Period » is the users' word; the model keeps the « close snapshot ». A row is never migrated by an
-- UPDATE: the JSON keys written here are a stored form of their own, frozen, read leniently, never a Java name.
CREATE TABLE core.close_snapshot (
    tenant_id    BIGINT      NOT NULL,
    name         TEXT        NOT NULL,
    scope        TEXT        NOT NULL,   -- the tiers' Processes' scope: who may read the close
    source       JSONB       NOT NULL,   -- {"kind": "entity"|"metric", "name": …}: what the tiers watch
    tiers        JSONB       NOT NULL,   -- [{name, process, process_revision}] in priority order (keys frozen: see below)
    default_tier TEXT        NOT NULL,   -- the tier of a subject every tier holds outside
    metrics      JSONB       NOT NULL,   -- per metric read: name, title, generation, definition version, as_of, computed_at
    freshness    JSONB       NOT NULL,   -- per connector under the source: last completed run, coverage, a run in progress
    closed_at    TIMESTAMPTZ NOT NULL,   -- the cut
    closed_by    BIGINT,                 -- the user who closed; null when the hub knows none
    replaces     TEXT,                   -- the close this one corrects; null for a first close
    subjects     INTEGER     NOT NULL,
    PRIMARY KEY (tenant_id, name),
    -- a close is replaced at most once: only the newest of a chain can be replaced (NULLs are distinct: many roots)
    CONSTRAINT close_snapshot_replaced_once UNIQUE (tenant_id, replaces),
    CONSTRAINT close_snapshot_replaces_fk FOREIGN KEY (tenant_id, replaces)
        REFERENCES core.close_snapshot (tenant_id, name),
    CONSTRAINT close_snapshot_not_itself CHECK (replaces IS DISTINCT FROM name),   -- a row satisfies its own FK
    CONSTRAINT close_snapshot_name_check CHECK (name ~ '^[a-z0-9][a-z0-9_-]{0,62}$'),
    CONSTRAINT close_snapshot_default_tier_check CHECK (default_tier ~ '^[a-z0-9][a-z0-9_-]{0,62}$'),
    CONSTRAINT close_snapshot_subjects_check CHECK (subjects >= 0)
);

CREATE TABLE core.close_snapshot_subject (
    tenant_id  BIGINT  NOT NULL,
    name       TEXT    NOT NULL,
    ordinal    INTEGER NOT NULL,   -- the subject's place in the close, as captured
    subject    JSONB   NOT NULL,   -- its keys and their values
    tier       TEXT,               -- the resolved tier; null when unresolved (an UNKNOWN before any INSIDE)
    membership JSONB   NOT NULL,   -- per tier: INSIDE, OUTSIDE or UNKNOWN, its condition evaluated at the cut
    "values"   JSONB   NOT NULL,   -- each figure shown: column, value (exact), unit, definition, metric
    PRIMARY KEY (tenant_id, name, ordinal),
    FOREIGN KEY (tenant_id, name) REFERENCES core.close_snapshot (tenant_id, name)
);

-- The policy of V104 and V123, with an explicit WITH CHECK; enabled, not forced (the owner lumnik_admin has BYPASSRLS).
ALTER TABLE core.close_snapshot ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON core.close_snapshot
    USING      (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint);
ALTER TABLE core.close_snapshot_subject ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON core.close_snapshot_subject
    USING      (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint);

-- Read and insert only: immutability is the database's, not only the door's. 01-roles.sh's default privileges give
-- lumnik_app every privilege on a table lumnik_admin creates: all of them are taken back first — UPDATE, DELETE, and
-- TRUNCATE, which RLS does not see (V47 did the same for the audit) — then only SELECT and INSERT given. lumnik_readonly
-- reads none. Guarded on the role's existence, as V123.
DO $$
BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'lumnik_app') THEN
    REVOKE ALL ON core.close_snapshot, core.close_snapshot_subject FROM lumnik_app;
    GRANT SELECT, INSERT ON core.close_snapshot, core.close_snapshot_subject TO lumnik_app;
  END IF;
END $$;
