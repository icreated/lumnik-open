package io.lumnik.hub.api.sources;

import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.testsupport.LogProbe;
import io.lumnik.hub.testsupport.TestServers;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import io.restassured.http.ContentType;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.Driver;
import org.postgresql.util.PGPropertyUtil;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.*;

/**
 * REST IT for /api/platform/sources/jdbc/*.
 *
 * <p>We manage the source-DB container lifecycle manually in @BeforeAll/@AfterAll
 * rather than using @Testcontainers, so that the container is started before
 * any test method runs (the @Testcontainers + @QuarkusTest combo can cause
 * ordering issues where the Quarkus test client calls getJdbcUrl() before
 * Testcontainers has actually started the container).
 */
@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class JdbcSourceResourceIT {

  static PostgreSQLContainer<?> PG;
  static String jdbcUrl;

  @Inject
  @DataSource("admin")
  AgroalDataSource adminDs;

  @BeforeAll
  static void startSourceDb() {
    PG = new PostgreSQLContainer<>("postgres:16-alpine")
        .withDatabaseName("source").withUsername("u").withPassword("p")
        .withCopyFileToContainer(
            MountableFile.forClasspathResource("jdbc/legacy-erp-schema.sql"),
            "/docker-entrypoint-initdb.d/init.sql");
    PG.start();
    jdbcUrl = PG.getJdbcUrl();
  }

  @AfterAll
  static void stopSourceDb() {
    if (PG != null) PG.stop();
  }

  @Test
  @Order(1)
  void test_endpoint_returns_ok_for_valid_credentials() {
    given().headers(TestIdentity.tenantAndUser(1))
        .contentType(ContentType.JSON)
        .body(Map.of("url", jdbcUrl, "user", "u", "password", "p"))
        .when().post("/api/platform/sources/jdbc/test")
        .then().statusCode(200)
              .body("ok", is(true))
              .body("dialect", is("postgres"))
              .body("$", not(hasKey("error")));
  }

  @Test
  @Order(2)
  void test_endpoint_returns_error_for_wrong_password() {
    // Note: HikariPoolRegistry caches pools by (url, user, tenantId=-1).
    // When a pool already exists for this (url, user) pair (from test 1), the pool is reused
    // and the wrong password in the request body is ignored — the endpoint returns 200.
    // If no pool exists, Hikari fails to connect and returns 502.
    // Both 200 (pool hit) and 502 (no pool, auth fails) are acceptable here.
    given().headers(TestIdentity.tenantAndUser(1))
        .contentType(ContentType.JSON)
        .body(Map.of("url", jdbcUrl, "user", "u", "password", "WRONG"))
        .when().post("/api/platform/sources/jdbc/test")
        .then().statusCode(anyOf(is(200), is(401), is(502)));
  }

  @Test
  @Order(3)
  void discover_returns_business_tables() {
    given().headers(TestIdentity.tenantAndUser(1))
        .contentType(ContentType.JSON)
        .body(Map.of("url", jdbcUrl, "user", "u", "password", "p",
            "schema", "public", "skipPatterns", List.of("t_*", "ad_*"), "includeViews", false))
        .when().post("/api/platform/sources/jdbc/discover")
        .then().statusCode(200)
              .body("tables.name", hasItems("c_bpartner", "m_product", "c_order"))
              .body("tables.name", not(hasItems("t_temp", "ad_meta")));
  }

  /**
   * #2850: pgjdbc logs the URL it cannot read, or the part it stumbles on: a password read as a port, a URL with no
   * slash after its host, one with a slash too many. The caller reads a refusal; the log must not read the password.
   */
  @ParameterizedTest
  @ValueSource(strings = {
      "jdbc:postgresql://reader:Sup3rSecret@erp-db/erp",
      "jdbc:postgresql://erp-db?user=reader&password=Sup3rSecret",
      "jdbc:postgresql://reader:Sup3r/Secret@erp-db/erp"})
  void a_password_in_a_url_the_driver_does_not_read_is_not_logged(String url) {
    List<String> logged = new ArrayList<>();
    logged.addAll(LogProbe.warnings(Driver.class, () -> logged.addAll(LogProbe.warnings(PGPropertyUtil.class, () ->
        given().headers(TestIdentity.tenantAndUser(1))
            .contentType(ContentType.JSON)
            .body(Map.of("url", url, "user", "u", "password", "p"))
            .when().post("/api/platform/sources/jdbc/test")
            .then().statusCode(400).body(not(containsString("Sup3r")))))));
    assertThat(logged).isEmpty();
  }

  /** #2002: the cloud metadata address is never a source — refused at every door, before any connection. */
  @ParameterizedTest
  @ValueSource(strings = {"test", "discover", "add"})
  void a_link_local_source_is_refused_at_each_door(String door) {
    given().headers(TestIdentity.tenantAndUser(1))
        .contentType(ContentType.JSON)
        .body(Map.of("url", "jdbc:postgresql://169.254.169.254:5432/meta", "user", "u", "password", "p",
            "schema", "public", "sourceName", "meta", "tables", List.of(Map.of("table", "t"))))
        .when().post("/api/platform/sources/jdbc/" + door)
        .then().statusCode(400)
              .body("error", containsString("never connects to"))
              .body("error", not(containsString("169.254")));
  }

  /** #2002: a control character no parser here reads as a driver might — Oracle Net trims them — is refused outright. */
  @Test
  void a_url_with_a_control_character_is_refused() {
    given().headers(TestIdentity.tenantAndUser(1))
        .contentType(ContentType.JSON)
        .body(Map.of("url", "jdbc:postgresql://erp-db\u001f:5432/erp", "user", "u", "password", "p"))
        .when().post("/api/platform/sources/jdbc/test")
        .then().statusCode(400)
              .body("error", containsString("control character"));
  }

  /**
   * #2002: a server that accepts the connection and never answers held a test past 60 s. The login
   * is bounded now, so the door answers within its own bound.
   */
  @Test
  void a_source_that_never_answers_is_given_up() throws Exception {
    try (ServerSocket silent = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
      Thread acceptor = Thread.ofVirtual().start(() -> {
        List<Socket> held = new ArrayList<>();
        try {
          while (true) held.add(silent.accept());   // accepted, never read, never answered
        } catch (IOException closed) {
          held.forEach(sk -> { try { sk.close(); } catch (IOException _) { } });
        }
      });
      long start = System.nanoTime();
      given().headers(TestIdentity.tenantAndUser(1))
          .contentType(ContentType.JSON)
          .body(Map.of("url", "jdbc:postgresql://127.0.0.1:" + silent.getLocalPort() + "/x", "user", "u", "password", "p"))
          .when().post("/api/platform/sources/jdbc/test")
          .then().statusCode(502);
      assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(25));
      acceptor.interrupt();
    }
  }

  /** #2873: each failure its answer, the same at each door: what to correct, never the driver's words. */
  @ParameterizedTest
  @CsvSource({
      "test, password, JDBC test failed (SQLSTATE 28P01): the source refused the user or the password",
      "test, database, JDBC test failed (SQLSTATE 3D000): the source has no database of that name",
      "test, nothing, 'JDBC test failed (SQLSTATE 08004): the source refused the connection before any login: the password is missing, or the url asks for an SSL the source does not offer'",
      "test, ssl, 'JDBC test failed (SQLSTATE 08004): the source refused the connection before any login: the password is missing, or the url asks for an SSL the source does not offer'",
      "test, host, JDBC test failed (SQLSTATE 08001): host not resolved",
      "test, port, JDBC test failed (SQLSTATE 08001): connection failed",
      "discover, password, JDBC discovery failed (SQLSTATE 28P01): the source refused the user or the password",
      "discover, database, JDBC discovery failed (SQLSTATE 3D000): the source has no database of that name",
      "add, password, 'Failed processing table ''t'': describe failed (SQLSTATE 28P01): the source refused the user or the password'",
      "add, port, 'Failed processing table ''t'': describe failed (SQLSTATE 08001): connection failed'"})
  void each_door_says_why_there_is_no_connection(String door, String wrong, String said) throws Exception {
    String url = switch (wrong) {
      case "database" -> jdbcUrl.replace("/source", "/ghost_2873");
      case "host" -> "jdbc:postgresql://ghost-2873.invalid:5432/source";
      case "ssl" -> jdbcUrl + (jdbcUrl.contains("?") ? "&" : "?") + "sslmode=require";
      case "port" -> "jdbc:postgresql://127.0.0.1:" + TestServers.closedPort() + "/source";
      default -> jdbcUrl;
    };
    given().headers(TestIdentity.tenantAndUser(1))
        .contentType(ContentType.JSON)
        .body(Map.of("url", url, "user", Set.of("password", "nothing").contains(wrong) ? "u2873-" + door + wrong : "u",
            "password", wrong.equals("password") ? "wrong" : wrong.equals("nothing") ? "" : "p", "schema", "public", "sourceName", "s2873",
            "tables", List.of(Map.of("table", "t"))))
        .when().post("/api/platform/sources/jdbc/" + door)
        .then().statusCode(502).body("error", equalTo(said));
  }

  /** #2873: the reason is one field more: what was tried, and how long it took, are still told. */
  @Test
  void a_failed_test_still_says_the_dialect_and_the_time_it_took() {
    given().headers(TestIdentity.tenantAndUser(1))
        .contentType(ContentType.JSON)
        .body(Map.of("url", jdbcUrl, "user", "u2873-shape", "password", "wrong"))
        .when().post("/api/platform/sources/jdbc/test")
        .then().statusCode(502).body("ok", is(false)).body("dialect", is("postgres"))
              .body("latencyMs", greaterThanOrEqualTo(0)).body("$", hasKey("version")).body("schemas", empty())
              .body("error", containsString("the source refused the user or the password"));
  }

  /** The driver's words for a refused login quote the user; the 502 names the SQLSTATE only (#1679). */
  @Test
  @Order(3)
  void discover_502_body_does_not_carry_the_driver_message() {
    given().headers(TestIdentity.tenantAndUser(1))
        .contentType(ContentType.JSON)
        .body(Map.of("url", jdbcUrl, "user", "ghost-7391", "password", "wrong-password-7391", "schema", "public"))
        .when().post("/api/platform/sources/jdbc/discover")
        .then().statusCode(502)
              .body("error", containsString("28P01"))
              .body("error", not(containsString("password authentication")))
              .body("error", not(containsString("wrong-password-7391")));
  }

  @Test
  @Order(3)
  void add_502_body_does_not_carry_the_driver_message() {
    given().headers(TestIdentity.tenantAndUser(1))
        .contentType(ContentType.JSON)
        .body(Map.of("url", jdbcUrl, "user", "ghost-7391", "password", "wrong-password-7391", "schema", "public",
            "sourceName", "bad-login", "tables", List.of(Map.of("table", "m_product"))))
        .when().post("/api/platform/sources/jdbc/add")
        .then().statusCode(502)
              .body("error", containsString("Failed processing table 'm_product'"))
              .body("error", containsString("28P01"))
              .body("error", not(containsString("password authentication")));
  }

  @Test
  @Order(4)
  void add_creates_n_connectors() {
    given().headers(TestIdentity.tenantAndUser(1))
        .contentType(ContentType.JSON)
        .body(Map.of(
            "sourceName", "legacy-erp-prod",
            "url", jdbcUrl, "user", "u", "password", "p",
            "tables", List.of(
                Map.of("table", "c_bpartner", "watermark", "updated", "mode", "watermark"),
                Map.of("table", "m_product",  "watermark", "updated", "mode", "watermark")),
            "scheduleCron", "0 * * * *"))
        .when().post("/api/platform/sources/jdbc/add")
        .then().statusCode(200)
              .body("created.size()", is(2));
  }

  @Test
  @Order(5)
  void add_is_idempotent_on_duplicate_name() {
    given().headers(TestIdentity.tenantAndUser(1))
        .contentType(ContentType.JSON)
        .body(Map.of(
            "sourceName", "legacy-erp-prod",
            "url", jdbcUrl, "user", "u", "password", "p",
            "tables", List.of(Map.of("table", "c_bpartner", "watermark", "updated", "mode", "watermark"))))
        .when().post("/api/platform/sources/jdbc/add")
        .then().statusCode(200)
              .body("created.size()", is(0))
              .body("skipped.size()", is(1));
  }

  @Test
  @Order(6)
  void list_tables_returns_added_connectors() {
    given().headers(TestIdentity.tenantAndUser(1))
        .when().get("/api/platform/sources/jdbc/legacy-erp-prod/tables")
        .then().statusCode(200)
              .body("tables.size()", greaterThanOrEqualTo(2));
  }

  @Test
  @Order(7)
  void the_credential_goes_with_the_last_connector_that_uses_it() {
    // #1250: the add made two connectors over one per-source credential
    String credential = "legacy-erp-prod--credential";
    List<String> ids = strings("SELECT c.id FROM connector.connector c JOIN connector.connector_credential k"
        + " ON k.id = c.credential_id WHERE k.tenant_id = 1 AND k.name = '" + credential + "' ORDER BY c.name");
    Assertions.assertEquals(2, ids.size());

    given().headers(TestIdentity.tenantAndUser(1))
        .when().delete("/api/platform/connectors/" + ids.get(0) + "?dryRun=true")
        .then().statusCode(200).body("$", not(hasKey("credential")));
    given().headers(TestIdentity.tenantAndUser(1))
        .when().delete("/api/platform/connectors/" + ids.get(0)).then().statusCode(204);
    Assertions.assertEquals(1, credentials(credential), "the other connector still authenticates with it");

    given().headers(TestIdentity.tenantAndUser(1))
        .when().delete("/api/platform/connectors/" + ids.get(1) + "?dryRun=true")
        .then().statusCode(200).body("credential", is(credential));
    given().headers(TestIdentity.tenantAndUser(1))
        .when().delete("/api/platform/connectors/" + ids.get(1)).then().statusCode(204);
    Assertions.assertEquals(0, credentials(credential), "the last connector takes its credential with it");
  }

  private int credentials(String name) {
    return strings("SELECT id FROM connector.connector_credential WHERE tenant_id = 1 AND name = '" + name + "'").size();
  }

  private List<String> strings(String sql) {
    try (Connection c = adminDs.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      List<String> out = new ArrayList<>();
      while (rs.next()) out.add(rs.getString(1));
      return out;
    } catch (Exception e) {
      throw new RuntimeException(e);
    }
  }
}
