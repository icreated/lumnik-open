package io.lumnik.hub.process;

import static io.lumnik.hub.testsupport.EntityFormulaFixture.PAYMENTS;
import static io.lumnik.hub.testsupport.EntityFormulaFixture.SALES;
import static io.lumnik.hub.testsupport.EntityFormulaFixture.TAUX;
import static io.lumnik.hub.testsupport.EntityFormulaFixture.commercial;
import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.scalar;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.ask.SchemaCardStore;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.entity.EntityRegistry;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.metric.MetricMaterializer;
import io.lumnik.hub.metric.MetricRefreshStore;
import io.lumnik.hub.metric.MetricViewCompiler;
import io.lumnik.hub.testsupport.EntityFormulaFixture;
import io.lumnik.hub.testsupport.MetricBuilds;
import io.lumnik.hub.testsupport.RowWatchFixture;
import io.lumnik.hub.testsupport.TenantReads;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #2300: a decision on a row that reads an Entity formula cites it — its value, its unit, its definition unfolded down
 * to the metrics — and every metric result the formula read, each with its own generation, definition version and
 * {@code as_of}: the vector of results read, never one merged {@code as_of}. The commercial's collection rate reads two
 * materialised metrics; a new result of either one wakes the row.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class EntityFormulaDecisionIT {

    private static final long T = 1L;
    private static final String TYPE = "decision.efd";

    private static final String PROCESS = """
        apiVersion: apps.lumnik.io/v1
        kind: Process
        metadata: { name: efd-taux }
        spec:
          scope: ventes
          on: { event: data.row.changed, table: connector.v_efcommercial }
          when: [ "taux_encaisse>=90" ]
          emit: { type: decision.efd, message: "{commercial} : {taux_encaisse} %", key: matricule }
        """;

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject EntityViewCompiler entities;
    @Inject EntityRegistry registry;
    @Inject MetricViewCompiler metrics;
    @Inject MetricRefreshStore refreshes;
    @Inject MetricMaterializer materializer;
    @Inject MetricJoinWatch joins;
    @Inject LookupFanOut fanOut;
    @Inject RowBaseline baseline;
    @Inject MatchIndexes matchIndexes;
    @Inject SchemaCardStore cards;

    private EntityFormulaFixture fixture;

    @BeforeEach
    void seed() throws Exception {
        fixture = new EntityFormulaFixture(adminDs, entities, registry, metrics, cards);
        clean();
        fixture.seed(List.of(T));
        fixture.apply(commercial(TAUX));
        execSql(adminDs, "INSERT INTO core.process_manifest (tenant_id, name, yaml_text, scope, on_table, emit_type) VALUES ("
            + T + ", 'efd-taux', '" + PROCESS.replace("'", "''") + "', 'ventes', 'connector.v_efcommercial', '" + TYPE
            + "')");
        RowWatchFixture.observeAll(adminDs);
        matchIndexes.ensureReverse(matchIndexes.reverse(matchIndexes.storedEntityHubwide("connector.v_efcommercial")
            .orElseThrow()));
    }

    @AfterEach
    void clean() {
        execSql(adminDs, "DELETE FROM core.process_manifest WHERE name = 'efd-taux'");
        execSql(adminDs, "DELETE FROM core.event_outbox WHERE event_type = '" + TYPE + "' OR (event_type = 'metric.published' "
            + "AND entity_key IN ('" + SALES + "', '" + PAYMENTS + "'))");
        execSql(adminDs, "DELETE FROM core.metric_join_memory WHERE metric IN ('" + SALES + "', '" + PAYMENTS + "')");
        fixture.drop();
    }

    private void rep(String matricule, String commercial) {
        execSql(adminDs, "INSERT INTO connector.t_ef_commerciaux (tenant_id, matricule, commercial) VALUES (" + T + ", '"
            + matricule + "', '" + commercial + "')");
    }

    private void sale(String ligne, String commercial, String montant) {
        execSql(adminDs, "INSERT INTO connector.t_ef_ventes (tenant_id, ligne, commercial, montant_ht) VALUES (" + T + ", '"
            + ligne + "', '" + commercial + "', " + montant + ")");
    }

    private void paid(String piece, String commercial, String montant) {
        execSql(adminDs, "INSERT INTO connector.t_ef_encaissements (tenant_id, piece, commercial, montant) VALUES (" + T
            + ", '" + piece + "', '" + commercial + "', " + montant + ")");
    }

    /**
     * One build and publication of {@code metric}, its result stamped as of {@code asOf}, then its joins' watch, the
     * baselines it started and the fan-out it queued: the generation's id. Rows written here by hand landed in no run, so
     * no result would carry an {@code as_of}: each is stamped its own, which the decision must keep apart.
     */
    private long publish(String metric, String asOf) {
        long generation = MetricBuilds.publish(adminDs, refreshes, materializer, T, metric);
        execSql(adminDs, "UPDATE core.metric_generation SET as_of = '" + asOf + "' WHERE id = " + generation);
        long event = scalar(adminDs, "SELECT max(id) FROM core.event_outbox WHERE event_type = 'metric.published' AND "
            + "entity_key = '" + metric + "' AND tenant_id = " + T);
        joins.onPublished(T, metric, event);
        baseline.runAll();
        fanOut.drain(500);
        baseline.runAll();
        return generation;
    }

    private List<String> decisions() {
        return Jdbc.query(adminDs, "EntityFormulaDecisionIT.decisions", "SELECT entity_key FROM core.event_outbox WHERE "
            + "event_type = ? ORDER BY id", ps -> ps.setString(1, TYPE), rs -> rs.getString(1));
    }

    private JsonNode evidence() throws Exception {
        return new ObjectMapper().readTree(Jdbc.queryOne(adminDs, "EntityFormulaDecisionIT.payload", "SELECT payload::text "
            + "FROM core.event_outbox WHERE event_type = ?", ps -> ps.setString(1, TYPE), rs -> rs.getString(1))
            .orElseThrow()).path("evidence");
    }

    @Test
    void aDecisionOnAFormulaCitesEveryMetricRead() throws Exception {
        // V-01 sold 100000, took 2000 back and was paid 85750: 85750 / 98000 = 87.5 %, outside
        rep("M-1", "V-01");
        sale("L-1", "V-01", "100000");
        sale("L-2", "V-01", "-2000");
        paid("P-1", "V-01", "85750");
        long sales = publish(SALES, "2026-12-01T00:00:00Z");
        publish(PAYMENTS, "2026-12-03T00:00:00Z");
        assertThat(decisions()).as("the first results are a baseline").isEmpty();

        paid("P-2", "V-01", "3626");   // 89376 / 98000 = 91.2 %: inside
        long payments = publish(PAYMENTS, "2026-12-05T00:00:00Z");

        assertThat(decisions()).containsExactly("M-1");
        JsonNode evidence = evidence();
        Map<String, JsonNode> heads = new HashMap<>();
        for (JsonNode metric : evidence.path("metrics")) heads.put(metric.path("name").asText(), metric);
        assertThat(heads).as("every metric the formula read, each its own head").containsOnlyKeys(SALES, PAYMENTS);

        JsonNode ventes = heads.get(SALES);
        assertThat(ventes.path("generation").asLong()).isEqualTo(sales);
        assertThat(ventes.path("definition_version").asInt()).isEqualTo(1);
        assertThat(ventes.path("as_of").asText()).isEqualTo("2026-12-01T00:00:00Z");
        assertThat(ventes.path("values").findValuesAsText("column")).containsExactly("ca", "avoirs");

        JsonNode encaisse = heads.get(PAYMENTS);
        assertThat(encaisse.path("generation").asLong()).isEqualTo(payments);
        assertThat(encaisse.path("definition_version").asInt()).isEqualTo(1);
        assertThat(encaisse.path("as_of").asText()).as("never one merged as_of").isEqualTo("2026-12-05T00:00:00Z");
        assertThat(encaisse.path("values").findValuesAsText("column")).as("encaissements is not read")
            .containsExactly("encaisse");
        assertThat(encaisse.path("values").get(0).path("value").decimalValue()).isEqualByComparingTo("89376");

        assertThat(evidence.path("formulas")).hasSize(1);
        JsonNode formula = evidence.path("formulas").get(0);
        assertThat(formula.path("column").asText()).isEqualTo("taux_encaisse");
        assertThat(formula.path("value").decimalValue()).isEqualByComparingTo("91.2");
        assertThat(formula.path("unit").asText()).isEqualTo("%");
        assertThat(formula.path("definition").asText()).isEqualTo(
            "formula(round((encaisse / (ca - avoirs)) * 100, 1)); encaisse ← ef_encaisse: sum(montant), by commercial; "
                + "ca ← ef_ventes: sum(greatest(montant_ht, 0)), by commercial; "
                + "avoirs ← ef_ventes: sum(-least(montant_ht, 0)), by commercial");
    }

    @Test
    void aNewResultOfEitherMetricWakesTheRow() {
        // V-02 sold 50000 and was paid 44000: 88.0 %, outside
        rep("M-2", "V-02");
        sale("L-3", "V-02", "50000");
        paid("P-3", "V-02", "44000");
        publish(SALES, "2026-12-01T00:00:00Z");
        publish(PAYMENTS, "2026-12-01T00:00:00Z");
        assertThat(decisions()).isEmpty();

        sale("L-4", "V-02", "-2000");   // a credit note: 44000 / 48000 = 91.7 %, and no payment run
        publish(SALES, "2026-12-02T00:00:00Z");

        assertThat(decisions()).containsExactly("M-2");
    }

    /**
     * A formula over the row alone joins no metric, so its row carries none of a join's reserved columns: a decision
     * reading it still cites it, and no metric; one reading no formula and no metric cites nothing.
     */
    @Test
    void aFormulaOverTheRowAloneIsCitedToo() {
        fixture.apply(commercial("  double_plafond: { formula: \"plafond * 2\", unit: EUR }\n")
            .replaceAll("(?s)joins:.*formulas:", "formulas:"));
        execSql(adminDs, "INSERT INTO connector.t_ef_commerciaux (tenant_id, matricule, commercial, plafond) VALUES (" + T
            + ", 'M-1', 'V-01', 5000)");

        Map<String, Object> evidence = evidenceOn("double_plafond>=10000");
        assertThat(evidence).containsOnlyKeys("metrics", "formulas");
        assertThat((List<?>) evidence.get("metrics")).isEmpty();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> formulas = (List<Map<String, Object>>) evidence.get("formulas");
        assertThat(formulas).hasSize(1);
        Map<String, Object> formula = formulas.getFirst();
        assertThat(formula).containsOnlyKeys("column", "value", "unit", "definition", "parts")
            .containsEntry("column", "double_plafond").containsEntry("unit", "EUR")
            .containsEntry("definition", "formula(plafond * 2); plafond ← the row")
            // #2369: the same, one entry per part, for the app's « Chiffres composés »
            .containsEntry("parts", List.of("formula(plafond * 2)", "plafond ← the row"));
        assertThat((BigDecimal) formula.get("value")).isEqualByComparingTo("10000");
        assertThat(evidenceOn("plafond>=5000")).as("no formula read, no metric").isNull();
    }

    /** What a decision of a row Process on M-1's row, under {@code when}, cites, as the row reads now. */
    private Map<String, Object> evidenceOn(String when) {
        ProcessConsumer.Rule rule = ProcessConsumer.Rule.of(new ProcessManifestStore.StoredProcess("efd-plafond", "ventes",
            "connector.v_efcommercial", List.of(when), TYPE, "{matricule}", null, "matricule", true, null, 1));
        return Jdbc.transaction(adminDs, "EntityFormulaDecisionIT.evidence", c -> {
            TenantReads.name(c, T);
            Map<String, Object> row = Jdbc.queryOne(c, "EntityFormulaDecisionIT.row", "SELECT * FROM "
                + "connector.v_efcommercial WHERE matricule = 'M-1'", ps -> {}, SourceRows::toMap).orElseThrow();
            return MetricJoinEvidence.of(c, T, rule, rule.columnsRead(), row, new DecideBatch(new HeldScopes()));
        });
    }
}
