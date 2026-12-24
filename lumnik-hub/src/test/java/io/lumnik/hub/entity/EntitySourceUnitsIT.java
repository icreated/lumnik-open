package io.lumnik.hub.entity;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.ask.ReadonlyTransactionsProfile;
import io.lumnik.hub.testsupport.LockWaits;
import io.lumnik.hub.testsupport.RegisteredTables;
import io.lumnik.hub.testsupport.RowWatchFixture;
import io.lumnik.hub.testsupport.TestTables;
import io.lumnik.hub.testsupport.TestThreads;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.hub.unit.UnitsManifestParser;
import io.lumnik.hub.unit.UnitsStore;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;

/**
 * #2480: each source's value is converted into the column's unit in its own branch of the view, before fusion. A US
 * source weighs in lb and reads °F, a European one writes kg and °C, a sensor gives its unit per row. The view holds kg
 * and °C, whatever wrote them; a unit read per row that converts into none is {@code NULL}, named in {@code _units}.
 */
@QuarkusTest
@TestProfile(ReadonlyTransactionsProfile.class)
class EntitySourceUnitsIT {

  @Inject @DataSource("admin") AgroalDataSource adminDs;
  @Inject UnitsStore units;
  @Inject EntityViewCompiler compiler;

  static final String MANIFEST = """
      kind: Entity
      name: SuItem
      match: [sku]
      scopes: [su]
      columns:
        weight: { unit: kg, prefer: t_su_us }
        temperature: { unit: °C }
      formulas:
        weight_g: { formula: "weight * 1000", unit: g }
      sources:
        - table: t_su_us
          map: { sku: sku, weight_lb: weight, temp_f: temperature }
          units: { weight: lb, temperature: °F }
        - table: t_su_eu
          map: { sku: sku, kg: weight, temp: temperature }
        - table: t_su_sensor
          map: { sku: sku, t: temperature, u: temperature_unit }
          units: { temperature: "{temperature_unit}" }
      """;

