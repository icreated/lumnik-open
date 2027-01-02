package io.lumnik.hub.process;

import io.agroal.api.AgroalDataSource;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.api.ScopeGuardedUpsert;
import io.lumnik.hub.entity.EntityRegistry;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityDefinitionLock;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.ProcessColumnGoneException;
import io.lumnik.hub.entity.ProcessRollUnfitException;
import io.lumnik.hub.metric.MetricDefinitionLock;
import io.lumnik.hub.metric.MetricManifestParser;
import io.lumnik.hub.metric.MetricMaterializer;
import io.lumnik.hub.metric.MetricRefreshStore;
import io.lumnik.hub.metric.MetricStore;
import io.lumnik.hub.metric.MetricViewCompiler;
import io.lumnik.hub.metric.MetricViewCompiler.MetricApplyResult;
import io.lumnik.hub.ask.SchemaCardStore;
import io.lumnik.hub.testsupport.EntityFormulaFixture;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.LockWaits;
import io.lumnik.hub.testsupport.MetricBuilds;
import io.lumnik.hub.testsupport.RegisteredTables;
import io.lumnik.hub.testsupport.TestTables;
import io.lumnik.hub.testsupport.TestThreads;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;

@QuarkusTest
class ProcessApplyResourceIT {

    @Inject SchemaCardStore store;
    @Inject EntityRegistry entities;
    @Inject EntityViewCompiler entityViews;
    @Inject MetricViewCompiler metrics;
    @Inject MatchIndexes matchIndexes;
    @Inject RowBaseline baseline;
    @Inject MetricStore metricStore;
    @Inject MetricRefreshStore refreshes;
    @Inject MetricMaterializer materializer;

    @Inject
    @DataSource("admin")
    AgroalDataSource adminDs;

