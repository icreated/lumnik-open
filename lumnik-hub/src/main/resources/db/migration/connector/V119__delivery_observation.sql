-- V119 — Expected delivery (#2274): one observation per endpoint of a csv-file connector declaring spec.expects, and
-- the durable trace of its lifecycle.
--
-- delivery_epoch is moved by the connector door's own transaction (on the default datasource) when the connector's
-- enabled flag, its type or its expects fingerprint changes, and by the endpoint's when its enabled flag changes. The
-- observation lives on the admin datasource and records the epochs it reconciled: a gap is a lifecycle event, even
-- when the door's prompt reconcile was lost.
ALTER TABLE connector.connector ADD COLUMN IF NOT EXISTS delivery_epoch BIGINT NOT NULL DEFAULT 0;
ALTER TABLE connector.connector_endpoint ADD COLUMN IF NOT EXISTS delivery_epoch BIGINT NOT NULL DEFAULT 0;

-- What the replay of an endpoint's runs has established. decision_key is the durable key (dedup_key) of the decision
-- the open streak published, never a reference to the outbox row: the retention purge may remove that row.
CREATE TABLE IF NOT EXISTS connector.delivery_observation (
    tenant_id           BIGINT      NOT NULL,
    connector_id        UUID        NOT NULL REFERENCES connector.connector(id) ON DELETE CASCADE,
    endpoint_id         UUID        NOT NULL REFERENCES connector.connector_endpoint(id) ON DELETE CASCADE,
    fingerprint         TEXT        NOT NULL,
    state               TEXT        NOT NULL CHECK (state IN ('HEALTHY', 'MISSED', 'SUSPENDED')),
    reason              TEXT,
    baseline_at         TIMESTAMPTZ,
    last_judged         TIMESTAMPTZ,
    replayed_started_at TIMESTAMPTZ,
    replayed_id         UUID,
    consumed_at         TIMESTAMPTZ,
    streak_since        TIMESTAMPTZ,
    streak_floor        TIMESTAMPTZ,
    decision_key        TEXT,
    connector_epoch     BIGINT      NOT NULL,
    endpoint_epoch      BIGINT      NOT NULL,
    PRIMARY KEY (connector_id, endpoint_id)
);
CREATE INDEX IF NOT EXISTS idx_delivery_observation_tenant ON connector.delivery_observation (tenant_id, connector_id);

-- The admin datasource alone reads and writes it.
REVOKE ALL ON connector.delivery_observation FROM PUBLIC;
DO $$
BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'lumnik_app') THEN
    REVOKE ALL ON connector.delivery_observation FROM lumnik_app;
  END IF;
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'lumnik_readonly') THEN
    REVOKE ALL ON connector.delivery_observation FROM lumnik_readonly;
  END IF;
END $$;
