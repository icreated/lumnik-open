package io.lumnik.hub.entity;

import static org.assertj.core.api.Assertions.assertThat;

import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.testsupport.TenantReads;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.assertj.core.api.ListAssert;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #2159: the fusion rule rewritten without ordered aggregates returns what today's rule returns, row for row. Each
 * fixture is compiled once through the real compiler; the reference view is the same SQL with every fused column's
 * representative and ledger swapped for {@link ReferenceFusion}'s, so both share every other byte of the assembly.
 * Rows are compared as {@code row_to_json} text: every value, {@code _canonical_key}, and {@code _conflicts} exactly,
 * JSON array order included. The disputed-rows probe is compared the same way.
 */
@QuarkusTest
class EntityFusionDifferentialIT {

  private static final String ENTITY_TYPE = "dfres";

  @Inject @DataSource("admin") AgroalDataSource adminDs;

  private final EntityViewCompiler compiler = new EntityViewCompiler();
  private final EntityManifestParser parser = new EntityManifestParser();

  @BeforeEach
  @AfterEach
  void dropFixtures() throws Exception {
    exec("DO $$ DECLARE r record; BEGIN"
        + " FOR r IN SELECT relname FROM pg_class WHERE relnamespace = 'connector'::regnamespace"
        + " AND relkind = 'r' AND relname LIKE 't\\_df\\_%' LOOP"
        + " EXECUTE format('DROP TABLE connector.%I CASCADE', r.relname); END LOOP; END $$",
        "DELETE FROM core.entity_identity WHERE entity_type = '" + ENTITY_TYPE + "'");
  }

  /** Three sources; a preference on the first, the middle and the last; a column two of three map; one never compared. */
  @Test
  void text_columns_with_nulls_repeated_values_and_preferences() throws Exception {
    table("t_df_a", "code text, city text, name text, seg text, tag text, note text",
        "('K1','Paris','N1','S1','T1','x')", "('K2',NULL,'Ann','S1','T1','n1')", "('K3',NULL,NULL,NULL,NULL,NULL)",
        "('K5','Metz','M','S','T','n')", "('K5','Albi','M','S','T','n')", "('K6','Zug','Z1','S','T','n')",
        "('K6','Ems','Z2','S','T','n')", "('K7','Oslo','O','S','T','n1')");
    table("t_df_b", "code text, city text, name text, seg text, note text",
        "('K1','Paris','N1','S1','x')", "('K2',NULL,'Bob','S2','n2')", "('K3','Lyon','Bea','Sb','nb')",
        "('K4','Brest','B4','S4','n4')", "('K5','Albi','M','S','n')", "('K7','Oslo','O','S','n2')");
    table("t_df_c", "code text, city text, name text, seg text, tag text, note text",
        "('K1','Paris','N1','S1','T1','x')", "('K2',NULL,'Cid','S3','T3','n3')", "('K3','Nice','Cy','Sc','Tc','nc')",
        "('K7','Oslo','O','S','T','n3')");
    String yaml = """
        kind: Entity
        name: DfText
        match: [code]
        columns:
          name: { prefer: t_df_a }
          seg: { prefer: t_df_b }
          tag: { prefer: t_df_c }
          note: { conflicts: false }
        sources:
          - table: t_df_a
            map: { code: code, city: city, name: name, seg: seg, tag: tag, note: note }
          - table: t_df_b
            map: { code: code, city: city, name: name, seg: seg, note: note }
          - table: t_df_c
            map: { code: code, city: city, name: name, seg: seg, tag: tag, note: note }
        """;
    compare(yaml, 7);
    probe(yaml, "city", List.of(), Map.of("city", List.of("Lyon", "Zug"))).isNotEmpty();
    probe(yaml, "name", List.of("tag"), Map.of("name", List.of("Bob", "Bea"))).isNotEmpty();
    probe(yaml, "seg", List.of("code"), Map.of("seg", List.of("S2"), "code", List.of("K2"))).isNotEmpty();
  }