    private void exec(String sql) {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
            st.execute(sql);
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    /** A two-source fusion whose view lands in the card beside the raw table it is built from. */
    private static final String ENTITY_YAML = """
        kind: Entity
        name: ProcFused
        match: [code]
        scopes: [procdesk]
        sources:
          - table: t_proc_demo
            map: { code: code, segment: segment }
          - table: t_proc_crm
            map: { code: code, segment: segment }
        """;

    @BeforeEach
    void seed() {
        exec("DELETE FROM core.process_manifest WHERE tenant_id = 1");
        exec("DELETE FROM connector.entity_manifest WHERE name = 'procfused'");
        entities.remove("procfused");   // an earlier test may have cached another definition under this name
        // Being in the card is not enough — the trigger table must be one a row writer fills.
        // t_proc_demo is a DynamicTableWriter target; ext_proc_hybrid is a HybridJsonbWriter one,
        // registered under the `hybrid:` marker — both stage data.row.changed.
        exec("DELETE FROM connector.dynamic_table WHERE tenant_id = 1 "
            + "AND mapping_id IN ('proc-demo', 'proc-crm', 'hybrid:ext.proc_hybrid')");
        exec("INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, schema_inferred) "
            + "VALUES (1, 'proc-demo', 'connector', 't_proc_demo', '{}'::jsonb)");
        exec("INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, schema_inferred) "
            + "VALUES (1, 'hybrid:ext.proc_hybrid', 'ext', 'proc_hybrid', '{}'::jsonb)");
        try (Connection c = adminDs.getConnection();
             var ps = c.prepareStatement(
                 "INSERT INTO connector.entity_manifest (name, yaml_text) VALUES (?, ?)")) {
            ps.setString(1, "procfused");
            ps.setString(2, ENTITY_YAML);
            ps.executeUpdate();
        } catch (Exception e) { throw new RuntimeException(e); }
        // No preload: the apply door goes through EntityRegistry.findReloadingIfMissing, the very
        // path that must see a manifest a second hub instance wrote.

        List<SchemaCard.Column> cols = List.of(
            new SchemaCard.Column("code", "text", "Code"),
            new SchemaCard.Column("segment", "text", "Segment", "Commercial segment.", null,
                    List.of("GOLD", "SILVER")));
        store.save(1L, "registry", new SchemaCard("procdesk", List.of(
            new SchemaCard.Table("connector.t_proc_demo", "Demo", cols),
            // The fused view is advertised beside the raw table — EntitySchemaBuilder puts it there.
            new SchemaCard.Table("connector.v_procfused", "ProcFused", cols),
            // …and so is the hybrid target — RegistrySchemaBuilder reads every dynamic_table row.
            new SchemaCard.Table("ext.proc_hybrid", "Hybrid", cols))));
    }

    private static final String MANIFEST = """
        apiVersion: apps.lumnik.io/v1
        kind: Process
        metadata: { name: gold-arrive }
        spec:
          scope: procdesk
          on: { event: data.row.changed, table: connector.t_proc_demo }
          when: [ segment=GOLD ]
          emit: { type: decision.gold-arrive, message: "GOLD!" }
        """;

    /**
     * #2212 review: a Process that watched a metric and is applied again on a table leaves no watch behind; one
     * applied on the metric again later starts from a fresh baseline, never from the rows of before.
     */
    @Test
    void applying_on_a_table_drops_a_metric_watch() throws Exception {
        given().config(YamlBody.CONFIG).header("X-Tenant-Id", "1").contentType("application/yaml").body(MANIFEST)
        .when().post("/api/processes/apply").then().statusCode(200);
        exec("INSERT INTO core.process_watch (process_id, tenant_id, state, fingerprint) SELECT id, 1, 'UNKNOWN', '{}' "
            + "FROM core.process_manifest WHERE tenant_id = 1 AND name = 'gold-arrive'");
        given().config(YamlBody.CONFIG).header("X-Tenant-Id", "1").contentType("application/yaml").body(MANIFEST)
        .when().post("/api/processes/apply").then().statusCode(200);
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT count(*) FROM core.process_watch w JOIN "
                 + "core.process_manifest m ON m.id = w.process_id WHERE m.tenant_id = 1 AND m.name = 'gold-arrive'")) {
            rs.next();
            Assertions.assertEquals(0, rs.getLong(1));
        }
    }

    /** #2304: a row Process that reads no window refuses a declared roll, and nothing is stored. */
    /** #2889: an apply leaves the switch as it is, and says so — "applied, emits" read as "on". */
    @Test
    void applying_a_disabled_process_says_that_it_is_still_disabled() {
        applyGold(MANIFEST).body("warnings", not(hasItem(containsString("still disabled"))));
        enable("gold-arrive", false).statusCode(200);
        for (String yaml : List.of(MANIFEST, MANIFEST + "# changed\n")) {
            applyGold(yaml).body("warnings", hasItem("still disabled, as it was before this apply: lm process enable gold-arrive turns it on"));
            given().header("X-Tenant-Id", "1").when().get("/api/processes").then()
                .body("find { it.name == 'gold-arrive' }.enabled", is(false));
        }
        enable("gold-arrive", true).statusCode(200);
        applyGold(MANIFEST).body("warnings", not(hasItem(containsString("still disabled"))));
    }

    private ValidatableResponse applyGold(String yaml) {
        return given().config(YamlBody.CONFIG).header("X-Tenant-Id", "1").contentType("application/yaml").body(yaml)
            .when().post("/api/processes/apply").then().statusCode(200);
    }

    @Test
    void aRowProcessReadingNoWindowRefusesRoll() {
        given().config(YamlBody.CONFIG).header("X-Tenant-Id", "1").contentType("application/yaml")
            .body(MANIFEST.replace("  when:", "  roll: rearm\n  when:")).when().post("/api/processes/apply")
            .then().statusCode(400)
            .body("error", is(MetricProcessFit.ROLL_DOES_NOTHING));
        given().header("X-Tenant-Id", "1").when().get("/api/processes").then().statusCode(200)
            .body("name", not(hasItem("gold-arrive")));
    }

    private static final String RAW_INVOICES = """
        kind: Entity
        name: PraFacture
        scopes: [credit]
        match: [facture]
        sources:
          - table: t_pra_factures
            map: { facture: facture, client: client, solde: solde, echeance: echeance }
        """;

    private static final String RAW_METRIC = """
        apiVersion: apps.lumnik.io/v1
        kind: Metric
        metadata:
          name: pra_echu
        spec:
          scope: credit
          title: Echu
          source:
            entity: PraFacture
          materialize: true
          by: [client]
          measures:
            echu: { sum: solde, unit: EUR }
          periods:
            trimestre:
              on: echeance
              period: quarter
              compare: to_date
              measures: [echu]
        """;

    private static final String RAW_ORDERS = """
        kind: Entity
        name: PraLecture
        scopes: [credit]
        match: [commande]
        sources:
          - table: t_pra_commandes
            map: { commande: commande, client: client, montant: montant }
        joins:
          - metric: pra_echu
            on: { client: client }
            map: { echu: echu, trimestre_echu_current: echu_trim, trimestre_echu_previous: echu_trim_prec,
                   trimestre_days: jours_trim }
        formulas:
          croissance_ca: { formula: "round((echu_trim - echu_trim_prec) / echu_trim_prec * 100, 1)", unit: "%" }
        """;

    private static final String WINDOW_PROCESS = """
        apiVersion: apps.lumnik.io/v1
        kind: Process
        metadata: { name: pra-window }
        spec:
          scope: credit
          on: { event: data.row.changed, table: connector.v_pralecture }
          when: [ "echu > 100" ]
          emit: { type: decision.pra-window, message: "{commande}", key: commande }
        """;

    /** A periods metric, the Entity joining its window and an Entity formula over it, both applied as tenant 1. */
    private void aWindowedEntity() throws Exception {
        aWindowedEntity(1L);
    }

    /**
     * {@link #aWindowedEntity()} applied as {@code tenant} — from the hub's own, every manifest is shared — with the card
     * of tenant 1 and of {@code tenant}.
     */
    private void aWindowedEntity(long tenant) throws Exception {
        cleanWindowed();
        EntitySourceTableFixture.create(adminDs, tenant, "t_pra_factures", "v_prafacture", "facture", "client",
            "solde numeric", "echeance date");
        EntitySourceTableFixture.create(adminDs, tenant, "t_pra_commandes", "v_pralecture", "commande", "client",
            "montant numeric");
        RegisteredTables.register(adminDs, tenant, "t_pra_factures");
        RegisteredTables.register(adminDs, tenant, "t_pra_commandes");
        entityViews.apply(new EntityManifestParser().parse(RAW_INVOICES), RAW_INVOICES, null, tenant);
        Assertions.assertInstanceOf(MetricApplyResult.Applied.class,
            metrics.apply(MetricManifestParser.INSTANCE.parse(RAW_METRIC), RAW_METRIC, null, tenant));
        entityViews.apply(new EntityManifestParser().parse(RAW_ORDERS), RAW_ORDERS, null, tenant);
        // every index a door would build, built now: no build in the background outlives the test's DROP
        matchIndexes.ensureAll(matchIndexes.storedEntity(tenant, "connector.v_pralecture").orElseThrow());
        List<SchemaCard.Column> columns = new ArrayList<>(List.of(new SchemaCard.Column("commande", "text", "Order"),
            new SchemaCard.Column("client", "text", "Customer")));
        for (String number : List.of("montant", "echu", "echu_trim", "echu_trim_prec", "jours_trim", "croissance_ca"))
            columns.add(new SchemaCard.Column(number, "numeric", number));
        for (long reader : new TreeSet<>(List.of(1L, tenant)))
            store.save(reader, "registry", new SchemaCard("credit",
                List.of(new SchemaCard.Table("connector.v_pralecture", "PraLecture", columns))));
    }

    @AfterEach
    void cleanWindowed() {
        long hub = DeploymentTenancy.HUBADMIN_TENANT;
        exec("DELETE FROM core.process_manifest WHERE tenant_id = " + hub + " AND name = 'pra-hub'");
        exec("DELETE FROM core.process_manifest WHERE tenant_id = 2 AND name = 'pra-other'");
        exec("DROP VIEW IF EXISTS connector.v_pralecture");
        exec("DELETE FROM connector.entity_manifest WHERE name = 'pralecture'");
        entities.remove("pralecture");   // a door's apply put it in this node's registry
        MetricBuilds.drop(adminDs, "pra_echu");
        store.delete(1L, "credit");
        store.delete(hub, "credit");
        exec("DROP VIEW IF EXISTS connector.v_prafacture");
        exec("DELETE FROM connector.entity_manifest WHERE name = 'prafacture'");
        TestTables.dropHeld(adminDs, "connector", "t_pra_factures", "t_pra_commandes");
        exec("DELETE FROM connector.dynamic_table WHERE table_name IN ('t_pra_factures', 't_pra_commandes')");
        exec("DELETE FROM connector.connector WHERE id = '" + CREDIT_WRITER + "'");
        store.delete(1L, "audit");
    }

    private static String rowWindowRequired(String column) {
        return "spec.roll is required: the Process reads " + column + ", joined from the periods entry trimestre of "
            + "pra_echu; declare roll: rearm (a new period starts every subject outside) or roll: continue (the state "
            + "crosses the period)";
    }

    private ValidatableResponse applyWindow(String yaml) {
        return given().config(YamlBody.CONFIG).header("X-Tenant-Id", "1").contentType("application/yaml").body(yaml)
            .when().post("/api/processes/apply").then();
    }

    private long storedWindowProcesses() {
        return Jdbc.queryOne(adminDs, "ProcessApplyResourceIT.stored", "SELECT count(*) FROM core.process_manifest "
            + "WHERE tenant_id = 1 AND name = 'pra-window'", ps -> {}, rs -> rs.getLong(1)).orElseThrow();
    }

    @Test
    void aWindowInTheConditionRequiresRoll() throws Exception {
        aWindowedEntity();
        applyWindow(WINDOW_PROCESS.replace("echu > 100", "echu_trim > 100")).statusCode(400)
            .body("error", is(rowWindowRequired("echu_trim")));
        Assertions.assertEquals(0, storedWindowProcesses(), "nothing stored");
    }

    @Test
    void aWindowInTheMessageRequiresRoll() throws Exception {
        aWindowedEntity();
        applyWindow(WINDOW_PROCESS.replace("{commande}", "{commande} {jours_trim}")).statusCode(400)
            .body("error", is(rowWindowRequired("jours_trim")));
        Assertions.assertEquals(0, storedWindowProcesses(), "nothing stored");
    }

    @Test
    void aWindowInTheFieldsRequiresRoll() throws Exception {
        aWindowedEntity();
        applyWindow(WINDOW_PROCESS.replace("key: commande }", "key: commande, fields: [echu_trim_prec] }"))
            .statusCode(400).body("error", is(rowWindowRequired("echu_trim_prec")));
        Assertions.assertEquals(0, storedWindowProcesses(), "nothing stored");
    }

    @Test
    void aFormulaOverAWindowIsAPeriodicRead() throws Exception {
        aWindowedEntity();
        applyWindow(WINDOW_PROCESS.replace("echu > 100", "croissance_ca < -20")).statusCode(400)
            .body("error", is(rowWindowRequired("echu_trim")));
        Assertions.assertEquals(0, storedWindowProcesses(), "nothing stored");
    }

    @Test
    void aPlainJoinedFigureNeedsNoRoll() throws Exception {
        aWindowedEntity();
        applyWindow(WINDOW_PROCESS).statusCode(200);
        applyWindow(WINDOW_PROCESS.replace("  when:", "  roll: continue\n  when:")).statusCode(400)
            .body("error", is(MetricProcessFit.ROLL_DOES_NOTHING));
    }

    @Test
    void aRowProcessWithRollIsStored() throws Exception {
        aWindowedEntity();
        String periodic = WINDOW_PROCESS.replace("echu > 100", "croissance_ca < -20");
        applyWindow(periodic.replace("  when:", "  roll: rearm\n  when:")).statusCode(200);
        String fingerprint = watchFingerprint();
        Assertions.assertNotNull(fingerprint);
        Assertions.assertTrue(Jdbc.queryOne(adminDs, "ProcessApplyResourceIT.yaml", "SELECT yaml_text FROM "
            + "core.process_manifest WHERE tenant_id = 1 AND name = 'pra-window'", ps -> {}, rs -> rs.getString(1))
            .orElseThrow().contains("roll: rearm"), "the roll is stored with the manifest");
        applyWindow(periodic.replace("  when:", "  roll: continue\n  when:")).statusCode(200);
        Assertions.assertEquals(fingerprint, watchFingerprint(), "roll is never part of the fingerprint");
    }

    private static String unreadableJoin(String path, String column) {
        return path + " reads " + column + ", joined from the metric pra_echu, whose definition this tenant cannot read: "
            + "whether it is a period's window is unknown; apply the metric first";
    }

    @Test
    void aJoinedMetricWithoutADefinitionIsRefused() throws Exception {
        aWindowedEntity();
        exec("DELETE FROM core.metric_manifest WHERE name = 'pra_echu'");
        applyWindow(WINDOW_PROCESS.replace("echu > 100", "echu_trim > 100")).statusCode(400)
            .body("error", is(unreadableJoin("spec.when", "echu_trim")));
        applyWindow(WINDOW_PROCESS.replace("echu > 100", "montant > 100").replace("{commande}", "{commande} {jours_trim}"))
            .statusCode(400).body("error", is(unreadableJoin("spec.emit.message", "jours_trim")));
        applyWindow(WINDOW_PROCESS.replace("echu > 100", "montant > 100")
            .replace("key: commande }", "key: commande, fields: [echu_trim_prec] }"))
            .statusCode(400).body("error", is(unreadableJoin("spec.emit.fields", "echu_trim_prec")));
        applyWindow(WINDOW_PROCESS.replace("echu > 100", "croissance_ca < -20")).statusCode(400)
            .body("error", is(unreadableJoin("spec.when", "echu_trim")));
        Assertions.assertEquals(0, storedWindowProcesses(), "nothing stored");
    }

    @Test
    void anUnreadableJoinNotReadIsIgnored() throws Exception {
        aWindowedEntity();
        exec("DELETE FROM core.metric_manifest WHERE name = 'pra_echu'");
        applyWindow(WINDOW_PROCESS.replace("echu > 100", "montant > 100")).statusCode(200);
    }

    // ── #2301: a table of bands on rows ─

    private static final String BAND_TABLE = """
        apiVersion: apps.lumnik.io/v1
        kind: Process
        metadata: { name: pra-window }
        spec:
          scope: credit
          on: { event: data.row.changed, table: connector.v_pralecture }
          bands:
            - name: palier-2
              when: [ "montant >= 1000", "echu > 100" ]
              message: "{commande} au palier 2"
            - name: palier-1
              when: [ "montant >= 500" ]
              message: "{commande} au palier 1"
              fields: [client]
          default: { name: hors-palier }
          emit: { type: decision.pra-window, key: commande }
        """;

    /** The watch of {@code pra-window}: its phase, its baseline's token and cause. */
    private record WatchRow(String phase, UUID token, String cause) {}

    private WatchRow bandWatch() {
        return Jdbc.queryOne(adminDs, "ProcessApplyResourceIT.bandWatch", "SELECT w.phase, w.baseline_token, "
            + "w.baseline_cause FROM core.process_row_watch w JOIN core.process_manifest m ON m.id = w.process_id "
            + "WHERE m.tenant_id = 1 AND m.name = 'pra-window'", ps -> {},
            rs -> new WatchRow(rs.getString(1), rs.getObject(2, UUID.class), rs.getString(3))).orElseThrow();
    }

    @Test
    void appliesABandTableOnATable() throws Exception {
        aWindowedEntity();
        applyWindow(BAND_TABLE).statusCode(200).body("table", is("connector.v_pralecture"))
            .body("emit", is("decision.pra-window"));
        Assertions.assertEquals(1, storedWindowProcesses());
        Assertions.assertEquals("{\"table\":\"connector.v_pralecture\",\"bands\":["
            + "{\"name\":\"palier-2\",\"condition\":[\"echu > 100\",\"montant >= 1000\"]},"
            + "{\"name\":\"palier-1\",\"condition\":[\"montant >= 500\"]}],\"default\":\"hors-palier\"}", watchFingerprint());
    }

    @Test
    void refusesABandLineOnAMissingColumn() throws Exception {
        aWindowedEntity();
        applyWindow(BAND_TABLE.replace("\"echu > 100\"", "\"ghost > 100\"")).statusCode(400)
            .body("error", is("band palier-2: when: column 'ghost' is not in connector.v_pralecture — fix the column "
                + "name or rediscover the scope"));
        applyWindow(BAND_TABLE.replace("fields: [client]", "fields: [ghost]")).statusCode(400)
            .body("error", is("band palier-1: spec.bands[1].fields names ghost — not a column of connector.v_pralecture"));
        Assertions.assertEquals(0, storedWindowProcesses(), "nothing stored");
    }

    @Test
    void refusesADefaultMessageNamingAMissingColumn() throws Exception {
        aWindowedEntity();
        applyWindow(BAND_TABLE.replace("{ name: hors-palier }", "{ name: hors-palier, message: \"{ghost} sort\" }"))
            .statusCode(400)
            .body("error", is("band hors-palier: message references {ghost} — not a column of connector.v_pralecture"));
        applyWindow(BAND_TABLE.replace("{ name: hors-palier }", "{ name: hors-palier, fields: [ghost] }"))
            .statusCode(400)
            .body("error", is("band hors-palier: spec.default.fields names ghost — not a column of connector.v_pralecture"));
        Assertions.assertEquals(0, storedWindowProcesses(), "nothing stored");
    }

    @Test
    void reapplyingWithOnlyAMessageChangedKeepsTheWatch() throws Exception {
        aWindowedEntity();
        applyWindow(BAND_TABLE).statusCode(200);
        WatchRow before = bandWatch();   // %test takes no baseline, at the door or behind it: the token stays put
        applyWindow(BAND_TABLE.replace("au palier 2", "monte au palier 2").replace("fields: [client]", "fields: [montant]")
            .replace("{ name: hors-palier }", "{ name: hors-palier, message: \"{commande} sort\" }")
            .replace("  emit:", "  descent: decide\n  emit:")).statusCode(200);
        Assertions.assertEquals(before, bandWatch(), "the messages, the fields, the default and descent keep what was seen");
    }

    @Test
    void reapplyingWithTheBandsReorderedTakesABaseline() throws Exception {
        aWindowedEntity();
        applyWindow(BAND_TABLE).statusCode(200);
        WatchRow before = bandWatch();
        String palier2 = """
                - name: palier-2
                  when: [ "montant >= 1000", "echu > 100" ]
                  message: "{commande} au palier 2"
            """;
        String reordered = BAND_TABLE.replace(palier2, "").replace("  default:", palier2 + "  default:");
        Assertions.assertTrue(reordered.indexOf("name: palier-1") < reordered.indexOf("name: palier-2"), reordered);
        applyWindow(reordered).statusCode(200);
        WatchRow after = bandWatch();
        Assertions.assertNotEquals(before.token(), after.token());
        Assertions.assertEquals("the process's table or condition changed", after.cause());
    }

    private String watchFingerprint() {
        return Jdbc.queryOne(adminDs, "ProcessApplyResourceIT.fingerprint", "SELECT w.fingerprint FROM "
            + "core.process_row_watch w JOIN core.process_manifest m ON m.id = w.process_id WHERE m.tenant_id = 1 "
            + "AND m.name = 'pra-window'", ps -> {}, rs -> rs.getString(1)).orElse(null);
    }

    // ── #2304: an Entity's apply never leaves a row Process's roll unfit ─

    /** {@link #RAW_ORDERS} with {@code echu} the current trimestre window, its formula over it. */
    private static final String ORDERS_ECHU_WINDOW = RAW_ORDERS
        .replace("echu: echu, trimestre_echu_current: echu_trim", "trimestre_echu_current: echu")
        .replace("(echu_trim - echu_trim_prec)", "(echu - echu_trim_prec)");

    /** {@link #RAW_ORDERS} with {@code echu_trim} a plain figure: no window joined, no formula. */
    private static final String ORDERS_NO_WINDOW = """
        kind: Entity
        name: PraLecture
        scopes: [credit]
        match: [commande]
        sources:
          - table: t_pra_commandes
            map: { commande: commande, client: client, montant: montant }
        joins:
          - metric: pra_echu
            on: { client: client }
            map: { echu: echu_trim }
        """;

    private static String withDouble(String operand) {
        return RAW_ORDERS + "  echu_x2: { formula: \"" + operand + " * 2\", unit: EUR }\n";
    }

    private static String rollUnfit(String why) {
        return "entity PraLecture would leave the roll of a row process unfit: " + why + " — disable it, apply the "
            + "entity, apply it again with roll (or without it where it reads no column of a periods entry), then "
            + "enable it";
    }

    private static String readsWithoutRoll(String process, String column) {
        return "process " + process + " reads " + column + ", joined from the periods entry trimestre of pra_echu, "
            + "without a roll";
    }

    private ValidatableResponse applyEntity(long tenant, String yaml) {
        return given().config(YamlBody.CONFIG).header("X-Tenant-Id", String.valueOf(tenant))
            .contentType("application/yaml").body(yaml).when().post("/api/entities/apply").then();
    }

    private ValidatableResponse enable(String process, boolean enabled) {
        return given().header("X-Tenant-Id", "1").contentType("application/json")
            .body("{\"enabled\": " + enabled + "}").when().put("/api/processes/" + process + "/enabled").then();
    }

    private String storedOrders() {
        return Jdbc.queryOne(adminDs, "ProcessApplyResourceIT.orders", "SELECT yaml_text FROM connector.entity_manifest "
            + "WHERE name = 'pralecture'", ps -> {}, rs -> rs.getString(1)).orElseThrow();
    }

    private Map<String, String> ordersView() {
        return Jdbc.transaction(adminDs, "ProcessApplyResourceIT.ordersView", c -> {
            return EntityViewCompiler.viewColumnTypes(c, "pralecture");
        });
    }

    @Test
    void anEntityRemappingAColumnToAWindowIsRefusedWhileAProcessReadsItWithoutRoll() throws Exception {
        aWindowedEntity();
        applyWindow(WINDOW_PROCESS).statusCode(200);
        var view = ordersView();
        applyEntity(1L, ORDERS_ECHU_WINDOW).statusCode(409)
            .body("error", is(rollUnfit(readsWithoutRoll("pra-window", "echu"))));
        Assertions.assertEquals(RAW_ORDERS, storedOrders(), "the stored Entity is as it was");
        Assertions.assertEquals(view, ordersView(), "the view is as it was");
    }

    @Test
    void anEntityFormulaRewrittenOverAWindowIsRefusedWhileAProcessReadsItWithoutRoll() throws Exception {
        aWindowedEntity();
        applyEntity(1L, withDouble("echu")).statusCode(200);
        applyWindow(WINDOW_PROCESS.replace("echu > 100", "echu_x2 > 100")).statusCode(200);
        var view = ordersView();
        applyEntity(1L, withDouble("echu_trim")).statusCode(409)
            .body("error", is(rollUnfit(readsWithoutRoll("pra-window", "echu_trim"))));
        Assertions.assertEquals(withDouble("echu"), storedOrders(), "the stored Entity is as it was");
        Assertions.assertEquals(view, ordersView(), "the view is as it was");
    }

    @Test
    void anEntityDroppingTheLastWindowIsRefusedWhileAProcessDeclaresRoll() throws Exception {
        aWindowedEntity();
        applyWindow(WINDOW_PROCESS.replace("echu > 100", "echu_trim > 100").replace("  when:", "  roll: rearm\n  when:"))
            .statusCode(200);
        var view = ordersView();
        applyEntity(1L, ORDERS_NO_WINDOW).statusCode(409)
            .body("error", is(rollUnfit("process pra-window declares a roll and would read no column of a periods "
                + "entry")));
        Assertions.assertEquals(RAW_ORDERS, storedOrders(), "the stored Entity is as it was");
        Assertions.assertEquals(view, ordersView(), "the view is as it was");
    }

    @Test
    void aDisabledProcessDoesNotBlockTheEntityButCannotBeEnabledUntilItFits() throws Exception {
        aWindowedEntity();
        applyWindow(WINDOW_PROCESS).statusCode(200);
        enable("pra-window", false).statusCode(200);
        applyEntity(1L, ORDERS_ECHU_WINDOW).statusCode(200);
        enable("pra-window", true).statusCode(409)
            .body("error", is("process pra-window cannot be enabled until it is applied again: "
                + rowWindowRequired("echu")));
        given().header("X-Tenant-Id", "1").when().get("/api/processes").then()
            .body("find { it.name == 'pra-window' }.enabled", is(false));
        applyWindow(WINDOW_PROCESS.replace("  when:", "  roll: continue\n  when:")).statusCode(200);
        enable("pra-window", true).statusCode(200);
    }

    @Test
    void anEntityReappliedUnchangedIsNotRefused() throws Exception {
        aWindowedEntity();
        applyWindow(WINDOW_PROCESS.replace("echu > 100", "croissance_ca < -20").replace("  when:", "  roll: rearm\n  when:"))
            .statusCode(200);
        applyEntity(1L, RAW_ORDERS).statusCode(200);
    }

    /**
     * The windowed Entity shared — applied from the hub's own tenant, read by every tenant — with tenant 1's
     * {@code pra-window} on it, reading {@code echu} without a roll.
     */
    private long aSharedEntityWatchedByTenant1() throws Exception {
        long hub = DeploymentTenancy.HUBADMIN_TENANT;
        aWindowedEntity(hub);
        RegisteredTables.register(adminDs, 1L, "t_pra_factures");
        RegisteredTables.register(adminDs, 1L, "t_pra_commandes");
        applyWindow(WINDOW_PROCESS).statusCode(200);
        return hub;
    }

    /** Tenant 1's {@code pra-window} as {@code lm process list} shows it to tenant 1. */
    private ValidatableResponse listedPraWindow() {
        return given().header("X-Tenant-Id", "1").when().get("/api/processes").then().statusCode(200);
    }

    /**
     * On a shared Entity, only the caller's own Process refuses the apply, named; another tenant's is neither named
     * nor touched: nothing is applied.
     */
    @Test
    void aSharedEntityIsRefusedForTheHubsOwnProcessAndNamesNoOtherTenant() throws Exception {
        long hub = aSharedEntityWatchedByTenant1();
        given().config(YamlBody.CONFIG).header("X-Tenant-Id", String.valueOf(hub)).contentType("application/yaml")
            .body(WINDOW_PROCESS.replace("pra-window", "pra-hub")).when().post("/api/processes/apply").then()
            .statusCode(200);
        applyEntity(hub, ORDERS_ECHU_WINDOW).statusCode(409)
            .body("error", is(rollUnfit(readsWithoutRoll("pra-hub", "echu"))))
            .body("error", not(containsString("pra-window")));
        listedPraWindow().body("find { it.name == 'pra-window' }.enabled", is(true))
            .body("find { it.name == 'pra-window' }.reason", nullValue());
    }

    /**
     * Ruling 22: another tenant's Process never vetoes a shared Entity. One the definition leaves unfit is disabled in
     * the apply, with why, where its tenant reads it; the hub's answer counts it and names nothing of it. Applied again
     * with a roll, it is enabled and runs.
     */
    @Test
    void aSharedEntityAppliedByTheHubDisablesAnotherTenantsUnfitProcess() throws Exception {
        long hub = aSharedEntityWatchedByTenant1();
        Timestamp since = now();
        String answer = applyEntity(hub, ORDERS_ECHU_WINDOW).statusCode(200).extract().asString();
        Assertions.assertEquals(List.of("false credit an apply of entity PraLecture disabled it: "
            + rowWindowRequired("echu") + " — apply it again with roll, then enable it"), disablesAudited(since));
        // ruling 24: never mentioned, not even counted
        for (String said : List.of("pra-window", "another tenant", "disabled"))
            Assertions.assertFalse(answer.contains(said), answer);
        listedPraWindow().body("find { it.name == 'pra-window' }.enabled", is(false))
            .body("find { it.name == 'pra-window' }.reason", is("an apply of entity PraLecture disabled it: "
                + rowWindowRequired("echu") + " — apply it again with roll, then enable it"));
        enable("pra-window", true).statusCode(409);
        applyWindow(WINDOW_PROCESS.replace("  when:", "  roll: continue\n  when:")).statusCode(200);
        enable("pra-window", true).statusCode(200);
        // %test takes no baseline at the door: the worker's pass, driven here
        baseline.runFor(praWindowId());
        listedPraWindow().body("find { it.name == 'pra-window' }.enabled", is(true))
            .body("find { it.name == 'pra-window' }.state", is("observing"))
            .body("find { it.name == 'pra-window' }.reason", nullValue());
    }

    /**
     * Ruling 24: the reason a disabled Process reads stays until its enable. A later apply of the Entity changing its
     * formulas resets the view's watches: never a disabled Process's, whose enable starts it again anyway.
     */
    @Test
    void aDisabledProcessKeepsItsReasonThroughALaterEntityApply() throws Exception {
        long hub = aSharedEntityWatchedByTenant1();
        applyEntity(hub, ORDERS_ECHU_WINDOW).statusCode(200);
        String reason = "an apply of entity PraLecture disabled it: " + rowWindowRequired("echu")
            + " — apply it again with roll, then enable it";
        listedPraWindow().body("find { it.name == 'pra-window' }.reason", is(reason));
        applyEntity(hub, ORDERS_ECHU_WINDOW + "  echu_x2: { formula: \"echu * 2\", unit: EUR }\n").statusCode(200);
        listedPraWindow().body("find { it.name == 'pra-window' }.enabled", is(false))
            .body("find { it.name == 'pra-window' }.reason", is(reason));
    }

    private static final UUID CREDIT_WRITER = UUID.fromString("23040000-0000-0000-0000-000000000024");

    /** What a caller is told of the unfit Processes it does not see in its own tenant: nothing it may not read. */
    private static final String UNSEEN = "it must be applied by an integrator who holds every scope of its processes";

    /**
     * Ruling 25: an unfit Process in a scope the caller does not hold refuses its apply, and the 409 neither names nor
     * counts it: nothing is disabled across scopes. A Process the caller sees is still named, the uniform sentence added
     * once. The compiler is asked as the door asks it, with the caller's grants: a bound caller on the wire needs an
     * OIDC profile of its own. The door answers its refusal's message as the 409's error, word for word.
     */
    @Test
    void aBoundCallerIsRefusedWhenAnUnfitProcessSitsInAScopeItDoesNotHold() throws Exception {
        aWindowedEntity();
        // #2048: a bound caller publishes only a table whose writers carry its scopes
        exec("INSERT INTO connector.connector (id, tenant_id, name, type_id, config, enabled, tags, sync_mode, skip_policy) "
            + "VALUES ('" + CREDIT_WRITER + "', 1, 'pra-writer', 'jdbc-generic', '{}'::jsonb, true, ARRAY['credit'], "
            + "'Incremental', '{\"type\":\"SkipUpTo\",\"maxSkips\":100}'::jsonb)");
        exec("UPDATE connector.dynamic_table SET connector_id = '" + CREDIT_WRITER + "' WHERE tenant_id = 1 "
            + "AND table_name = 't_pra_commandes'");
        store.save(1L, "registry", new SchemaCard("audit", List.of(new SchemaCard.Table("connector.v_pralecture",
            "PraLecture", List.of(new SchemaCard.Column("commande", "text", "Order"),
                new SchemaCard.Column("echu", "numeric", "echu"))))));
        applyWindow(WINDOW_PROCESS).statusCode(200);
        applyWindow(WINDOW_PROCESS.replace("pra-window", "pra-audit").replace("scope: credit", "scope: audit"))
            .statusCode(200);
        EntityManifest next = new EntityManifestParser().parse(ORDERS_ECHU_WINDOW);
        Set<String> credit = Set.of("credit");
        var view = ordersView();

        ProcessRollUnfitException both = Assertions.assertThrows(ProcessRollUnfitException.class,
            () -> entityViews.applyReporting(next, ORDERS_ECHU_WINDOW, credit, 1L));
        Assertions.assertEquals(rollUnfit(readsWithoutRoll("pra-window", "echu")) + "; the entity must be applied by "
            + "an integrator who holds every scope of its processes", both.getMessage());

        enable("pra-window", false).statusCode(200);
        ProcessRollUnfitException unseen = Assertions.assertThrows(ProcessRollUnfitException.class,
            () -> entityViews.applyReporting(next, ORDERS_ECHU_WINDOW, credit, 1L));
        Assertions.assertEquals("entity PraLecture would leave the roll of a row process unfit; " + UNSEEN,
            unseen.getMessage(), "neither named nor counted");
        for (ProcessRollUnfitException refused : List.of(both, unseen))
            Assertions.assertFalse(refused.getMessage().contains("pra-audit") || refused.getMessage().matches(".*\\d.*"),
                refused.getMessage());
        listedPraWindow().body("find { it.name == 'pra-audit' }.enabled", is(true))
            // its card was written by hand: the Entity is not in that scope, which a list says (#2729)
            .body("find { it.name == 'pra-audit' }.reason", containsString("not in the 'audit' scope"));
        Assertions.assertEquals(RAW_ORDERS, storedOrders(), "the stored Entity is as it was");
        Assertions.assertEquals(view, ordersView(), "the view is as it was");
    }

    /** {@code pra-window} with {@code roll: rearm} reading the window {@code echu_trim}, then its roll removed by hand. */
    private void anUnfitProcessNoDoorLetsIn() {
        applyWindow(WINDOW_PROCESS.replace("echu > 100", "echu_trim > 100").replace("  when:", "  roll: rearm\n  when:"))
            .statusCode(200);
        exec("UPDATE core.process_manifest SET yaml_text = replace(yaml_text, '  roll: rearm' || chr(10), '') "
            + "WHERE tenant_id = 1 AND name = 'pra-window'");
    }

    /**
     * Ruling 24: an Entity's apply judges the roll only when what makes a column a window may change — its metric joins,
     * its formulas (a metric's re-apply never changes a joined column's nature, #2304) — or when no Entity is stored. A
     * re-apply changing a source alone judges nothing: a Process left unfit by hand does not refuse it; a formula's change
     * does.
     */
    @Test
    void anEntityReappliedWithoutAJoinOrFormulaChangeJudgesNoProcess() throws Exception {
        aWindowedEntity();
        anUnfitProcessNoDoorLetsIn();
        String sourceOnly = RAW_ORDERS.replace("montant: montant", "montant: total");
        applyEntity(1L, sourceOnly).statusCode(200);
        applyEntity(1L, sourceOnly + "  echu_x2: { formula: \"echu * 2\", unit: EUR }\n").statusCode(409)
            .body("error", is(rollUnfit(readsWithoutRoll("pra-window", "echu_trim"))));
    }

    /**
     * #2746: an Entity's delete drops the view its Processes read: each is disabled with the delete, and says why. Its
     * enable waits for the Entity; applied again it enables nothing, and without the column the Process reads, the enable
     * says that (#2412).
     */
    @Test
    void anEntitysDeleteDisablesTheProcessesOnItsView() throws Exception {
        aWindowedEntity();
        applyWindow(WINDOW_PROCESS.replace("echu > 100", "echu_trim > 100").replace("  when:", "  roll: rearm\n  when:"))
            .statusCode(200);
        String orders = storedOrders();
        Timestamp since = now();
        given().header("X-Tenant-Id", "1").when().delete("/api/entities/PraLecture").then().statusCode(204);
        String gone = "entity PraLecture was deleted — apply the entity again, then enable it";
        listedPraWindow().body("find { it.name == 'pra-window' }.enabled", is(false))
            .body("find { it.name == 'pra-window' }.reason", is(gone));
        Assertions.assertEquals(List.of("false credit " + gone), disablesAudited(since), "its tenant's trail");
        enable("pra-window", true).statusCode(409).body("error", is("process pra-window cannot be enabled: no Entity is stored under "
            + "connector.v_pralecture — apply the entity, then enable it"));

        applyEntity(1L, ORDERS_NO_WINDOW.replace("""
            joins:
              - metric: pra_echu
                on: { client: client }
                map: { echu: echu_trim }
            """, "")).statusCode(200);
        listedPraWindow().body("find { it.name == 'pra-window' }.enabled", is(false));
        enable("pra-window", true).statusCode(409).body("error", containsString("spec.when reads 'echu_trim', not a column of"));
        applyEntity(1L, orders).statusCode(200);
        enable("pra-window", true).statusCode(200);
        listedPraWindow().body("find { it.name == 'pra-window' }.enabled", is(true))
            .body("find { it.name == 'pra-window' }.reason", nullValue());
    }

    /** #2746: a shared Entity deleted by the hub takes the view from every tenant: another tenant's Process says it too. */
    @Test
    void aSharedEntitysDeleteDisablesAnotherTenantsProcess() throws Exception {
        long hub = aSharedEntityWatchedByTenant1();
        Timestamp since = now();

        given().header("X-Tenant-Id", String.valueOf(hub)).when().delete("/api/entities/PraLecture").then().statusCode(204);

        String gone = "entity PraLecture was deleted — apply the entity again, then enable it";
        listedPraWindow().body("find { it.name == 'pra-window' }.enabled", is(false))
            .body("find { it.name == 'pra-window' }.reason", is(gone));
        Assertions.assertEquals(List.of("false credit " + gone), disablesAudited(since), "in its own tenant's trail");
    }

    /** Removed once the door has let the caller in and before the enable reads it, on rows or on a metric: unknown, never a 500. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aProcessRemovedAsItsEnableBeginsIsUnknown(boolean onMetric) {
        given().config(YamlBody.CONFIG).header("X-Tenant-Id", "1").contentType("application/yaml").body(MANIFEST)
            .when().post("/api/processes/apply").then().statusCode(200);
        enable("gold-arrive", false).statusCode(200);
        ProcessManifestStore removing = new ProcessManifestStore() {
            @Override
            public boolean onMetric(long tenant, String name) {   // the door's last question before the enable
                delete(tenant, name);
                return onMetric;
            }
        };
        removing.adminDs = adminDs;
        QuarkusMock.installMockForType(removing, ProcessManifestStore.class);

        enable("gold-arrive", true).statusCode(404).body("error", is("unknown process: gold-arrive"));
    }

    private static final String OTHER_ORDERS = """
        kind: Entity
        name: PraAutre
        scopes: [credit]
        match: [commande]
        sources:
          - table: t_pra_commandes
            map: { commande: commande, client: client, montant: montant }
        """;

    /**
     * #2746: applied on another view while its enable waits for the Entity it read first, and that view's Entity deleted:
     * the enable judges the Process as it is then. The Entity it read first is there, and would have let it through.
     */
    @Test
    void aProcessMovedWhileItsEnableWaitsIsJudgedOnItsNewView() throws Exception {
        aWindowedEntity();
        String onRows = WINDOW_PROCESS.replace("echu > 100", "montant > 100");
        applyWindow(onRows).statusCode(200);
        enable("pra-window", false).statusCode(200);
        try {
            entityViews.apply(new EntityManifestParser().parse(OTHER_ORDERS), OTHER_ORDERS, null, 1L);
            List<SchemaCard.Column> columns = List.of(new SchemaCard.Column("commande", "text", "Order"),
                new SchemaCard.Column("client", "text", "Customer"), new SchemaCard.Column("montant", "numeric", "montant"));
            store.save(1L, "registry", new SchemaCard("credit", List.of(
                new SchemaCard.Table("connector.v_pralecture", "PraLecture", columns),
                new SchemaCard.Table("connector.v_praautre", "PraAutre", columns))));
            CompletableFuture<ValidatableResponse> enable;
            try (Connection entity = adminDs.getConnection()) {
                entity.setAutoCommit(false);
                EntityDefinitionLock.exclusive(entity, "PraLecture");
                enable = CompletableFuture.supplyAsync(() -> enable("pra-window", true), TestThreads.OWN);
                LockWaits.awaitAdvisoryWaiters(adminDs, EntityDefinitionLock.key("pralecture"), 1);

                applyWindow(onRows.replace("v_pralecture", "v_praautre")).statusCode(200);
                given().header("X-Tenant-Id", "1").when().delete("/api/entities/PraAutre").then().statusCode(204);
                entity.rollback();
            }

            enable.get(30, TimeUnit.SECONDS).statusCode(409).body("error", is("process pra-window cannot be enabled: no Entity "
                + "is stored under connector.v_praautre — apply the entity, then enable it"));
            listedPraWindow().body("find { it.name == 'pra-window' }.enabled", is(false));
        } finally {
            exec("DROP VIEW IF EXISTS connector.v_praautre");
            exec("DELETE FROM connector.entity_manifest WHERE name = 'praautre'");
            entities.remove("praautre");
        }
    }

    /** #2746: a delete refused or rolled back disables nothing. */
    @Test
    void aDeleteThatDoesNotCommitDisablesNothing() throws Exception {
        aWindowedEntity();
        applyWindow(WINDOW_PROCESS.replace("echu > 100", "montant > 100")).statusCode(200);
        Assertions.assertThrows(RuntimeException.class, () -> entityViews.delete(1L, "PraLecture", c -> {
            throw new SQLException("the door's own write failed");
        }));
        listedPraWindow().body("find { it.name == 'pra-window' }.enabled", is(true));
    }

    // ── #2412: an Entity's apply never leaves a row Process reading a column its view no longer holds ─

    /** {@link #RAW_ORDERS} without {@code montant}: a source column dropped, nothing a window is made of changed. */
    private static final String ORDERS_NO_MONTANT = RAW_ORDERS.replace("client: client, montant: montant", "client: client");

    private static String columnGone(String why) {
        return "entity PraLecture would not hold a column a row process reads: " + why + " — keep the column in the "
            + "entity, or first apply it again without it, or disable it";
    }

    /** What {@code lm process list} and the enable door say of a Process reading {@code montant} at {@code path}. */
    private static String montantGone(String path) {
        return path + " reads 'montant', not a column of connector.v_pralecture";
    }

    /** {@code pra-window} reading {@code montant} at each place a row Process reads a column, and that place's path. */
    static Stream<Arguments> readsMontant() {
        return Stream.of(
            Arguments.of(WINDOW_PROCESS.replace("echu > 100", "montant > 100"), "spec.when"),
            Arguments.of(WINDOW_PROCESS.replace("echu > 100", "echu > {montant}"), "spec.when"),
            Arguments.of(WINDOW_PROCESS.replace("\"{commande}\"", "\"{commande} {montant}\""), "spec.emit.message"),
            Arguments.of(WINDOW_PROCESS.replace("key: commande", "key: commande, fields: [montant]"), "spec.emit.fields"),
            Arguments.of(WINDOW_PROCESS.replace("key: commande", "key: montant"), "spec.emit.key"),
            Arguments.of(BAND_TABLE, "spec.bands[0].when"));
    }

    /**
     * A column the Process reads, dropped by the Entity's re-apply, refuses it, 409, naming the Process, the column and
     * where it reads it; the Entity and its view stay as they were, the Process enabled.
     */
    @ParameterizedTest
    @MethodSource("readsMontant")
    void anEntityDroppingAColumnAProcessReadsIsRefused(String process, String path) throws Exception {
        aWindowedEntity();
        applyWindow(process).statusCode(200);
        var view = ordersView();
        applyEntity(1L, ORDERS_NO_MONTANT).statusCode(409)
            .body("error", is(columnGone("process pra-window reads 'montant' in " + path)));
        Assertions.assertEquals(RAW_ORDERS, storedOrders(), "the stored Entity is as it was");
        Assertions.assertEquals(view, ordersView(), "the view is as it was");
        Assertions.assertTrue(view.containsKey("montant"), view.toString());
        listedPraWindow().body("find { it.name == 'pra-window' }.enabled", is(true));
    }

    // #2484: a row Process's thresholds were written in the units its columns held when it was applied.

    private static String ordersIn(String unit) {
        return RAW_ORDERS + "columns:\n  montant: { unit: " + unit + " }\n";
    }

    private static final String MONTANT_PROCESS = WINDOW_PROCESS.replace("echu > 100", "montant > 100");

    private static final String EUR_TO_USD = "montant: written against EUR, now USD";

    /** An Entity changing the unit of a column an enabled Process compares is refused, 409; nothing is applied. */
    @Test
    void aUnitChangeUnderAnEnabledProcessIsRefusedAndNothingIsApplied() throws Exception {
        aWindowedEntity();
        applyEntity(1L, ordersIn("EUR")).statusCode(200);
        applyWindow(MONTANT_PROCESS).statusCode(200);
        applyEntity(1L, ordersIn("USD")).statusCode(409).body("error", is("entity PraLecture would change the unit of a "
            + "column a row process compares: process pra-window compares " + EUR_TO_USD + " — disable it, apply the "
            + "entity, apply it again with its thresholds in the new unit, then enable it"));
        Assertions.assertEquals(ordersIn("EUR"), storedOrders(), "the stored Entity is as it was");
        listedPraWindow().body("find { it.name == 'pra-window' }.enabled", is(true));
    }

    /** #2489: a formula's unit is a column's: moved under an enabled Process comparing it, the apply is refused. */
    @Test
    void aFormulasUnitChangeUnderAnEnabledProcessIsRefused() throws Exception {
        aWindowedEntity();
        applyWindow(WINDOW_PROCESS.replace("echu > 100", "croissance_ca > 10")   // a joined period's figure: a roll
            .replace("  scope: credit\n", "  scope: credit\n  roll: continue\n")).log().ifValidationFails().statusCode(200);
        applyEntity(1L, RAW_ORDERS.replace("unit: \"%\" }", "unit: \"1\" }")).statusCode(409)
            .body("error", containsString("process pra-window compares croissance_ca: written against %, now 1"));
    }

    /**
     * #2489 review: a Process applied before formulas had units recorded none for one; an Entity's apply fills it with
     * the unit it held, so moving it while the Process is disabled is judged at its enable.
     */
    @Test
    void aFormulaRecordedWithNoUnitIsFilledAndItsMoveJudgedAtTheEnable() throws Exception {
        aWindowedEntity();
        applyWindow(WINDOW_PROCESS.replace("echu > 100", "croissance_ca > 10")
            .replace("  scope: credit\n", "  scope: credit\n  roll: continue\n")).statusCode(200);
        exec("UPDATE core.process_manifest SET read_units = '{\"croissance_ca\": null}' WHERE tenant_id = 1 "
            + "AND name = 'pra-window'");   // as recorded before #2489
        enable("pra-window", false).statusCode(200);
        applyEntity(1L, RAW_ORDERS.replace("unit: \"%\" }", "unit: \"1\" }")).statusCode(200);
        enable("pra-window", true).statusCode(409)
            .body("error", containsString("croissance_ca: written against %, now 1"));
    }

    /** The gesture, played: disabled, the Entity moves; its enable is refused until it is applied again. */
    @Test
    void theGestureMovesTheUnitAndTheEnableWaitsForTheProcessAppliedAgain() throws Exception {
        aWindowedEntity();
        applyEntity(1L, ordersIn("EUR")).statusCode(200);
        applyWindow(MONTANT_PROCESS).statusCode(200);
        enable("pra-window", false).statusCode(200);
        applyEntity(1L, ordersIn("USD")).statusCode(200);
        enable("pra-window", true).statusCode(409).body("error", is("process pra-window cannot be enabled: its "
            + "condition compares " + EUR_TO_USD + " — apply it again with its thresholds in the new unit, then enable it"));
        applyWindow(MONTANT_PROCESS.replace("montant > 100", "montant > 110")).statusCode(200);
        enable("pra-window", true).statusCode(200);
        listedPraWindow().body("find { it.name == 'pra-window' }.enabled", is(true));
    }

    /** By meaning: another name of the same unit changes nothing; nor does a unit given to a column that had none. */
    @Test
    void anotherNameOfTheSameUnitOrAUnitWhereThereWasNoneIsNoChange() throws Exception {
        aWindowedEntity();
        applyWindow(MONTANT_PROCESS).statusCode(200);   // written against no unit
        applyEntity(1L, ordersIn("lb")).statusCode(200);
        applyWindow(MONTANT_PROCESS).statusCode(200);   // written against lb
        applyEntity(1L, ordersIn("lbs")).statusCode(200);
        listedPraWindow().body("find { it.name == 'pra-window' }.enabled", is(true));
    }

    /** A unit given where there was none changes no number; changing it afterwards does, though the Process recorded none. */
    @Test
    void aUnitGivenThenChangedUnderAnEnabledProcessIsRefused() throws Exception {
        aWindowedEntity();
        applyWindow(MONTANT_PROCESS).statusCode(200);   // written against no unit
        applyEntity(1L, ordersIn("EUR")).statusCode(200);
        applyEntity(1L, ordersIn("USD")).statusCode(409).body("error", containsString(EUR_TO_USD));
    }

    /** Disabled while a unit is given, then changed: its enable is refused, as the apply is for an enabled one. */
    @Test
    void aUnitGivenThenChangedWhileDisabledRefusesTheEnable() throws Exception {
        aWindowedEntity();
        applyWindow(MONTANT_PROCESS).statusCode(200);   // written against no unit
        enable("pra-window", false).statusCode(200);
        applyEntity(1L, ordersIn("EUR")).statusCode(200);
        applyEntity(1L, ordersIn("USD")).statusCode(200);
        enable("pra-window", true).statusCode(409).body("error", containsString(EUR_TO_USD));
    }

    /** A unit given is filled into the Processes of the tenants that read the Entity only: another's is not its to write. */
    @Test
    void aUnitGivenIsFilledIntoTheOwnersProcessesOnly() throws Exception {
        aWindowedEntity();
        applyWindow(MONTANT_PROCESS).statusCode(200);   // written against no unit
        // a Process of another tenant on the same view, left from before the Entity was tenant 1's
        exec("INSERT INTO core.process_manifest SELECT (jsonb_populate_record(NULL::core.process_manifest, to_jsonb(p) "
            + "|| jsonb_build_object('id', gen_random_uuid(), 'tenant_id', 2, 'name', 'pra-other'))).* "
            + "FROM core.process_manifest p WHERE tenant_id = 1 AND name = 'pra-window'");
        applyEntity(1L, ordersIn("EUR")).statusCode(200);
        Assertions.assertEquals(List.of("1 {\"montant\": \"EUR\"}", "2 {\"montant\": null}"),
            Jdbc.query(adminDs, "ProcessApplyResourceIT.readUnits", "SELECT tenant_id || ' ' || read_units::text FROM "
                + "core.process_manifest WHERE name IN ('pra-window', 'pra-other') ORDER BY tenant_id", ps -> {},
                rs -> rs.getString(1)));
    }

    /** On a shared Entity, every tenant reads it: the hub's apply fills the unit it gives into each one's Process. */
    @Test
    void aUnitTheHubGivesASharedEntityIsFilledIntoEveryTenantsProcess() throws Exception {
        long hub = DeploymentTenancy.HUBADMIN_TENANT;
        aWindowedEntity(hub);
        RegisteredTables.register(adminDs, 1L, "t_pra_factures");
        RegisteredTables.register(adminDs, 1L, "t_pra_commandes");
        applyWindow(MONTANT_PROCESS).statusCode(200);   // written against no unit
        applyEntity(hub, ordersIn("EUR")).statusCode(200);
        Assertions.assertEquals("{\"montant\": \"EUR\"}", Jdbc.queryOne(adminDs, "ProcessApplyResourceIT.readUnits",
            "SELECT read_units::text FROM core.process_manifest WHERE tenant_id = 1 AND name = 'pra-window'", ps -> {},
            rs -> rs.getString(1)).orElseThrow());
    }

    /**
     * A Process applied before V151 recorded nothing: the Entity's apply judges it against the stored definition it was
     * applied over; its enable is free — the migration blocks nothing that exists.
     */
    @Test
    void aProcessFromBeforeV151IsJudgedAgainstTheStoredDefinitionAndEnabledFreely() throws Exception {
        aWindowedEntity();
        applyEntity(1L, ordersIn("EUR")).statusCode(200);
        applyWindow(MONTANT_PROCESS).statusCode(200);
        exec("UPDATE core.process_manifest SET read_units = NULL WHERE tenant_id = 1 AND name = 'pra-window'");
        applyEntity(1L, ordersIn("USD")).statusCode(409).body("error", containsString(EUR_TO_USD));

        enable("pra-window", false).statusCode(200);
        applyEntity(1L, ordersIn("USD")).statusCode(200);
        enable("pra-window", true).statusCode(200);
    }

    /** On a shared Entity, another tenant's Process never vetoes the hub's apply: it is disabled, with why, audited. */
    @Test
    void aSharedEntitysUnitChangeDisablesAnotherTenantsProcess() throws Exception {
        long hub = DeploymentTenancy.HUBADMIN_TENANT;
        aWindowedEntity(hub);
        RegisteredTables.register(adminDs, 1L, "t_pra_factures");
        RegisteredTables.register(adminDs, 1L, "t_pra_commandes");
        applyEntity(hub, ordersIn("EUR")).statusCode(200);
        applyWindow(MONTANT_PROCESS).statusCode(200);
        Timestamp since = now();
        String reason = "an apply of entity PraLecture changed a unit it compares: " + EUR_TO_USD
            + " — apply it again with its thresholds in the new unit, then enable it";
        applyEntity(hub, ordersIn("USD")).statusCode(200);
        Assertions.assertEquals(List.of("false credit " + reason), disablesAudited(since));
        listedPraWindow().body("find { it.name == 'pra-window' }.enabled", is(false))
            .body("find { it.name == 'pra-window' }.reason", is(reason));
    }

    // #2515: a column an Entity joins from a metric holds its measure's unit; the metric's apply moves it.

    private static final String ECHU_IN_USD = RAW_METRIC.replace("unit: EUR", "unit: USD");

    private static final String ECHU_EUR_TO_USD = "echu: written against EUR, now USD";

    private ValidatableResponse applyMetric(long tenant, String yaml) {
        return given().config(YamlBody.CONFIG).header("X-Tenant-Id", String.valueOf(tenant))
            .contentType("application/yaml").body(yaml).when().post("/api/metrics/apply").then();
    }

    /** What tenant 1's {@code pra-window} recorded of its columns' units. */
    private String praWindowUnits() {
        return Jdbc.queryOne(adminDs, "ProcessApplyResourceIT.praWindowUnits", "SELECT read_units::text FROM "
            + "core.process_manifest WHERE tenant_id = 1 AND name = 'pra-window'", ps -> {}, rs -> rs.getString(1))
            .orElseThrow();
    }

    private int praEchuVersion() {
        return Jdbc.queryOne(adminDs, "ProcessApplyResourceIT.praEchuVersion", "SELECT definition_version FROM "
            + "core.metric_manifest WHERE name = 'pra_echu'", ps -> {}, rs -> rs.getInt(1)).orElseThrow();
    }

    /** A Process comparing a joined column records the unit of the measure it is joined from. */
    @Test
    void aJoinedColumnIsRecordedInItsMeasuresUnit() throws Exception {
        aWindowedEntity();
        applyWindow(WINDOW_PROCESS).statusCode(200);
        Assertions.assertEquals("{\"echu\": \"EUR\"}", praWindowUnits());
    }

    /** The metric moving the unit of a joined column an enabled Process compares is refused, 409; nothing is applied. */
    @Test
    void aMetricMovingAJoinedUnitUnderAnEnabledProcessIsRefusedAndNothingIsApplied() throws Exception {
        aWindowedEntity();
        applyWindow(WINDOW_PROCESS).statusCode(200);
        int version = praEchuVersion();
        applyMetric(1L, ECHU_IN_USD).statusCode(409).body("error", is("metric pra_echu would change the unit of a column "
            + "a row process compares: process pra-window compares " + ECHU_EUR_TO_USD + " — disable it, apply the "
            + "metric, apply it again with its thresholds in the new unit, then enable it"));
        Assertions.assertEquals(version, praEchuVersion(), "the stored metric is as it was");
        listedPraWindow().body("find { it.name == 'pra-window' }.enabled", is(true));
    }

    /** The gesture, played on the metric: disabled, the measure moves; its enable waits for the Process applied again. */
    @Test
    void theGestureOnAMetricMovesTheUnitAndTheEnableWaitsForTheProcessAppliedAgain() throws Exception {
        aWindowedEntity();
        applyWindow(WINDOW_PROCESS).statusCode(200);
        enable("pra-window", false).statusCode(200);
        applyMetric(1L, ECHU_IN_USD).statusCode(200);
        enable("pra-window", true).statusCode(409).body("error", is("process pra-window cannot be enabled: its "
            + "condition compares " + ECHU_EUR_TO_USD + " — apply it again with its thresholds in the new unit, then "
            + "enable it"));
        applyWindow(WINDOW_PROCESS.replace("echu > 100", "echu > 110")).statusCode(200);
        enable("pra-window", true).statusCode(200);
        listedPraWindow().body("find { it.name == 'pra-window' }.enabled", is(true));
    }

    /** By meaning: another name of the measure's unit changes nothing. */
    @Test
    void anotherNameOfAJoinedMeasuresUnitIsNoChange() throws Exception {
        aWindowedEntity();
        applyMetric(1L, RAW_METRIC.replace("unit: EUR", "unit: lb")).statusCode(200);
        applyWindow(WINDOW_PROCESS).statusCode(200);   // written against lb
        applyMetric(1L, RAW_METRIC.replace("unit: EUR", "unit: lbs")).statusCode(200);
        listedPraWindow().body("find { it.name == 'pra-window' }.enabled", is(true));
    }

    /**
     * A Process applied before #2515 recorded no unit for a joined column: enabled, the metric's apply judges it against
     * the definition it rewrites.
     */
    @Test
    void aProcessThatRecordedNoJoinedUnitIsJudgedAgainstTheDefinitionTheMetricRewrites() throws Exception {
        aWindowedEntity();
        applyWindow(WINDOW_PROCESS).statusCode(200);
        exec("UPDATE core.process_manifest SET read_units = '{\"echu\": null}' WHERE tenant_id = 1 AND name = 'pra-window'");
        applyMetric(1L, ECHU_IN_USD).statusCode(409).body("error", containsString(ECHU_EUR_TO_USD));
    }

    /** Disabled, it is filled in with the unit the metric's apply moves away from: its enable is refused. */
    @Test
    void aProcessThatRecordedNoJoinedUnitIsFilledInAndItsEnableJudged() throws Exception {
        aWindowedEntity();
        applyWindow(WINDOW_PROCESS).statusCode(200);
        exec("UPDATE core.process_manifest SET read_units = '{\"echu\": null}' WHERE tenant_id = 1 AND name = 'pra-window'");
        enable("pra-window", false).statusCode(200);
        applyMetric(1L, ECHU_IN_USD).statusCode(200);
        Assertions.assertEquals("{\"echu\": \"EUR\"}", praWindowUnits());
        enable("pra-window", true).statusCode(409).body("error", containsString(ECHU_EUR_TO_USD));
    }

    /** The Entity's apply fills it in too, with the unit of the measure it joins. */
    @Test
    void aProcessThatRecordedNoJoinedUnitIsFilledInByTheEntitysApply() throws Exception {
        aWindowedEntity();
        applyWindow(WINDOW_PROCESS).statusCode(200);
        exec("UPDATE core.process_manifest SET read_units = '{\"echu\": null}' WHERE tenant_id = 1 AND name = 'pra-window'");
        applyEntity(1L, RAW_ORDERS).statusCode(200);
        Assertions.assertEquals("{\"echu\": \"EUR\"}", praWindowUnits());
    }

    /** On a shared metric, another tenant's Process never vetoes the hub's apply: it is disabled, with why, audited. */
    @Test
    void aSharedMetricsUnitMoveDisablesAnotherTenantsProcess() throws Exception {
        long hub = DeploymentTenancy.HUBADMIN_TENANT;
        aWindowedEntity(hub);
        RegisteredTables.register(adminDs, 1L, "t_pra_factures");
        RegisteredTables.register(adminDs, 1L, "t_pra_commandes");
        applyWindow(WINDOW_PROCESS).statusCode(200);
        Timestamp since = now();
        String reason = "an apply of metric pra_echu changed a unit it compares: " + ECHU_EUR_TO_USD
            + " — apply it again with its thresholds in the new unit, then enable it";
        applyMetric(hub, ECHU_IN_USD).statusCode(200);
        Assertions.assertEquals(List.of("false credit " + reason), disablesAudited(since));
        listedPraWindow().body("find { it.name == 'pra-window' }.enabled", is(false))
            .body("find { it.name == 'pra-window' }.reason", is(reason));
    }

    /** The Entity mapping a joined column from a measure in another unit moves it, as a unit it declares would. */
    @Test
    void anEntityJoiningAColumnFromAMeasureInAnotherUnitIsRefused() throws Exception {
        aWindowedEntity();
        applyMetric(1L, RAW_METRIC.replace("echu: { sum: solde, unit: EUR }",
            "echu: { sum: solde, unit: EUR }\n    echu_usd: { sum: solde, unit: USD }")).statusCode(200);
        applyWindow(WINDOW_PROCESS).statusCode(200);
        applyEntity(1L, RAW_ORDERS.replace("map: { echu: echu,", "map: { echu_usd: echu,")).statusCode(409)
            .body("error", is("entity PraLecture would change the unit of a column a row process compares: process "
                + "pra-window compares " + ECHU_EUR_TO_USD + " — disable it, apply the entity, apply it again with its "
                + "thresholds in the new unit, then enable it"));
    }

    /** A condition comparing a joined column with a column of another known unit is refused, as two declared ones are. */
    @Test
    void aConditionComparingAJoinedColumnWithAColumnInAnotherUnitIsRefused() throws Exception {
        aWindowedEntity();
        applyEntity(1L, ordersIn("USD")).statusCode(200);
        applyWindow(WINDOW_PROCESS.replace("echu > 100", "echu > {montant}")).statusCode(400).body("error", is("when: "
            + "'echu > {montant}' compares echu (EUR) with montant (USD); the hub converts no condition: compare two "
            + "columns of one unit"));
    }

    /** A unit the Entity writes for a column it joins is the measure's to say: another one is warned about, not its own. */
    @Test
    void anEntityWritingAnotherUnitForAJoinedColumnIsWarned() throws Exception {
        aWindowedEntity();
        applyEntity(1L, RAW_ORDERS + "columns:\n  echu: { unit: USD }\n").statusCode(200)
            .body("warnings", hasItem("columns.echu.unit: USD, but echu is joined from measure echu of metric "
                + "pra_echu, in EUR: the column holds EUR — remove the unit, or write EUR"));
        applyEntity(1L, RAW_ORDERS + "columns:\n  echu: { unit: EUR }\n").statusCode(200)
            .body("warnings", anyOf(nullValue(), not(hasItem(containsString("is joined from")))));
    }

    /**
     * A metric applied between the apply's read of the units — its conditions are checked against them — and its
     * transaction: the apply is refused, as an Entity applied meanwhile refuses it; nothing is recorded unchecked.
     */
    @Test
    void aMetricAppliedWhileAProcessIsAppliedRefusesTheApply() throws Exception {
        aWindowedEntity();
        CompletableFuture<ValidatableResponse> apply;
        try (Connection holder = adminDs.getConnection()) {
            holder.setAutoCommit(false);
            MetricDefinitionLock.exclusive(holder, "pra_echu");
            try (Statement st = holder.createStatement()) {   // the next definition, as a metric's apply writes it
                st.executeUpdate("INSERT INTO core.metric_definition (name, version, citation, owner_tenant_id) SELECT "
                    + "name, version + 1, replace(citation::text, '\"EUR\"', '\"USD\"')::jsonb, owner_tenant_id FROM "
                    + "core.metric_definition WHERE name = 'pra_echu' ORDER BY version DESC LIMIT 1");
            }
            apply = CompletableFuture.supplyAsync(() -> applyWindow(WINDOW_PROCESS), TestThreads.OWN);
            LockWaits.awaitBlockedBy(adminDs, holder);
            holder.commit();
        }
        apply.get(30, TimeUnit.SECONDS).statusCode(409).body("error", is("a metric Entity PraLecture joins was applied "
            + "while this process was: apply the process again"));
        Assertions.assertEquals(0, storedWindowProcesses(), "nothing stored");
    }

    /**
     * A metric's apply that stores it invalid forgets its generations. It takes a Process's row only after: a join watch
     * holding a generation it deletes, then a Process's row, never waits on it in a cycle (#2515 review).
     */
    @Test
    void aMetricStoredInvalidTakesNoProcessRowBeforeItForgetsItsGenerations() throws Exception {
        aWindowedEntity();
        String eurInvoices = RAW_INVOICES + "columns:\n  solde: { unit: EUR }\n";
        entityViews.apply(new EntityManifestParser().parse(eurInvoices), eurInvoices, null, 1L);
        MetricBuilds.publish(adminDs, refreshes, materializer, 1L, "pra_echu");
        applyWindow(WINDOW_PROCESS).statusCode(200);
        enable("pra-window", false).statusCode(200);
        // recorded before #2515: the apply below fills it in, and so takes its row
        exec("UPDATE core.process_manifest SET read_units = '{\"echu\": null}' WHERE tenant_id = 1 AND name = 'pra-window'");
        CompletableFuture<ValidatableResponse> apply;
        try (Connection join = adminDs.getConnection()) {
            join.setAutoCommit(false);
            try (Statement st = join.createStatement()) {   // as a join watch holds the generation it reads
                st.executeQuery("SELECT id FROM core.metric_generation WHERE tenant_id = 1 AND metric = 'pra_echu' "
                    + "AND current FOR SHARE").close();
            }
            // kg, which a column in EUR cannot become: stored invalid, its generations forgotten
            apply = CompletableFuture.supplyAsync(() -> applyMetric(1L, RAW_METRIC.replace("unit: EUR", "unit: kg")),
                TestThreads.OWN);
            LockWaits.awaitBlockedBy(adminDs, join);
            try (Statement st = join.createStatement()) {   // then the Process's row, as its roll takes it
                st.execute("SET LOCAL lock_timeout = '20s'");
                st.executeQuery("SELECT 1 FROM core.process_manifest WHERE tenant_id = 1 AND name = 'pra-window' "
                    + "FOR UPDATE").close();
            }
            join.commit();
        }
        apply.get(30, TimeUnit.SECONDS).statusCode(200).body("status", is("invalid"));
        Assertions.assertEquals("{\"echu\": \"EUR\"}", praWindowUnits());
    }

    /**
     * The doors of a row Process hold the definition of each metric its Entity joins, shared, as the Entity's apply
     * does: a metric apply moving a unit is waited for, and never judges the Process as it was while the door records
     * the unit before.
     */
    @ParameterizedTest
    @ValueSource(strings = {"apply", "enable"})
    void aRowProcessDoorHoldsTheMetricsItsEntityJoins(String door) throws Exception {
        aWindowedEntity();
        applyWindow(WINDOW_PROCESS).statusCode(200);
        enable("pra-window", false).statusCode(200);
        try (Connection holder = adminDs.getConnection()) {
            holder.setAutoCommit(false);
            MetricDefinitionLock.exclusive(holder, "pra_echu");
            CompletableFuture<Integer> waiting = CompletableFuture.supplyAsync(() -> (door.equals("apply")
                ? applyWindow(WINDOW_PROCESS) : enable("pra-window", true)).extract().statusCode(), TestThreads.OWN);
            LockWaits.awaitBlockedBy(adminDs, holder);
            holder.rollback();
            Assertions.assertEquals(200, waiting.get(30, TimeUnit.SECONDS));
        }
    }

    /** A re-apply that drops a column no Process reads is applied: only what a Process reads is judged. */
    @Test
    void anEntityDroppingAColumnNoProcessReadsIsApplied() throws Exception {
        aWindowedEntity();
        applyWindow(WINDOW_PROCESS).statusCode(200);
        applyEntity(1L, ORDERS_NO_MONTANT).statusCode(200);
        Assertions.assertFalse(ordersView().containsKey("montant"));
    }

    /** A disabled Process is not judged by the Entity's apply: its enable is, until the Entity holds the column again. */
    @Test
    void aDisabledProcessReadingADroppedColumnIsJudgedAtItsEnable() throws Exception {
        aWindowedEntity();
        applyWindow(WINDOW_PROCESS.replace("echu > 100", "montant > 100")).statusCode(200);
        enable("pra-window", false).statusCode(200);
        applyEntity(1L, ORDERS_NO_MONTANT).statusCode(200);
        enable("pra-window", true).statusCode(409)
            .body("error", is("process pra-window cannot be enabled: " + montantGone("spec.when") + " — apply it again "
                + "without it, or enable it once the entity holds it again"));
        listedPraWindow().body("find { it.name == 'pra-window' }.enabled", is(false));
        applyEntity(1L, RAW_ORDERS).statusCode(200);
        enable("pra-window", true).statusCode(200);
    }

    /**
     * On a shared Entity, another tenant's Process reading a column the hub's apply drops never refuses it: it is
     * disabled, its reason in {@code lm process list}, and the answer says nothing of it. Its enable is refused while the
     * column is gone; the Entity applied with it again, the enable starts it.
     */
    @Test
    void aSharedEntityDroppingAColumnDisablesAnotherTenantsProcessReadingIt() throws Exception {
        long hub = DeploymentTenancy.HUBADMIN_TENANT;
        aWindowedEntity(hub);
        RegisteredTables.register(adminDs, 1L, "t_pra_factures");
        RegisteredTables.register(adminDs, 1L, "t_pra_commandes");
        applyWindow(WINDOW_PROCESS.replace("echu > 100", "montant > 100")).statusCode(200);
        Timestamp since = now();
        String answer = applyEntity(hub, ORDERS_NO_MONTANT).statusCode(200).extract().asString();
        for (String said : List.of("pra-window", "montant", "disabled"))
            Assertions.assertFalse(answer.contains(said), answer);
        Assertions.assertEquals(List.of("false credit an apply of entity PraLecture disabled it: " + montantGone("spec.when")
            + " — apply it again without it, or enable it once the entity holds it again"), disablesAudited(since),
            "recorded in tenant 1's trail, as a disable by hand is");
        listedPraWindow().body("find { it.name == 'pra-window' }.enabled", is(false))
            .body("find { it.name == 'pra-window' }.reason", is("an apply of entity PraLecture disabled it: "
                + montantGone("spec.when") + " — apply it again without it, or enable it once the entity holds it again"));
        enable("pra-window", true).statusCode(409);
        applyEntity(hub, RAW_ORDERS).statusCode(200);
        enable("pra-window", true).statusCode(200);
        listedPraWindow().body("find { it.name == 'pra-window' }.enabled", is(true))
            .body("find { it.name == 'pra-window' }.reason", nullValue());
    }

    /**
     * A Process of the caller's tenant in a scope it does not hold refuses the apply, neither named nor counted; one it
     * sees is named, the uniform sentence added once. Nothing is applied.
     */
    @Test
    void aBoundCallerIsRefusedWithoutTheNameOfAProcessReadingADroppedColumnInAScopeItDoesNotHold() throws Exception {
        aWindowedEntity();
        exec("INSERT INTO connector.connector (id, tenant_id, name, type_id, config, enabled, tags, sync_mode, skip_policy) "
            + "VALUES ('" + CREDIT_WRITER + "', 1, 'pra-writer', 'jdbc-generic', '{}'::jsonb, true, ARRAY['credit'], "
            + "'Incremental', '{\"type\":\"SkipUpTo\",\"maxSkips\":100}'::jsonb)");
        exec("UPDATE connector.dynamic_table SET connector_id = '" + CREDIT_WRITER + "' WHERE tenant_id = 1 "
            + "AND table_name = 't_pra_commandes'");
        store.save(1L, "registry", new SchemaCard("audit", List.of(new SchemaCard.Table("connector.v_pralecture",
            "PraLecture", List.of(new SchemaCard.Column("commande", "text", "Order"),
                new SchemaCard.Column("montant", "numeric", "montant"))))));
        String reads = WINDOW_PROCESS.replace("echu > 100", "montant > 100");
        applyWindow(reads).statusCode(200);
        applyWindow(reads.replace("pra-window", "pra-audit").replace("scope: credit", "scope: audit")).statusCode(200);
        EntityManifest next = new EntityManifestParser().parse(ORDERS_NO_MONTANT);
        Set<String> credit = Set.of("credit");

        ProcessColumnGoneException both = Assertions.assertThrows(ProcessColumnGoneException.class,
            () -> entityViews.applyReporting(next, ORDERS_NO_MONTANT, credit, 1L));
        Assertions.assertEquals(columnGone("process pra-window reads 'montant' in spec.when") + "; the entity must be "
            + "applied by an integrator who holds every scope of its processes", both.getMessage());

        enable("pra-window", false).statusCode(200);
        ProcessColumnGoneException unseen = Assertions.assertThrows(ProcessColumnGoneException.class,
            () -> entityViews.applyReporting(next, ORDERS_NO_MONTANT, credit, 1L));
        Assertions.assertEquals("entity PraLecture would not hold a column a row process reads; " + UNSEEN,
            unseen.getMessage(), "neither named nor counted");
        for (ProcessColumnGoneException refused : List.of(both, unseen))
            Assertions.assertFalse(refused.getMessage().contains("pra-audit"), refused.getMessage());
        Assertions.assertEquals(RAW_ORDERS, storedOrders(), "the stored Entity is as it was");
    }

    /**
     * The Process's own apply judges the stored Entity too, not the scope's card alone: the card is refreshed after an
     * Entity's apply commits, and a Process applied before that would be stored reading a column its view lacks.
     */
    @Test
    void aProcessAppliedOverAStaleCardIsRefusedAColumnItsEntityNoLongerHolds() throws Exception {
        aWindowedEntity();
        entityViews.apply(new EntityManifestParser().parse(ORDERS_NO_MONTANT), ORDERS_NO_MONTANT, null, 1L);
        // the card still lists montant: nothing refreshed it
        applyWindow(WINDOW_PROCESS.replace("echu > 100", "montant > 100")).statusCode(400)
            .body("error", is(montantGone("spec.when")));
        Assertions.assertEquals(0, storedWindowProcesses(), "nothing stored");
    }

    /**
     * A metric join's hidden columns beside its values ({@code _<metric>_as_of}…) are the view's: a Process citing one
     * is not judged blind, and an apply dropping another column goes through.
     */
    @Test
    void aMetricJoinsHiddenColumnIsOneTheViewHolds() throws Exception {
        aWindowedEntity();
        List<SchemaCard.Column> columns = new ArrayList<>(List.of(new SchemaCard.Column("commande", "text", "Order"),
            new SchemaCard.Column("echu", "numeric", "echu"), new SchemaCard.Column("montant", "numeric", "montant"),
            new SchemaCard.Column("_pra_echu_as_of", "date", "as of")));
        store.save(1L, "registry", new SchemaCard("credit",
            List.of(new SchemaCard.Table("connector.v_pralecture", "PraLecture", columns))));
        applyWindow(WINDOW_PROCESS.replace("\"{commande}\"", "\"{commande} {_pra_echu_as_of}\"")).statusCode(200);
        applyEntity(1L, ORDERS_NO_MONTANT).statusCode(200);
    }

    /**
     * A Process already reading a column its view lacks — left so before this judgment existed — refuses every apply of
     * its Entity while it is enabled, one that changes nothing included.
     */
    @Test
    void aProcessBlindBeforeTheApplyRefusesAnUnchangedReapply() throws Exception {
        aWindowedEntity();
        applyWindow(WINDOW_PROCESS.replace("echu > 100", "montant > 100")).statusCode(200);
        enable("pra-window", false).statusCode(200);
        applyEntity(1L, ORDERS_NO_MONTANT).statusCode(200);
        exec("UPDATE core.process_manifest SET enabled = true WHERE tenant_id = 1 AND name = 'pra-window'");
        applyEntity(1L, ORDERS_NO_MONTANT).statusCode(409)
            .body("error", is(columnGone("process pra-window reads 'montant' in spec.when")));
    }

    private Timestamp now() {
        return Jdbc.queryOne(adminDs, "ProcessApplyResourceIT.now", "SELECT clock_timestamp()", ps -> {},
            rs -> rs.getTimestamp(1)).orElseThrow();
    }

    /** What tenant 1's trail records of {@code pra-window} switched off since {@code since}: enabled, scope, reason. */
    private List<String> disablesAudited(Timestamp since) {
        return Jdbc.query(adminDs, "ProcessApplyResourceIT.audit", "SELECT changes->>'enabled' || ' ' || "
            + "(changes->>'scope') || ' ' || (changes->>'reason') FROM core.audit_outbox WHERE tenant_id = 1 "
            + "AND entity_type = 'Process' AND entity_key = 'pra-window' AND operation = 'UPDATE' "
            + "AND changes->>'enabled' = 'false' AND created_at >= ?", ps -> ps.setTimestamp(1, since),
            rs -> rs.getString(1));
    }

    /** Tenant 1's {@code pra-window}'s id. */
    private UUID praWindowId() {
        return Jdbc.queryOne(adminDs, "ProcessApplyResourceIT.praWindow", "SELECT id FROM core.process_manifest "
            + "WHERE tenant_id = 1 AND name = 'pra-window'", ps -> {}, rs -> rs.getObject(1, UUID.class)).orElseThrow();
    }

    /** The backend id of the transaction {@code c} holds open. */
    private static long pid(Connection c) throws Exception {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT pg_backend_pid()")) {
            rs.next();
            return rs.getLong(1);
        }
    }

    /** Until another backend waits on {@code holder}'s locks, or {@code work} is done without waiting; 20 s at most. */
    private void awaitBlockedBy(long holder, Future<?> work) throws Exception {
        for (int i = 0; i < 400 && !work.isDone(); i++) {
            boolean waits = Jdbc.queryOne(adminDs, "ProcessApplyResourceIT.blocked", "SELECT count(*) > 0 FROM "
                + "pg_stat_activity WHERE ? = ANY (pg_blocking_pids(pid))", ps -> ps.setLong(1, holder),
                rs -> rs.getBoolean(1)).orElseThrow();
            if (waits) return;
            Thread.sleep(50);
        }
    }

    /**
     * Ruling 26: a door holding a Process's row — an apply moving it, a delete — then takes its watch. A shared apply
     * disabling that Process takes them in the same order, before any reset of the view's watches: it waits on the row,
     * holding no watch, and the door takes the watch unwaited. Neither is aborted.
     */
    @Test
    void aDoorHoldingAProcessWhileASharedApplyDisablesItDeadlocksNothing() throws Exception {
        long hub = aSharedEntityWatchedByTenant1();
        UUID id = praWindowId();
        EntityManifest next = new EntityManifestParser().parse(ORDERS_ECHU_WINDOW);
        CompletableFuture<EntityViewCompiler.ApplyReport> apply;
        try (Connection door = adminDs.getConnection()) {
            door.setAutoCommit(false);
            try (Statement st = door.createStatement()) {
                st.execute("SET LOCAL lock_timeout = '20s'");
                st.executeUpdate("UPDATE core.process_manifest SET updated_at = now() WHERE tenant_id = 1 "
                    + "AND name = 'pra-window'");
            }
            apply = CompletableFuture.supplyAsync(() -> entityViews.applyReporting(next, ORDERS_ECHU_WINDOW, null, hub), TestThreads.OWN);
            awaitBlockedBy(pid(door), apply);
            try (Statement st = door.createStatement()) {
                st.executeQuery("SELECT 1 FROM core.process_row_watch WHERE tenant_id = 1 AND process_id = '" + id
                    + "' FOR UPDATE").close();
            }
            door.commit();
        }
        Assertions.assertInstanceOf(ScopeGuardedUpsert.Applied.class, apply.get(60, TimeUnit.SECONDS).outcome());
        listedPraWindow().body("find { it.name == 'pra-window' }.enabled", is(false));
    }

    /**
     * Ruling 26: a reset of the view's watches locks each of them first, then reads which Processes are enabled. An
     * enable in flight — its row written, its watch held, as the enable door does — is waited for, and its watch reset
     * with the others: read before the locks, it was taken for disabled and left un-reset.
     */
    @Test
    void aResetOfTheViewsWatchesWaitsForAnEnableInFlight() throws Exception {
        aWindowedEntity();
        applyWindow(WINDOW_PROCESS).statusCode(200);
        enable("pra-window", false).statusCode(200);
        UUID id = praWindowId();
        String cause = "a joined metric's definition changed (in the test)";
        CompletableFuture<Void> reset;
        try (Connection enabling = adminDs.getConnection()) {
            enabling.setAutoCommit(false);
            try (Statement st = enabling.createStatement()) {
                st.executeUpdate("UPDATE core.process_manifest SET enabled = true WHERE tenant_id = 1 AND name = 'pra-window'");
                st.executeQuery("SELECT 1 FROM core.process_row_watch WHERE tenant_id = 1 AND process_id = '" + id
                    + "' FOR UPDATE").close();
            }
            reset = CompletableFuture.runAsync(() -> Jdbc.transaction(adminDs, "ProcessApplyResourceIT.reset", c -> {
                RowWatchStore.resetAllOn(c, null, "connector.v_pralecture", cause);
            }), TestThreads.OWN);
            awaitBlockedBy(pid(enabling), reset);
            enabling.commit();
        }
        reset.get(60, TimeUnit.SECONDS);
        Assertions.assertEquals(cause, Jdbc.queryOne(adminDs, "ProcessApplyResourceIT.cause", "SELECT baseline_cause "
            + "FROM core.process_row_watch WHERE tenant_id = 1 AND process_id = ?", ps -> ps.setObject(1, id),
            rs -> rs.getString(1)).orElseThrow(), "the enabled Process's watch is reset");
    }

    /**
     * Ruling 26: an enable fails closed when its Entity's stored definition cannot be read: nothing is enabled unjudged,
     * for the Entity's next apply may judge nothing (it judges only a change to what makes a window).
     */
    @Test
    void anEnableIsRefusedWhileItsEntitysStoredDefinitionCannotBeRead() throws Exception {
        aWindowedEntity();
        applyWindow(WINDOW_PROCESS).statusCode(200);
        enable("pra-window", false).statusCode(200);
        exec("UPDATE connector.entity_manifest SET yaml_text = 'kind: Entity' || chr(10) || 'name: PraLecture' || chr(10) "
            + "|| 'match: [commande' || chr(10) WHERE name = 'pralecture'");
        enable("pra-window", true).statusCode(409).body("error", is("process pra-window cannot be enabled: the stored "
            + "definition of its Entity cannot be read — its owner applies it again first, the hub's administrator for a "
            + "shared Entity"));
        listedPraWindow().body("find { it.name == 'pra-window' }.enabled", is(false));
    }

    /**
     * Ruling 27: what a reset of the view's watches reads once it holds them is which Processes are still enabled ON THE
     * VIEW. One moved off it meanwhile — its row written, its watch held, as an apply moving it does — is not reset
     * under the view's cause.
     */
    @Test
    void aResetOfTheViewsWatchesLeavesAProcessMovedOffItMeanwhile() throws Exception {
        aWindowedEntity();
        applyWindow(WINDOW_PROCESS).statusCode(200);
        UUID id = praWindowId();
        String cause = "a joined metric's definition changed (in the test)";
        CompletableFuture<Void> reset;
        try (Connection moving = adminDs.getConnection()) {
            moving.setAutoCommit(false);
            try (Statement st = moving.createStatement()) {
                st.executeUpdate("UPDATE core.process_manifest SET on_table = 'connector.t_pra_commandes' "
                    + "WHERE tenant_id = 1 AND name = 'pra-window'");
                st.executeQuery("SELECT 1 FROM core.process_row_watch WHERE tenant_id = 1 AND process_id = '" + id
                    + "' FOR UPDATE").close();
            }
            reset = CompletableFuture.runAsync(() -> Jdbc.transaction(adminDs, "ProcessApplyResourceIT.reset", c -> {
                RowWatchStore.resetAllOn(c, null, "connector.v_pralecture", cause);
            }), TestThreads.OWN);
            awaitBlockedBy(pid(moving), reset);
            moving.commit();
        }
        reset.get(60, TimeUnit.SECONDS);
        Assertions.assertNotEquals(cause, Jdbc.queryOne(adminDs, "ProcessApplyResourceIT.cause", "SELECT baseline_cause "
            + "FROM core.process_row_watch WHERE tenant_id = 1 AND process_id = ?", ps -> ps.setObject(1, id),
            rs -> rs.getString(1)).orElseThrow(), "the Process moved off the view is not reset under its cause");
    }

    /**
     * Ruling 27: an enable fails closed when the Entity under its Process's view exists but its tenant does not read it —
     * another tenant's: that Entity's applies judge only its owner's Processes. The refusal names no owner. (No door
     * lets such a Process be declared; one left from before owners is written here by hand.)
     */
    @Test
    void anEnableIsRefusedWhenItsViewsEntityIsAnotherTenants() throws Exception {
        aWindowedEntity();   // PraLecture is tenant 1's
        exec("INSERT INTO core.process_manifest (tenant_id, name, yaml_text, scope, on_table, emit_type, enabled) VALUES "
            + "(2, 'pra-other', $y$" + WINDOW_PROCESS.replace("pra-window", "pra-other") + "$y$, 'credit', "
            + "'connector.v_pralecture', 'decision.pra-other', false)");
        given().header("X-Tenant-Id", "2").contentType("application/json").body("{\"enabled\": true}")
            .when().put("/api/processes/pra-other/enabled").then().statusCode(409)
            .body("error", is("process pra-other cannot be enabled: the Entity under its view is not one this tenant "
                + "reads"));
        Assertions.assertFalse(Jdbc.queryOne(adminDs, "ProcessApplyResourceIT.otherEnabled", "SELECT enabled FROM "
            + "core.process_manifest WHERE tenant_id = 2 AND name = 'pra-other'", ps -> {}, rs -> rs.getBoolean(1))
            .orElseThrow());
    }

    /** {@code pra-window} on the Entity's source table instead, reading a column of it. */
    private static final String ON_THE_TABLE = """
        apiVersion: apps.lumnik.io/v1
        kind: Process
        metadata: { name: pra-window }
        spec:
          scope: credit
          on: { event: data.row.changed, table: connector.t_pra_commandes }
          when: [ "montant > 100" ]
          emit: { type: decision.pra-window, message: "{commande}" }
        """;

    /** What the shared Entity's apply judges of the roll of the Processes on its view, as the definition it writes. */
    private RowRollFit.Judged judged(long hub, String yaml) {
        EntityManifest next = new EntityManifestParser().parse(yaml);
        return Jdbc.transaction(adminDs, "ProcessApplyResourceIT.judge", c -> {
            return RowRollFit.judge(c, metricStore, next, hub, null);
        });
    }

    private void disable(RowRollFit.Judged judged) {
        Jdbc.transaction(adminDs, "ProcessApplyResourceIT.disable", c -> {
            RowRollFit.disable(c, judged.elsewhere());
        });
    }

    /**
     * Ruling 24: the apply disables the Process it judged, and only that one. Moved onto a table between the judgment
     * and the disable — a door that takes no lock on this Entity — it is another Process: it stays enabled, no reason.
     */
    @Test
    void aProcessMovedBetweenTheJudgmentAndTheDisableStaysEnabled() throws Exception {
        long hub = aSharedEntityWatchedByTenant1();
        RowRollFit.Judged judged = judged(hub, ORDERS_ECHU_WINDOW);
        Assertions.assertEquals(1, judged.elsewhere().size(), "tenant 1's pra-window is judged unfit");
        store.save(1L, "registry", new SchemaCard("credit", List.of(new SchemaCard.Table("connector.t_pra_commandes",
            "Commandes", List.of(new SchemaCard.Column("commande", "text", "Order"),
                new SchemaCard.Column("montant", "numeric", "Amount"))))));
        applyWindow(ON_THE_TABLE).statusCode(200);
        disable(judged);
        listedPraWindow().body("find { it.name == 'pra-window' }.table", is("connector.t_pra_commandes"))
            .body("find { it.name == 'pra-window' }.enabled", is(true))
            .body("find { it.name == 'pra-window' }.reason", nullValue());
    }

    /** Ruling 24: a Process deleted between the judgment and the disable is skipped: the apply never fails on it. */
    @Test
    void aProcessDeletedBetweenTheJudgmentAndTheDisableIsSkipped() throws Exception {
        long hub = aSharedEntityWatchedByTenant1();
        RowRollFit.Judged judged = judged(hub, ORDERS_ECHU_WINDOW);
        Assertions.assertEquals(1, judged.elsewhere().size(), "tenant 1's pra-window is judged unfit");
        given().header("X-Tenant-Id", "1").when().delete("/api/processes/pra-window").then().statusCode(204);
        Assertions.assertDoesNotThrow(() -> disable(judged));
        listedPraWindow().body("name", not(hasItem("pra-window")));
    }

    @Test
    void appliesAndLists() {
        given().config(YamlBody.CONFIG).header("X-Tenant-Id", "1").contentType("application/yaml").body(MANIFEST)
        .when().post("/api/processes/apply")
        .then().statusCode(200)
            .body("name", is("gold-arrive"))
            .body("table", is("connector.t_proc_demo"))
            .body("emit", is("decision.gold-arrive"));

        given().header("X-Tenant-Id", "1")
        .when().get("/api/processes")
        .then().statusCode(200)
            .body("name", hasItem("gold-arrive"))
            .body("enabled", hasItem(true));
    }

    @Test
    void refusesAnUnknownKeyWithTheHonoredSurface() {
        given().config(YamlBody.CONFIG).header("X-Tenant-Id", "1").contentType("application/yaml")
            .body(MANIFEST.replace("scope: procdesk", "scope: procdesk\n  scop: x"))
        .when().post("/api/processes/apply")
        .then().statusCode(400)
            .body("error", equalTo("unknown key(s) in the manifest: spec.scop — kind:Process honors "
                + ProcessManifestParser.honoredSurface()));
    }

    @Test
    void manifestIsRetrievable() {
        given().config(YamlBody.CONFIG).header("X-Tenant-Id", "1").contentType("application/yaml").body(MANIFEST)
            .post("/api/processes/apply").then().statusCode(200);

        String yaml = given().header("X-Tenant-Id", "1")
        .when().get("/api/processes/gold-arrive/manifest")
        .then().statusCode(200).extract().asString();
        Assertions.assertTrue(yaml.contains("kind: Process"), yaml);
        Assertions.assertTrue(yaml.contains("segment=GOLD"), yaml);
    }

    @Test
    void unknownManifestIs404() {
        given().header("X-Tenant-Id", "1")
        .when().get("/api/processes/nope/manifest")
        .then().statusCode(404);
    }

    @Test
    void applyIsAnUpsert() {
        given().config(YamlBody.CONFIG).header("X-Tenant-Id", "1").contentType("application/yaml").body(MANIFEST)
            .post("/api/processes/apply").then().statusCode(200);
        given().config(YamlBody.CONFIG).header("X-Tenant-Id", "1").contentType("application/yaml")
            .body(MANIFEST.replace("GOLD!", "GOLD encore"))
            .post("/api/processes/apply").then().statusCode(200);
        given().header("X-Tenant-Id", "1").when().get("/api/processes")
        .then().body("findAll { it.name == 'gold-arrive' }", hasSize(1));
    }

    @Test
    void refusesAnOutOfDomainCondition_400() {
        given().config(YamlBody.CONFIG).header("X-Tenant-Id", "1").contentType("application/yaml")
            .body(MANIFEST.replace("segment=GOLD", "segment=PLATINUM"))
        .when().post("/api/processes/apply")
        .then().statusCode(400)
            .body("error", containsString("PLATINUM"))
            .body("error", containsString("GOLD, SILVER"));
    }

    @Test
    void refusesAnUnknownTriggerTable_400() {
        given().config(YamlBody.CONFIG).header("X-Tenant-Id", "1").contentType("application/yaml")
            .body(MANIFEST.replace("connector.t_proc_demo", "connector.t_ghost"))
        .when().post("/api/processes/apply")
        .then().statusCode(400)
            .body("error", containsString("t_ghost"));
    }

    @Test
    void unknownScope_404() {
        given().config(YamlBody.CONFIG).header("X-Tenant-Id", "1").contentType("application/yaml")
            .body(MANIFEST.replace("procdesk", "ghostscope"))
        .when().post("/api/processes/apply")
        .then().statusCode(404);
    }

    @Test
    void withoutTenant_401() {
        given().config(YamlBody.CONFIG).contentType("application/yaml").body(MANIFEST)
        .when().post("/api/processes/apply")
        .then().statusCode(401);
    }

    @Test
    void refusesAMessageReferencingAnUnknownColumn_400() {
        given().config(YamlBody.CONFIG).header("X-Tenant-Id", "1").contentType("application/yaml")
            .body(MANIFEST.replace("GOLD!", "Client {segmen} arrive"))
        .when().post("/api/processes/apply")
        .then().statusCode(400)
            .body("error", containsString("{segmen}"))
            .body("error", containsString("connector.t_proc_demo"));
    }

    @Test
    void appliesAValidTemplatedMessage_200() {
        given().config(YamlBody.CONFIG).header("X-Tenant-Id", "1").contentType("application/yaml")
            .body(MANIFEST.replace("GOLD!", "Client {code} en {segment}"))
        .when().post("/api/processes/apply")
        .then().statusCode(200);
    }

    @Test
    void acceptsAThresholdCondition_andRefusesANonOrderedValue_400() {
        given().config(YamlBody.CONFIG).header("X-Tenant-Id", "1").contentType("application/yaml")
            .body(MANIFEST.replace("segment=GOLD", "code>=100"))
        .when().post("/api/processes/apply")
        .then().statusCode(200);

        given().config(YamlBody.CONFIG).header("X-Tenant-Id", "1").contentType("application/yaml")
            .body(MANIFEST.replace("segment=GOLD", "segment>abc"))
        .when().post("/api/processes/apply")
        .then().statusCode(400)
            .body("error", containsString("not a number or ISO date"));
    }

    /** #1830: a column operand is written {column}, quoted in a YAML flow list; the door checks the right-hand column too. */
    @Test
    void acceptsAColumnOperand_andRefusesAnUnknownRightHandColumn_400() {
        given().config(YamlBody.CONFIG).header("X-Tenant-Id", "1").contentType("application/yaml")
            .body(MANIFEST.replace("segment=GOLD", "\"code={segment}\""))
        .when().post("/api/processes/apply")
        .then().statusCode(200);

        given().config(YamlBody.CONFIG).header("X-Tenant-Id", "1").contentType("application/yaml")
            .body(MANIFEST.replace("segment=GOLD", "\"code={nowhere}\""))
        .when().post("/api/processes/apply")
        .then().statusCode(400)
            .body("error", containsString("nowhere"));
    }

    /**
     * A decision's {@code source} is {@code process:<name>} in a VARCHAR(120) column: a longer name used to apply cleanly and then
     * lose every decision to a 22001. Refused at the door; a process already stored is still loaded.
     */
    @Test
    void refusesANameLongerThanTheSourceColumnHolds_400() {
        String longest = "x".repeat(112);
        given().config(YamlBody.CONFIG).header("X-Tenant-Id", "1").contentType("application/yaml")
            .body(MANIFEST.replace("gold-arrive", longest))
        .when().post("/api/processes/apply")
        .then().statusCode(200);

        given().config(YamlBody.CONFIG).header("X-Tenant-Id", "1").contentType("application/yaml")
            .body(MANIFEST.replace("gold-arrive", longest + "x"))
        .when().post("/api/processes/apply")
        .then().statusCode(400)
            .body("error", containsString("metadata.name"))
            .body("error", containsString("112"));
    }

    private void registerCrm() {
        exec("DELETE FROM connector.dynamic_table WHERE tenant_id = 1 AND mapping_id = 'proc-crm'");
        exec("INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, schema_inferred) "
            + "VALUES (1, 'proc-crm', 'connector', 't_proc_crm', '{}'::jsonb)");
    }

    /** Replaces the stored Entity (the registry's copy is dropped, so the door re-reads the row). */
    private void storeEntity(String yaml) {
        exec("DELETE FROM connector.entity_manifest WHERE name = 'procfused'");
        try (Connection c = adminDs.getConnection();
             var ps = c.prepareStatement("INSERT INTO connector.entity_manifest (name, yaml_text) VALUES (?, ?)")) {
            ps.setString(1, "procfused");
            ps.setString(2, yaml);
            ps.executeUpdate();
        } catch (Exception e) { throw new RuntimeException(e); }
        entities.remove("procfused");
    }

    private ValidatableResponse applyOnFusedView() {
        return given().config(YamlBody.CONFIG).header("X-Tenant-Id", "1").contentType("application/yaml")
            .body(MANIFEST.replace("connector.t_proc_demo", "connector.v_procfused"))
        .when().post("/api/processes/apply").then();
    }

    /**
     * #482, then #1833. A fused entity view is in the card, and nothing writes rows INTO a view. A Process on a
     * {@code match:} Entity fires on a change in the Entity's SOURCE tables (#1833), so the door asks of each source
     * what it asked of a trigger table before: that a connector's row writer fills it. A source it cannot fire on
     * would leave the process silent for that source for ever.
     */
    @Test
    void refusesAProcessOnAnEntityWhoseSourceCannotFire_400() {
        applyOnFusedView().statusCode(400)
            .body("error", containsString("connector.t_proc_crm"))
            .body("error", containsString("connector.v_procfused"))
            .body("error", containsString("data.row.changed"));

        given().header("X-Tenant-Id", "1").when().get("/api/processes")
        .then().statusCode(200).body("name", not(hasItem("gold-arrive")));
    }

    @Test
    void appliesAProcessOnAMatchEntityWhoseSourcesAllFire() {
        registerCrm();
        applyOnFusedView().statusCode(200);

        given().header("X-Tenant-Id", "1").when().get("/api/processes")
        .then().statusCode(200).body("name", hasItem("gold-arrive"));
    }

    /**
     * #2300: a row Process on an Entity's view reads its formulas as it reads a mapped column — in {@code when}, in the
     * message and in {@code emit.fields} — and a name the view does not carry is refused as any other.
     */
    @Test
    void aProcessReadsAnEntitysFormula() throws Exception {
        EntityFormulaFixture fixture = new EntityFormulaFixture(adminDs, entityViews, entities, metrics, store);
        try {
            fixture.seed(List.of(1L));
            fixture.apply(EntityFormulaFixture.commercial(EntityFormulaFixture.TAUX));
            store.save(1L, "registry", new SchemaCard("ventes", List.of(new SchemaCard.Table("connector.v_efcommercial",
                "EfCommercial", List.of(new SchemaCard.Column("matricule", "text", "Matricule"))))));

            given().config(YamlBody.CONFIG).header("X-Tenant-Id", "1").contentType("application/yaml")
                .body(formulaProcess("{taux_encaisse}")).when().post("/api/processes/apply").then().statusCode(200);
            given().config(YamlBody.CONFIG).header("X-Tenant-Id", "1").contentType("application/yaml")
                .body(formulaProcess("{taux_encais}")).when().post("/api/processes/apply").then().statusCode(400)
                .body("error", containsString("message references {taux_encais} \u2014 not a column of "
                    + "connector.v_efcommercial"));
        } finally {
            exec("DELETE FROM core.process_manifest WHERE tenant_id = 1");
            fixture.drop();
        }
    }

    private static String formulaProcess(String message) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Process
            metadata: { name: ef-taux-bas }
            spec:
              scope: ventes
              on: { event: data.row.changed, table: connector.v_efcommercial }
              when: [ "taux_encaisse>=90" ]
              emit: { type: decision.ef-taux, message: "Taux %s", fields: [ taux_encaisse ] }
            """.formatted(message);
    }

    private static final String ENTITY_WITH_JOINS = """
        kind: Entity
        name: ProcFused
        match: [code]
        scopes: [procdesk]
        sources:
          - table: t_proc_demo
            map: { code: code, segment: segment }
        joins:
          - table: t_proc_crm
            from: code
            to: code
            map: { segment: crm_segment }
        """;

    /** #1834: a lookup change fans out to the fused rows, so an Entity with {@code joins:} is served. */
    @Test
    void appliesAProcessOnAnEntityWithJoins() {
        registerCrm();
        storeEntity(ENTITY_WITH_JOINS);
        applyOnFusedView().statusCode(200);
    }

    /** A lookup nothing writes events for would never re-evaluate the rows it reaches: said at apply, with the table named. */
    @Test
    void refusesAProcessOnAnEntityWhoseLookupCannotFire_400() {
        storeEntity(ENTITY_WITH_JOINS);   // t_proc_crm is not a table a connector registered
        applyOnFusedView().statusCode(400)
            .body("error", containsString("joins connector.t_proc_crm"))
            .body("error", containsString("data.row.changed"));
    }

    /** Another node re-applied the Entity as a resolution one; this node's registry still holds the old shape. The door decides on the stored row. */
    @Test
    void decidesOnTheStoredEntity_notOnThisNodesCopy() {
        registerCrm();
        applyOnFusedView().statusCode(200);   // loads the plain Entity into the registry
        exec("UPDATE connector.entity_manifest SET yaml_text = $y$"
            + """
            kind: Entity
            name: ProcFused
            scopes: [procdesk]
            sources:
              - table: t_proc_demo
                map: { code: code, segment: segment }
              - table: t_proc_crm
                map: { code: code, segment: segment }
            resolution:
              identity:
                t_proc_demo: code
                t_proc_crm: code
              cascade:
                - id: by-code
                  exact: { fields: [code] }
            """
            + "$y$ WHERE name = 'procfused'");   // the registry is NOT told

        applyOnFusedView().statusCode(400).body("error", containsString("resolution:"));
    }

    /**
     * #1846: an Entity's view is in the cards of the Entity's own {@code scopes:} only, and the door asks the card of the
     * Process's scope for {@code on.table}. A Process of one scope cannot name the view of an Entity of another, so its
     * decisions can never carry fused fields of rows outside its scope.
     */
    @Test
    void refusesAProcessOnTheViewOfAnEntityThatIsNotInItsScope_400() {
        registerCrm();
        List<SchemaCard.Column> cols = List.of(new SchemaCard.Column("code", "text", "Code"));
        store.save(1L, "registry", new SchemaCard("procdesk", List.of(
            new SchemaCard.Table("connector.t_proc_demo", "Demo", cols))));   // the Entity is declared for another scope

        applyOnFusedView().statusCode(400).body("error", containsString("is not in the 'procdesk' scope"));
    }

    /** #1846: a stored Entity another version wrote and this one cannot read is a refusal that says so, not a 500. */
    @Test
    void refusesAProcessWhenTheStoredEntityCannotBeRead_400() {
        registerCrm();
        storeEntity("kind: Entity\nname: ProcFused\nmatch: [code\n");

        // who may apply it again, never a name: a tenant cannot apply a shared Entity (ruling 28)
        applyOnFusedView().statusCode(400).body("error", is("spec.on.table 'connector.v_procfused' is the view of an "
            + "Entity whose stored definition cannot be read — its owner applies it again first, the hub's administrator "
            + "for a shared Entity"));
    }

    @Test
    void refusesAProcessOnAResolutionEntity_400() {
        registerCrm();
        storeEntity("""
            kind: Entity
            name: ProcFused
            scopes: [procdesk]
            sources:
              - table: t_proc_demo
                map: { code: code, segment: segment }
              - table: t_proc_crm
                map: { code: code, segment: segment }
            resolution:
              identity:
                t_proc_demo: code
                t_proc_crm: code
              cascade:
                - id: by-code
                  exact: { fields: [code] }
            """);
        applyOnFusedView().statusCode(400)
            .body("error", containsString("resolution:"))
            .body("error", containsString("procfused"));
    }

    @Test
    void validatesTheKeyAndTheConditionsAgainstTheEntityCard() {
        registerCrm();
        given().config(YamlBody.CONFIG).header("X-Tenant-Id", "1").contentType("application/yaml")
            .body(MANIFEST.replace("connector.t_proc_demo", "connector.v_procfused")
                .replace("emit: {", "emit: { key: nowhere,"))
        .when().post("/api/processes/apply")
        .then().statusCode(400)
            .body("error", containsString("spec.emit.key names nowhere"))
            .body("error", containsString("connector.v_procfused"));

        given().config(YamlBody.CONFIG).header("X-Tenant-Id", "1").contentType("application/yaml")
            .body(MANIFEST.replace("connector.t_proc_demo", "connector.v_procfused")
                .replace("segment=GOLD", "\"code={nowhere}\""))
        .when().post("/api/processes/apply")
        .then().statusCode(400)
            .body("error", containsString("nowhere"));
    }

    /**
     * #1816: the hybrid writer stages data.row.changed now, so a Process on an {@code ext.*} target a
     * connector run registered is accepted.
     */
    @Test
    void appliesAProcessOnARegisteredHybridTarget() {
        given().config(YamlBody.CONFIG).header("X-Tenant-Id", "1").contentType("application/yaml")
            .body(MANIFEST.replace("connector.t_proc_demo", "ext.proc_hybrid"))
        .when().post("/api/processes/apply")
        .then().statusCode(200).body("table", is("ext.proc_hybrid"));
    }

    /**
     * #482, the shape the first fix waved through: a card can carry a table no connector ever
     * registered. The guard asks the positive question — is there a registry row — so a name
     * nothing writes into is refused.
     */
    @Test
    void refusesAProcessOnAnExtNameNothingRegistered_400() {
        exec("DELETE FROM connector.dynamic_table WHERE tenant_id = 1 AND mapping_id = 'hybrid:ext.proc_hybrid'");
        given().config(YamlBody.CONFIG).header("X-Tenant-Id", "1").contentType("application/yaml")
            .body(MANIFEST.replace("connector.t_proc_demo", "ext.proc_hybrid"))
        .when().post("/api/processes/apply")
        .then().statusCode(400)
            .body("error", containsString("ext.proc_hybrid"))
            .body("error", containsString("cannot fire"))
            // A hybrid table lives in the schema its target names, not only in ext (#1816).
            .body("error", containsString(
                "a hybrid table, <schema>.<name>, usually ext.<name> (a REST endpoint's target or a one-shot ingest)"));
    }

    // ── Disable and delete: the two gestures a declared process never had (#487) ─

    @Test
    void disableStopsItFiringAndEnablePutsItBack() {
        given().config(YamlBody.CONFIG).header("X-Tenant-Id", "1").contentType("application/yaml").body(MANIFEST)
            .post("/api/processes/apply").then().statusCode(200);

        given().header("X-Tenant-Id", "1").contentType("application/json").body("{\"enabled\": false}")
        .when().put("/api/processes/gold-arrive/enabled")
        .then().statusCode(200).body("enabled", is(false));

        given().header("X-Tenant-Id", "1").when().get("/api/processes")
        .then().body("find { it.name == 'gold-arrive' }.enabled", is(false));

        given().header("X-Tenant-Id", "1").contentType("application/json").body("{\"enabled\": true}")
            .put("/api/processes/gold-arrive/enabled").then().statusCode(200);
        given().header("X-Tenant-Id", "1").when().get("/api/processes")
        .then().body("find { it.name == 'gold-arrive' }.enabled", is(true));
    }

    @Test
    void deleteRemovesItAndTheSecondDeleteIs404() {
        given().config(YamlBody.CONFIG).header("X-Tenant-Id", "1").contentType("application/yaml").body(MANIFEST)
            .post("/api/processes/apply").then().statusCode(200);

        given().header("X-Tenant-Id", "1").when().delete("/api/processes/gold-arrive")
        .then().statusCode(204);

        given().header("X-Tenant-Id", "1").when().get("/api/processes")
        .then().body("findAll { it.name == 'gold-arrive' }", hasSize(0));

        // An unknown name is the same 404 the manifest door answers — one boundary, one word.
        given().header("X-Tenant-Id", "1").when().delete("/api/processes/gold-arrive")
        .then().statusCode(404).body("error", containsString("gold-arrive"));
    }

    @Test
    void enabledWithoutABody_400() {
        given().config(YamlBody.CONFIG).header("X-Tenant-Id", "1").contentType("application/yaml").body(MANIFEST)
            .post("/api/processes/apply").then().statusCode(200);
        given().header("X-Tenant-Id", "1").contentType("application/json").body("{}")
        .when().put("/api/processes/gold-arrive/enabled")
        .then().statusCode(400).body("error", containsString("enabled"));
    }

    @Test
    void deleteWithoutTenant_401() {
        given().when().delete("/api/processes/gold-arrive").then().statusCode(401);
    }
}
