package io.lumnik.hub.connector.mapping.writer;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.tenant.TenantContext;
import io.lumnik.hub.connector.mapping.spec.MappingTarget;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLWarning;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #1198: a {@code t_*} table holds every tenant's rows, so a row is unique per tenant, not across
 * the table. Two tenants ingesting the same row into a table of the same name each read their own,
 * as the application role under RLS. #1990: so is a unique index a connector declares on it.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class RowHashPerTenantRlsIT {

  private static final String V73 = "db/migration/connector/V73__row_hash_unique_per_tenant.sql";
  private static final String V96 = "db/migration/connector/V96__declared_indexes_per_tenant.sql";
  private static final String V100 = "db/migration/connector/V100__declared_unique_indexes_partial.sql";
  private static final String V102 = "db/migration/connector/V102__declared_index_names_in_bytes.sql";
  private static final List<String> ACCENTED = List.of("Libellé", "Désignation", "Référence");
  private static final List<MappingTarget.Index> UNIQUE_CODE = List.of(new MappingTarget.Index(List.of("code"), true));

  @Inject DynamicTableWriter writer;
  @Inject AgroalDataSource appDs;
  @Inject @DataSource("admin") AgroalDataSource adminDs;

  @Test
  void two_tenants_ingesting_the_same_rows_each_read_them() throws Exception {
    String table = "t_rowhash1198_" + System.nanoTime();
    write(table, 1L);
    write(table, 2L);

    assertThat(rowsSeenBy(1L, table)).isEqualTo(2);
    assertThat(rowsSeenBy(2L, table)).isEqualTo(2);
  }

  @Test
  void a_table_created_before_the_upgrade_takes_a_second_tenants_rows_once_migrated() throws Exception {
    String table = "t_rowhash1198_old_" + System.nanoTime();
    try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
      // the shape every t_* table had before #1198
      st.execute("CREATE TABLE connector." + table + " (id BIGSERIAL PRIMARY KEY, _row_hash TEXT UNIQUE NOT NULL, "
          + "_ingested_at TIMESTAMPTZ NOT NULL DEFAULT now(), _source TEXT, _run_id UUID, _mapping_version INT, "
          + "tenant_id BIGINT NOT NULL, code TEXT)");
      replayTwice(st, V73);
    }
    write(table, 1L);
    write(table, 2L);

    assertThat(rowsSeenBy(2L, table)).isEqualTo(2);
  }

  /**
   * #1990: a unique index tenant B declares on code no longer refuses tenant A's row with the same code, and told A
   * that B held it. Every index on the table holds the tenant: led by tenant_id, or in its predicate.
   */
  @Test
  void a_declared_unique_index_is_per_tenant() throws Exception {
    String table = "t_declidx1990_" + System.nanoTime();
    write(table, 2L, UNIQUE_CODE);
    write(table, 1L, UNIQUE_CODE);

    assertThat(rowsSeenBy(1L, table)).isEqualTo(2);
    assertThat(rowsSeenBy(2L, table)).isEqualTo(2);
    assertThat(indexDefs(table)).as("every index of a shared table holds the tenant")
        .allSatisfy(def -> assertThat(def.contains("(tenant_id") || def.contains("WHERE")).as(def).isTrue())
        .anySatisfy(def -> assertThat(def).contains("UNIQUE INDEX").contains("WHERE (tenant_id = 1)"))
        .anySatisfy(def -> assertThat(def).contains("UNIQUE INDEX").contains("WHERE (tenant_id = 2)"));
  }

  /**
   * #2088: a unique index tenant 1 declares binds tenant 1's rows only. Tenant 2, which declares the same columns
   * non-unique, holds two rows with one code, and gets its own index.
   */
  @Test
  void a_declared_unique_index_binds_its_tenant_only() throws Exception {
    String table = "t_declidx2088_" + System.nanoTime();
    write(table, 1L, UNIQUE_CODE);
    write(table, 2L, List.of(new MappingTarget.Index(List.of("code"), false)),
        List.of(Map.of("code", "same"), Map.of("code", "same")));

    assertThat(rowsSeenBy(2L, table)).isEqualTo(2);
    assertThat(indexDefs(table))
        .anySatisfy(def -> assertThat(def).contains("UNIQUE INDEX").contains("WHERE (tenant_id = 1)"))
        .anySatisfy(def -> assertThat(def).doesNotContain("UNIQUE").contains("(tenant_id, code)"));
  }

  /**
   * #2088: V100 rebuilds a shared unique declared index as one partial index per tenant the registry holds on the
   * table, under the name createIndexes gives it — the long name too. A non-unique one is left shared.
   */
  @ParameterizedTest
  @ValueSource(ints = {0, 60})
  void a_shared_unique_declared_index_is_rebuilt_per_tenant(int nameLength) throws Exception {
    String stem = "t_declidx2088_old_" + System.nanoTime();
    String table = nameLength == 0 ? stem : (stem + "x".repeat(nameLength)).substring(0, nameLength);
    try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
      st.execute("CREATE TABLE connector." + table + " (id BIGSERIAL PRIMARY KEY, _row_hash TEXT NOT NULL, "
          + "tenant_id BIGINT NOT NULL, code TEXT, name TEXT, UNIQUE (tenant_id, _row_hash))");
      // what createIndexes built after #1990
      st.execute("CREATE UNIQUE INDEX \"" + table + "_idx_code\" ON connector." + table + " (tenant_id, code)");
      if (nameLength == 0) {   // a cut name holds one index
        st.execute("CREATE INDEX \"" + table + "_idx_name\" ON connector." + table + " (tenant_id, name)");
      }
      for (long tenant : new long[] {1, 2}) {
        st.execute("INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, "
            + "schema_inferred) VALUES (" + tenant + ", 'jdbc:" + table + "', 'connector', '" + table + "', '{}')");
      }
      replayTwice(st, V100);
    }
    MappingTarget.Table spec = new MappingTarget.Table("connector", table, true, MappingTarget.OnConflict.SKIP, List.of());
    assertThat(indexNames(table)).contains(
        DynamicTableWriter.declaredIndexName(spec, List.of("code"), 1L),
        DynamicTableWriter.declaredIndexName(spec, List.of("code"), 2L));
    assertThat(indexDefs(table))
        .noneMatch(def -> def.contains("UNIQUE") && def.endsWith("(tenant_id, code)"))
        .anySatisfy(def -> assertThat(def).endsWith("btree (code) WHERE (tenant_id = 1)"))
        .anySatisfy(def -> assertThat(def).endsWith("btree (code) WHERE (tenant_id = 2)"));
    if (nameLength == 0) {
      assertThat(indexDefs(table)).anySatisfy(def -> assertThat(def).doesNotContain("UNIQUE").endsWith("(tenant_id, name)"));
    }
  }

  /**
   * #2131: a unique index on accented columns, declared by tenants 1 and 11. Fitted in characters, both names were
   * cut by PostgreSQL to the same 63 bytes and tenant 11's was skipped; fitted in bytes, each tenant has its own.
   */
  @Test
  void two_tenants_of_an_accented_unique_index_each_get_it() throws Exception {
    String table = table2131();
    List<MappingTarget.Index> accented = List.of(new MappingTarget.Index(ACCENTED, true));
    write(table, 1L, accented, accentedRows());
    write(table, 11L, accented, accentedRows());

    assertThat(indexDefs(table))
        .anySatisfy(def -> assertThat(def).contains("UNIQUE INDEX").contains("WHERE (tenant_id = 1)"))
        .anySatisfy(def -> assertThat(def).contains("UNIQUE INDEX").contains("WHERE (tenant_id = 11)"));
  }

  /**
   * #2131: on a hub where the collision happened, V102 renames tenant 1's cut index to its new name and gives tenant
   * 11, registered on the table, its missing copy. A plain index PostgreSQL cut is renamed too, so createIndexes finds
   * it again instead of building a twin.
   */
  @Test
  void the_upgrade_repairs_a_unique_index_lost_to_a_cut_name() throws Exception {
    String table = table2131();
    MappingTarget.Table spec = new MappingTarget.Table("connector", table, true, MappingTarget.OnConflict.SKIP, List.of());
    String quoted = "\"Libellé\", \"Désignation\", \"Référence\"";
    List<String> plain = List.of("Libellé", "Désignation", "Référence", "Numéro");
    try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
      st.execute("CREATE TABLE connector." + table + " (id BIGSERIAL PRIMARY KEY, _row_hash TEXT NOT NULL, "
          + "tenant_id BIGINT NOT NULL, " + quoted.replace("\",", "\" TEXT,") + " TEXT, \"Numéro\" TEXT, UNIQUE (tenant_id, _row_hash))");
      // what createIndexes built before #2131: the names it asked for, which PostgreSQL cut
      String base = table + "_uidx_" + String.join("_", ACCENTED);
      st.execute("CREATE UNIQUE INDEX \"" + base + "_1\" ON connector." + table + " (" + quoted + ") WHERE tenant_id = 1");
      st.execute("CREATE INDEX \"" + table + "_idx_" + String.join("_", plain) + "\" ON connector." + table
          + " (tenant_id, " + quoted + ", \"Numéro\")");
      for (long tenant : new long[] {1, 11}) {
        st.execute("INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, "
            + "schema_inferred) VALUES (" + tenant + ", 'jdbc:" + table + "', 'connector', '" + table + "', '{}')");
      }
      replayTwice(st, V102);
    }
    assertThat(indexNames(table)).contains(
        DynamicTableWriter.declaredIndexName(spec, ACCENTED, 1L),
        DynamicTableWriter.declaredIndexName(spec, ACCENTED, 11L),
        DynamicTableWriter.plainIndexName(spec, plain));
    assertThat(indexDefs(table))
        .anySatisfy(def -> assertThat(def).contains("UNIQUE INDEX").endsWith("WHERE (tenant_id = 1)"))
        .anySatisfy(def -> assertThat(def).contains("UNIQUE INDEX").endsWith("WHERE (tenant_id = 11)"));
  }

  /**
   * #2131: a tenant whose rows already break the lost rule gets no index; the warning hands over the SQL to make it,
   * since no later run does. Once the duplicates are gone, that SQL builds the index.
   */
  @Test
  void a_tenant_whose_rows_break_the_lost_rule_is_handed_the_sql() throws Exception {
    String table = table2131();
    MappingTarget.Table spec = new MappingTarget.Table("connector", table, true, MappingTarget.OnConflict.SKIP, List.of());
    String quoted = "\"Libellé\", \"Désignation\", \"Référence\"";
    String warnings;
    try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
      st.execute("CREATE TABLE connector." + table + " (id BIGSERIAL PRIMARY KEY, _row_hash TEXT NOT NULL, "
          + "tenant_id BIGINT NOT NULL, " + quoted.replace("\",", "\" TEXT,") + " TEXT, UNIQUE (tenant_id, _row_hash))");
      st.execute("CREATE UNIQUE INDEX \"" + table + "_uidx_" + String.join("_", ACCENTED) + "_1\" ON connector." + table
          + " (" + quoted + ") WHERE tenant_id = 1");
      st.execute("INSERT INTO connector." + table + " (_row_hash, tenant_id, " + quoted + ") VALUES "
          + "('h1', 11, 'a', 'b', 'R'), ('h2', 11, 'a', 'b', 'R')");
      for (long tenant : new long[] {1, 11}) {
        st.execute("INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, "
            + "schema_inferred) VALUES (" + tenant + ", 'jdbc:" + table + "', 'connector', '" + table + "', '{}')");
      }
      warnings = replayTwice(st, V102);
      assertThat(indexNames(table)).doesNotContain(DynamicTableWriter.declaredIndexName(spec, ACCENTED, 11L));

      String sql = warnings.substring(warnings.indexOf("then run: ") + "then run: ".length()).strip();
      st.execute("DELETE FROM connector." + table + " WHERE _row_hash = 'h2'");
      st.execute(sql);
    }
    assertThat(indexNames(table)).contains(DynamicTableWriter.declaredIndexName(spec, ACCENTED, 11L));
  }

  /** 23 characters, as the issue's example: the unique name fits 63 characters and not 63 bytes. */
  private static String table2131() {
    return "t_u2131_" + String.format("%015d", System.nanoTime() % 1_000_000_000_000_000L);
  }

  private static List<Map<String, Object>> accentedRows() {
    return List.of(Map.of("code", "C-1", "Libellé", "a", "Désignation", "b", "Référence", "R-1"),
        Map.of("code", "C-2", "Libellé", "a", "Désignation", "b", "Référence", "R-2"));
  }

  /**
   * #1990: an index declared before the upgrade is rebuilt by V96 under its name, per tenant, unique as it was — the
   * long name too, which PostgreSQL cut at 63 bytes and the declared name no longer matches whole. A non-unique and
   * a two-column one too, tenant_id once whatever the old one listed, its collation and storage kept. What
   * createIndexes never made is left as it is — a hash index, a DESC column, an INCLUDE list, NULLS NOT DISTINCT — and
   * a table without a tenant_id column does not stop it. One a constraint holds, a foreign key references or the
   * replica identity uses cannot be dropped: it is left, and the migration names it in a WARNING.
   */
  @ParameterizedTest
  @ValueSource(ints = {0, 60})
  void a_declared_index_from_before_the_upgrade_is_rebuilt_per_tenant(int nameLength) throws Exception {
    String stem = "t_declidx1990_old_" + System.nanoTime();
    String table = nameLength == 0 ? stem : (stem + "x".repeat(nameLength)).substring(0, nameLength);
    try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
      st.execute("CREATE TABLE connector." + table + " (id BIGSERIAL PRIMARY KEY, _row_hash TEXT NOT NULL, "
          + "_ingested_at TIMESTAMPTZ NOT NULL DEFAULT now(), _source TEXT, _run_id UUID, _mapping_version INT, "
          + "tenant_id BIGINT NOT NULL, code TEXT, name TEXT, UNIQUE (tenant_id, _row_hash))");
      // what createIndexes built before #1990
      st.execute("CREATE UNIQUE INDEX \"" + table + "_idx_code\" ON connector." + table + " (code)");
      if (nameLength == 0) {   // a cut name holds one index: these would all be the same name
        st.execute("CREATE INDEX \"" + table + "_idx_name_tenant_id\" ON connector." + table + " (name, tenant_id)");
        // what it never made
        st.execute("CREATE INDEX \"" + table + "_idx_hashed\" ON connector." + table + " USING hash (code)");
        st.execute("CREATE INDEX \"" + table + "_idx_desc\" ON connector." + table + " (name DESC)");
        st.execute("CREATE INDEX \"" + table + "_idx_incl\" ON connector." + table + " (name) INCLUDE (code)");
        st.execute("CREATE UNIQUE INDEX \"" + table + "_idx_nnd\" ON connector." + table + " (name) NULLS NOT DISTINCT");
        st.execute("CREATE TABLE connector." + table + "_nt (code TEXT)");
        st.execute("CREATE INDEX \"" + table + "_nt_idx_code\" ON connector." + table + "_nt (code)");
        // made like createIndexes', then given a collation or storage of their own: rebuilt, keeping them
        st.execute("CREATE INDEX \"" + table + "_idx_coll\" ON connector." + table + " (name COLLATE \"C\")");
        st.execute("CREATE INDEX \"" + table + "_idx_ff\" ON connector." + table + " (code) WITH (fillfactor = 70)");
        st.execute("ALTER TABLE connector." + table + " CLUSTER ON \"" + table + "_idx_ff\"");
        st.execute("COMMENT ON INDEX connector.\"" + table + "_idx_ff\" IS 'kept'");
        // what cannot be dropped: left, and named
        st.execute("ALTER TABLE connector." + table + " ADD CONSTRAINT \"" + table + "_idx_held\" UNIQUE (name, code)");
        st.execute("CREATE UNIQUE INDEX \"" + table + "_idx_ref\" ON connector." + table + " (_source)");
        st.execute("CREATE TABLE connector." + table + "_side (src TEXT REFERENCES connector." + table + " (_source))");
        st.execute("CREATE UNIQUE INDEX \"" + table + "_idx_ri\" ON connector." + table + " (_row_hash, tenant_id)");
        st.execute("ALTER TABLE connector." + table + " REPLICA IDENTITY USING INDEX \"" + table + "_idx_ri\"");
      }
      String warnings = replayTwice(st, V96);
      if (nameLength == 0) {
        assertThat(warnings).contains(table + "_idx_held", table + "_idx_ref", table + "_idx_ri")
            .doesNotContain(table + "_idx_code", table + "_idx_coll", table + "_idx_ff");
      }
    }
    assertThat(indexDefs(table)).noneMatch(def -> def.endsWith("btree (code)") || def.endsWith("(name, tenant_id)"))
        .anySatisfy(def -> assertThat(def).contains("UNIQUE INDEX").contains("(tenant_id, code)"));
    if (nameLength == 0) {
      assertThat(indexDefs(table))
          .anySatisfy(def -> assertThat(def).doesNotContain("UNIQUE").contains("(tenant_id, name)"))
          .anySatisfy(def -> assertThat(def).contains("USING hash (code)"))
          .anySatisfy(def -> assertThat(def).endsWith("btree (name DESC)"))
          .anySatisfy(def -> assertThat(def).endsWith("btree (name) INCLUDE (code)"))
          .anySatisfy(def -> assertThat(def).endsWith("btree (name) NULLS NOT DISTINCT"))
          .anySatisfy(def -> assertThat(def).endsWith("btree (name, code)"))
          .anySatisfy(def -> assertThat(def).endsWith("btree (_source)"))
          .anySatisfy(def -> assertThat(def).endsWith("btree (_row_hash, tenant_id)"))
          .anySatisfy(def -> assertThat(def).endsWith("btree (tenant_id, name COLLATE \"C\")"))
          .anySatisfy(def -> assertThat(def).endsWith("btree (tenant_id, code) WITH (fillfactor='70')"));
      assertThat(Jdbc.queryOne(adminDs, "kept", "SELECT ix.indisclustered::text || ' ' || obj_description(ix.indexrelid, "
              + "'pg_class') FROM pg_index ix JOIN pg_class ic ON ic.oid = ix.indexrelid WHERE ic.relname = ?",
              ps -> ps.setString(1, table + "_idx_ff"), rs -> rs.getString(1)))
          .as("the CLUSTER mark and the comment follow the rebuilt index").contains("true kept");
      assertThat(indexDefs(table + "_nt")).singleElement().asString().endsWith("(code)");
      // Left as they were, these still span tenants: out of the way of the writes below.
      Jdbc.update(adminDs, "drop", "DROP TABLE connector." + table + "_nt, connector." + table + "_side; "
          + "DROP INDEX connector.\"" + table + "_idx_nnd\", connector.\"" + table + "_idx_ref\"", ps -> {});
    }

    write(table, 2L, UNIQUE_CODE);
    write(table, 1L, UNIQUE_CODE);
    assertThat(rowsSeenBy(1L, table)).isEqualTo(2);
    assertThat(rowsSeenBy(2L, table)).isEqualTo(2);
  }

  /** Runs the shipped migration twice; returns the warnings of the first run. */
  private String replayTwice(Statement st, String migration) throws Exception {
    try (InputStream in = Objects.requireNonNull(getClass().getClassLoader().getResourceAsStream(migration),
        migration + " is not on the test classpath")) {
      String sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
      st.clearWarnings();
      st.execute(sql);
      StringBuilder warnings = new StringBuilder();
      for (SQLWarning w = st.getWarnings(); w != null; w = w.getNextWarning()) warnings.append(w.getMessage()).append('\n');
      st.execute(sql);
      return warnings.toString();
    }
  }

  private List<String> indexNames(String table) {
    return Jdbc.query(adminDs, "indexnames", "SELECT indexname FROM pg_indexes WHERE schemaname = 'connector' "
        + "AND tablename = ?", ps -> ps.setString(1, table), rs -> rs.getString(1));
  }

  private List<String> indexDefs(String table) {
    return Jdbc.query(adminDs, "indexdefs", "SELECT indexdef FROM pg_indexes WHERE schemaname = 'connector' "
        + "AND tablename = ? AND indexname NOT LIKE '%pkey'", ps -> ps.setString(1, table), rs -> rs.getString(1));
  }

  private void write(String table, long tenant) {
    write(table, tenant, List.of());
  }

  /** Two rows, identical whichever tenant writes them, with the hash the writer would compute. */
  private void write(String table, long tenant, List<MappingTarget.Index> indexes) {
    write(table, tenant, indexes, List.of(Map.of("code", "C-1"), Map.of("code", "C-2")));
  }

  /** Each row hashed by its code and its place, so two rows with one code are two rows. */
  private void write(String table, long tenant, List<MappingTarget.Index> indexes, List<Map<String, Object>> rows) {
    MappingTarget.Table spec = new MappingTarget.Table("connector", table, true, MappingTarget.OnConflict.SKIP, indexes);
    List<Map<String, Object>> sys = IntStream.range(0, rows.size()).mapToObj(i -> {
      Map<String, Object> s = new HashMap<>();
      s.put("_row_hash", "h-" + rows.get(i).get("code") + "-" + i);
      s.put("_mapping", "jdbc:" + table);
      s.put("_source", "jdbc:" + table);
      s.put("_mapping_version", 1);
      return s;
    }).toList();
    TenantContext.runAsSystem(() -> writer.write(spec, rows, sys, tenant));
  }

  private int rowsSeenBy(long tenant, String table) throws Exception {
    try (Connection c = appDs.getConnection(); Statement st = c.createStatement()) {
      c.setAutoCommit(false);
      st.execute("SET LOCAL app.current_tenant = '" + tenant + "'");
      try (ResultSet rs = st.executeQuery("SELECT count(*) FROM connector." + table)) {
        rs.next();
        int n = rs.getInt(1);
        c.commit();
        return n;
      }
    }
  }
}