  /** Text the collation orders differently from its bytes: case and accents, several values in one source. */
  @Test
  void text_the_collation_orders_unlike_its_bytes() throws Exception {
    table("t_df_ca", "code text, label text",
        "('C1','école')", "('C1','Ecole')", "('C1','ecole')", "('C2','alpha')");
    table("t_df_cb", "code text, label text", "('C1','Zeta')", "('C2','Alpha')", "('C2','Écrin')");
    String yaml = """
        kind: Entity
        name: DfColl
        match: [code]
        sources:
          - table: t_df_ca
            map: { code: code, label: label }
          - table: t_df_cb
            map: { code: code, label: label }
        """;
    compare(yaml, 2);
    probe(yaml, "label", List.of(), Map.of("label", List.of("alpha", "Zeta"))).isNotEmpty();
  }

  /** Numbers of differing scales and widths, days, and a naive timestamp read as UTC beside an instant. */
  @Test
  void typed_columns() throws Exception {
    table("t_df_ya", "code text, amount numeric(12,4), qty int4, day date, at timestamp",
        "('Y1',7.0000,3,'2026-07-01','2026-07-01 10:00')", "('Y2',7.5,4,'2026-07-02','2026-07-02 10:00')",
        "('Y3',1.10,1,'2026-07-03','2026-07-03 08:00')", "('Y3',1.1,2,'2026-07-03','2026-07-03 09:00')");
    table("t_df_yb", "code text, amount int4, qty int8, day date, at timestamptz",
        "('Y1',7,3,'2026-07-01','2026-07-01 10:00+00')", "('Y2',8,5,'2026-07-03','2026-07-02 12:00+02')",
        "('Y3',NULL,NULL,NULL,NULL)");
    String yaml = """
        kind: Entity
        name: DfTyped
        match: [code]
        sources:
          - table: t_df_ya
            map: { code: code, amount: amount, qty: qty, day: day, at: at }
          - table: t_df_yb
            map: { code: code, amount: amount, qty: qty, day: day, at: at }
        """;
    compare(yaml, 3);
    probe(yaml, "amount", List.of(), Map.of("amount", List.of("8", "7"))).isNotEmpty();
    probe(yaml, "qty", List.of("day"), Map.of("qty", List.of("1"))).isNotEmpty();
  }

  /** Days beside times (#1327), the day source preferred (#1379): a time still comes before a day. */
  @Test
  void days_beside_times_with_the_day_source_preferred() throws Exception {
    table("t_df_t1", "code text, due timestamptz",
        "('D1','2026-07-01 10:00+00')", "('D2','2026-07-01 10:00+00')", "('D3','2026-07-01 10:00+00')");
    table("t_df_d", "code text, due date",
        "('D1','2026-07-01')", "('D2','2026-07-01')", "('D3','2026-07-02')", "('D4','2026-07-04')",
        "('D5','2026-07-05')");
    table("t_df_t2", "code text, due timestamptz",
        "('D1','2026-07-01 10:00+00')", "('D2','2026-07-01 15:00+00')", "('D5','2026-07-05 00:00+00')",
        "('D5','2026-07-05 06:00+00')");
    String yaml = """
        kind: Entity
        name: DfDays
        match: [code]
        columns:
          due: { prefer: t_df_d }
        sources:
          - table: t_df_t1
            map: { code: code, due: due }
          - table: t_df_d
            map: { code: code, due: due }
          - table: t_df_t2
            map: { code: code, due: due }
        """;
    compare(yaml, 5);
    probe(yaml, "due", List.of(), Map.of("due",
        List.of("2026-07-01 15:00:00+00", "2026-07-02 00:00:00+00", "2026-07-05 06:00:00+00"))).isNotEmpty();
  }

  /** More than ten sources: a rank is a number, so source 10 never sorts before source 2. */
  @Test
  void eleven_sources() throws Exception {
    StringBuilder map = new StringBuilder();
    for (int i = 0; i <= 10; i++) {
      List<String> rows = new ArrayList<>();
      if (i == 2) rows.add("('E1','two','w2')");
      if (i == 10) rows.addAll(List.of("('E1','ten','w10')", "('E2','ten','w10')"));
      if (i == 1) rows.add("('E2','one','w1')");
      table("t_df_s" + i, "code text, v text, w text", rows.toArray(String[]::new));
      map.append("  - table: t_df_s").append(i).append("\n    map: { code: code, v: v, w: w }\n");
    }
    String yaml = "kind: Entity\nname: DfEleven\nmatch: [code]\ncolumns:\n  w: { prefer: t_df_s10 }\nsources:\n" + map;
    compare(yaml, 2);
    probe(yaml, "v", List.of("w"), Map.of("v", List.of("two", "one"))).isNotEmpty();
  }

