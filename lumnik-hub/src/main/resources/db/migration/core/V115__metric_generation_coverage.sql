-- V115 — The coverage of an over_time metric's generation (#2248, metric-over-time spec §6): how far its entity's
-- sources were known complete when it was built (the oldest last Completed run over every stream that writes one), the
-- participants that coverage was read from (a fingerprint of durable ids: another topology never inherits it), and the
-- instant from which a newer coverage completes a period this generation did not have — a build is owed from then.
-- All three NULL for a metric without over_time; the coverage and that instant NULL together, when no coverage was known.

ALTER TABLE core.metric_generation
    ADD COLUMN coverage_as_of       TIMESTAMPTZ,
    ADD COLUMN coverage_fingerprint TEXT,
    ADD COLUMN coverage_rebuild_at  TIMESTAMPTZ,
    ADD CONSTRAINT metric_generation_coverage_with_its_participants
        CHECK (coverage_fingerprint IS NOT NULL OR (coverage_as_of IS NULL AND coverage_rebuild_at IS NULL)),
    ADD CONSTRAINT metric_generation_coverage_with_its_rebuild
        CHECK ((coverage_as_of IS NULL) = (coverage_rebuild_at IS NULL));
