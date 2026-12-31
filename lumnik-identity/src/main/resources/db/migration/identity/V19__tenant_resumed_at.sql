-- V19 — a tenant deactivated is a tenant paused (#2869).
--
-- archived_at says it is paused, since when; the hub then refuses its callers and starts none of its work. resumed_at says
-- when it last came back: what waited is not older for the time the pause took, and a cron slot missed meanwhile is not
-- made up. NULL for a tenant never paused.

ALTER TABLE identity.tenant ADD COLUMN resumed_at TIMESTAMPTZ NULL;

-- The hub's own tenant is the one that reactivates the others. Deactivating it did nothing until now, and is refused from
-- now on: paused by an old call, nobody could bring it back.
UPDATE identity.tenant SET archived_at = NULL WHERE id = 11;
