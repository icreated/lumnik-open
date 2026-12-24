package io.lumnik.hub.entity;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.agroal.api.AgroalDataSource;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.ask.SchemaCardStore;
import io.lumnik.hub.metric.MetricCompiler;
import io.lumnik.hub.metric.MetricDefinitionLock;
import io.lumnik.hub.metric.MetricManifestParser;
import io.lumnik.hub.metric.MetricStore;
import io.lumnik.hub.metric.MetricViewCompiler;
import io.lumnik.hub.metric.MetricViewCompiler.MetricApplyResult;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.RegisteredTables;
import io.lumnik.hub.testsupport.RowWatchFixture;
import io.lumnik.hub.testsupport.TestTables;
import io.lumnik.hub.testsupport.TestThreads;
import io.lumnik.hub.testsupport.YamlBody;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import io.lumnik.common.sql.Jdbc;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #2288: what the Entity's apply refuses of a metric join, by the door, each a {@code 400} saying the structure; and a
 * row Process refused on an Entity that joins a metric (its publication would not re-evaluate the rows yet), both ways.
 */
@QuarkusTest
class EntityMetricJoinApplyIT {

    private static final long T = 2L;
    private static final List<String> METRICS = List.of("emja_echu", "emja_flat", "emja_month", "emja_shared",
        "emja_cyc");

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject EntityViewCompiler entities;
    @Inject MetricViewCompiler metrics;
    @Inject SchemaCardStore cards;
    @Inject MetricStore metricStore;

    private static String invoices(String joins) {
        return """
            kind: Entity
            name: EmjaFacture
            scopes: [credit]
            match: [facture]
            sources:
              - table: t_emja_factures
                map: { facture: facture, client: client, solde: solde, echeance: echeance }
            """ + joins;
    }

    private static String orders(String scopes, String joins) {
        return """
            kind: Entity
            name: EmjaCommande
            scopes: %s
            match: [commande]
            sources:
              - table: t_emja_commandes
                map: { commande: commande, client: client }
            """.formatted(scopes) + joins;
    }

    private static String join(String metric, String on, String map) {
        return "joins:\n  - metric: " + metric + "\n    on: " + on + "\n    map: " + map + "\n";
    }

