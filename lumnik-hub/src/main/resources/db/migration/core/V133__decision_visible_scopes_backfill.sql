-- V133 — the decisions stored before V132 get their source's scopes, as the manifests say them today (#2294): a
-- Process's or a Workflow's scope, a connector's tags, each of the decision's own tenant. A soft-deleted connector
-- keeps its tags, as the inbox read them before V132: it read every connector row, whatever its deleted_at. A decision
-- this cannot place (its source is gone, or it came from a hook) gets {}: scopeless, as it reads today. One pass: a
-- source names at most one row ((tenant_id, name) is unique in each table, deleted connectors included, and the
-- prefixes keep them apart).
-- Idempotent: only a decision still without scopes is touched, so a second run changes nothing.
--
-- No VALIDATE CONSTRAINT: it would read the whole outbox at startup, and it guards nothing more. V132's NOT VALID
-- check already holds every row written or updated from now on, and once no decision is left without scopes, an
-- UPDATE of any stored row (#2277's repair after a restore) passes it.

UPDATE core.event_outbox o
SET visible_scopes = COALESCE((
    SELECT s.scopes FROM (
        SELECT tenant_id, 'process:' || name AS source, ARRAY[scope] AS scopes FROM core.process_manifest
        UNION ALL
        SELECT tenant_id, 'workflow:' || name, ARRAY[scope] FROM core.workflow_manifest
        UNION ALL
        SELECT tenant_id, 'connector:' || name, tags FROM connector.connector
    ) s
    WHERE s.tenant_id = o.tenant_id AND s.source = o.source), '{}')
WHERE o.event_type LIKE 'decision.%'
  AND o.visible_scopes IS NULL;
