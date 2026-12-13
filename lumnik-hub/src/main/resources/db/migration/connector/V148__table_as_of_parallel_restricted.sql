-- V148 — connector.table_as_of may sit in a parallel plan (#2455).
-- An Entity view with spans calls it once per read. Left PARALLEL UNSAFE, the default, it made every query on such a
-- view serial, even one reading none of the span columns. RESTRICTED keeps it in the leader, where the view's
-- InitPlan runs anyway, and lets the rest of the plan go parallel.
ALTER FUNCTION connector.table_as_of(regclass) PARALLEL RESTRICTED;