  /** A resolution: entity: every canonical column, the resolved group and the one nothing resolved. */
  @Test
  void a_resolution_entity() throws Exception {
    table("t_df_rerp", "\"CUSTOMER_ID\" text, \"NAME_COL\" text, \"CITY\" text",
        "('C1','Acme','Paris')", "('C2','Solo','Lyon')");
    table("t_df_rcrm", "\"CONTACT_ID\" text, \"NAME_COL\" text, \"CITY\" text",
        "('P1','ACME SA','Paris')", "('P1','Acme','Nice')");
    UUID entity = UUID.randomUUID();
    identity("t_df_rerp", "C1", entity);
    identity("t_df_rcrm", "P1", entity);
    String yaml = """
        kind: Entity
        name: DfRes
        sources:
          - table: t_df_rerp
            map: { CUSTOMER_ID: customer_id, NAME_COL: name, CITY: city }
          - table: t_df_rcrm
            map: { CONTACT_ID: contact_id, NAME_COL: name, CITY: city }
        columns:
          city: { prefer: t_df_rcrm }
        resolution:
          identity:
            t_df_rerp: customer_id
            t_df_rcrm: contact_id
          cascade:
            - id: erp-key
              exact: { fields: [customer_id] }
        """;
    compare(yaml, 2);
  }

  /** A lookup over a fused column (#846): the fused body sits inside the joined view, one key ambiguous. */
  @Test
  void a_lookup_over_a_fused_column() throws Exception {
    table("t_df_la", "code text, city text, name text", "('L1','Paris','A')", "('L2','Lyon','B')");
    table("t_df_lb", "code text, city text, name text", "('L1','Nice','A2')", "('L2','Lyon','B')");
    table("t_df_lk", "city text, region text", "('Paris','IDF')", "('Lyon','ARA')", "('Lyon','AURA')");
    String yaml = """
        kind: Entity
        name: DfLook
        match: [code]
        sources:
          - table: t_df_la
            map: { code: code, city: city, name: name }
          - table: t_df_lb
            map: { code: code, city: city, name: name }
        joins:
          - table: t_df_lk
            from: city
            to: city
            map: { region: region }
        """;
    compare(yaml, 2);
  }

  // ------------------------------------------------------------------------------------------------------------

