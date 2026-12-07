-- V118 — Which PostgreSQL cluster, and which database in it, the stored transaction ids were given in (#2277).
-- A transaction id is its cluster's: a dump restored elsewhere (a new server, a major upgrade by dump and restore, a
-- rebuilt install) or recreated by restore.sh keeps its rows' ids while the new database counts on from another point.
-- The hub records the cluster (pg_control_system().system_identifier, null where the server does not let it be read)
-- and the database (its OID: unique inside one cluster only, a new cluster can give the same one), and at each start
-- compares: either one changed means every stored id is shifted below the ids the new database will give
-- (ClusterMoveRepair), order kept. One row; only the admin datasource reads or writes it.

CREATE TABLE IF NOT EXISTS core.database_identity (
    one          BOOLEAN     PRIMARY KEY DEFAULT true CHECK (one),
    cluster_id   BIGINT,
    database_oid BIGINT      NOT NULL,
    recorded_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

REVOKE ALL ON core.database_identity FROM PUBLIC;
DO $$
BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'lumnik_app') THEN
    REVOKE ALL ON core.database_identity FROM lumnik_app;
  END IF;
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'lumnik_readonly') THEN
    REVOKE ALL ON core.database_identity FROM lumnik_readonly;
  END IF;
END $$;
