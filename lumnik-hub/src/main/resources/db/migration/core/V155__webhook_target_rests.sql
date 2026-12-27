-- V155 (#2742): one receiver that never answers delayed every other one, all tenants. Deliveries go out one at a time
-- for each target, and a target that times out several times in a row rests before it is asked again. Kept here, not in
-- a hub's memory: a restart, or another instance, keeps to it, and the integration says it.

ALTER TABLE core.webhook_endpoint
    ADD COLUMN timeouts_in_a_row INT NOT NULL DEFAULT 0,
    ADD COLUMN rest_seconds      INT NOT NULL DEFAULT 0,
    ADD COLUMN resting_until     TIMESTAMPTZ,
    ADD COLUMN asked_until       TIMESTAMPTZ;

COMMENT ON COLUMN core.webhook_endpoint.timeouts_in_a_row IS 'Deliveries that timed out since the target last answered, whatever it answered.';
COMMENT ON COLUMN core.webhook_endpoint.rest_seconds IS 'How long the last rest was: the next one, if the target still does not answer, is twice as long.';
COMMENT ON COLUMN core.webhook_endpoint.resting_until IS 'No delivery leaves for the target before this instant; then one does, the oldest. NULL = not resting.';
COMMENT ON COLUMN core.webhook_endpoint.asked_until IS 'A person''s test or replay has the target to itself until then at the latest: no delivery of its queue is claimed. NULL = none.';

-- The next delivery of ONE target: V24's index had every target's pending rows by id, and a target with thousands of
-- them stood in front of the others.
CREATE INDEX idx_webhook_delivery_next ON core.webhook_delivery (endpoint_id, id)
    WHERE succeeded = FALSE AND attempts < 3;
DROP INDEX core.idx_webhook_delivery_retry;

-- Whether one of a target's deliveries is in flight, asked before each: at most one row a target.
CREATE INDEX idx_webhook_delivery_in_flight ON core.webhook_delivery (endpoint_id)
    WHERE claimed_until IS NOT NULL AND succeeded = FALSE AND attempts < 3;
