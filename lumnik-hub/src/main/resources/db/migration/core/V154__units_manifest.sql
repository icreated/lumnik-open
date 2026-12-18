-- V154 — kind:Units (#2522, step 5a of #2458): how a tenant reads figures — the locale numbers are written in, the unit
-- system, the unit a dimension is shown in. Presentation only: nothing stored, recomputed or compared reads it.
-- Global like core.vital_manifest (V142), no RLS: one per tenant, the tenant it was applied from (owner_tenant_id); NULL
-- is the hub's shared default, applied from hubadmin. A tenant reads its own, else the shared one, else today's (fr-FR,
-- every figure as stored). Its name is a label: one per owner, another name replaces it. revision moves on every apply.

CREATE SEQUENCE IF NOT EXISTS core.units_manifest_revision_seq;

CREATE TABLE IF NOT EXISTS core.units_manifest (
    name            TEXT        NOT NULL,
    yaml_text       TEXT        NOT NULL,
    owner_tenant_id BIGINT,
    revision        BIGINT      NOT NULL DEFAULT nextval('core.units_manifest_revision_seq'),
    applied_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    applied_by      BIGINT,
    -- one per tenant, and one shared (NULLS NOT DISTINCT): the conflict target of every apply
    CONSTRAINT units_manifest_one_per_owner UNIQUE NULLS NOT DISTINCT (owner_tenant_id)
);
