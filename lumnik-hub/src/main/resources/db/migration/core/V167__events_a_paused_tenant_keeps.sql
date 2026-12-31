-- V167 — The events a consumer keeps for a paused tenant (#2869).
--
-- The Processes and the Workflows read the outbox by one position for every tenant: a paused tenant's event cannot wait
-- there, or everyone would wait with it. The position moves on, and the event leaves a row here, in the same transaction.
-- When the tenant comes back, its events are read again in their order, before any newer one of its own, and the row goes
-- with the reading. The event itself stays in core.event_outbox, whose purge leaves it as long as
-- the row is here.

CREATE TABLE core.event_held (
    consumer_name TEXT   NOT NULL,
    tenant_id     BIGINT NOT NULL,
    event_id      BIGINT NOT NULL,
    PRIMARY KEY (consumer_name, tenant_id, event_id)
);

ALTER TABLE core.event_held ENABLE ROW LEVEL SECURITY;
-- the sweeper writes in system mode ('0', as for core.event_dead_letter, V88); everything else sees its own tenant
CREATE POLICY tenant_isolation ON core.event_held
    USING (current_setting('app.current_tenant', true) = '0'
           OR tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint);
