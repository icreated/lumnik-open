-- V177 — A run's cancel reaches the hub that runs it (#2894).
--
-- With several hubs on one database, the cancel may arrive at one that does not run the run. It writes its ask here, and
-- the hub that holds the run reads it within seconds. Null for a run nobody asked to cancel, or cancelled where it ran.

ALTER TABLE connector.connector_run ADD COLUMN cancel_requested_at timestamptz;
