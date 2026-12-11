-- #2304: the windows of a generation. One object per `periods` entry, keyed by the entry's name: the four bounds, the
-- current window's days and the coverage the build cut it at. Read from the entry's bounds alone, so a result with no
-- group has them too. NULL for a metric without `periods`, a build without coverage, and a generation built before this
-- migration (periods are unreleased: no backfill).
ALTER TABLE core.metric_generation ADD COLUMN windows JSONB;