    private static String metric(String name, String entity, String scope, String by, boolean materialize) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: %s
            spec:
              scope: %s
              title: Échu
              source:
                entity: %s
              materialize: %s
              by: %s
              measures:
                echu: { sum: solde, unit: EUR }
            """.formatted(name, scope, entity, materialize, by);
    }

    private static String ordersMetric(String name) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: %s
            spec:
              scope: credit
              title: Commandes
              source:
                entity: EmjaCommande
              materialize: true
              by: [client]
              measures:
                commandes: { count: rows }
            """.formatted(name);
    }

    @BeforeEach
    void seed() throws Exception {
        clean();
        EntitySourceTableFixture.create(adminDs, T, "t_emja_factures", "v_emjafacture", "facture", "client",
            "solde numeric", "echeance date");
        EntitySourceTableFixture.create(adminDs, T, "t_emja_commandes", "v_emjacommande", "commande", "client");
        RegisteredTables.register(adminDs, T, "t_emja_factures");
        RegisteredTables.register(adminDs, T, "t_emja_commandes");
        applyHere(invoices(""));
        applyMetric(metric("emja_echu", "EmjaFacture", "credit", "[client]", true));
    }

    @AfterEach
    void clean() {
        execSql(adminDs, "DELETE FROM core.process_manifest WHERE name = 'emja-gros'");
        execSql(adminDs, "DELETE FROM connector.dynamic_table WHERE mapping_id = 'emja-commandes'");
        execSql(adminDs, "DELETE FROM core.workflow_manifest WHERE name = 'emja-echu'");
        execSql(adminDs, "DROP VIEW IF EXISTS connector.v_emjavue CASCADE");
        execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name = 'emjavue'");
        execSql(adminDs, "DROP VIEW IF EXISTS connector.v_emjacommande, connector.v_emjafacture CASCADE");
        for (String m : METRICS) {
            execSql(adminDs, "DROP VIEW IF EXISTS " + MetricCompiler.viewName(m) + ", " + MetricCompiler.computeViewName(m));
            execSql(adminDs, "DELETE FROM core.metric_manifest WHERE name = '" + m + "'");
            execSql(adminDs, "DELETE FROM core.metric_definition WHERE name = '" + m + "'");
        }
        execSql(adminDs, "DROP VIEW IF EXISTS connector.v_emjapartage");
        execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name IN ('emjacommande', 'emjafacture', 'emjapartage')");
        TestTables.dropHeld(adminDs, "connector", "t_emja_factures", "t_emja_commandes");
        execSql(adminDs, "DELETE FROM connector.dynamic_table WHERE table_name IN ('t_emja_factures', 't_emja_commandes')");
    }

    private void applyHere(String yaml) {
        entities.apply(new EntityManifestParser().parse(yaml), yaml, null, T);
    }

    private void applyMetric(String yaml) {
        assertThat(metrics.apply(MetricManifestParser.INSTANCE.parse(yaml), yaml, null, T))
            .isInstanceOf(MetricApplyResult.Applied.class);
    }

    private ValidatableResponse apply(String yaml) {
        return given().config(YamlBody.CONFIG).header("X-Tenant-Id", String.valueOf(T)).contentType("application/yaml")
            .body(yaml).post("/api/entities/apply").then();
    }

    private void refused(String yaml, String... words) {
        ValidatableResponse r = apply(yaml).statusCode(400);
        for (String w : words) r.body("error", Matchers.containsString(w));
    }

    @Test
    void aJoinThatHoldsIsApplied() {
        apply(orders("[credit]", join("emja_echu", "{ client: client }", "{ echu: echu }"))).statusCode(200);
    }

    /**
     * #2489: applied first in a unit its column does not hold yet, a metric an Entity joins waits invalid as any other —
     * its Entity applied first would invalidate it just the same, so a refusal protected nothing (#2483 review).
     */
    @Test
    void aJoinedMetricInAUnitItsColumnDoesNotHoldWaitsInvalidAsAnyOther() {
        applyHere(invoices("") + "columns:\n  solde: { unit: EUR }\n");
        apply(orders("[credit]", join("emja_echu", "{ client: client }", "{ echu: echu }"))).statusCode(200);
        given().config(YamlBody.CONFIG).header("X-Tenant-Id", String.valueOf(T)).contentType("application/yaml")
            .body(metric("emja_echu", "EmjaFacture", "credit", "[client]", true).replace("unit: EUR", "unit: USD"))
            .post("/api/metrics/apply").then().statusCode(200).body("status", Matchers.equalTo("invalid"))
            .body("invalidReason", Matchers.equalTo("spec.measures.echu.unit: the measure declares USD, and its column "
                + "solde holds EUR — EUR and USD are two currencies, and the hub never converts one: read the amount "
                + "your source already converted, or keep each currency apart; the metric waits, invalid, until they "
                + "agree"));
        // #2489 review: its joiner, applied again meanwhile, is refused with why — not « apply it again first »
        refused(orders("[credit]", join("emja_echu", "{ client: client }", "{ echu: echu }")),
            "joins: metric 'emja_echu' is invalid: spec.measures.echu.unit: the measure declares USD");
    }

    @Test
    void anUnknownMetricIsRefused() {
        refused(orders("[credit]", join("emja_nope", "{ client: client }", "{ echu: echu }")), "emja_nope",
            "no metric");
    }

    @Test
    void aMetricThatIsNotMaterialisedIsRefused() {
        applyMetric(metric("emja_flat", "EmjaFacture", "credit", "[client]", false));
        refused(orders("[credit]", join("emja_flat", "{ client: client }", "{ echu: echu }")), "emja_flat",
            "materialize: true");
    }

    @Test
    void onMustBeTheMetricsWholeBy() {
        refused(orders("[credit]", join("emja_echu", "{ facture: commande }", "{ echu: echu }")), "emja_echu",
            "[client]");
    }

    @Test
    void aMetricGroupedByAPeriodIsRefused() {
        applyMetric(metric("emja_month", "EmjaFacture", "credit", "[client, { month: echeance }]", true));
        refused(orders("[credit]", join("emja_month", "{ client: client }", "{ echu: echu }")), "emja_month",
            "period");
    }

    @Test
    void anUnknownMeasureIsRefused() {
        refused(orders("[credit]", join("emja_echu", "{ client: client }", "{ total: echu }")), "emja_echu",
            "'total' is not a measure");
    }

    @Test
    void aSharedMetricIsNotATenantsToJoin() {
        String shared = invoices("").replace("EmjaFacture", "EmjaPartage");
        entities.apply(new EntityManifestParser().parse(shared), shared, null, DeploymentTenancy.HUBADMIN_TENANT);
        String yaml = metric("emja_shared", "EmjaPartage", "credit", "[client]", true);
        assertThat(metrics.apply(MetricManifestParser.INSTANCE.parse(yaml), yaml, null, DeploymentTenancy.HUBADMIN_TENANT))
            .isInstanceOf(MetricApplyResult.Applied.class);
        refused(orders("[credit]", join("emja_shared", "{ client: client }", "{ echu: echu }")), "emja_shared",
            "its own owner");
    }

    @Test
    void aMetricDoesNotReadAColumnJoinedFromAMetric() {
        apply(orders("[credit]", join("emja_echu", "{ client: client }", "{ echu: echu }"))).statusCode(200);
        String yaml = """
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: emja_cyc
            spec:
              scope: credit
              title: Échu des commandes
              source:
                entity: EmjaCommande
              materialize: true
              by: [client]
              measures:
                total: { sum: echu, unit: EUR }
            """;
        given().config(YamlBody.CONFIG).header("X-Tenant-Id", String.valueOf(T)).contentType("application/yaml")
            .body(yaml).post("/api/metrics/apply").then().statusCode(400)
            .body("error", Matchers.containsString("echu"));
    }

    @Test
    void aBoundCallerLearnsNothingOfAMetricOutsideItsScopes() {
        // the preflight alone: the door's source checks would refuse this caller first, for its own reasons
        EntityManifest m = new EntityManifestParser().parse(
            orders("[sales]", join("emja_echu", "{ client: client }", "{ echu: echu }")));
        assertThatThrownBy(() -> Jdbc.transaction(adminDs, "EntityMetricJoinApplyIT.bound", c -> {
            MetricJoinSql.preflight(c, m, T, metricStore, Set.of("sales"));
        })).isInstanceOf(MetricJoinRefusedException.class).hasMessageContaining("no metric of that name")
            .hasMessageNotContaining("credit");
    }

    @Test
    void aBoundCallerIsNotToldOfACycleThroughAMetricOutsideItsScopes() {
        applyHere(orders("[credit]", ""));
        applyMetric(ordersMetric("emja_cyc"));   // over EmjaCommande, in credit: joining it closes a cycle
        EntityManifest m = new EntityManifestParser().parse(
            orders("[sales]", join("emja_cyc", "{ client: client }", "{ commandes: commandes }")));
        assertThatThrownBy(() -> Jdbc.transaction(adminDs, "EntityMetricJoinApplyIT.boundCycle", c -> {
            MetricJoinSql.preflight(c, m, T, metricStore, Set.of("sales"));
        })).hasMessageContaining("no metric of that name").hasMessageNotContaining("cycle");
    }

    @Test
    void aWorkflowDoesNotWatchAMetricsColumn() {
        apply(orders("[credit]", join("emja_echu", "{ client: client }", "{ echu: echu }"))).statusCode(200);
        cards.save(T, "registry", new SchemaCard("credit", List.of(new SchemaCard.Table("connector.v_emjacommande",
            "EmjaCommande", List.of(new SchemaCard.Column("echu", "numeric", "Échu"))))));
        given().config(YamlBody.CONFIG).header("X-Tenant-Id", String.valueOf(T)).contentType("application/yaml")
            .body("""
                apiVersion: apps.lumnik.io/v1
                kind: Workflow
                metadata: { name: emja-echu }
                spec:
                  scope: credit
                  provenance: declared
                  on: { table: connector.v_emjacommande, column: echu }
                  states:
                    - { code: "0", initial: true }
                    - { code: "100", terminal: true }
                  transitions:
                    - { from: ["0"], to: "100" }
                """).post("/api/workflows/apply").then().statusCode(400)
            .body("error", Matchers.containsString("joined from metric emja_echu"));
    }

    @Test
    void theScopesMustBeExactlyTheMetrics() {
        refused(orders("[credit, sales]", join("emja_echu", "{ client: client }", "{ echu: echu }")), "emja_echu",
            "exactly");
    }

    @Test
    void aMetricOverThisEntityIsACycle() {
        applyHere(orders("[credit]", ""));
        applyMetric(ordersMetric("emja_cyc"));
        refused(orders("[credit]", join("emja_cyc", "{ client: client }", "{ commandes: commandes }")), "cycle",
            "EmjaCommande");
    }

    @Test
    void aMetricOverAnEntityThatJoinsAMetricOverThisOneIsACycle() {
        applyHere(orders("[credit]", ""));
        applyMetric(ordersMetric("emja_cyc"));
        applyHere(invoices(join("emja_cyc", "{ client: client }", "{ commandes: commandes }")));
        refused(orders("[credit]", join("emja_echu", "{ client: client }", "{ echu: echu }")), "cycle",
            "EmjaFacture");
    }

    @Test
    void anEntityInTheMiddleOfTheChainDoesNotCloseACycle() {
        // EmjaCommande joins emja_echu, computed over EmjaFacture: EmjaFacture may not then read EmjaCommande
        apply(orders("[credit]", join("emja_echu", "{ client: client }", "{ echu: echu }"))).statusCode(200);
        refused(invoices("""
            joins:
              - table: v_emjacommande
                from: client
                to: client
                map: { commande: derniere_commande }
            """), "cycle", "EmjaFacture");
    }

    @Test
    void anotherEntityDoesNotReadAMetricsValuesThroughThisOnesView() {
        apply(orders("[credit]", join("emja_echu", "{ client: client }", "{ echu: echu }"))).statusCode(200);
        refused("""
            kind: Entity
            name: EmjaVue
            scopes: [credit]
            match: [commande]
            sources:
              - table: v_emjacommande
                map: { commande: commande, echu: echu_lu }
            """, "echu", "emja_echu");
    }

    /**
     * The race a cycle check would lose without the graph's lock: the metric re-applied over an Entity that reads this
     * one, while this one's join to it is applied. The metric's apply holds the lock until its commit; the Entity's
     * apply waits for it, then walks what is stored.
     */
    @Test
    void aJoinAppliedWhileItsMetricMovesOverAReaderOfThisEntityWaitsAndIsRefused() throws Exception {
        applyHere(orders("[credit]", ""));
        applyHere("""
            kind: Entity
            name: EmjaVue
            scopes: [credit]
            match: [commande]
            sources:
              - table: v_emjacommande
                map: { commande: commande, client: client }
            """);
        try (Connection held = adminDs.getConnection()) {
            held.setAutoCommit(false);
            MetricJoiners.lockGraph(held);
            MetricDefinitionLock.exclusive(held, "emja_echu");
            try (Statement st = held.createStatement()) {
                st.executeUpdate("UPDATE core.metric_manifest SET entity = 'EmjaVue' WHERE name = 'emja_echu'");
            }
            long pid = pid(held);
            CompletableFuture<Integer> join = CompletableFuture.supplyAsync(() -> apply(
                orders("[credit]", join("emja_echu", "{ client: client }", "{ echu: echu }"))).extract().statusCode(),
                    TestThreads.OWN);
            for (int i = 0; i < 200 && !join.isDone() && !blocked(pid); i++) Thread.sleep(50);
            assertThat(join.isDone()).as("the Entity's apply waits for the metric's").isFalse();
            held.commit();
            assertThat(join.get(30, TimeUnit.SECONDS)).isEqualTo(400);
        }
    }

    @Test
    void aTextColumnDoesNotMeetADateKey() {
        applyMetric(metric("emja_month", "EmjaFacture", "credit", "[echeance]", true));
        refused(orders("[credit]", join("emja_month", "{ echeance: client }", "{ echu: echu }")), "client",
            "same kind");
    }

    @Test
    void aDateColumnDoesNotMeetAKeyThatIsNotOne() {
        execSql(adminDs, "DROP VIEW IF EXISTS connector.v_emjacommande");
        execSql(adminDs, "ALTER TABLE connector.t_emja_commandes ADD COLUMN jour date");
        RegisteredTables.register(adminDs, T, "t_emja_commandes");
        String yaml = orders("[credit]", join("emja_echu", "{ client: jour }", "{ echu: echu }"))
            .replace("map: { commande: commande, client: client }", "map: { commande: commande, client: client, jour: jour }");
        refused(yaml, "jour", "date");
    }

    @Test
    void aMetricOverAnEntityBuiltOnThisOnesViewIsACycle() {
        applyHere(orders("[credit]", ""));
        applyHere("""
            kind: Entity
            name: EmjaVue
            scopes: [credit]
            match: [commande]
            sources:
              - table: v_emjacommande
                map: { commande: commande, client: client }
            """);
        applyMetric(ordersMetric("emja_cyc").replace("entity: EmjaCommande", "entity: EmjaVue"));
        refused(orders("[credit]", join("emja_cyc", "{ client: client }", "{ commandes: commandes }")), "cycle",
            "EmjaVue");
    }

    /**
     * The race the two doors would lose without the Entity's lock: a join written while a row process is applied. The
     * Entity's apply holds its definition lock until its commit; the process door waits for it, reads the Entity again,
     * and refuses what it validated against the Entity as it was.
     */
    @Test
    void aRowProcessAppliedWhileTheEntityIsWrittenWaitsAndIsRefused() throws Exception {
        applyHere(orders("[credit]", ""));
        cards.save(T, "registry", new SchemaCard("credit", List.of(new SchemaCard.Table("connector.v_emjacommande",
            "EmjaCommande", List.of(new SchemaCard.Column("client", "text", "Client"))))));
        String joined = orders("[credit]", join("emja_echu", "{ client: client }", "{ echu: echu }"));
        try (Connection held = adminDs.getConnection()) {
            held.setAutoCommit(false);
            EntityDefinitionLock.exclusive(held, "emjacommande");
            try (PreparedStatement ps = held.prepareStatement(
                "UPDATE connector.entity_manifest SET yaml_text = ? WHERE name = 'emjacommande'")) {
                ps.setString(1, joined);
                ps.executeUpdate();
            }
            long pid = pid(held);
            CompletableFuture<Integer> process = CompletableFuture.supplyAsync(() -> given().config(YamlBody.CONFIG)
                .header("X-Tenant-Id", String.valueOf(T)).contentType("application/yaml")
                .body("apiVersion: apps.lumnik.io/v1\nkind: Process\nmetadata: { name: emja-gros }\nspec:\n  scope: credit\n"
                    + "  on: { event: data.row.changed, table: connector.v_emjacommande }\n  when: [ \"client = C-1\" ]\n"
                    + "  emit: { type: decision.emja, message: \"gros\" }\n")
                .post("/api/processes/apply").then().extract().statusCode(), TestThreads.OWN);
            for (int i = 0; i < 200 && !process.isDone() && !blocked(pid); i++) Thread.sleep(50);
            assertThat(process.isDone()).as("the process door waits for the Entity's apply").isFalse();
            held.commit();
            assertThat(process.get(30, TimeUnit.SECONDS)).isEqualTo(409);
        }
    }

    private static long pid(Connection c) throws Exception {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT pg_backend_pid()")) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private boolean blocked(long pid) {
        return Jdbc.exists(adminDs, "EntityMetricJoinApplyIT.blocked", "SELECT 1 FROM pg_stat_activity "
            + "WHERE ? = ANY(pg_blocking_pids(pid))", ps -> ps.setInt(1, (int) pid));
    }

    /** #2288 PR 2: a row Process on an Entity that joins a metric is applied; a publication re-evaluates its rows. */
    @Test
    void aRowProcessOnAnEntityThatJoinsAMetricIsApplied() {
        apply(orders("[credit]", join("emja_echu", "{ client: client }", "{ echu: echu }"))).statusCode(200);
        // the card as the hub writes it: the Entity's own columns, never a metric's (#2288 PR 1)
        cards.save(T, "registry", new SchemaCard("credit", List.of(new SchemaCard.Table("connector.v_emjacommande",
            "EmjaCommande", List.of(new SchemaCard.Column("commande", "text", "Commande"),
                new SchemaCard.Column("client", "text", "Client"))))));
        execSql(adminDs, "INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, "
            + "schema_inferred) VALUES (" + T + ", 'emja-commandes', 'connector', 't_emja_commandes', '{}'::jsonb)");
        given().config(YamlBody.CONFIG).header("X-Tenant-Id", String.valueOf(T)).contentType("application/yaml")
            .body("apiVersion: apps.lumnik.io/v1\nkind: Process\nmetadata: { name: emja-gros }\nspec:\n  scope: credit\n"
                + "  on: { event: data.row.changed, table: connector.v_emjacommande }\n  when: [ \"echu > 100\" ]\n"
                + "  emit: { type: decision.emja, message: \"gros\" }\n")
            .post("/api/processes/apply").then().statusCode(200);
    }

    /** #2288 PR 2: a metric join added under a row Process takes it a new baseline, silently. */
    @Test
    void anEntityWatchedByARowProcessGainsAMetricJoinAndItsProcessTakesANewBaseline() {
        applyHere(orders("[credit]", ""));
        execSql(adminDs, "INSERT INTO core.process_manifest (tenant_id, name, scope, on_table, yaml_text, emit_type) VALUES ("
            + T + ", 'emja-gros', 'credit', 'connector.v_emjacommande', 'x', 'decision.emja')");
        RowWatchFixture.observeAll(adminDs);
        apply(orders("[credit]", join("emja_echu", "{ client: client }", "{ echu: echu }"))).statusCode(200);
        assertThat(Jdbc.queryOne(adminDs, "EntityMetricJoinApplyIT.watch", "SELECT phase || ':' || baseline_cause FROM "
            + "core.process_row_watch w JOIN core.process_manifest m ON m.id = w.process_id WHERE m.name = 'emja-gros'",
            ps -> {}, rs -> rs.getString(1))).contains("BASELINING:the Entity's metric join changed");
    }
}
