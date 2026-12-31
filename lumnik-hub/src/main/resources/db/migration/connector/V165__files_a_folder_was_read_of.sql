-- V165 — Which files of a remote folder an endpoint has read (#2861). Its position kept a date, the last file's: any file
-- dated before it was taken for read, and one sent with its own date never was. After a failed archive step only the last
-- file was tried again.
--
-- One row a path at a place: the version of it last read, whether it is still to be archived, and when that was last tried. Written
-- once the file's rows are committed. A file archived keeps its row: put back as it was, it has been read. The rows go
-- with their endpoint, and are forgotten with its position (lm endpoint reset-cursor). place is what the position keeps
-- beside it (V161): the source and the hub table it is of. Two sources may
-- hold a file of one path, two buckets say: read at another place, it has not been read at this one, and each keeps its own
-- row for the day the endpoint comes back to it.
--
-- Written by lumnik_admin. lumnik_app reads its tenant's rows and writes none, as V138.

CREATE TABLE connector.folder_file (
    tenant_id   BIGINT      NOT NULL,
    endpoint_id UUID        NOT NULL REFERENCES connector.connector_endpoint (id) ON DELETE CASCADE,
    path        TEXT        NOT NULL,
    place       JSONB       NOT NULL,
    modified    TIMESTAMPTZ NOT NULL,
    size        BIGINT      NOT NULL,
    etag        TEXT,
    to_archive  BOOLEAN     NOT NULL,
    tried_at    TIMESTAMPTZ,
    PRIMARY KEY (endpoint_id, path, place)
);

ALTER TABLE connector.folder_file ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON connector.folder_file
    USING      (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint);

DO $$
BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'lumnik_app') THEN
    GRANT SELECT ON connector.folder_file TO lumnik_app;
    REVOKE INSERT, UPDATE, DELETE, TRUNCATE ON connector.folder_file FROM lumnik_app;
  END IF;
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'lumnik_readonly') THEN
    REVOKE ALL ON connector.folder_file FROM lumnik_readonly;
  END IF;
END $$;
