-- V117 — Where a full refresh stages its rows until it is accepted (#2268).
-- A csv-file connector reading one local file is a full refresh (#1195): its guards judge the run only at its end. Its
-- chunks used to be written straight into connector.t_<name>, so a refused run left its rows, their events and its
-- mutations for every reader. They are staged here instead, one table per live table (connector_refresh.t_<name>,
-- created by the admin writer), and published in one transaction when the run is accepted, or discarded.
-- Only the admin datasource reaches this schema: no USAGE for lumnik_app or lumnik_readonly, so whatever a default
-- privilege grants on a table inside it reaches nobody. Nothing reads it as a hub table.

CREATE SCHEMA IF NOT EXISTS connector_refresh;
REVOKE ALL ON SCHEMA connector_refresh FROM PUBLIC;
