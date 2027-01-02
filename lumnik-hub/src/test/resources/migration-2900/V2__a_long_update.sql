-- The first pass waits in the middle of its update for the lock the test holds; a second pass takes the rows the other way
-- round, as a large table's scan does, which starts where another one is (#2900).
DO $$
BEGIN
  IF nextval('mig2900.passes') = 1 THEN
    UPDATE mig2900.shared SET changed = changed + 1 WHERE id = 1;
    PERFORM pg_advisory_xact_lock(2900);
    UPDATE mig2900.shared SET changed = changed + 1 WHERE id = 2;
  ELSE
    UPDATE mig2900.shared SET changed = changed + 1 WHERE id = 2;
    UPDATE mig2900.shared SET changed = changed + 1 WHERE id = 1;
  END IF;
END $$;
