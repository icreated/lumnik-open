-- V175 — a result an earlier version made or dated is asked once whether it reads another Entity's span (#2879).
--
-- A span's minutes move with the date its readings attest, a row changed or not. Read through a second Entity, nothing said
-- so: a run of the readings that brought no row moved the result's date and left its figures. Its date is then already the
-- current one, so the hub, which now follows such a date, would find nothing to do until the next one.
--
-- What an Entity reads through others is its manifest's to say, and only the hub reads a manifest. So span_asked says at which
-- watermark, by its md5, this version made the result, moved its date or asked it. The metrics' sweep asks each one where it is
-- not the watermark the result has (MetricFreshness.judge): computed again when it reads another's span, else marked.
--
-- No default: an earlier version still running during an upgrade knows nothing of the column. A result it makes has none, and
-- one whose date it moves keeps the mark of the former date: both are asked.

ALTER TABLE core.metric_generation ADD COLUMN span_asked TEXT;