  @BeforeEach
  void seedAndApply() throws Exception {
    try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
      st.execute("DROP VIEW IF EXISTS connector.\"v_suitem\", connector.\"v_suslot\"");
      st.execute("DELETE FROM connector.entity_manifest WHERE name = 'suslot'");
      TestTables.dropHeld(adminDs, "connector", "t_su_us", "t_su_eu", "t_su_sensor", "t_su_text");
      st.execute("CREATE TABLE connector.t_su_us (tenant_id bigint NOT NULL, sku text, weight_lb numeric, temp_f int8)");
      st.execute("CREATE TABLE connector.t_su_eu (tenant_id bigint NOT NULL, sku text, kg numeric, temp numeric)");
      st.execute("CREATE TABLE connector.t_su_sensor (tenant_id bigint NOT NULL, sku text, t numeric, u text)");
      st.execute("CREATE TABLE connector.t_su_text (tenant_id bigint NOT NULL, sku text, w text)");
      for (String t : new String[]{"t_su_us", "t_su_eu", "t_su_sensor", "t_su_text"})
        st.execute("DO $$ BEGIN GRANT SELECT ON connector." + t + " TO lumnik_app; GRANT SELECT ON connector." + t
            + " TO lumnik_readonly; EXCEPTION WHEN OTHERS THEN NULL; END $$");
      // A: 150 lb is 68.0388555 kg, the EU source wrote 68.04; 212 °F is 100 °C
      st.execute("INSERT INTO connector.t_su_us VALUES (1, 'A', 150, 212)");
      // F: 51 °F is 10.555… °C — a bigint whose conversion does not fall on a whole number (#2482 review)
      st.execute("INSERT INTO connector.t_su_us VALUES (1, 'F', 1, 51)");
      st.execute("INSERT INTO connector.t_su_eu VALUES (1, 'A', 68.04, NULL), (1, 'B', 2, 20)");
      // C: 50 °F is 10 °C; D: a padded unit reads as written once trimmed; E: a unit the catalogue does not convert
      st.execute("INSERT INTO connector.t_su_sensor VALUES (1, 'C', 50, '°F'), (1, 'D', 20, ' °C '), (1, 'E', 5, 'KG')");
      // H, I: a value without its unit (#2488); J: neither
      st.execute("INSERT INTO connector.t_su_sensor VALUES (1, 'H', 7, NULL), (1, 'I', 8, '  '), (1, 'J', NULL, NULL), "
          + "(1, 'K', NULL, 'KG')");   // K: a unit that converts into none, and no value to lose
      st.execute("DELETE FROM connector.entity_manifest WHERE name = 'suitem'");
    }
    for (String t : new String[]{"t_su_us", "t_su_eu", "t_su_sensor", "t_su_text"}) RegisteredTables.register(adminDs, 1L, t);
    apply(MANIFEST).then().log().ifValidationFails().statusCode(200);
  }

  /** In UTF-8, said: YamlBody's default charset is ISO-8859-1, and the hub would read °F as two other characters. */
  private static Response apply(String yaml) {
    return given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(1))
        .contentType("application/yaml; charset=UTF-8").body(yaml).post("/api/entities/apply");
  }

  /** sku → the view's row: weight, temperature, weight_g, _conflicts and _units, as text. */
  private Map<String, Map<String, String>> rows() throws Exception {
    Map<String, Map<String, String>> rows = new LinkedHashMap<>();
    try (Connection c = adminDs.getConnection(); Statement st = c.createStatement();
         ResultSet rs = st.executeQuery("SELECT sku, weight::text, temperature::text, weight_g::text, _conflicts::text, "
             + "_units::text FROM connector.v_suitem ORDER BY sku")) {
      while (rs.next()) {
        Map<String, String> row = new LinkedHashMap<>();
        for (String col : new String[]{"weight", "temperature", "weight_g", "_conflicts", "_units"})
          row.put(col, rs.getString(col));
        rows.put(rs.getString("sku"), row);
      }
    }
    return rows;
  }

  @Test
  void everySourceIsReadInTheColumnsUnit() throws Exception {
    Map<String, Map<String, String>> rows = rows();
    assertThat(rows.get("A")).containsEntry("weight", "68.0388555")     // 150 lb, the preferred source
        .containsEntry("temperature", "100");                            // 212 °F
    assertThat(new BigDecimal(rows.get("A").get("weight_g")))
        .isEqualByComparingTo("68038.8555");                             // a formula reads the converted value
    assertThat(rows.get("B")).containsEntry("weight", "2").containsEntry("temperature", "20");   // already kg and °C
    assertThat(rows.get("C")).containsEntry("temperature", "10");       // 50 °F, its unit read from the row
    assertThat(rows.get("D")).containsEntry("temperature", "20");       // ' °C ', trimmed
    assertThat(rows.get("F").get("temperature")).startsWith("10.55555555");   // 51 °F from a bigint: no integer division
  }

  /**
   * #2523: a tenant reading in us units. Each row shows under _display its readings in lb and °F and its formula in g
   * in oz, beside the values as stored; a formula in °C is no reading — 25 °C is 5 °C above one — and stays out.
   */
  @Test
  void aTenantsDisplayShowsARowsFiguresAndLeavesAFormulaInDegreesAsStored() throws Exception {
    apply(MANIFEST.replace("weight_g: { formula: \"weight * 1000\", unit: g }",
        "weight_g: { formula: \"weight * 1000\", unit: g }\n  warmer: { formula: \"temperature + 5\", unit: °C }"))
        .then().log().ifValidationFails().statusCode(200);
    String us = "apiVersion: apps.lumnik.io/v1\nkind: Units\nmetadata: { name: us }\nspec: { display: { system: us } }\n";
    units.apply(UnitsManifestParser.INSTANCE.parse(us), us, 1, null);
    try {
      given().headers(TestIdentity.tenantAndUser(1)).get("/api/entities/suitem?sku=B").then().statusCode(200)
          .body("[0].weight", equalTo("2")).body("[0].temperature", equalTo("20")).body("[0].warmer", equalTo("25"))
          .body("[0]._display.units", equalTo(Map.of("weight", "lb", "temperature", "°F", "weight_g", "oz av")))
          .body("[0]._display.values.weight", equalTo(4.41f)).body("[0]._display.values.temperature", equalTo(68.0f))
          .body("[0]._display.values.weight_g", equalTo(70.55f))
          .body("[0]._display.values", not(hasKey("warmer")));
    } finally {
      Jdbc.update(adminDs, "EntitySourceUnitsIT.units", "DELETE FROM core.units_manifest WHERE owner_tenant_id = 1",
          ps -> {});
    }
  }

  @Test
  void twoSourcesDisagreeInTheColumnsUnit() throws Exception {
    assertThat(rows().get("A").get("_conflicts")).contains("\"weight\"").contains("68.0388555").contains("68.04");
  }

  @Test
  void aUnitReadPerRowThatConvertsIntoNoneIsNullAndNamed() throws Exception {
    Map<String, String> e = rows().get("E");
    assertThat(e.get("temperature")).isNull();
    assertThat(e.get("_units")).isEqualTo("{\"temperature\": [\"KG\"]}");
    assertThat(rows().get("C").get("_units")).isEqualTo("{}");
    given().headers(TestIdentity.tenantAndUser(1)).get("/api/entities/suitem?sku=E").then().statusCode(200)
        .body("[0]._units", containsString("KG"));   // lm entity get shows it, as it shows _conflicts
  }

  /** #2488: a row that gives a value without its unit loses it, named as the unit it wrote: none. One with no value loses nothing. */
  @Test
  void aValueWithoutItsUnitIsNullAndNamed() throws Exception {
    Map<String, Map<String, String>> rows = rows();
    for (String sku : new String[]{"H", "I"})
      assertThat(rows.get(sku)).as(sku).containsEntry("temperature", null).containsEntry("_units", "{\"temperature\": [\"\"]}");
    assertThat(rows.get("J").get("_units")).isEqualTo("{}");
    assertThat(rows.get("K").get("_units")).as("_units names what a row lost").isEqualTo("{}");
  }

  /** #2488: every source feeding a converted column writes a number — the view holds it as one. */
  @Test
  void anotherSourceWritingAConvertedColumnAsText_isRefusedAndNothingIsStored() throws Exception {
    String mixed = MANIFEST.replace("  - table: t_su_eu\n    map: { sku: sku, kg: weight, temp: temperature }",
        "  - table: t_su_text\n    map: { sku: sku, w: weight }")
        .replace("formulas:\n  weight_g: { formula: \"weight * 1000\", unit: g }\n", "");   // a formula would refuse a text first
    assertThat(mixed).as("the replaced source").contains("t_su_text").doesNotContain("formulas");
    apply(mixed).then().statusCode(400).body("error", containsString("source 't_su_text': its column 'w' feeds weight, "
        + "which source 't_su_us' converts, and is not a number — a converted column is a number in every source; parse it "
        + "at the door (parse-number)"));
    assertThat(rows().get("A")).as("the view as it was").containsEntry("weight", "68.0388555");
  }

  /** #2488: another unit a source declares rescales every value of the column, as another formula does: row Processes start again. */
  @Test
  void aSourcesUnitsChangedStartTheRowProcessesAgain() throws Exception {
    try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
      st.execute("DELETE FROM core.process_manifest WHERE tenant_id = 1 AND name = 'su-heavy'");
      st.execute("INSERT INTO core.process_manifest (tenant_id, name, yaml_text, scope, on_table, emit_type) VALUES (1, "
          + "'su-heavy', 'apiVersion: apps.lumnik.io/v1\nkind: Process\nmetadata: { name: su-heavy }\nspec:\n  scope: su\n"
          + "  on: { event: data.row.changed, table: connector.v_suitem }\n  when: [ \"weight>50\" ]\n"
          + "  emit: { type: decision.su-heavy, message: \"{sku}\", key: sku }\n', 'su', 'connector.v_suitem', "
          + "'decision.su-heavy')");
    }
    try {
      RowWatchFixture.observeAll(adminDs);
      apply(MANIFEST).then().statusCode(200);
      assertThat(baselineCause()).as("the same units: the baseline stays").isEqualTo("test");
      apply(MANIFEST.replace("units: { weight: lb, temperature: °F }", "units: { weight: lbs, temperature: °F }"))
          .then().statusCode(200);
      assertThat(baselineCause()).as("another name of the same unit: no value moved").isEqualTo("test");
      apply(MANIFEST.replace("units: { weight: lb, temperature: °F }", "units: { weight: g, temperature: °F }"))
          .then().log().ifValidationFails().statusCode(200);
      assertThat(baselineCause()).isEqualTo("the Entity's source units changed");
    } finally {
      try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
        st.execute("DELETE FROM core.process_manifest WHERE tenant_id = 1 AND name = 'su-heavy'");
      }
    }
  }

  /**
   * #2541: a row Process comparing a column held in the tenant's own unit records it in its owner's units. The Entity
   * applied again with another name of that unit — sac, sacs — moves no threshold: no 409, the Process kept.
   */
  @Test
  void aProcessComparingAColumnInTheTenantsOwnUnitKeepsItsThresholdsUnderAnotherName() throws Exception {
    String depot = "apiVersion: apps.lumnik.io/v1\nkind: Units\nmetadata: { name: depot }\nspec:\n"
        + "  units:\n    sac: { is: 25 kg, aliases: [sacs] }\n";
    try {
      units.apply(UnitsManifestParser.INSTANCE.parse(depot), depot, 1, null);
      apply(MANIFEST.replace("weight: { unit: kg, prefer: t_su_us }", "weight: { unit: sac, prefer: t_su_us }"))
          .then().log().ifValidationFails().statusCode(200);
      given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(1)).contentType("application/yaml")
          .body("apiVersion: apps.lumnik.io/v1\nkind: Process\nmetadata: { name: su-sacks }\nspec:\n  scope: su\n"
              + "  on: { event: data.row.changed, table: connector.v_suitem }\n  when: [ \"weight>2\" ]\n"
              + "  emit: { type: decision.su-sacks, message: \"{sku}\", key: sku }\n")
          .post("/api/processes/apply").then().log().ifValidationFails().statusCode(200);
      apply(MANIFEST.replace("weight: { unit: kg, prefer: t_su_us }", "weight: { unit: sacs, prefer: t_su_us }"))
          .then().log().ifValidationFails().statusCode(200);
    } finally {
      Jdbc.update(adminDs, "EntitySourceUnitsIT.sacks", "DELETE FROM core.process_manifest WHERE tenant_id = 1 AND "
          + "name = 'su-sacks'", ps -> {});
      Jdbc.update(adminDs, "EntitySourceUnitsIT.sacks", "DELETE FROM core.units_manifest WHERE owner_tenant_id = 1",
          ps -> {});
    }
  }

  private String baselineCause() throws Exception {
    try (Connection c = adminDs.getConnection(); Statement st = c.createStatement();
         ResultSet rs = st.executeQuery("SELECT baseline_cause FROM core.process_row_watch w JOIN core.process_manifest m "
             + "ON m.id = w.process_id WHERE m.tenant_id = 1 AND m.name = 'su-heavy'")) {
      assertThat(rs.next()).isTrue();
      return rs.getString(1);
    }
  }

  /** #2488: a canonical column named as a slot of {@code _units} is the Entity's: the slots take another name. */
  @Test
  void aCanonicalColumnNamedLikeAUnitsSlotIsHeld() throws Exception {
    apply("""
        kind: Entity
        name: SuSlot
        match: [sku]
        scopes: [su]
        columns:
          temperature: { unit: °C }
        sources:
          - table: t_su_sensor
            map: { sku: sku, t: temperature, u: temperature_unit }
            units: { temperature: "{temperature_unit}" }
          - table: t_su_eu
            map: { sku: sku, kg: _u0 }
        """).then().log().ifValidationFails().statusCode(200);
    try (Connection c = adminDs.getConnection(); Statement st = c.createStatement();
         ResultSet rs = st.executeQuery("SELECT sku, _u0::text, temperature::text, _units::text FROM connector.v_suslot "
             + "WHERE sku IN ('B', 'E') ORDER BY sku")) {
      assertThat(rs.next()).isTrue();
      assertThat(rs.getString(2)).isEqualTo("2");
      assertThat(rs.next()).isTrue();
      assertThat(rs.getString(4)).isEqualTo("{\"temperature\": [\"KG\"]}");
    }
  }

  /**
   * #2482 review: a unit column a source writes as a number is read as its text — a code converts into no unit, so the
   * value is NULL and named, never an SQL error at apply.
   */
  @Test
  void aUnitColumnWrittenAsANumberIsReadAsItsText() throws Exception {
    try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
      st.execute("DROP VIEW IF EXISTS connector.\"v_sucode\"");
      st.execute("DROP TABLE IF EXISTS connector.t_su_code");
      st.execute("CREATE TABLE connector.t_su_code (tenant_id bigint NOT NULL, sku text, t numeric, code int8)");
      st.execute("DO $$ BEGIN GRANT SELECT ON connector.t_su_code TO lumnik_app; GRANT SELECT ON connector.t_su_code"
          + " TO lumnik_readonly; EXCEPTION WHEN OTHERS THEN NULL; END $$");
      st.execute("INSERT INTO connector.t_su_code VALUES (1, 'G', 5, 2)");
      st.execute("DELETE FROM connector.entity_manifest WHERE name = 'sucode'");
    }
    RegisteredTables.register(adminDs, 1L, "t_su_code");
    apply("""
        kind: Entity
        name: SuCode
        match: [sku]
        scopes: [su]
        columns:
          temperature: { unit: °C }
        sources:
          - table: t_su_code
            map: { sku: sku, t: temperature, code: temperature_code }
            units: { temperature: "{temperature_code}" }
        """).then().log().ifValidationFails().statusCode(200);
    try (Connection c = adminDs.getConnection(); Statement st = c.createStatement();
         ResultSet rs = st.executeQuery("SELECT temperature::text, _units::text FROM connector.v_sucode")) {
      assertThat(rs.next()).isTrue();
      assertThat(rs.getString(1)).isNull();
      assertThat(rs.getString(2)).isEqualTo("{\"temperature\": [\"2\"]}");
    }
  }

  /**
   * #2483: a Process comparing two columns of known, different units is refused — the hub converts no condition, so the
   * numbers would be compared as they are.
   */
  @Test
  void aProcessComparingTwoKnownUnitsIsRefused() {
    given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(1)).contentType("application/yaml")
        .body("apiVersion: apps.lumnik.io/v1\nkind: Process\nmetadata: { name: su-hot }\nspec:\n  scope: su\n"
            + "  on: { event: data.row.changed, table: connector.v_suitem }\n  when: [ \"weight>{temperature}\" ]\n"
            + "  emit: { type: decision.su-hot, message: \"hot\" }\n")
        .post("/api/processes/apply").then().statusCode(400)
        .body("error", containsString("when: 'weight>{temperature}' compares weight (kg) with temperature (°C); the hub "
            + "converts no condition: compare two columns of one unit"));
  }

  @Test
  void theViewHoldsAConvertedColumnAsADecimal() throws Exception {
    try (Connection c = adminDs.getConnection()) {
      assertThat(EntityViewCompiler.viewColumnTypes(c, "SuItem"))
          .containsEntry("weight", "numeric").containsEntry("temperature", "numeric");   // temp_f is int8
    }
  }

  @Test
  void aSourceDeclaringTheUnitOfAText_isRefusedAndNothingIsStored() {
    String text = MANIFEST.replace("  - table: t_su_eu\n    map: { sku: sku, kg: weight, temp: temperature }",
        "  - table: t_su_text\n    map: { sku: sku, w: weight }\n    units: { weight: kg }");
    assertThat(text).as("the replaced source").contains("t_su_text");
    apply(text).then().statusCode(400).body("error", containsString(
        "source 't_su_text', units.weight: its column 'w' is not a number — only a number converts"));
  }

  /**
   * #2540: a tenant's own units, in its Entities' views. A barrel source declares tonneau; a cellar source writes its unit
   * per row (tonneau, its alias, or L); a cask Entity holds its column in tonneau from litres. Another tenant naming
   * tonneau is refused: those units are its owner's only.
   */
  @Test
  void aTenantsOwnUnitsConvertDeclaredAndPerRow() throws Exception {
    String cellar = "apiVersion: apps.lumnik.io/v1\nkind: Units\nmetadata: { name: cellar }\nspec:\n"
        + "  units:\n    tonneau: { is: 900 L, aliases: [tonneaux] }\n";
    try {
      units.apply(UnitsManifestParser.INSTANCE.parse(cellar), cellar, 1, null);
      try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
        st.execute("DROP VIEW IF EXISTS connector.\"v_sucellar\", connector.\"v_sucask\"");
        st.execute("DELETE FROM connector.entity_manifest WHERE name IN ('sucellar', 'sucask', 'sucellartwo')");
        TestTables.dropHeld(adminDs, "connector", "t_su_cellar", "t_su_barrels");
        st.execute("CREATE TABLE connector.t_su_cellar (tenant_id bigint NOT NULL, sku text, v numeric, vu text)");
        st.execute("CREATE TABLE connector.t_su_barrels (tenant_id bigint NOT NULL, sku text, v numeric)");
        for (String t : new String[]{"t_su_cellar", "t_su_barrels"})
          st.execute("DO $$ BEGIN GRANT SELECT ON connector." + t + " TO lumnik_app; GRANT SELECT ON connector." + t
              + " TO lumnik_readonly; EXCEPTION WHEN OTHERS THEN NULL; END $$");
        st.execute("INSERT INTO connector.t_su_cellar VALUES (1, 'A', 2, 'tonneau'), (1, 'B', 3, 'L'), (1, 'C', 1, 'tonneaux')");
        st.execute("INSERT INTO connector.t_su_barrels VALUES (1, 'D', 1), (1, 'E', 1800)");
      }
      for (String t : new String[]{"t_su_cellar", "t_su_barrels"}) {
        RegisteredTables.register(adminDs, 1L, t);
        RegisteredTables.register(adminDs, 2L, t);
      }
      apply("""
          kind: Entity
          name: SuCellar
          match: [sku]
          scopes: [su]
          columns:
            volume: { unit: L }
          sources:
            - table: t_su_cellar
              map: { sku: sku, v: volume, vu: volume_unit }
              units: { volume: "{volume_unit}" }
            - table: t_su_barrels
              map: { sku: sku, v: volume }
              units: { volume: tonneau }
          """).then().log().ifValidationFails().statusCode(200);
      assertThat(volumes("v_sucellar")).containsEntry("A", "1800").containsEntry("B", "3").containsEntry("C", "900")
          .containsEntry("D", "900").containsEntry("E", "1620000");
      apply("""
          kind: Entity
          name: SuCask
          match: [sku]
          scopes: [su]
          columns:
            volume: { unit: tonneaux }
          sources:
            - table: t_su_barrels
              map: { sku: sku, v: volume }
              units: { volume: L }
          """).then().log().ifValidationFails().statusCode(200);
      assertThat(volumes("v_sucask")).containsEntry("E", "2");   // 1800 L
      assertThat(volumes("v_sucask").get("D")).startsWith("0.00111111");   // 1 L

      given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(2)).contentType("application/yaml; charset=UTF-8")
          .body("kind: Entity\nname: SuCellarTwo\nmatch: [sku]\nscopes: [su]\ncolumns:\n  volume: { unit: L }\n"
              + "sources:\n  - table: t_su_barrels\n    map: { sku: sku, v: volume }\n    units: { volume: tonneau }\n")
          .post("/api/entities/apply").then().statusCode(400)
          .body("error", equalTo("source 't_su_barrels', units.volume: the hub does not convert tonneau into L"));
    } finally {
      Jdbc.update(adminDs, "EntitySourceUnitsIT.cellar", "DELETE FROM connector.entity_manifest WHERE name IN "
          + "('sucellar', 'sucask', 'sucellartwo')", ps -> {});
      Jdbc.update(adminDs, "EntitySourceUnitsIT.cellar", "DELETE FROM core.units_manifest WHERE owner_tenant_id = 1",
          ps -> {});
    }
  }

  private static final String CELLAR = "apiVersion: apps.lumnik.io/v1\nkind: Units\nmetadata: { name: cellar }\nspec:\n"
      + "  units:\n    tonneau: { is: 900 L }\n";

  /** SuLate, in L, reading its unit per row: X wrote tonneau, which tenant 1 has not named yet; Y wrote L. */
  private void lateEntity() throws Exception {
    try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
      st.execute("DROP VIEW IF EXISTS connector.su_late_watch");
      st.execute("DROP VIEW IF EXISTS connector.\"v_sulate\"");
      st.execute("DELETE FROM connector.entity_manifest WHERE name = 'sulate'");
      TestTables.dropHeld(adminDs, "connector", "t_su_late");
      st.execute("CREATE TABLE connector.t_su_late (tenant_id bigint NOT NULL, sku text, v numeric, vu text)");
      st.execute("DO $$ BEGIN GRANT SELECT ON connector.t_su_late TO lumnik_app; GRANT SELECT ON connector.t_su_late"
          + " TO lumnik_readonly; EXCEPTION WHEN OTHERS THEN NULL; END $$");
      st.execute("INSERT INTO connector.t_su_late VALUES (1, 'X', 2, 'tonneau'), (1, 'Y', 3, 'L')");
    }
    RegisteredTables.register(adminDs, 1L, "t_su_late");
    apply("""
        kind: Entity
        name: SuLate
        match: [sku]
        scopes: [su]
        columns:
          volume: { unit: L }
        sources:
          - table: t_su_late
            map: { sku: sku, v: volume, vu: volume_unit }
            units: { volume: "{volume_unit}" }
        """).then().log().ifValidationFails().statusCode(200);
  }

  private void noLate() {
    Jdbc.update(adminDs, "EntitySourceUnitsIT.late", "DROP VIEW IF EXISTS connector.su_late_watch", ps -> {});
    Jdbc.update(adminDs, "EntitySourceUnitsIT.late", "DELETE FROM connector.entity_manifest WHERE name = 'sulate'",
        ps -> {});
    Jdbc.update(adminDs, "EntitySourceUnitsIT.late", "DELETE FROM core.units_manifest WHERE owner_tenant_id = 1",
        ps -> {});
  }

  /**
   * #2545 review: a unit the tenant names after a row wrote it. The view read it per row as none — NULL, named in
   * _units — and reads it from the kind: Units apply on, the Entity never applied again; a view built on it stays.
   */
  @Test
  void aUnitNamedAfterARowWroteItIsReadFromItsApply() throws Exception {
    try {
      lateEntity();
      Jdbc.update(adminDs, "EntitySourceUnitsIT.watch", "CREATE VIEW connector.su_late_watch AS SELECT sku, volume "
          + "FROM connector.v_sulate", ps -> {});
      assertThat(volumes("v_sulate")).containsEntry("X", null).containsEntry("Y", "3");
      assertThat(lateUnits()).contains("tonneau");   // named: a unit it read as none

      units.apply(UnitsManifestParser.INSTANCE.parse(CELLAR), CELLAR, 1, null);

      assertThat(volumes("v_sulate")).containsEntry("X", "1800").containsEntry("Y", "3");
      assertThat(volumes("su_late_watch")).containsEntry("X", "1800");
      assertThat(lateUnits()).doesNotContain("tonneau");
    } finally {
      noLate();
    }
  }

  /**
   * #2545 review: the views a kind: Units apply replaces are taken in the hub's one lock order — the metric-join graph,
   * then the Entities' definitions — as a metric's apply takes them. Held by another, the graph is waited for with no
   * Entity's lock taken: a metric's apply holding it, and waiting for the Entity, never waits on the Units apply.
   */
  @Test
  void aUnitsApplyTakesTheGraphBeforeAnyEntitysDefinition() throws Exception {
    try {
      lateEntity();
      CompletableFuture<Long> applying;
      try (Connection holder = adminDs.getConnection()) {
        holder.setAutoCommit(false);
        MetricJoiners.lockGraph(holder);   // as a metric's apply holds it
        applying = CompletableFuture.supplyAsync(() -> units.apply(UnitsManifestParser.INSTANCE.parse(CELLAR), CELLAR, 1,
            null), TestThreads.OWN);
        LockWaits.awaitAdvisoryWaiters(adminDs, "metric_join_graph", 1);
        assertThat(LockWaits.advisoryHeld(adminDs, EntityDefinitionLock.key("SuLate"), "ExclusiveLock"))
            .as("no Entity's definition held while the graph is waited for").isZero();
        holder.rollback();
      }
      applying.get(30, TimeUnit.SECONDS);
      assertThat(volumes("v_sulate")).containsEntry("X", "1800");
    } finally {
      noLate();
    }
  }

  /**
   * #2545 review: the manifests a Units apply replaces the views of are read again once locked. SuLate, selected, is
   * deleted while the apply waits for the graph: its view is gone, and stays gone — never rebuilt from what was read.
   */
  @Test
  void anEntityDeletedWhileAUnitsApplyWaitsIsNotRebuilt() throws Exception {
    try {
      lateEntity();
      CompletableFuture<Long> applying;
      try (Connection holder = adminDs.getConnection()) {
        holder.setAutoCommit(false);
        MetricJoiners.lockGraph(holder);
        applying = CompletableFuture.supplyAsync(() -> units.apply(UnitsManifestParser.INSTANCE.parse(CELLAR), CELLAR, 1,
            null), TestThreads.OWN);
        LockWaits.awaitAdvisoryWaiters(adminDs, "metric_join_graph", 1);   // SuLate selected, its lock not yet taken
        assertThat(compiler.deleteReporting(1L, "SuLate", null)).isPresent();
        holder.rollback();
      }
      applying.get(30, TimeUnit.SECONDS);
      assertThat(Jdbc.exists(adminDs, "EntitySourceUnitsIT.view", "SELECT 1 FROM pg_views WHERE schemaname = 'connector' "
          + "AND viewname = 'v_sulate'", ps -> {})).as("the deleted Entity's view, never rebuilt").isFalse();
    } finally {
      noLate();
    }
  }

  /**
   * #2545 review: an Entity made per-row while a Units apply is in flight — absent from what the apply replaces —
   * waits for its turn and compiles in the units it committed: its row in tonneau converts.
   */
  @Test
  void anEntityMadePerRowDuringAUnitsApplyReadsItsUnits() throws Exception {
    String fixed = """
        kind: Entity
        name: SuNew
        match: [sku]
        scopes: [su]
        columns:
          volume: { unit: L }
        sources:
          - table: t_su_late
            map: { sku: sku, v: volume }
        """;
    String perRow = fixed.replace("map: { sku: sku, v: volume }",
        "map: { sku: sku, v: volume, vu: volume_unit }\n    units: { volume: \"{volume_unit}\" }");
    try {
      lateEntity();   // per-row: the Units apply has a view to replace, and waits for the graph
      Jdbc.update(adminDs, "EntitySourceUnitsIT.new", "DELETE FROM connector.entity_manifest WHERE name = 'sunew'", ps -> {});
      apply(fixed).then().log().ifValidationFails().statusCode(200);
      CompletableFuture<Long> applying;
      CompletableFuture<Integer> madePerRow;
      try (Connection holder = adminDs.getConnection()) {
        holder.setAutoCommit(false);
        MetricJoiners.lockGraph(holder);
        applying = CompletableFuture.supplyAsync(() -> units.apply(UnitsManifestParser.INSTANCE.parse(CELLAR), CELLAR, 1,
            null), TestThreads.OWN);
        LockWaits.awaitAdvisoryWaiters(adminDs, "metric_join_graph", 1);
        madePerRow = CompletableFuture.supplyAsync(() -> apply(perRow).then().extract().statusCode(), TestThreads.OWN);
        LockWaits.awaitAdvisoryWaiters(adminDs, "core.units_manifest:1", 1);   // the Entity's apply waits for the turn
        holder.rollback();
      }
      applying.get(30, TimeUnit.SECONDS);
      assertThat(madePerRow.get(30, TimeUnit.SECONDS)).isEqualTo(200);
      assertThat(volumes("v_sunew")).containsEntry("X", "1800");
    } finally {
      Jdbc.update(adminDs, "EntitySourceUnitsIT.new", "DROP VIEW IF EXISTS connector.v_sunew", ps -> {});
      Jdbc.update(adminDs, "EntitySourceUnitsIT.new", "DELETE FROM connector.entity_manifest WHERE name = 'sunew'", ps -> {});
      noLate();
    }
  }

  /** Row X's _units of v_sulate, as text: the units it read as none. */
  private String lateUnits() throws Exception {
    try (Connection c = adminDs.getConnection(); Statement st = c.createStatement();
         ResultSet rs = st.executeQuery("SELECT coalesce(_units::text, '') FROM connector.v_sulate WHERE sku = 'X'")) {
      rs.next();
      return rs.getString(1);
    }
  }

  /** sku → volume, as text, of {@code view}. */
  private Map<String, String> volumes(String view) throws Exception {
    Map<String, String> volumes = new LinkedHashMap<>();
    try (Connection c = adminDs.getConnection(); Statement st = c.createStatement();
         ResultSet rs = st.executeQuery("SELECT sku, volume::text FROM connector." + view + " ORDER BY sku")) {
      while (rs.next()) volumes.put(rs.getString(1), rs.getString(2));
    }
    return volumes;
  }
}
