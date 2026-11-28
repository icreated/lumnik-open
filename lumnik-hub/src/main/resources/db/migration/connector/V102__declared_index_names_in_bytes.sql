-- V102 — A declared index name is fitted in bytes, as PostgreSQL cuts it (#2131).
-- createIndexes (and V100) fitted <table>_uidx_<columns>_<tenant> to 63 CHARACTERS; PostgreSQL keeps 63 BYTES. With an
-- accented column the tenant suffix was cut away: two tenants asked for one name, and CREATE UNIQUE INDEX IF NOT
-- EXISTS skipped the second, whose unique rule never existed. A plain <table>_idx_<columns> was not fitted at all.
-- Java now fits both in bytes, cut on a character, a cut name followed by 12 hex digits of its SHA-256.
-- Here, for each declared index on a connector.t_* table whose name PostgreSQL cut:
--   1. it is renamed to the name Java now gives it, so a later createIndexes finds it instead of building a twin;
--   2. a unique one: each tenant registered on the table (connector.dynamic_table) whose own name was cut to that same
--      name, and that has no copy, gets one under its new name. Which tenant declared it is not recorded, so a
--      tenant that never declared it may drop its copy. Rows that already break the rule leave it out, named in a
--      WARNING. Idempotent: a renamed index is no longer a cut name.

CREATE FUNCTION connector.v102_clip(s text, max_bytes int) RETURNS text LANGUAGE plpgsql IMMUTABLE AS $$
DECLARE k int := length(s);
BEGIN
  WHILE octet_length(left(s, k)) > max_bytes LOOP k := k - 1; END LOOP;
  RETURN left(s, k);
END $$;

-- The name Java gives now (SourceKeyIndex.fitted).
CREATE FUNCTION connector.v102_fit_bytes(base text, suffix text) RETURNS text LANGUAGE sql IMMUTABLE AS $$
  SELECT CASE WHEN octet_length(base || suffix) <= 63 THEN base || suffix
              ELSE connector.v102_clip(base, 63 - octet_length(suffix) - 13) || '_'
                   || left(encode(sha256(convert_to(base, 'UTF8')), 'hex'), 12) || suffix END
$$;

-- The name Java gave before, fitted in characters (V100's expression), as PostgreSQL then kept it.
CREATE FUNCTION connector.v102_kept_before(base text, suffix text) RETURNS text LANGUAGE sql IMMUTABLE AS $$
  SELECT connector.v102_clip(CASE WHEN length(base || suffix) <= 63 THEN base || suffix
                                  ELSE left(base, 63 - length(suffix) - 13) || '_'
                                       || left(encode(sha256(convert_to(base, 'UTF8')), 'hex'), 12) || suffix END, 63)
$$;

DO $$
DECLARE
  i record;
  t bigint;
  base text;
  fresh text;
  cols text;
BEGIN
  FOR i IN
    SELECT ic.relname AS name, ix.indrelid::regclass AS rel, tc.relname AS tbl, ix.indisunique AS uniq,
           substring(pg_catalog.pg_get_expr(ix.indpred, ix.indrelid) FROM '^\(tenant_id = ''?(\d+)''?(?:::bigint)?\)$')::bigint AS owner,
           (SELECT array_agg(a.attname ORDER BY k.ord)
              FROM unnest(ix.indkey::int2[]) WITH ORDINALITY AS k(attnum, ord)
              JOIN pg_catalog.pg_attribute a ON a.attrelid = ix.indrelid AND a.attnum = k.attnum
             WHERE a.attname <> 'tenant_id') AS rest,
           ix.indpred IS NULL AND (SELECT a.attname FROM pg_catalog.pg_attribute a
                                    WHERE a.attrelid = ix.indrelid AND a.attnum = ix.indkey[0]) = 'tenant_id' AS led
      FROM pg_catalog.pg_index ix
      JOIN pg_catalog.pg_class ic ON ic.oid = ix.indexrelid
      JOIN pg_catalog.pg_class tc ON tc.oid = ix.indrelid
      JOIN pg_catalog.pg_namespace ns ON ns.oid = tc.relnamespace
     WHERE ns.nspname = 'connector'
       AND left(tc.relname, 2) = 't_'
       AND ix.indexprs IS NULL
  LOOP
    CONTINUE WHEN i.rest IS NULL;
    IF i.uniq AND i.owner IS NOT NULL THEN
      -- <table>_uidx_<columns>_<tenant>, partial on its tenant (createIndexes, V100)
      base := i.tbl || '_uidx_' || array_to_string(i.rest, '_');
      CONTINUE WHEN connector.v102_kept_before(base, '_' || i.owner) <> i.name;
      fresh := connector.v102_fit_bytes(base, '_' || i.owner);
      IF fresh <> i.name AND to_regclass(format('connector.%I', fresh)) IS NULL THEN
        EXECUTE format('ALTER INDEX connector.%I RENAME TO %I', i.name, fresh);
      END IF;
      SELECT string_agg(quote_ident(c), ', ') INTO cols FROM unnest(i.rest) AS c;
      FOR t IN SELECT DISTINCT d.tenant_id FROM connector.dynamic_table d
                WHERE d.table_schema = 'connector' AND d.table_name = i.tbl AND d.tenant_id <> i.owner LOOP
        CONTINUE WHEN connector.v102_kept_before(base, '_' || t) <> i.name;
        fresh := connector.v102_fit_bytes(base, '_' || t);
        CONTINUE WHEN to_regclass(format('connector.%I', fresh)) IS NOT NULL;
        BEGIN
          EXECUTE format('CREATE UNIQUE INDEX %I ON %s (%s) WHERE tenant_id = %s', fresh, i.rel, cols, t);
        EXCEPTION WHEN unique_violation THEN
          -- createIndexes runs on a first write or a new column only, and this migration once: the gesture is the SQL.
          RAISE WARNING 'V102 (#2131): tenant % already holds two rows with one (%) in %, so its unique index % was '
                        'not made; remove the duplicates, then run: %', t, cols, i.rel, fresh,
                        format('CREATE UNIQUE INDEX %I ON %s (%s) WHERE tenant_id = %s;', fresh, i.rel, cols, t);
        END;
      END LOOP;
    ELSIF NOT i.uniq AND i.led THEN
      -- <table>_idx_<declared columns>, shared, led by tenant_id: declared with or without tenant_id first (V96)
      FOREACH base IN ARRAY ARRAY[i.tbl || '_idx_' || array_to_string(i.rest, '_'),
                                  i.tbl || '_idx_tenant_id_' || array_to_string(i.rest, '_')] LOOP
        CONTINUE WHEN octet_length(base) <= 63 OR connector.v102_clip(base, 63) <> i.name;
        fresh := connector.v102_fit_bytes(base, '');
        IF to_regclass(format('connector.%I', fresh)) IS NULL THEN
          EXECUTE format('ALTER INDEX connector.%I RENAME TO %I', i.name, fresh);
        END IF;
        EXIT;
      END LOOP;
    END IF;
  END LOOP;
END $$;

DROP FUNCTION connector.v102_kept_before(text, text);
DROP FUNCTION connector.v102_fit_bytes(text, text);
DROP FUNCTION connector.v102_clip(text, int);
