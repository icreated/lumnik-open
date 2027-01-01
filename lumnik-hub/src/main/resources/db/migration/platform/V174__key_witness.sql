-- V174 (#2884) — What tells the hub it runs with another secret than the one its resolved customers were matched with.
--
-- The rows an exact rule matched keep a fingerprint made with LUMNIK_ENTITY_RESOLUTION_HMAC_SECRET. Under another
-- secret no fingerprint compares equal, so a hub restored with a new .env cut its customers in two and said nothing.
-- One row per key id (LUMNIK_ENTITY_RESOLUTION_HMAC_KEY_ID): a fixed text, fingerprinted with the secret in use the
-- first time the hub runs with that id. The secret itself is never here. The two encryption keys need no witness: what
-- they encrypted is read with them or not.

CREATE TABLE platform.key_witness (
    name        TEXT        PRIMARY KEY,
    witness     BYTEA       NOT NULL,
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

COMMENT ON TABLE platform.key_witness IS
    'A fixed text fingerprinted with each secret the hub cannot do without: another fingerprint is another secret.';

-- the hub's own table, no tenant's: read and written by lumnik_admin only
REVOKE ALL ON platform.key_witness FROM PUBLIC;
DO $$
BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'lumnik_app') THEN
    REVOKE ALL ON platform.key_witness FROM lumnik_app;
  END IF;
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'lumnik_readonly') THEN
    REVOKE ALL ON platform.key_witness FROM lumnik_readonly;
  END IF;
END $$;
