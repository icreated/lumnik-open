-- V179 — Which topic an endpoint reads, and how far it was read before its messages had a name (#2891).
--
-- A message is known by its topic, its partition and its offset, no longer by its content: three equal events are three rows.
-- One row here for each topic an endpoint has read. It stays when the endpoint's position is reset.
--
--   identity       what the topic is called in a row's hash. Never changed while the topic is the same one.
--   topic_id       the broker's own id of it; null when the broker gives none.
--   heads          {partition: next offset} when the last run started: a topic that holds fewer is another one.
--   content_below  {partition: offset}: below it, messages were written under the hash of their content. One of them read
--                  again takes the row that holds its content, when there is one left. Fixed for good.
--   reached_at     {partition: milliseconds}: when content_below was first reached. No id was kept of a topic read before this
--                  version: one made again since has its first message below that offset, dated after it. Dates are the
--                  producer's, so this is a doubt, which the first run says, and no proof.
--
-- A topic read before this version has its row made here: no broker is asked, so its cluster ('') and identity (null) are the
-- first run's to fill. Its heads are where the endpoint stands, or stood when its last run ended if it was reset since. Its
-- content_below is the furthest any of its runs went: an endpoint reset and not yet read again to there has older rows above
-- its position. A chunk's rows are committed before its position: a run stopped in between left rows its position does not
-- say. Nothing tells them from others, so they are not below it: their messages, read again, are rows beside them.

CREATE TABLE IF NOT EXISTS connector.kafka_topic (
    tenant_id     BIGINT  NOT NULL,
    endpoint_id   UUID    NOT NULL REFERENCES connector.connector_endpoint (id) ON DELETE CASCADE,
    cluster       TEXT    NOT NULL,
    topic         TEXT    NOT NULL,
    identity      TEXT,
    topic_id      TEXT,
    generation    INT     NOT NULL DEFAULT 1,
    heads         JSONB   NOT NULL DEFAULT '{}',
    content_below JSONB   NOT NULL DEFAULT '{}',
    reached_at    JSONB   NOT NULL DEFAULT '{}',
    PRIMARY KEY (endpoint_id, topic, cluster)
);

WITH kafka AS (
    SELECT e.id, e.tenant_id, c.config ->> 'topic' AS topic
      FROM connector.connector_endpoint e JOIN connector.connector c ON c.id = e.connector_id
     WHERE c.type_id = 'kafka' AND c.config ->> 'topic' IS NOT NULL
), positions AS (
    SELECT p.endpoint_id, 'infinity'::timestamptz AS at, p.captured_at AS reached, p.cursor_value AS value FROM connector.connector_cursor p
    UNION ALL
    SELECT r.endpoint_id, r.started_at, r.ended_at, r.cursor_after FROM connector.connector_run r
), offsets AS (
    SELECT k.id, p.at, p.reached, o.key AS partition, o.value::bigint AS next
      FROM kafka k
      JOIN positions p ON p.endpoint_id = k.id AND jsonb_typeof(p.value -> 'offsets') = 'object'
     CROSS JOIN LATERAL jsonb_each_text(p.value -> 'offsets') o
     WHERE o.key ~ '^[0-9]{1,9}$' AND o.value ~ '^[0-9]{1,18}$'
), furthest AS (
    -- one pass over the runs: a hub keeps every one of them
    SELECT id, partition, max(next) AS next, max(next) FILTER (WHERE at = latest) AS stands,
           min(reached) FILTER (WHERE next = most) AS reached
      FROM (SELECT id, at, reached, partition, next, max(at) OVER (PARTITION BY id) AS latest,
                   max(next) OVER (PARTITION BY id, partition) AS most FROM offsets) o
     GROUP BY id, partition
)
INSERT INTO connector.kafka_topic (tenant_id, endpoint_id, cluster, topic, heads, content_below, reached_at)
SELECT k.tenant_id, k.id, '', k.topic,
       coalesce(jsonb_object_agg(f.partition, f.stands) FILTER (WHERE f.stands IS NOT NULL), '{}'),
       jsonb_object_agg(f.partition, f.next),
       coalesce(jsonb_object_agg(f.partition, (extract(epoch FROM f.reached) * 1000)::bigint) FILTER (WHERE f.reached IS NOT NULL), '{}')
  FROM kafka k
  JOIN furthest f ON f.id = k.id
 GROUP BY k.tenant_id, k.id, k.topic
ON CONFLICT DO NOTHING;

ALTER TABLE connector.kafka_topic ENABLE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS tenant_isolation ON connector.kafka_topic;
CREATE POLICY tenant_isolation ON connector.kafka_topic
    USING      (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint);

DO $$
BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'lumnik_app') THEN
    GRANT SELECT ON connector.kafka_topic TO lumnik_app;
    REVOKE INSERT, UPDATE, DELETE, TRUNCATE ON connector.kafka_topic FROM lumnik_app;
  END IF;
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'lumnik_readonly') THEN
    REVOKE ALL ON connector.kafka_topic FROM lumnik_readonly;
  END IF;
END $$;