  /** The view and its reference over the same tables: equal rows, the expected count, and at least one dispute. */
  private void compare(String yaml, int rows) throws Exception {
    EntityManifest m = parser.parse(yaml);
    try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
      c.setAutoCommit(false);   // the zone is SET LOCAL, so the pooled connection keeps its own; the views roll back too
      try {
        st.execute("SET LOCAL TIME ZONE 'UTC'");
        TenantReads.name(c, 1);
        EntityViewCompiler.Sources sources = EntityViewCompiler.sources(c, m);
        String create = compiler.buildStatements(m, sources).stream().filter(s -> s.startsWith("CREATE VIEW "))
            .findFirst().orElseThrow();
        String view = create.substring("CREATE VIEW ".length(), create.indexOf(" WITH (security_invoker"));
        String refView = view.substring(0, view.length() - 1) + "_ref\"";
        boolean resolved = m.resolution() != null;
        List<String> fused = m.fusedColumns().stream().filter(col -> resolved || !m.match().contains(col)).toList();
        st.execute(create);
        st.execute(reference(create, m, sources, fused, fused).replace("CREATE VIEW " + view, "CREATE VIEW " + refView));

        List<String> actual = rows(c, "SELECT row_to_json(df_row)::text FROM " + view + " df_row", List.of());
        assertThat(actual).as("the view's rows").hasSize(rows)
            .isEqualTo(rows(c, "SELECT row_to_json(df_row)::text FROM " + refView + " df_row", List.of()));
        assertThat(actual).as("a fixture with a dispute").anyMatch(r -> !r.contains("\"_conflicts\":{}"));
      } finally {
        c.rollback();
      }
    }
  }

  /** The disputed-rows probe and its reference, bound to {@code values} by column, compared row for row. */
  private ListAssert<String> probe(String yaml, String probed, List<String> filtered,
                                   Map<String, List<String>> values) throws Exception {
    EntityManifest m = parser.parse(yaml);
    try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
      c.setAutoCommit(false);   // the zone is SET LOCAL, so the pooled connection keeps its own
      try {
        st.execute("SET LOCAL TIME ZONE 'UTC'");
        TenantReads.name(c, 1);
        EntityViewCompiler.Sources sources = EntityViewCompiler.sources(c, m);
        EntityViewCompiler.ProbeRelation r = compiler.probeRelation(m, sources, probed, filtered).orElseThrow();
        List<String> carried = new ArrayList<>(List.of(probed));
        filtered.stream().filter(f -> !m.match().contains(f)).forEach(carried::add);
        String ref = reference(r.sql(), m, sources, carried, List.of(probed));
        List<List<String>> binds = r.paramColumns().stream().map(col -> values.getOrDefault(col, List.of())).toList();
        List<String> actual = rows(c, "SELECT row_to_json(df_row)::text FROM " + r.sql() + " df_row", binds);
        assertThat(actual).as("the probe of %s", probed)
            .isEqualTo(rows(c, "SELECT row_to_json(df_row)::text FROM " + ref + " df_row", binds));
        return assertThat(actual);
      } finally {
        c.rollback();
      }
    }
  }

  /** {@code sql} with each column's representative, then its ledger, swapped for the reference rule's. */
  private static String reference(String sql, EntityManifest m, EntityViewCompiler.Sources sources,
                                  Collection<String> shown, Collection<String> ledgered) {
    String out = sql;
    for (String col : ledgered) {
      EntityViewCompiler.Fusion f = EntityViewCompiler.fusion(m, sources, col);
      if (f.compared()) out = swap(out, f.ledger(col), ReferenceFusion.of(m, sources, col).ledger(col));
    }
    for (String col : shown) {
      EntityViewCompiler.Fusion f = EntityViewCompiler.fusion(m, sources, col);
      out = swap(out, f.representative(col), ReferenceFusion.of(m, sources, col).representative(col));
    }
    return out;
  }

  private static String swap(String sql, String from, String to) {
    assertThat(sql).as("the compiled SQL renders the rule").contains(from);
    return sql.replace(from, to);
  }

  private static List<String> rows(Connection c, String sql, List<List<String>> binds) throws Exception {
    try (PreparedStatement ps = c.prepareStatement(sql + " ORDER BY 1")) {
      for (int i = 0; i < binds.size(); i++) ps.setArray(i + 1, c.createArrayOf("text", binds.get(i).toArray()));
      List<String> out = new ArrayList<>();
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) out.add(rs.getString(1));
      }
      return out;
    }
  }

  private void table(String name, String columns, String... rows) throws Exception {
    List<String> sql = new ArrayList<>(List.of("CREATE TABLE connector." + name + " (" + columns + ")"));
    if (rows.length > 0) sql.add("INSERT INTO connector." + name + " VALUES " + String.join(", ", rows));
    exec(sql.toArray(String[]::new));
  }

  private void identity(String source, String sourceId, UUID entity) throws Exception {
    try (Connection c = adminDs.getConnection(); PreparedStatement ps = c.prepareStatement(
        "INSERT INTO core.entity_identity (tenant_id, entity_type, source, source_id, state, entity_id)"
            + " VALUES (1, ?, ?, ?, 'resolved', ?)")) {
      ps.setString(1, ENTITY_TYPE);
      ps.setString(2, source);
      ps.setString(3, sourceId);
      ps.setObject(4, entity);
      ps.executeUpdate();
    }
  }

  private void exec(String... sql) throws Exception {
    try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
      for (String s : sql) st.execute(s);
    }
  }
}
