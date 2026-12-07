-- #2288: an Entity joins a materialised metric's points one row at a time, by the point's key. The key is stored in a
-- canonical form, digested by sha256 — a long text dimension would pass the index row limit V104 notes — and looked up by
-- (generation, key): a read of one row never scans, normalises nor groups the whole generation.
ALTER TABLE core.metric_point ADD COLUMN join_key BYTEA;
CREATE INDEX metric_point_join_key_idx ON core.metric_point (generation_id, join_key);

-- A generation built before its points carried a key: an Entity reads it as absent (never an invented 0) until the
-- metric is computed again.
ALTER TABLE core.metric_generation ADD COLUMN joinable BOOLEAN NOT NULL DEFAULT false;
