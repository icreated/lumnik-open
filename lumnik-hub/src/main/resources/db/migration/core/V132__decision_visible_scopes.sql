-- V132 — a decision is born with the scopes that make it visible (#2294). Its emitter writes them in the same
-- statement: a Process's scope, a Workflow's scope, a connector's tags. `{}` is scopeless. The inbox reads this
-- column, never today's manifests: a decision stays visible in the scope it was born in, whatever happens to its
-- source afterwards.
--
-- Every other event leaves the column NULL. The check holds for every row written from now on; NOT VALID leaves the
-- rows already stored unchecked, and takes no long lock on the outbox. V133 fills every stored decision.

ALTER TABLE core.event_outbox ADD COLUMN visible_scopes TEXT[];

ALTER TABLE core.event_outbox
    ADD CONSTRAINT event_outbox_decision_scopes_check
    CHECK (event_type NOT LIKE 'decision.%' OR visible_scopes IS NOT NULL) NOT VALID;

-- An open decision now stays until acked, so a tenant's decisions only grow. A bound caller's inbox and an app's
-- (`InboxResource`: `visible_scopes && grants`, `visible_scopes @> {scope}`) find their own decisions here, without
-- walking every other scope's. Partial like idx_event_outbox_decisions (V65): no other event enters it. Its
-- predicate also names `visible_scopes IS NOT NULL`, which only a test of the scopes implies: an unbound read, which
-- has none, never scans the whole index (every tenant's decisions) and keeps idx_event_outbox_decisions.
CREATE INDEX idx_event_outbox_decision_scopes ON core.event_outbox USING gin (visible_scopes)
    WHERE event_type LIKE 'decision.%' AND visible_scopes IS NOT NULL;

-- The nightly purge's ack statement (`EventRetentionPurger.DELETE_ACKED`) finds the acks that age out here, then each
-- decision they close by its primary key: that statement never walks the open decisions, which stay however old.
CREATE INDEX idx_event_outbox_acks ON core.event_outbox (created_at)
    WHERE event_type = 'annotation.decision.acked';
