package io.lumnik.hub.entity;

import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.connector.mapping.writer.FileOrder;
import io.lumnik.hub.api.ScopeGuardedUpsert;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.testsupport.RegisteredTables;
import io.lumnik.hub.testsupport.TenantReads;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #1185: a {@code connector.t_*} table the hub wrote is insert-only — a changed source row is a NEW row
 * beside its old version, under a newer {@code _run_id}. The entity reads, per source and per key, only
 * the rows of the newest run that brought that key: the update wins, the old version is not a conflict
 * of the source with itself, and a changed lookup row no longer makes its key ambiguous. Rows a single
 * run brought twice stay a genuine disagreement. A table with no {@code _run_id} (a hybrid REST target,
 * an upsert already) is read as before.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class EntityLatestRunIT {

  private static final String RUN1 = "00000000-0000-0000-0000-000000001185";
  private static final String RUN2 = "00000000-0000-0000-0000-000000002185";

  private static final String ERP = "t_lr_erp (code, ville, fam)";
  private static final String FAM = "t_lr_fam (fk, libelle)";
  private static final String FUSED = "ville || '|' || famille";

  @Inject EntityViewCompiler compiler;

  @Inject
  @DataSource("admin")
  AgroalDataSource adminDs;

  @AfterEach
  void cleanup() throws Exception {
    exec("DROP VIEW IF EXISTS connector.v_latestrun", "DROP VIEW IF EXISTS connector.v_latestres",
        "DROP TABLE IF EXISTS connector.t_lr_erp, connector.t_lr_crm, connector.t_lr_fam",
        "DELETE FROM connector.entity_manifest WHERE name IN ('latestrun', 'latestres')");
  }

  @Test
  void the_newest_run_of_a_key_wins_and_its_old_version_is_no_conflict() throws Exception {
    exec(history("t_lr_erp", "code", "ville", "fam"),
        "CREATE TABLE connector.t_lr_crm (tenant_id bigint NOT NULL, code text, ville text)",
        history("t_lr_fam", "fk", "libelle"),
        // run 1, then run 2 changes C1's town, renames family F1 and brings C3 twice with two towns
        insert(ERP, RUN1, "C1", "Grenoble", "F1"), insert(ERP, RUN1, "C2", "Lyon", "F1"),
        insert(FAM, RUN1, "F1", "Visserie"),
        insert(ERP, RUN2, "C1", "Valence", "F1"),
        insert(FAM, RUN2, "F1", "Boulonnerie"),
        insert(ERP, RUN2, "C3", "Annecy", "F1"), insert(ERP, RUN2, "C3", "Albertville", "F1"),
        "INSERT INTO connector.t_lr_crm VALUES (1, 'C1', 'Valence')");
    apply("""
        kind: Entity
        name: LatestRun
        match: [code]
        sources:
          - table: t_lr_erp
            map: { code: code, ville: ville, fam: fam }
          - table: t_lr_crm
            map: { code: code, ville: ville }
        joins:
          - table: t_lr_fam
            from: fam
            to: fk
            map: { libelle: famille }
        """);

    assertThat(row("v_latestrun", FUSED, "code = 'C1'")).isEqualTo("Valence|Boulonnerie|{}");
    assertThat(row("v_latestrun", FUSED, "code = 'C2'")).as("a key run 2 did not bring keeps run 1's row")
        .isEqualTo("Lyon|Boulonnerie|{}");
    assertThat(row("v_latestrun", FUSED, "code = 'C3'")).as("two rows of ONE run still disagree")
        .startsWith("Albertville|Boulonnerie|{\"ville\":");
  }

  @Test
  void a_lookup_key_that_changes_shape_between_runs_is_still_one_key() throws Exception {
    // the join compares numeric-shaped keys by value (7.0 = 7), so the newest run is picked per value too
    exec(history("t_lr_erp", "code", "ville", "fam"), history("t_lr_fam", "fk", "libelle"),
        insert(ERP, RUN1, "C1", "Valence", "7"),
        insert(FAM, RUN1, "7.0", "Visserie"), insert(FAM, RUN2, "7", "Boulonnerie"),
        "CREATE TABLE connector.t_lr_crm (tenant_id bigint NOT NULL, code text, ville text)");
    apply("""
        kind: Entity
        name: LatestRun
        match: [code]
        sources:
          - table: t_lr_erp
            map: { code: code, ville: ville, fam: fam }
          - table: t_lr_crm
            map: { code: code, ville: ville }
        joins:
          - table: t_lr_fam
            from: fam
            to: fk
            map: { libelle: famille }
        """);

    assertThat(row("v_latestrun", FUSED, "code = 'C1'")).isEqualTo("Valence|Boulonnerie|{}");
  }

  @Test
  void a_resolution_entity_reads_the_newest_run_of_each_identity() throws Exception {
    exec(history("t_lr_erp", "code", "ville", "fam"),
        insert(ERP, RUN1, "C1", "Grenoble", "F1"), insert(ERP, RUN2, "C1", "Valence", "F1"));
    apply("""
        kind: Entity
        name: LatestRes
        sources:
          - table: t_lr_erp
            map: { code: code, ville: ville }
        resolution:
          identity:
            t_lr_erp: code
          cascade:
            - id: by-code
              exact: { fields: [code] }
        """);

    assertThat(row("v_latestres", "ville", "_handle = 't_lr_erp:C1'")).isEqualTo("Valence|{}");
  }

  /**
   * #2164: a REST table names the run that last changed each row in {@code _changed_run_id}, never {@code _run_id}. It
   * is still read whole: two rows of one key from two runs disagree, the newer does not hide the older. And the view
   * does not carry the column: it is the hub's write provenance, not a fact of the source.
   */
  @Test
  void a_rest_table_with_its_run_column_is_still_read_whole_and_never_exposes_it() throws Exception {
    exec("CREATE TABLE connector.t_lr_erp (id bigserial PRIMARY KEY, tenant_id bigint NOT NULL, external_id text, "
            + "code text, ville text, _changed_run_id uuid)",
        "CREATE TABLE connector.t_lr_crm (tenant_id bigint NOT NULL, code text, ville text)",
        "INSERT INTO connector.t_lr_erp (tenant_id, external_id, code, ville, _changed_run_id) VALUES "
            + "(1, 'e1', 'C1', 'Grenoble', '" + RUN1 + "'), (1, 'e2', 'C1', 'Valence', '" + RUN2 + "')");
    apply("""
        kind: Entity
        name: LatestRun
        match: [code]
        sources:
          - table: t_lr_erp
            map: { code: code, ville: ville }
          - table: t_lr_crm
            map: { code: code, ville: ville }
        """);

    assertThat(row("v_latestrun", "ville", "code = 'C1'")).as("read whole: the two rows disagree")
        .contains("{\"ville\":");
    try (Connection c = adminDs.getConnection(); Statement st = c.createStatement();
         ResultSet rs = st.executeQuery("SELECT count(*) FROM pg_attribute WHERE attrelid = 'connector.v_latestrun'"
             + "::regclass AND attname = '_changed_run_id'")) {
      rs.next();
      assertThat(rs.getLong(1)).as("the view never carries the run column").isZero();
    }
  }

  /**
   * #2856: two readings of one instant in a folder's table, the correction in the more recent file and read first. The row,
   * its reading before and its spans all take the correction.
   */
  @Test
  void readings_of_one_instant_are_told_apart_by_their_file_everywhere() throws Exception {
    exec("CREATE TABLE connector.t_lr_erp (id bigserial PRIMARY KEY, _run_id uuid, tenant_id bigint NOT NULL, _file_at timestamptz, "
            + "_file text, room text, at timestamptz, temp numeric)",
        FileOrder.mark("connector.t_lr_erp"),
        "CREATE TABLE connector.t_lr_crm (id bigserial PRIMARY KEY, tenant_id bigint NOT NULL, room text, since timestamptz, till timestamptz)",
        "INSERT INTO connector.t_lr_crm (tenant_id, room, since, till) VALUES (1, 'R', '2026-01-01 10:00Z', '2026-01-01 10:20Z')",
        reading("b.csv", 2, "10:00", 9), reading("a.csv", 1, "10:00", 1),
        reading("b.csv", 2, "10:10", 8), reading("a.csv", 1, "10:10", 2));
    apply("""
        kind: Entity
        name: LatestRun
        match: [room]
        sources:
          - table: t_lr_erp
            map: { room: room, at: at, temp: temp }
            latest_by: at
            previous: 10m
          - table: t_lr_crm
            map: { room: room, since: since, till: till }
        spans:
          hot:
            readings: t_lr_erp
            on: { room: room }
            at: at
            at_most: 10m
            from: since
            to: till
            when: "temp>5"
        """);

    assertThat(row("v_latestrun", "temp || '|' || temp_before || '|' || hot_minutes", "room = 'R'")).startsWith("8|9|10");   // hot from 10:00 to 10:10: nothing says how long the last one holds
  }

  /** #2856: a table read only as a span's readings gets its files' columns too, and the view is compiled again with them. */
  @Test
  void a_table_of_readings_only_is_followed_when_it_learns_its_files() throws Exception {
    exec("CREATE TABLE connector.t_lr_erp (id bigserial PRIMARY KEY, _run_id uuid, tenant_id bigint NOT NULL, room text, at timestamptz, temp numeric)",
        "CREATE TABLE connector.t_lr_crm (id bigserial PRIMARY KEY, tenant_id bigint NOT NULL, room text, since timestamptz, till timestamptz)");
    apply("""
        kind: Entity
        name: LatestRun
        match: [room]
        sources:
          - table: t_lr_crm
            map: { room: room, since: since, till: till }
        spans:
          hot:
            readings: t_lr_erp
            on: { room: room }
            at: at
            at_most: 10m
            from: since
            to: till
            when: "temp>5"
        """);
    try (Connection c = adminDs.getConnection()) {
      compiler.recompileOver(c, "connector", "t_lr_erp", tx -> {
        try (Statement st = tx.createStatement()) {
          st.execute("ALTER TABLE connector.t_lr_erp ADD COLUMN _file_at timestamptz, ADD COLUMN _file text");
          st.execute(FileOrder.mark("connector.t_lr_erp"));
        }
      });
      try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT pg_get_viewdef('connector.v_latestrun'::regclass)")) {
        rs.next();
        assertThat(rs.getString(1)).contains("_file_at");
      }
    }
  }

  private static String reading(String file, int day, String at, int temp) {
    return "INSERT INTO connector.t_lr_erp (_run_id, tenant_id, _file_at, _file, room, at, temp) VALUES ('" + RUN1 + "', 1, '2026-02-0"
        + day + "Z', '" + file + "', 'R', '2026-01-01 " + at + "Z', " + temp + ")";
  }

  /** A table shaped like the ones {@code DynamicTableWriter} creates: its system prelude, then text columns. */
  private static String history(String table, String... cols) {
    StringBuilder ddl = new StringBuilder("CREATE TABLE connector.").append(table)
        .append(" (id bigserial PRIMARY KEY, _run_id uuid, tenant_id bigint NOT NULL");
    for (String c : cols) ddl.append(", ").append(c).append(" text");
    return ddl.append(')').toString();
  }

  /** {@code into} is the table and its columns, e.g. {@code t_lr_fam (fk, libelle)}. */
  private static String insert(String into, String run, String... values) {
    int open = into.indexOf('(');
    return "INSERT INTO connector." + into.substring(0, open) + "(_run_id, tenant_id, " + into.substring(open + 1)
        + " VALUES ('" + run + "', 1, '" + String.join("', '", values) + "')";
  }

  /** Applied as tenant 1, which records every table the manifest reads, as its writers would (#2023). */
  private void apply(String yaml) {
    EntityManifest m = new EntityManifestParser().parse(yaml);
    m.sources().forEach(s -> RegisteredTables.register(adminDs, 1L, s.table()));
    m.spans().values().forEach(sp -> RegisteredTables.register(adminDs, 1L, sp.readings()));
    m.joins().forEach(j -> RegisteredTables.register(adminDs, 1L, j.table()));
    assertThat(compiler.apply(m, yaml, null, 1L)).isInstanceOf(ScopeGuardedUpsert.Applied.class);
  }

  /** {@code cols} and the row's ledger, joined by {@code |}. */
  private String row(String view, String cols, String where) throws Exception {
    try (Connection c = TenantReads.connection(adminDs, 1); Statement st = c.createStatement();
         ResultSet rs = st.executeQuery("SELECT " + cols + " || '|' || _conflicts::text FROM connector." + view
             + " WHERE " + where)) {
      assertThat(rs.next()).as(view + " has a row where " + where).isTrue();
      String out = rs.getString(1);
      assertThat(rs.next()).as("one row only").isFalse();
      return out;
    }
  }

  private void exec(String... sql) throws Exception {
    try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
      for (String s : sql) st.execute(s);
    }
  }
}
