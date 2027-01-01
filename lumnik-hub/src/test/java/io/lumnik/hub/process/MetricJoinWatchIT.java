package io.lumnik.hub.process;

import static io.lumnik.hub.testsupport.EntityFormulaFixture.PAYMENTS;
import static io.lumnik.hub.testsupport.EntityFormulaFixture.SALES;
import static io.lumnik.hub.testsupport.EntityFormulaFixture.TAUX;
import static io.lumnik.hub.testsupport.EntityFormulaFixture.commercial;
import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.scalar;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasToString;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.ask.SchemaCardStore;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.EntityRegistry;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.metric.MetricManifestParser;
import io.lumnik.hub.metric.MetricMaterializer;
import io.lumnik.hub.metric.MetricRefreshStore;
import io.lumnik.hub.metric.MetricViewCompiler;
import io.lumnik.hub.metric.MetricViewCompiler.MetricApplyResult;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.EntityFormulaFixture;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.MetricBuilds;
import io.lumnik.hub.testsupport.RegisteredTables;
import io.lumnik.hub.testsupport.RowWatchFixture;
import io.lumnik.hub.testsupport.TestTables;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.lumnik.testkit.auth.TestIdentity;
import io.restassured.path.json.JsonPath;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * #2288: a metric's publication re-evaluates the rows of an Entity joining it whose group changed, and only those,
 * under the entry semantics of #2287. Invoices give a metric of the overdue per customer; orders join it; a row Process
 * decides when an order's customer is over 1000. Each step is a real build and publication, the fan-out driven by hand.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class MetricJoinWatchIT {

    private static final long T = 1L;
    private static final String METRIC = "mjw_echu";
    private static final String VIEW = "connector.v_mjwcommande";
    private static final String TYPE = "decision.mjw";

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject EntityViewCompiler entities;
    @Inject MetricViewCompiler metrics;
    @Inject MetricRefreshStore refreshes;
    @Inject MetricMaterializer materializer;
    @Inject MetricJoinWatch joins;
    @Inject LookupFanOut fanOut;
    @Inject RowBaseline baseline;
    @Inject MatchIndexes matchIndexes;
    @Inject EntityRegistry registry;
    @Inject SchemaCardStore cards;

    private static final String INVOICES = """
        kind: Entity
        name: MjwFacture
        scopes: [credit]
        match: [facture]
        sources:
          - table: t_mjw_factures
            map: { facture: facture, client: client, solde: solde }
        """;

    private static String metric(String where) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: mjw_echu
            spec:
              scope: credit
              title: Échu
              source:
                entity: MjwFacture
              materialize: true
            %s  by: [client]
              measures:
                echu: { sum: solde, unit: EUR }
            """.formatted(where);
    }

    private static final String ORDERS = """
        kind: Entity
        name: MjwCommande
        scopes: [credit]
        match: [commande]
        sources:
          - table: t_mjw_commandes
            map: { commande: commande, client: client }
        joins:
          - metric: mjw_echu
            on: { client: client }
            map: { echu: echu }
        """;

    private static final String PROCESS = """
        apiVersion: apps.lumnik.io/v1
        kind: Process
        metadata: { name: mjw-gros }
        spec:
          scope: credit
          on: { event: data.row.changed, table: connector.v_mjwcommande }
          when: [ "echu > 1000" ]
          emit: { type: decision.mjw, message: "{commande}: {echu}", key: commande }
        """;

    /** #2300: a row Process on an Entity formula, the commercial's collection rate. */
    private static final String TAUX_PROCESS = """
        apiVersion: apps.lumnik.io/v1
        kind: Process
        metadata: { name: mjw-taux }
        spec:
          scope: ventes
          on: { event: data.row.changed, table: connector.v_efcommercial }
          when: [ "taux_encaisse>=90" ]
          emit: { type: decision.mjw, message: "{matricule}: {taux_encaisse}", key: matricule }
        """;

    @BeforeEach
    void seed() throws Exception {
        clean();
        EntitySourceTableFixture.create(adminDs, T, "t_mjw_factures", "v_mjwfacture", "facture", "client", "solde numeric");
        EntitySourceTableFixture.create(adminDs, T, "t_mjw_commandes", "v_mjwcommande", "commande", "client");
        for (long t : new long[] {1L, 2L}) {
            RegisteredTables.register(adminDs, t, "t_mjw_factures");
            RegisteredTables.register(adminDs, t, "t_mjw_commandes");
        }
        apply(INVOICES);
        applyMetric(metric(""));
        apply(ORDERS);
        execSql(adminDs, "INSERT INTO core.process_manifest (tenant_id, name, yaml_text, scope, on_table, emit_type) VALUES ("
            + T + ", 'mjw-gros', '" + PROCESS.replace("'", "''") + "', 'credit', '" + VIEW + "', '" + TYPE + "')");
        RowWatchFixture.observeAll(adminDs);
        matchIndexes.ensureReverse(matchIndexes.reverse(matchIndexes.storedEntityHubwide(VIEW).orElseThrow()));
        order("O-1", "C-1");
        order("O-2", "C-2");
    }

    @AfterEach
    void clean() {
        execSql(adminDs, "DELETE FROM core.event_dead_letter WHERE consumer_name = '" + LookupFanOut.CONSUMER_NAME + "'");
        execSql(adminDs, "DELETE FROM core.process_manifest WHERE name = 'mjw-gros'");
        execSql(adminDs, "DELETE FROM core.event_outbox WHERE event_type = '" + TYPE + "' OR (event_type = 'metric.published' "
            + "AND entity_key = '" + METRIC + "')");
        execSql(adminDs, "DELETE FROM core.metric_join_memory WHERE metric = '" + METRIC + "'");
        execSql(adminDs, "DROP VIEW IF EXISTS " + VIEW);
        execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name = 'mjwcommande'");
        MetricBuilds.drop(adminDs, METRIC);
        execSql(adminDs, "DROP VIEW IF EXISTS connector.v_mjwfacture");
        execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name = 'mjwfacture'");
        TestTables.dropHeld(adminDs, "connector", "t_mjw_factures", "t_mjw_commandes");
        execSql(adminDs, "DELETE FROM connector.dynamic_table WHERE table_name IN ('t_mjw_factures', 't_mjw_commandes')");
    }

    private void apply(String yaml) {
        entities.apply(new EntityManifestParser().parse(yaml), yaml, null, DeploymentTenancy.HUBADMIN_TENANT);
    }

    private void applyMetric(String yaml) {
        assertThat(metrics.apply(MetricManifestParser.INSTANCE.parse(yaml), yaml, null, DeploymentTenancy.HUBADMIN_TENANT))
            .isInstanceOf(MetricApplyResult.Applied.class);
    }

    private void order(String commande, String client) {
        execSql(adminDs, "INSERT INTO connector.t_mjw_commandes (tenant_id, commande, client) VALUES (" + T + ", '"
            + commande + "', '" + client + "')");
    }

    /** The customer's open invoices replaced by one of {@code amount} (none when null). */
    private void owes(long tenant, String client, String amount) {
        execSql(adminDs, "DELETE FROM connector.t_mjw_factures WHERE tenant_id = " + tenant + " AND client = '" + client + "'");
        if (amount != null)
            execSql(adminDs, "INSERT INTO connector.t_mjw_factures (tenant_id, facture, client, solde) VALUES (" + tenant
                + ", 'F-" + client + "', '" + client + "', " + amount + ")");
    }

    /**
     * One build and publication for {@code tenant}, then its joins' watch, the baselines it started, and the fan-out it
     * queued (a page parked while a baseline ran replays after it).
     */
    private void publish(long tenant) {
        MetricBuilds.publish(adminDs, refreshes, materializer, tenant, METRIC);
        long event = scalar(adminDs, "SELECT max(id) FROM core.event_outbox WHERE event_type = 'metric.published' AND "
            + "entity_key = '" + METRIC + "' AND tenant_id = " + tenant);
        joins.onPublished(tenant, METRIC, event);
        baseline.runAll();
        fanOut.drain(500);
        baseline.runAll();
    }

    private String baselineCause() {
        return baselineCause("mjw-gros");
    }

    private String baselineCause(String process) {
        return Jdbc.queryOne(adminDs, "MetricJoinWatchIT.cause", "SELECT baseline_cause FROM core.process_row_watch w "
            + "JOIN core.process_manifest m ON m.id = w.process_id WHERE m.name = ?", ps -> ps.setString(1, process),
            rs -> rs.getString(1)).orElseThrow();
    }

    private long memoryGeneration(long tenant) {
        return scalar(adminDs, "SELECT generation_id FROM core.metric_join_memory WHERE tenant_id = " + tenant
            + " AND metric = '" + METRIC + "'");
    }

    private long currentGeneration(long tenant) {
        return scalar(adminDs, "SELECT id FROM core.metric_generation WHERE tenant_id = " + tenant + " AND metric = '"
            + METRIC + "' AND current");
    }

    private List<String> decisions() {
        return Jdbc.query(adminDs, "MetricJoinWatchIT.decisions", "SELECT entity_key FROM core.event_outbox WHERE "
            + "event_type = ? ORDER BY id", ps -> ps.setString(1, TYPE), rs -> rs.getString(1));
    }

    private long work() {
        return scalar(adminDs, "SELECT count(*) FROM core.process_fanout f JOIN core.process_manifest m ON m.id = f.process_id "
            + "WHERE m.name = 'mjw-gros'");
    }

    /**
     * The first result fills the memory silently and the Processes take a new baseline: what their rows were judged on
     * read no result, and a row the result put inside must not decide later, on an unrelated change of the row.
     */
    @Test
    void theFirstGenerationFillsTheMemoryAndTheProcessesTakeANewBaseline() {
        owes(T, "C-1", "1500");
        publish(T);
        assertThat(work()).isZero();
        assertThat(decisions()).isEmpty();
        assertThat(scalar(adminDs, "SELECT count(*) FROM core.metric_join_group WHERE metric = '" + METRIC + "'"))
            .isEqualTo(1);
        assertThat(baselineCause()).isEqualTo(MetricJoinWatch.FIRST_RESULT);
    }

    /**
     * #2870: the joined metric is invalid, so its column is empty and nothing decides: the list says it, with the reason, as
     * long as it lasts. A Process that only shows the column still decides, and is told what it will not show.
     */
    @Test
    void anInvalidJoinedMetricIsSaidWhereTheProcessIsListed() {
        owes(T, "C-1", "1500");
        publish(T);
        assertThat(listed()).isEqualTo("observing: null");
        String why = "metric mjw_echu, joined by its entity, is invalid: MjwFacture has no column solde";

        execSql(adminDs, "UPDATE core.metric_manifest SET status = 'invalid', invalid_reason = 'MjwFacture has no column solde' "
            + "WHERE name = '" + METRIC + "'");
        assertThat(listed()).isEqualTo("suspended: " + why);

        execSql(adminDs, "UPDATE core.process_manifest SET yaml_text = replace(yaml_text, 'echu > 1000', 'client = C-1') "
            + "WHERE name = 'mjw-gros'");
        assertThat(listed()).isEqualTo("observing: " + why);
        execSql(adminDs, "UPDATE core.process_manifest SET yaml_text = replace(yaml_text, '{commande}: {echu}', '{commande}') "
            + "WHERE name = 'mjw-gros'");
        assertThat(listed()).as("it reads nothing of the metric").isEqualTo("observing: null");
    }

    /** #2870: the bands are read in order: one that is always unknown hides the others, one that may be false does not. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "echu > 1000 | client = C-1 | suspended",
        "echu > 1000 | echu > 500 | suspended",
        "client = C-1 | echu > 1000 | observing",
        "echu > 1000\", \"client = C-2 | client = C-1 | observing",
        "echu > 1000\", \"client = C-2 | echu > 500 | suspended"})
    void aProcessWhoseBandsCanStillDecideIsNotSuspended(String first, String second, String state) {
        execSql(adminDs, "UPDATE core.metric_manifest SET status = 'invalid', invalid_reason = 'MjwFacture has no column solde' "
            + "WHERE name = '" + METRIC + "'");
        execSql(adminDs, "UPDATE core.process_manifest SET yaml_text = replace(replace(yaml_text, 'when: [ \"echu > 1000\" ]', "
            + "'bands: [ { name: big, when: [ \"" + first + "\" ], message: \"{commande}\" }, { name: other, when: [ \"" + second
            + "\" ], message: \"{commande}\" } ]\n  default: { name: none, message: \"{commande}\" }'), 'message: \"{commande}: {echu}\", ', '') WHERE name = 'mjw-gros'");

        assertThat(listed()).isEqualTo(state + ": metric mjw_echu, joined by its entity, is invalid: MjwFacture has no column solde");
    }

    private String listed() {
        JsonPath processes = given().header("X-Tenant-Id", String.valueOf(T)).get("/api/processes").then().statusCode(200)
            .extract().jsonPath();
        return processes.getString("find { it.name == 'mjw-gros' }.state") + ": "
            + processes.getString("find { it.name == 'mjw-gros' }.reason");
    }

    /** The memory follows the publications while no Process is on: one applied later compares from the current result. */
    @Test
    void theMemoryFollowsThePublicationsWhileNoProcessIsOn() {
        execSql(adminDs, "UPDATE core.process_manifest SET enabled = false WHERE name = 'mjw-gros'");
        owes(T, "C-1", "500");
        publish(T);
        assertThat(memoryGeneration(T)).isEqualTo(currentGeneration(T));
    }

    /**
     * A join the Entity's apply gains is compared from the current result, not from nothing: the change after it
     * decides, as the next publication finds the memory the apply filled. The Process is off while the Entity holds no
     * {@code echu}: on, it would be disabled by that apply (#2412).
     */
    @Test
    void aJoinGainedByTheEntitysApplyIsComparedFromTheCurrentResult() {
        owes(T, "C-1", "500");
        publish(T);
        execSql(adminDs, "UPDATE core.process_manifest SET enabled = false WHERE name = 'mjw-gros'");
        apply(ORDERS.replace("""
            joins:
              - metric: mjw_echu
                on: { client: client }
                map: { echu: echu }
            """, ""));
        execSql(adminDs, "UPDATE core.process_manifest SET enabled = true WHERE name = 'mjw-gros'");
        apply(ORDERS);
        assertThat(memoryGeneration(T)).as("filled by the apply").isEqualTo(currentGeneration(T));
        baseline.runAll();
        owes(T, "C-1", "1300");
        publish(T);
        assertThat(decisions()).containsExactly("O-1");
    }

    @Test
    void aGroupWhoseValueChangesReachesItsRowsOnly() {
        owes(T, "C-1", "500");
        owes(T, "C-2", "200");
        publish(T);
        owes(T, "C-1", "1300");
        publish(T);

        assertThat(work()).as("C-1's group only").isEqualTo(1);
        assertThat(decisions()).containsExactly("O-1");
    }

    /** #2719: rows judged while the metric served no result are judged again when it does, its figures moved or not. */
    @Test
    void aResultWithdrawnMeanwhileReachesEveryGroupAtTheNextOne() {
        owes(T, "C-1", "1300");
        owes(T, "C-2", "200");
        publish(T);
        order("O-3", "C-1");   // written while no result served: judged without one, it said nothing

        Jdbc.transaction(adminDs, "MetricJoinWatchIT.reach", c -> {
            MetricJoinWatch.reachAllAtNextResult(c, T, "MjwCommande", METRIC);
        });
        execSql(adminDs, "DELETE FROM connector.t_mjw_factures WHERE client = 'C-2'");
        publish(T);

        assertThat(decisions()).as("C-1 did not move").containsExactly("O-3");
        assertThat(scalar(adminDs, "SELECT count(*) FROM core.metric_join_group WHERE metric = '" + METRIC + "'"))
            .as("C-2's group went").isEqualTo(1);
    }

    /**
     * #2636: a metric's publication queues its fan-out too; given up after its last failed page, it keeps a dead letter
     * on the publication, whose replay takes it up again — the work rows are all that is left of which groups changed.
     */
    @Test
    void aPublicationsFanOutGivenUpKeepsADeadLetterWhoseReplayTakesItUpAgain() {
        owes(T, "C-1", "500");
        publish(T);
        owes(T, "C-1", "1300");
        MetricBuilds.publish(adminDs, refreshes, materializer, T, METRIC);
        long event = scalar(adminDs, "SELECT max(id) FROM core.event_outbox WHERE event_type = 'metric.published' AND "
            + "entity_key = '" + METRIC + "' AND tenant_id = " + T);
        joins.onPublished(T, METRIC, event);
        baseline.runAll();
        try (FailingFanOutPages failing = FailingFanOutPages.on(adminDs)) {
            failing.failEveryPass(fanOut);
        }
        assertThat(decisions()).isEmpty();
        int letter = given().headers(TestIdentity.tenantAndUser(T)).get("/api/platform/events/dead-letters?open=true&consumer="
                + LookupFanOut.CONSUMER_NAME)
            .then().statusCode(200).body("target", contains("process:mjw-gros")).body("eventId", contains(hasToString(String.valueOf(event))))
            .extract().path("[0].id");

        given().headers(TestIdentity.tenantAndUser(T)).post("/api/platform/events/dead-letters/" + letter + "/replay")
            .then().statusCode(200);
        fanOut.drain(500);
        baseline.runAll();

        assertThat(decisions()).containsExactly("O-1");
    }

    /** #2288: a decision keeps the generation it read, the value with its unit, and the definition of that version. */
    @Test
    void theDecisionKeepsTheGenerationAndTheDefinitionItRead() throws Exception {
        owes(T, "C-1", "500");
        publish(T);
        owes(T, "C-1", "1300");
        publish(T);
        long generation = scalar(adminDs, "SELECT id FROM core.metric_generation WHERE tenant_id = " + T + " AND metric = '"
            + METRIC + "' AND current");

        JsonNode payload = new ObjectMapper().readTree(Jdbc.queryOne(adminDs, "MetricJoinWatchIT.payload", "SELECT "
            + "payload::text FROM core.event_outbox WHERE event_type = ?", ps -> ps.setString(1, TYPE),
            rs -> rs.getString(1)).orElseThrow());
        JsonNode metric = payload.path("evidence").path("metrics").get(0);
        assertThat(metric.path("name").asText()).isEqualTo(METRIC);
        assertThat(metric.path("generation").asLong()).isEqualTo(generation);
        assertThat(metric.path("definition_version").asInt()).isEqualTo(1);
        assertThat(Instant.parse(metric.path("computed_at").asText())).as("an instant, as a metric decision writes it")
            .isEqualTo(Jdbc.queryOne(adminDs, "MetricJoinWatchIT.computed", "SELECT computed_at FROM core.metric_generation "
                + "WHERE id = ?", ps -> ps.setLong(1, generation), rs -> Jdbc.instant(rs, 1)).orElseThrow());
        JsonNode value = metric.path("values").get(0);
        assertThat(value.path("column").asText()).isEqualTo("echu");
        assertThat(value.path("value").decimalValue()).isEqualByComparingTo("1300");
        assertThat(value.path("unit").asText()).isEqualTo("EUR");
        assertThat(value.path("definition").asText()).startsWith("sum(solde)");
    }

    @Test
    void aGroupThatDisappearsReachesItsRowsAndTheyReArm() {
        owes(T, "C-1", "500");
        publish(T);
        owes(T, "C-1", "1300");
        publish(T);
        owes(T, "C-1", null);   // paid: its group is gone, its orders read 0
        publish(T);
        owes(T, "C-1", "1400");
        publish(T);

        assertThat(decisions()).as("entered, left with the group, entered again").containsExactly("O-1", "O-1");
    }

    /**
     * Two points on one key (the view reads it unknown) are one group whose values are unknown: compared as such, never a
     * change on every publication because the memory kept one of them.
     */
    @Test
    void twoPointsOnOneKeyAreOneUnknownGroupNotAChangeEachTime() {
        owes(T, "C-1", "500");
        publish(T);
        owes(T, "C-1", "600");
        publishWithATwin(T);
        owes(T, "C-1", "700");
        long event = publishWithATwin(T);
        assertThat(scalar(adminDs, "SELECT count(*) FROM core.process_fanout WHERE source_event_id = " + event))
            .as("unknown before, unknown now").isZero();
    }

    /** A publication whose current generation holds a second point on C-1's key, then its watch: the event's id. */
    private long publishWithATwin(long tenant) {
        MetricBuilds.publish(adminDs, refreshes, materializer, tenant, METRIC);
        execSql(adminDs, "INSERT INTO core.metric_point (generation_id, tenant_id, group_key, measures, disputed, join_key) "
            + "SELECT generation_id, tenant_id, group_key, jsonb_set(measures, '{echu}', '1'), disputed, join_key FROM "
            + "core.metric_point WHERE generation_id = " + currentGeneration(tenant));
        long event = scalar(adminDs, "SELECT max(id) FROM core.event_outbox WHERE event_type = 'metric.published' AND "
            + "entity_key = '" + METRIC + "' AND tenant_id = " + tenant);
        joins.onPublished(tenant, METRIC, event);
        return event;
    }

    /**
     * One source holding two lines for one order: the view fuses each column on its own (the lowest), so the order reads
     * the customer of one line and the invoice of the other — a pair no line holds. Its group's change still reaches it.
     */
    @Test
    void aPairNoLineHoldsIsStillReached() throws Exception {
        try {
            lines();
            execSql(adminDs, "INSERT INTO connector.t_mjw_lignes (tenant_id, commande, client, facture) VALUES (" + T
                + ", 'O-9', 'C-1', 'F-C-2'), (" + T + ", 'O-9', 'C-2', 'F-C-1')");
            owes(T, "C-1", "500");
            owes(T, "C-2", "200");
            publishOf(T, "mjw_echu2");
            owes(T, "C-1", "1300");
            publishOf(T, "mjw_echu2");
            assertThat(decisions()).as("O-9 reads (C-1, F-C-1)").containsExactly("O-9");
        } finally {
            dropLines();
        }
    }

    /** Groups that change together and share their first value are one reverse read, not one each. */
    @Test
    void groupsSharingTheirFirstValueAreReadOnce() throws Exception {
        try {
            lines();
            execSql(adminDs, "INSERT INTO connector.t_mjw_lignes (tenant_id, commande, client, facture) VALUES (" + T
                + ", 'O-9', 'C-1', 'F-1')");
            invoice("F-1", "C-1", "100");
            invoice("F-2", "C-1", "100");
            publishOf(T, "mjw_echu2");
            invoice("F-1", "C-1", "200");
            invoice("F-2", "C-1", "300");
            long event = publishOf(T, "mjw_echu2");
            assertThat(scalar(adminDs, "SELECT count(*) FROM core.process_fanout WHERE source_event_id = " + event))
                .as("(C-1, F-1) and (C-1, F-2) both read C-1's rows").isEqualTo(1);
        } finally {
            dropLines();
        }
    }

    private void invoice(String facture, String client, String amount) {
        execSql(adminDs, "DELETE FROM connector.t_mjw_factures WHERE tenant_id = " + T + " AND facture = '" + facture + "'");
        execSql(adminDs, "INSERT INTO connector.t_mjw_factures (tenant_id, facture, client, solde) VALUES (" + T + ", '"
            + facture + "', '" + client + "', " + amount + ")");
    }

    /** An Entity of order lines joining {@code mjw_echu2} (by client and invoice), and a row Process on it. */
    private void lines() throws Exception {
        EntitySourceTableFixture.create(adminDs, T, "t_mjw_lignes", "v_mjwligne", "commande", "client", "facture");
        RegisteredTables.register(adminDs, T, "t_mjw_lignes");
        applyMetric(metric("").replace("name: mjw_echu", "name: mjw_echu2").replace("by: [client]",
            "by: [client, facture]"));
        apply("""
            kind: Entity
            name: MjwLigne
            scopes: [credit]
            match: [commande]
            sources:
              - table: t_mjw_lignes
                map: { commande: commande, client: client, facture: facture }
            joins:
              - metric: mjw_echu2
                on: { client: client, facture: facture }
                map: { echu: echu }
            """);
        execSql(adminDs, "INSERT INTO core.process_manifest (tenant_id, name, yaml_text, scope, on_table, emit_type) "
            + "VALUES (" + T + ", 'mjw-lignes', '" + PROCESS.replace("mjw-gros", "mjw-lignes")
                .replace("v_mjwcommande", "v_mjwligne").replace("'", "''") + "', 'credit', 'connector.v_mjwligne', '"
            + TYPE + "')");
        RowWatchFixture.observeAll(adminDs);
        matchIndexes.ensureReverse(matchIndexes.reverse(matchIndexes.storedEntityHubwide("connector.v_mjwligne")
            .orElseThrow()));
    }

    private void dropLines() {
        execSql(adminDs, "DELETE FROM core.process_manifest WHERE name = 'mjw-lignes'");
        execSql(adminDs, "DELETE FROM core.metric_join_memory WHERE metric = 'mjw_echu2'");
        execSql(adminDs, "DELETE FROM core.event_outbox WHERE event_type = 'metric.published' AND entity_key = "
            + "'mjw_echu2'");
        execSql(adminDs, "DROP VIEW IF EXISTS connector.v_mjwligne");
        execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name = 'mjwligne'");
        MetricBuilds.drop(adminDs, "mjw_echu2");
        TestTables.dropHeld(adminDs, "connector", "t_mjw_lignes");
        execSql(adminDs, "DELETE FROM connector.dynamic_table WHERE table_name = 't_mjw_lignes'");
    }

    private long publishOf(long tenant, String metric) {
        MetricBuilds.publish(adminDs, refreshes, materializer, tenant, metric);
        long event = scalar(adminDs, "SELECT max(id) FROM core.event_outbox WHERE event_type = 'metric.published' AND "
            + "entity_key = '" + metric + "' AND tenant_id = " + tenant);
        joins.onPublished(tenant, metric, event);
        baseline.runAll();
        fanOut.drain(500);
        baseline.runAll();
        return event;
    }

    /** An Entity deleted takes its joins' memory with it. */
    @Test
    void aDeletedEntityTakesItsMemoryWithIt() {
        owes(T, "C-1", "500");
        publish(T);
        execSql(adminDs, "DELETE FROM core.process_manifest WHERE name = 'mjw-gros'");
        entities.delete(DeploymentTenancy.HUBADMIN_TENANT, "MjwCommande", null);
        assertThat(scalar(adminDs, "SELECT count(*) FROM core.metric_join_memory WHERE metric = '" + METRIC + "'")).isZero();
    }

    @Test
    void aNewDefinitionVersionResetsTheProcessesSilently() {
        owes(T, "C-1", "500");
        publish(T);
        applyMetric(metric("  where: [solde>0]\n"));   // compatible: a new definition version
        owes(T, "C-1", "1300");
        publish(T);

        assertThat(work()).as("a new definition is a baseline, not a change").isZero();
        assertThat(decisions()).isEmpty();
        assertThat(baselineCause()).isEqualTo(MetricJoinWatch.NEW_DEFINITION);
    }

    /**
     * #2839: the CI's gesture, everything applied again right after a run and before the metric is rebuilt. Nothing in it
     * changed: what the run changed is a change, and decides once.
     */
    @ParameterizedTest
    @ValueSource(strings = {"entity", "metric", "both"})
    void anUnchangedManifestAppliedAgainLosesNoDecisionAndRaisesNone(String applied) {
        owes(T, "C-1", "500");
        owes(T, "C-2", "1200");   // inside before the Process watched: no entry, now or after
        publish(T);
        owes(T, "C-1", "1300");

        if (!applied.equals("metric")) apply(INVOICES);
        if (!applied.equals("entity")) applyMetric(metric(""));
        publish(T);

        assertThat(decisions()).containsExactly("O-1");
        apply(INVOICES);
        publish(T);
        assertThat(decisions()).as("applied again with nothing new").containsExactly("O-1");
    }

    /** The run widened a column first: the same version, over views PostgreSQL now prints otherwise. */
    @Test
    void anUnchangedManifestAppliedAfterAColumnWidenedLosesNoDecision() throws Exception {
        owes(T, "C-1", "500");
        publish(T);
        owes(T, "C-1", "1300");
        apply(INVOICES);
        try (Connection c = adminDs.getConnection()) {
            entities.reshape(c, "connector", "t_mjw_factures", List.of("facture"), tx -> Jdbc.update(tx, "widen",
                "ALTER TABLE connector.t_mjw_factures ALTER COLUMN facture TYPE varchar(200)", ps -> { }));
        }
        apply(INVOICES);
        publish(T);

        assertThat(decisions()).containsExactly("O-1");
    }

    /** While it was invalid it served nothing: rows judged meanwhile were judged without it, so it starts again. */
    @Test
    void aMetricThatWasInvalidStartsAgainWithTheDefinitionItHad() {
        owes(T, "C-1", "1300");
        publish(T);
        applyMetric(metric("  where: [solde>0]\n"));
        publish(T);
        assertThat(baselineCause()).isEqualTo(MetricJoinWatch.NEW_DEFINITION);

        apply(INVOICES.replace(", solde: solde", ""));   // the metric is invalid: its generations go
        apply(INVOICES);
        publish(T);

        assertThat(baselineCause()).isEqualTo(MetricJoinWatch.FIRST_RESULT);
    }

    /** The metric's words are the same, and its figures are not: its Entity reads another column. */
    @Test
    void anEntityThatReadsAnotherColumnIsANewDefinition() {
        execSql(adminDs, "ALTER TABLE connector.t_mjw_factures ADD COLUMN brut numeric");
        owes(T, "C-1", "500");
        publish(T);
        execSql(adminDs, "UPDATE connector.t_mjw_factures SET brut = 1300 WHERE tenant_id = " + T);
        apply(INVOICES.replace("solde: solde", "brut: solde"));
        publish(T);

        assertThat(decisions()).isEmpty();
        assertThat(baselineCause()).isEqualTo(MetricJoinWatch.NEW_DEFINITION);
    }

    /** Compiled by an earlier hub, a version says nothing of what it computed: it cannot be told unchanged. */
    @Test
    void aVersionThatDoesNotSayItsDefinitionIsANewOne() {
        owes(T, "C-1", "500");
        publish(T);
        execSql(adminDs, "UPDATE core.metric_definition SET citation = citation - 'computes' WHERE name = '" + METRIC + "'");
        apply(INVOICES);
        owes(T, "C-1", "1300");
        publish(T);

        assertThat(decisions()).isEmpty();
        assertThat(baselineCause()).isEqualTo(MetricJoinWatch.NEW_DEFINITION);
    }

    /**
     * #2300: another formula changes what the Entity's rows read, as another metric join does: the row Processes on it
     * take a new baseline, silently. A row the new formula puts inside does not decide on the next change reaching it.
     */
    @Test
    void aChangedFormulaStartsTheRowProcessesAgainSilently() throws Exception {
        EntityFormulaFixture fixture = new EntityFormulaFixture(adminDs, entities, registry, metrics, cards);
        dropTaux(fixture);
        try {
            fixture.seed(List.of(T));
            fixture.apply(commercial(TAUX));
            // V-01 sold 100000, took 2000 back and was paid 85750: 85750 / 98000 = 87.5 %, outside
            execSql(adminDs, "INSERT INTO connector.t_ef_commerciaux (tenant_id, matricule, commercial) VALUES (" + T
                + ", 'M-1', 'V-01')");
            execSql(adminDs, "INSERT INTO connector.t_ef_ventes (tenant_id, ligne, commercial, montant_ht) VALUES (" + T
                + ", 'L-1', 'V-01', 100000), (" + T + ", 'L-2', 'V-01', -2000)");
            paid("P-1", "85750");
            execSql(adminDs, "INSERT INTO core.process_manifest (tenant_id, name, yaml_text, scope, on_table, emit_type) "
                + "VALUES (" + T + ", 'mjw-taux', '" + TAUX_PROCESS.replace("'", "''") + "', 'ventes', "
                + "'connector.v_efcommercial', '" + TYPE + "')");
            RowWatchFixture.observeAll(adminDs);
            matchIndexes.ensureReverse(matchIndexes.reverse(matchIndexes.storedEntityHubwide("connector.v_efcommercial")
                .orElseThrow()));
            publishOf(T, SALES);
            publishOf(T, PAYMENTS);
            assertThat(decisions()).isEmpty();

            // V-01: 85750 / 93000 = 92.2 %, inside under the new formula
            fixture.apply(commercial(
                "  taux_encaisse: { formula: \"round(encaisse / (ca - avoirs - 5000) * 100, 1)\", unit: \"%\" }\n"));
            paid("P-2", "10");   // a change of V-01's group, which reaches its row
            publishOf(T, PAYMENTS);

            assertThat(decisions()).as("a new formula is a new baseline, not an entry").isEmpty();
            assertThat(baselineCause("mjw-taux")).isEqualTo("the Entity's formula changed");
        } finally {
            dropTaux(fixture);
        }
    }

    /** A formula written again with other spaces is the same tree: no row Process starts over. */
    @Test
    void aFormulaWrittenAgainWithOtherSpacesKeepsTheBaselines() throws Exception {
        EntityFormulaFixture fixture = new EntityFormulaFixture(adminDs, entities, registry, metrics, cards);
        dropTaux(fixture);
        try {
            fixture.seed(List.of(T));
            fixture.apply(commercial(TAUX));
            execSql(adminDs, "INSERT INTO connector.t_ef_commerciaux (tenant_id, matricule, commercial) VALUES (" + T
                + ", 'M-1', 'V-01')");
            execSql(adminDs, "INSERT INTO core.process_manifest (tenant_id, name, yaml_text, scope, on_table, emit_type) "
                + "VALUES (" + T + ", 'mjw-taux', '" + TAUX_PROCESS.replace("'", "''") + "', 'ventes', "
                + "'connector.v_efcommercial', '" + TYPE + "')");
            RowWatchFixture.observeAll(adminDs);
            String before = baselineCause("mjw-taux");

            fixture.apply(commercial(
                "  taux_encaisse: { formula: \"round( encaisse/(ca-avoirs)*100 , 1 )\", unit: \"%\" }\n"));
            assertThat(baselineCause("mjw-taux")).as("the same tree: the baseline keeps its cause").isEqualTo(before)
                .isNotEqualTo("the Entity's formula changed");

            fixture.apply(commercial(
                "  taux_encaisse: { formula: \"round(encaisse / (ca - avoirs) * 10, 1)\", unit: \"%\" }\n"));
            assertThat(baselineCause("mjw-taux")).as("another tree: a new baseline").isEqualTo("the Entity's formula changed");
        } finally {
            dropTaux(fixture);
        }
    }

    /** The formula's Process, what the publications of its metrics left, and the fixture. */
    private void dropTaux(EntityFormulaFixture fixture) {
        execSql(adminDs, "DELETE FROM core.process_manifest WHERE name = 'mjw-taux'");
        execSql(adminDs, "DELETE FROM core.metric_join_memory WHERE metric IN ('" + SALES + "', '" + PAYMENTS + "')");
        execSql(adminDs, "DELETE FROM core.event_outbox WHERE event_type = 'metric.published' AND entity_key IN ('"
            + SALES + "', '" + PAYMENTS + "')");
        fixture.drop();
    }

    private void paid(String piece, String amount) {
        execSql(adminDs, "INSERT INTO connector.t_ef_encaissements (tenant_id, piece, commercial, montant) VALUES (" + T
            + ", '" + piece + "', 'V-01', " + amount + ")");
    }

    @Test
    void anotherTenantsPublicationReachesNothingHere() {
        owes(T, "C-1", "500");
        publish(T);
        owes(2L, "C-1", "5000");
        publish(2L);
        assertThat(work()).isZero();
        assertThat(decisions()).isEmpty();
    }
}
