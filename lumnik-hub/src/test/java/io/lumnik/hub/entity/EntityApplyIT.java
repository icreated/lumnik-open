package io.lumnik.hub.entity;

import io.lumnik.hub.testsupport.RegisteredTables;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.testkit.auth.TestIdentity;
import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.stream.Stream;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class EntityApplyIT {

  @Inject
  @DataSource("admin")
  AgroalDataSource adminDs;

  @Inject EntityRegistry registry;

  // RestAssured doesn't know application/yaml natively; treat it as TEXT.
  static final String MANIFEST = """
      kind: Entity
      name: Customer
      match: [id]
      sources:
        - table: t_cust_src
          map:
            ROW_ID: id
            NAME: name
            OU_TYPE_CD: segment
      """;

  @BeforeEach
  void createSourceTable() throws Exception {
    try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
      st.execute("DELETE FROM connector.entity_manifest WHERE name IN ('customer', 'roster')");
      st.execute("DROP VIEW IF EXISTS connector.\"v_roster\"");
      st.execute("DROP VIEW IF EXISTS connector.\"v_customer\"");
      st.execute("DROP TABLE IF EXISTS connector.t_cust_src");
      st.execute("CREATE TABLE connector.t_cust_src ("
          + "tenant_id bigint NOT NULL, \"ROW_ID\" text, \"NAME\" text, \"OU_TYPE_CD\" text)");
      st.execute("GRANT SELECT ON connector.t_cust_src TO lumnik_app");
    }
    RegisteredTables.register(adminDs, 1L, "t_cust_src");
  }

  /**
   * A manifest whose source tables were never created (connectors not run yet) is a
   * PREDICTABLE state on a fresh install — it must refuse honestly, naming the missing
   * relation and the gesture, never escape as an anonymous 500 (seen live on the first
   * Windows install: 'Error id 0df2fac5…' for a missing connector.cust_siebel).
   */
  @Test
  void apply_over_missing_source_tables_refuses_honestly() {
    String orphan = """
        kind: Entity
        name: Orphan
        match: [id]
        sources:
          - table: t_never_ingested
            map:
              ROW_ID: id
        """;
    given().config(YamlBody.CONFIG)
        .headers(TestIdentity.tenantAndUser(1))
        .contentType("application/yaml").body(orphan)
        .post("/api/entities/apply")
        .then().statusCode(409)
        .body("error", Matchers.containsString("t_never_ingested"))
        .body("error", Matchers.containsString("does not exist"))
        .body("error", Matchers.containsString("run the source connectors"));
  }

  /**
   * #2003: an Entity fuses the tables connectors write, never the hub's own. A view over connector_credential or
   * entity_manifest would hand their rows to every lm_user of the tenant, and the chat; some have no RLS at all.
   * Refused before anything is compiled, as a source and as a lookup.
   */
  @Test
  void a_platform_table_is_refused_as_a_source() {
    String grab = """
        kind: Entity
        name: Grab
        match: [id]
        sources:
          - table: connector_credential
            map:
              ROW_ID: id
        """;
    given().config(YamlBody.CONFIG)
        .headers(TestIdentity.tenantAndUser(1))
        .contentType("application/yaml").body(grab)
        .post("/api/entities/apply")
        .then().statusCode(400)
        .body("error", Matchers.containsString("connector_credential is not a table a connector writes"));
  }

  /** A REST target not made yet (no t_ prefix, nothing recorded) is still the fresh-install 409, not a refusal. */
  @Test
  void a_rest_target_not_made_yet_is_still_run_your_connectors() {
    given().config(YamlBody.CONFIG)
        .headers(TestIdentity.tenantAndUser(1))
        .contentType("application/yaml").body(MANIFEST.replace("t_cust_src", "cust_rest_not_yet"))
        .post("/api/entities/apply")
        .then().statusCode(409)
        .body("error", Matchers.containsString("run the source connectors"));
  }

  @Test
  void a_platform_table_is_refused_as_a_lookup() {
    String grab = MANIFEST + """
        joins:
          - table: entity_manifest
            from: name
            to: NAME
            map: { YAML: yaml }
        """;
    given().config(YamlBody.CONFIG)
        .headers(TestIdentity.tenantAndUser(1))
        .contentType("application/yaml").body(grab)
        .post("/api/entities/apply")
        .then().statusCode(400)
        .body("error", Matchers.containsString("entity_manifest is not a table a connector writes"));
  }

  /**
   * #2042: an Entity over another Entity's view reaches no reader the source does not. Reads ask {@code allowsAny}, so
   * its scopes must be among the source's: a scope of its own would show the source's rows to that scope's holders,
   * and a scopeless Entity is read by tenant-wide callers only, who read the source already.
   */
  @ParameterizedTest(name = "[{index}] customer {0}, roster {1} -> {2}")
  @MethodSource("rosterScopes")
  void an_entity_over_another_entitys_view_stays_within_its_scopes(String customerScopes, String rosterScopes,
                                                                  int status) {
    apply(customer(customerScopes)).statusCode(200);

    apply(roster(rosterScopes, "v_customer")).statusCode(status);
  }

  static Stream<Arguments> rosterScopes() {
    return Stream.of(
        Arguments.of("[hr]", "[ops]", 400),
        Arguments.of("[hr]", "[hr, ops]", 400),
        Arguments.of("[]", "[hr]", 400),
        Arguments.of("[hr]", "[]", 200),
        Arguments.of("[hr]", "[hr]", 200),
        Arguments.of("[hr, ops]", "[ops]", 200));
  }

  @Test
  void the_refusal_names_the_entity_read_and_its_scopes() {
    apply(customer("[hr]")).statusCode(200);

    apply(roster("[ops]", "v_customer")).statusCode(400)
        .body("error", Matchers.containsString("v_customer is entity customer's view, scoped [hr]"));
  }

  @Test
  void an_entity_read_as_a_lookup_stays_within_its_scopes() {
    apply(customer("[hr]")).statusCode(200);
    String lookup = roster("[ops]", "t_cust_src") + """
        joins:
          - table: v_customer
            from: id
            to: id
            map: { name: customer_name }
        """;

    apply(lookup).statusCode(400).body("error", Matchers.containsString("scoped [hr]"));
  }

  @Test
  void a_view_of_an_entity_not_applied_yet_says_apply_it_first() {
    apply(roster("[]", "v_customer")).statusCode(409)
        .body("error", Matchers.containsString("apply entity customer first"));
  }

  private static String customer(String scopes) {
    return MANIFEST.replace("match: [id]", "scopes: " + scopes + "\nmatch: [id]");
  }

  /** Roster over {@code table}: its key column is {@code id} in an entity view, {@code ROW_ID} in t_cust_src. */
  private static String roster(String scopes, String table) {
    return """
        kind: Entity
        name: Roster
        scopes: %s
        match: [id]
        sources:
          - table: %s
            map:
              %s: id
        """.formatted(scopes, table, table.startsWith("v_") ? "id" : "ROW_ID");
  }

  private static ValidatableResponse apply(String yaml) {
    return given().config(YamlBody.CONFIG)
        .headers(TestIdentity.tenantAndUser(1))
        .contentType("application/yaml").body(yaml)
        .post("/api/entities/apply")
        .then();
  }

  /**
   * #971: a mapped column the physical table lacks (a typo, or a column renamed upstream) is as
   * ordinary a mistake as a missing table — a 400 naming the table and the column, never the
   * bare 500 of a CREATE VIEW failing with 42703.
   */
  @Test
  void a_map_key_naming_a_column_the_source_lacks_is_a_400_naming_table_and_column() {
    given().config(YamlBody.CONFIG)
        .headers(TestIdentity.tenantAndUser(1))
        .contentType("application/yaml").body(MANIFEST.replace("NAME: name", "NMAE: name"))
        .post("/api/entities/apply")
        .then().statusCode(400)
        .body("error", Matchers.containsString("t_cust_src"))
        .body("error", Matchers.containsString("NMAE"));
  }

  /**
   * #614 made resolution: a manifest-valid alternative to match:, refused with 501 until the
   * engine that consumes it existed (#616-#620). #620 is the last of those — apply now compiles a
   * resolution: manifest exactly like a match: one; the projection itself (_entity_id/_resolution,
   * the LEFT JOIN over the crosswalk) is #618's concern, proved in EntityViewCompilerResolutionIT.
   */
  @Test
  void apply_of_a_resolution_manifest_succeeds() throws Exception {
    try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
      st.execute("DELETE FROM connector.entity_manifest WHERE name = 'customerresolved'");
      st.execute("DROP VIEW IF EXISTS connector.\"v_customerresolved\"");
      st.execute("DROP TABLE IF EXISTS connector.t_erp_customers");
      st.execute("CREATE TABLE connector.t_erp_customers ("
          + "tenant_id bigint NOT NULL, \"CUSTOMER_ID\" text)");
      st.execute("GRANT SELECT ON connector.t_erp_customers TO lumnik_app");
    }
    RegisteredTables.register(adminDs, 1L, "t_erp_customers");
    String resolutionManifest = """
        kind: Entity
        name: CustomerResolved
        sources:
          - table: t_erp_customers
            map:
              CUSTOMER_ID: customer_id
        resolution:
          identity:
            t_erp_customers: customer_id
          cascade:
            - id: erp-key
              exact: { fields: [customer_id] }
        """;
    given().config(YamlBody.CONFIG)
        .headers(TestIdentity.tenantAndUser(1))
        .contentType("application/yaml").body(resolutionManifest)
        .post("/api/entities/apply")
        .then().statusCode(200)
        .body("name", Matchers.equalTo("CustomerResolved"))
        .body("view", Matchers.equalTo("connector.\"v_customerresolved\""));
  }

  @Test
  void apply_creates_the_view() throws Exception {
    given().config(YamlBody.CONFIG)
        .headers(TestIdentity.tenantAndUser(1))
        .contentType("application/yaml").body(MANIFEST)
        .post("/api/entities/apply")
        .then().statusCode(200)
        .body("name", Matchers.equalTo("Customer"))
        .body("view", Matchers.equalTo("connector.\"v_customer\""));

    try (Connection c = adminDs.getConnection(); Statement st = c.createStatement();
         ResultSet rs = st.executeQuery(
             "SELECT count(*) FROM information_schema.views "
                 + "WHERE table_schema = 'connector' AND table_name = 'v_customer'")) {
      rs.next();
      assertThat(rs.getLong(1)).isEqualTo(1L);
    }
  }

  @Test
  void apply_persists_manifest_to_db() throws Exception {
    given().config(YamlBody.CONFIG)
        .headers(TestIdentity.tenantAndUser(1))
        .contentType("application/yaml").body(MANIFEST)
        .post("/api/entities/apply")
        .then().statusCode(200);

    try (Connection c = adminDs.getConnection(); Statement st = c.createStatement();
         ResultSet rs = st.executeQuery(
             "SELECT yaml_text FROM connector.entity_manifest WHERE name = 'customer'")) {
      assertThat(rs.next()).isTrue();
      assertThat(rs.getString("yaml_text")).isEqualTo(MANIFEST);
    }
  }

  @Test
  void registry_reloads_manifests_from_db() throws Exception {
    // Seed directly into DB (bypass the apply endpoint)
    try (Connection c = adminDs.getConnection();
         var ps = c.prepareStatement(
             "INSERT INTO connector.entity_manifest (name, yaml_text) VALUES (?, ?)")) {
      ps.setString(1, "customer");
      ps.setString(2, MANIFEST);
      ps.executeUpdate();
    }

    registry.loadFromDb();

    assertThat(registry.findHubwide("Customer")).isNotNull();
    assertThat(registry.findHubwide("customer")).isNotNull();
  }

  @Test
  void loadFromDb_rejects_yaml_with_divergent_name() throws Exception {
    // DB key = 'customer' but YAML declares name: Supplier — data integrity violation
    String divergentYaml = MANIFEST.replace("name: Customer", "name: Supplier");
    try (Connection c = adminDs.getConnection();
         var ps = c.prepareStatement(
             "INSERT INTO connector.entity_manifest (name, yaml_text) VALUES (?, ?)")) {
      ps.setString(1, "customer");
      ps.setString(2, divergentYaml);
      ps.executeUpdate();
    }
    assertThatThrownBy(() -> registry.loadFromDb())
        .isInstanceOf(RuntimeException.class);
  }

  /**
   * Every refusal {@code docs/entities.md} tables, with the message it promises — not merely the
   * status. Asserting only {@code statusCode(400)} is what let the door ship a bodyless refusal:
   * {@code EntityManifestParser} pins the RULES, and a rule and its DELIVERY are two claims.
   *
   * <p>Each case names the rule and a fragment of the exact text, so a reworded refusal fails here
   * rather than silently breaking the documented contract.
   */
  /** #1604: 61 characters is the longest name whose view name, {@code v_<name>}, PostgreSQL keeps whole. */
  @Test
  void a_name_of_61_characters_is_applied_and_its_view_keeps_the_whole_name() throws Exception {
    String name = "c".repeat(61);
    given().config(YamlBody.CONFIG)
        .headers(TestIdentity.tenantAndUser(1))
        .contentType("application/yaml").body(MANIFEST.replace("name: Customer", "name: " + name))
        .post("/api/entities/apply")
        .then().statusCode(200)
        .body("view", Matchers.equalTo(EntityViewCompiler.viewName(name)));
    try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
      st.execute("DELETE FROM connector.entity_manifest WHERE name = '" + name + "'");
      st.execute("DROP VIEW IF EXISTS connector.\"v_" + name + "\"");
    }
  }

  static Stream<Arguments> refusals() {
    return Stream.of(
        Arguments.of("wrong kind",
            MANIFEST.replace("kind: Entity", "kind: Connector"),
            "kind must be 'Entity'"),
        Arguments.of("name is not an identifier",
            MANIFEST.replace("name: Customer", "name: my-customer"),
            "name must be a simple identifier"),
        Arguments.of("name too long for its view (#1604)",
            MANIFEST.replace("name: Customer", "name: " + "C".repeat(62)),
            "name has 62 characters; at most 61"),
        Arguments.of("a column PostgreSQL would cut (#2893)",
            MANIFEST.replace("NAME: name", "NAME: " + "c".repeat(63) + "A").replace("OU_TYPE_CD: segment", "OU_TYPE_CD: " + "c".repeat(63) + "B"),
            "has 64 bytes, and PostgreSQL keeps 63 of a name"),
        Arguments.of("no match column",
            MANIFEST.replace("match: [id]", "match: []"),
            "match must declare at least one column"),
        Arguments.of("duplicate match column",
            MANIFEST.replace("match: [id]", "match: [id, ID]"),
            "match declares a duplicate column"),
        Arguments.of("no sources",
            """
            kind: Entity
            name: Customer
            match: [id]
            sources: []
            """,
            "sources must have at least one source"),
        Arguments.of("reserved canonical column",
            MANIFEST.replace("NAME: name", "NAME: _src"),
            "is reserved"),
        Arguments.of("reserved canonical column _canonical_key (#671's own system column)",
            MANIFEST.replace("NAME: name", "NAME: _canonical_key"),
            "is reserved"),
        Arguments.of("duplicate canonical column in one source",
            MANIFEST.replace("OU_TYPE_CD: segment", "OU_TYPE_CD: name"),
            "maps duplicate canonical column"),
        Arguments.of("source does not map the match column in the same case",
            MANIFEST.replace("ROW_ID: id", "ROW_ID: Id"),
            "does not map the match column"),
        Arguments.of("scope is not a legal role name",
            MANIFEST.replace("match: [id]", "match: [id]\nscopes: [Clients]"),
            "scope must be lowercase"),
        Arguments.of("grounding names a column that does not exist",
            MANIFEST.replace("match: [id]", "match: [id]\ncolumns:\n  NAME:\n    label: Nom"),
            "columns references unknown canonical column"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("refusals")
  void refusal_carries_its_message(String rule, String badManifest, String expected) {
    given().config(YamlBody.CONFIG)
        .headers(TestIdentity.tenantAndUser(1))
        .contentType("application/yaml").body(badManifest)
        .post("/api/entities/apply")
        .then().statusCode(400)
        .contentType(ContentType.JSON)
        .body("error", Matchers.containsString(expected));
  }
}
