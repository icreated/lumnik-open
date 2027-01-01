package io.lumnik.hub.entity;

import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.testsupport.JvmZone;
import io.lumnik.hub.testsupport.RegisteredTables;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.sql.Connection;
import java.sql.Statement;
import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

/**
 * An entity read writes a timestamp the same text whatever zone the hub runs in (#1323): a column its
 * sources hold as a timestamp is one in the view, written as its UTC instant (#1325).
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class EntityReadTimestampIT {

  @Inject
  @DataSource("admin")
  AgroalDataSource adminDs;

  static final String MANIFEST = """
      kind: Entity
      name: StampedOrder
      match: [order_no]
      sources:
        - table: t_stamp_erp
          map:
            no: order_no
            at: ordered_at
            due: due
            amount: amount
      """;

  @BeforeEach
  void seedAndApply() throws Exception {
    try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
      st.execute("DROP VIEW IF EXISTS connector.\"v_stampedorder\"");
      st.execute("DROP TABLE IF EXISTS connector.t_stamp_erp");
      st.execute("CREATE TABLE connector.t_stamp_erp (tenant_id bigint NOT NULL, \"no\" text, \"at\" timestamptz, due date, amount numeric)");
      st.execute("ALTER TABLE connector.t_stamp_erp ENABLE ROW LEVEL SECURITY");
      st.execute("CREATE POLICY t_stamp_erp_iso ON connector.t_stamp_erp"
          + " USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint)");
      st.execute("GRANT SELECT ON connector.t_stamp_erp TO lumnik_app");
      st.execute("INSERT INTO connector.t_stamp_erp VALUES (1,'SO-1','2026-07-01 00:00:00.000500+00','2026-07-01',12.50)");
      st.execute("INSERT INTO connector.t_stamp_erp VALUES (1,'SO-2','infinity','-infinity','NaN'),"
          + "(1,'SO-3','0001-01-01 00:00+00','0001-01-01','Infinity'),"
          + "(1,'SO-4','4712-01-01 00:00+00 BC','4712-01-01 BC','-Infinity'),"
          + "(1,'SO-5','1582-10-10 12:00+00','1582-10-10',1),(1,'SO-6','2011-12-30 10:00+00','2011-12-30',1)");
    }
    RegisteredTables.register(adminDs, 1L, "t_stamp_erp");
    given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(1))
        .contentType("application/yaml").body(MANIFEST)
        .post("/api/entities/apply").then().statusCode(200);
  }

  @Test
  void aTimestampIsWrittenInUtc_whateverTheHubsZone() {
    given().headers(TestIdentity.tenantAndUser(1))
        .get("/api/entities/stampedorder?order_no=SO-1")
        .then().statusCode(200)
        .body("[0].ordered_at", equalTo("2026-07-01T00:00:00.000500Z"));
  }

  /**
   * #2878: one {@code NaN} does not make the Entity unreadable, and what PostgreSQL holds is what is read: read more times
   * than the driver needs to turn to its binary form, whose calendar is not its text's.
   */
  @ParameterizedTest
  @CsvSource({"SO-1, 2026-07-01T00:00:00.000500Z, 2026-07-01, 12.5", "SO-2, infinity, -infinity, NaN",
      "SO-3, 0001-01-01T00:00:00Z, 0001-01-01, Infinity", "SO-4, -4711-01-01T00:00:00Z, -4711-01-01, -Infinity",
      "SO-5, 1582-10-10T12:00:00Z, 1582-10-10, 1", "SO-6, 2011-12-30T10:00:00Z, 2011-12-30, 1"})
  void everyValueReadsAsItIsHeld(String order, String at, String due, String amount) throws Exception {
    read(order, at, due, amount);
    JvmZone.inZone("Pacific/Apia", () -> read(order, at, due, amount));   // its clocks have no 30 December 2011
  }

  private static void read(String order, String at, String due, String amount) {
    for (int read = 0; read < 12; read++)
      given().headers(TestIdentity.tenantAndUser(1)).get("/api/entities/stampedorder?limit=10")
          .then().statusCode(200)
          .body("find { it.order_no == '" + order + "' }.ordered_at", equalTo(at))
          .body("find { it.order_no == '" + order + "' }.due", equalTo(due))
          .body("find { it.order_no == '" + order + "' }.amount", equalTo(amount));
  }

  /** A page is a window of the whole order. */
  @Test
  void pagesFollowEachOther() {
    given().headers(TestIdentity.tenantAndUser(1)).get("/api/entities/stampedorder?limit=2&offset=1")
        .then().statusCode(200).body("order_no", equalTo(List.of("SO-2", "SO-3")));
  }
}
