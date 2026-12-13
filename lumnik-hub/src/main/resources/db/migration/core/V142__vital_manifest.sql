-- V142 — kind:Vital (#2336): a declared rule over one measure of one materialised metric, read by Lux.
-- Global like core.metric_manifest (V103), no RLS: a vital belongs to the tenant it was applied from
-- (owner_tenant_id NULL is shared, from hubadmin). It has no scope of its own: it follows its metric's, read at
-- query time. revision moves on every apply.

CREATE SEQUENCE IF NOT EXISTS core.vital_manifest_revision_seq;

CREATE TABLE IF NOT EXISTS core.vital_manifest (
    name            TEXT PRIMARY KEY,
    yaml_text       TEXT        NOT NULL,
    metric          TEXT        NOT NULL,
    owner_tenant_id BIGINT,
    revision        BIGINT      NOT NULL DEFAULT nextval('core.vital_manifest_revision_seq'),
    applied_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    applied_by      BIGINT
);

CREATE INDEX IF NOT EXISTS vital_manifest_metric_idx ON core.vital_manifest (metric);
