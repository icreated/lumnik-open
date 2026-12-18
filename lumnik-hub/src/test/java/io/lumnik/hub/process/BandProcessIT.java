package io.lumnik.hub.process;

import static io.lumnik.hub.testsupport.EntityFormulaFixture.PAYMENTS;
import static io.lumnik.hub.testsupport.EntityFormulaFixture.SALES;
import static io.lumnik.hub.testsupport.EntityFormulaFixture.TAUX;
import static io.lumnik.hub.testsupport.EntityFormulaFixture.commercial;
import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.scalar;
import static io.lumnik.hub.testsupport.EventItSupport.sweptByHand;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.ask.SchemaCardStore;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.entity.EntityRegistry;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.metric.MetricMaterializer;
import io.lumnik.hub.metric.MetricRefreshStore;
import io.lumnik.hub.metric.MetricViewCompiler;
import io.lumnik.hub.process.RowBaseline.Step;
import io.lumnik.hub.testsupport.EntityFormulaFixture;
import io.lumnik.hub.testsupport.MetricBuilds;
import io.lumnik.hub.testsupport.RowWatchFixture;
import io.lumnik.hub.testsupport.TestTables;
import io.quarkus.agroal.DataSource;
import io.quarkus.arc.ClientProxy;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #2301: a table of bands decides on the band its row enters, with that band's words, and says where it came from. The
 * spec's two bands on a dynamic table (its subject the row's id), plus one line reading a column operand; then two bands
 * on an Entity joining two metrics, where the evidence cites what the decision shows.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class BandProcessIT {

    private static final long T = 1L;
    private static final String TABLE = "connector.t_bp_commerciaux";
    private static final String TYPE = "decision.bp-table";
    private static final String ENTITY_TYPE = "decision.bp-entity";

    private static final String PALIER_2 = "{commercial} entre au palier 2 (2 %) — CA {ca} €, encaissé {taux_encaisse} %";

    private static String process(String descent, String palier2Message) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Process
            metadata: { name: bp-table }
            spec:
              scope: bp
              on: { event: data.row.changed, table: connector.t_bp_commerciaux }
              bands:
                - name: palier-2
                  when: [ "ca>=120000", "taux_marge>=25", "taux_avoirs<=3", "taux_encaisse>=90", "ca>={objectif}" ]
                  message: "%s"
                - name: palier-1
                  when: [ "ca>=80000", "taux_marge>=22", "taux_avoirs<=5", "taux_encaisse>=70" ]
                  message: "{commercial} entre au palier 1 (1 %%) — CA {ca} €, encaissé {taux_encaisse} %%"
              default: { name: hors-palier, message: "{commercial} sort des paliers" }
              descent: %s
              emit: { type: decision.bp-table, key: commercial }
            """.formatted(palier2Message, descent);
    }

    /** Two bands on the Entity, each reading one joined metric: {@code ca} the sales', {@code encaisse} the payments'. */
    private static String onEntity(String descent) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Process
            metadata: { name: bp-entity }
            spec:
              scope: ventes
              on: { event: data.row.changed, table: connector.v_efcommercial }
              bands:
                - name: palier-2
                  when: [ "ca>=100000" ]
                  message: "{commercial} au palier 2, avoirs {avoirs}"
                - name: palier-1
                  when: [ "encaisse>=50000" ]
                  message: "{commercial} au palier 1"
              default: { name: hors-palier, message: "{commercial} sort" }
              descent: %s
              emit: { type: decision.bp-entity, key: matricule }
            """.formatted(descent);
    }

    // a row in each band: ca, taux_marge, taux_avoirs, taux_encaisse, objectif
    private static final String P2 = "130000, 30, 2, 95, 100000";
    private static final String P1 = "90000, 23, 4, 75, 100000";
    private static final String NONE = "50000, 10, 10, 10, 100000";

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject RowSubjectSweep sweep;
    @Inject RowBaseline baseline;
    @Inject EntityViewCompiler entities;
    @Inject EntityRegistry registry;
    @Inject MetricViewCompiler metrics;
    @Inject MetricRefreshStore refreshes;
    @Inject MetricMaterializer materializer;
    @Inject MetricJoinWatch joins;
    @Inject LookupFanOut fanOut;
    @Inject ProcessConsumer consumer;
    @Inject MatchIndexes matchIndexes;
    @Inject SchemaCardStore cards;

    private EntityFormulaFixture fixture;
    private final ObjectMapper json = new ObjectMapper();

    private void exec(String sql) {
        execSql(adminDs, sql);
    }

    @BeforeEach
    void seed() {
        clean();
        exec("CREATE TABLE " + TABLE + " (id bigserial PRIMARY KEY, tenant_id bigint NOT NULL, _row_hash text, "
           + "commercial text, ca numeric, taux_marge numeric, taux_avoirs numeric, taux_encaisse numeric, objectif numeric)");
        exec("ALTER TABLE " + TABLE + " ENABLE ROW LEVEL SECURITY");
        exec("CREATE POLICY tenant_isolation ON " + TABLE
           + " USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint)");
        exec("GRANT SELECT ON " + TABLE + " TO lumnik_app, lumnik_readonly");
        exec("INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, schema_inferred) "
           + "VALUES (1, 'bp-commerciaux', 'connector', 't_bp_commerciaux', '{}'::jsonb)");
        manifest("silent", PALIER_2);
        RowWatchFixture.observing(adminDs, T, "bp-table");
    }

    @AfterEach
    void clean() {
        exec("DELETE FROM core.process_manifest WHERE name IN ('bp-table', 'bp-entity')");
        exec("DELETE FROM core.event_outbox WHERE source = 'it-bp' OR event_type IN ('" + TYPE + "', '" + ENTITY_TYPE
           + "') OR (event_type = 'metric.published' AND entity_key IN ('" + SALES + "', '" + PAYMENTS + "'))");
        exec("DELETE FROM connector.dynamic_table WHERE mapping_id = 'bp-commerciaux'");
        TestTables.dropHeld(adminDs, "connector", "t_bp_commerciaux");
        if (fixture != null) {
            exec("DELETE FROM core.metric_join_memory WHERE metric IN ('" + SALES + "', '" + PAYMENTS + "')");
            fixture.drop();
            fixture = null;
        }
    }

    /** The table Process stored as an apply stores it: a new revision, the watch kept. */
    private void manifest(String descent, String palier2Message) {
        manifest(process(descent, palier2Message));
    }

    private void manifest(String written) {
        String yaml = written.replace("'", "''");
        exec("INSERT INTO core.process_manifest (tenant_id, name, yaml_text, scope, on_table, emit_type) VALUES (1, "
           + "'bp-table', '" + yaml + "', 'bp', '" + TABLE + "', '" + TYPE + "') ON CONFLICT (tenant_id, name) DO UPDATE "
           + "SET yaml_text = EXCLUDED.yaml_text, revision = nextval('core.process_manifest_revision_seq')");
    }

    /** One row written, and its event: what an ingestion run does. */
    private void write(String sql, String hash) {
        exec(sql);
        event(hash);
        awaitSwept();
    }

    private void event(String... hashes) {
        List<String> values = new ArrayList<>();
        for (String h : hashes)
            values.add("(1, 'data.row.changed', 'it-bp', '" + TABLE + "', '" + h + "', '{\"op\":\"update\"}'::jsonb, NOW(), NOW())");
        exec("INSERT INTO core.event_outbox (tenant_id, event_type, source, entity, entity_key, payload, occurred_at, "
           + "created_at) VALUES " + String.join(", ", values));
    }

    private void insert(String band, String hash) {
        write("INSERT INTO " + TABLE + " (tenant_id, _row_hash, commercial, ca, taux_marge, taux_avoirs, taux_encaisse, "
            + "objectif) VALUES (1, '" + hash + "', 'V-01', " + band + ")", hash);
    }

    private void update(String band, String hash) {
        String[] v = band.split(", ");
        write("UPDATE " + TABLE + " SET _row_hash = '" + hash + "', ca = " + v[0] + ", taux_marge = " + v[1]
            + ", taux_avoirs = " + v[2] + ", taux_encaisse = " + v[3] + ", objectif = " + v[4]
            + " WHERE commercial = 'V-01'", hash);
    }

    private void awaitSwept() {
        sweptByHand(adminDs, "process", consumer::tick);
    }

    private List<JsonNode> decisions(String type) {
        return Jdbc.query(adminDs, "BandProcessIT.decisions", "SELECT payload::text FROM core.event_outbox WHERE "
            + "tenant_id = 1 AND event_type = ? ORDER BY id", ps -> ps.setString(1, type), rs -> {
                try {
                    return json.readTree(rs.getString(1));
                } catch (Exception e) { throw new RuntimeException(e); }
            });
    }

    private UUID process(String name) {
        return Jdbc.queryOne(adminDs, "BandProcessIT.process", "SELECT id FROM core.process_manifest WHERE tenant_id = 1 "
            + "AND name = ?", ps -> ps.setString(1, name), rs -> rs.getObject(1, UUID.class)).orElseThrow();
    }

    /** What the table Process keeps of its one subject: {@code state:band}, or null when it keeps nothing. */
    private String kept() {
        return Jdbc.queryOne(adminDs, "BandProcessIT.kept", "SELECT s.state || ':' || COALESCE(s.band, '') FROM "
            + "core.process_row_subject s JOIN core.process_manifest m ON m.id = s.process_id WHERE m.name = 'bp-table'",
            ps -> {}, rs -> rs.getString(1)).orElse(null);
    }

    /** What the watch keeps of every subject, {@code state:band}, sorted. */
    private List<String> keptAll() {
        return Jdbc.query(adminDs, "BandProcessIT.keptAll", "SELECT s.state || ':' || COALESCE(s.band, '') FROM "
            + "core.process_row_subject s JOIN core.process_manifest m ON m.id = s.process_id WHERE m.name = 'bp-table' "
            + "ORDER BY 1", ps -> {}, rs -> rs.getString(1));
    }

    private void row(String commercial, String band) {
        exec("INSERT INTO " + TABLE + " (tenant_id, _row_hash, commercial, ca, taux_marge, taux_avoirs, taux_encaisse, "
            + "objectif) VALUES (1, 'h-" + commercial + "', '" + commercial + "', " + band + ")");
    }

    private static List<String> messages(List<JsonNode> decisions) {
        return decisions.stream().map(d -> d.path("message").asText()).toList();
    }

    /** A descent into no band's {@code membership}: each band named, in band order, {@code OUTSIDE}. */
    private JsonNode membership(String... bands) {
        ArrayNode out = json.createArrayNode();
        for (String b : bands) out.addObject().put("band", b).put("state", "OUTSIDE");
        return out;
    }

    // ── a table on a dynamic table ─

    @Test
    void aJumpFromNoBandToPalier2DecidesOnceAsPalier2() {
        insert(NONE, "h1");
        assertThat(decisions(TYPE)).isEmpty();
        update(P2, "h2");

        List<JsonNode> decisions = decisions(TYPE);
        assertThat(messages(decisions)).containsExactly("V-01 entre au palier 2 (2 %) — CA 130000 €, encaissé 95 %");
        JsonNode band = decisions.get(0).path("band");
        assertThat(band.path("name").asText()).isEqualTo("palier-2");
        assertThat(band.path("from").asText()).isEqualTo("hors-palier");
        assertThat(band.path("move").asText()).isEqualTo("rise");
        assertThat(band.path("lines").findValuesAsText("line")).containsExactly("ca>=120000", "taux_marge>=25",
            "taux_avoirs<=3", "taux_encaisse>=90", "ca>={objectif}");
        assertThat(band.path("lines").findValues("holds")).allMatch(JsonNode::booleanValue);
        ArrayNode values = json.createArrayNode();   // a list in the line's order: jsonb re-sorts an object's keys
        values.addObject().put("column", "ca").put("value", 130000);
        values.addObject().put("column", "objectif").put("value", 100000);
        assertThat(band.path("lines").get(4).path("values")).isEqualTo(values);
        assertThat(band.has("left")).isFalse();
        assertThat(band.has("membership")).isFalse();
        assertThat(kept()).isEqualTo("INSIDE:palier-2");
    }

    @Test
    void twoEventsInOneBatchDecideOnceForTheHighestBand() {
        exec("INSERT INTO " + TABLE + " (tenant_id, _row_hash, commercial, ca, taux_marge, taux_avoirs, taux_encaisse, "
            + "objectif) VALUES (1, 'h1', 'V-01', " + P1 + ")");
        exec("UPDATE " + TABLE + " SET ca = 130000, taux_marge = 30, taux_avoirs = 2, taux_encaisse = 95");
        // one statement: both in the consumer's next batch. This pins what is seen — one decision, the highest band —
        // whichever way the batch gets there; it cannot tell a batch that dedups its subject from one that does not
        event("h1", "h1");
        awaitSwept();

        List<JsonNode> decisions = decisions(TYPE);
        assertThat(decisions).hasSize(1);
        assertThat(decisions.get(0).path("band").path("name").asText()).isEqualTo("palier-2");
        assertThat(decisions.get(0).path("band").path("from").asText()).isEqualTo("hors-palier");
    }

    @Test
    void palier2ThenPalier1IsSilentThenPalier2DecidesAgain() {
        insert(P2, "h1");
        update(P1, "h2");
        assertThat(decisions(TYPE)).as("a silent descent").hasSize(1);
        assertThat(kept()).isEqualTo("INSIDE:palier-1");
        update(P2, "h3");

        List<JsonNode> decisions = decisions(TYPE);
        assertThat(decisions).hasSize(2);
        assertThat(decisions.get(1).path("band").path("name").asText()).isEqualTo("palier-2");
        assertThat(decisions.get(1).path("band").path("from").asText()).isEqualTo("palier-1");
        assertThat(decisions.get(1).path("band").path("move").asText()).isEqualTo("rise");
    }

    @Test
    void underDecideADescentDecidesWithTheBandLeft() {
        manifest("decide", PALIER_2);
        insert(P2, "h1");
        update(P1, "h2");

        List<JsonNode> decisions = decisions(TYPE);
        assertThat(messages(decisions)).containsExactly("V-01 entre au palier 2 (2 %) — CA 130000 €, encaissé 95 %",
            "V-01 entre au palier 1 (1 %) — CA 90000 €, encaissé 75 %");
        JsonNode band = decisions.get(1).path("band");
        assertThat(band.path("name").asText()).isEqualTo("palier-1");
        assertThat(band.path("from").asText()).isEqualTo("palier-2");
        assertThat(band.path("move").asText()).isEqualTo("descent");
        assertThat(band.path("lines").findValues("holds")).allMatch(JsonNode::booleanValue);
        assertThat(band.path("left").findValuesAsText("line")).hasSize(5);
        assertThat(band.path("left").get(0).path("holds").booleanValue()).as("ca>=120000 on 90000").isFalse();
        assertThat(band.has("membership")).isFalse();
    }

    @Test
    void underDecideNoBandSpeaksWithTheDefaultMessage() {
        manifest("decide", PALIER_2);
        insert(P1, "h1");
        update(NONE, "h2");

        List<JsonNode> decisions = decisions(TYPE);
        assertThat(decisions).hasSize(2);
        JsonNode last = decisions.get(1);
        assertThat(last.path("message").asText()).isEqualTo("V-01 sort des paliers");
        assertThat(last.path("fields")).isEqualTo(json.createObjectNode().put("commercial", "V-01"));
        JsonNode band = last.path("band");
        assertThat(band.path("name").asText()).isEqualTo("hors-palier");
        assertThat(band.path("from").asText()).isEqualTo("palier-1");
        assertThat(band.path("lines")).isEmpty();
        assertThat(band.path("left").findValuesAsText("line")).hasSize(4);
        assertThat(band.path("membership")).isEqualTo(membership("palier-2", "palier-1"));
        assertThat(kept()).as("no band keeps nothing").isNull();
    }

    /** #2401, the C1 shape: palier-2 decides from palier-1 only; a move from elsewhere is silent, but tracked. */
    @Test
    void aBandWithFromIsSilentFromNoBandThenDecidesFromTheBandItNames() {
        manifest(process("silent", PALIER_2).replace("    - name: palier-2\n",
            "    - name: palier-2\n      from: [palier-1]\n"));
        insert(P2, "h1");
        assertThat(decisions(TYPE)).as("no band → palier-2").isEmpty();
        assertThat(kept()).as("the band is taken all the same").isEqualTo("INSIDE:palier-2");
        update(P1, "h2");
        assertThat(decisions(TYPE)).as("a silent descent").isEmpty();
        update(P2, "h3");

        List<JsonNode> decisions = decisions(TYPE);
        assertThat(messages(decisions)).containsExactly("V-01 entre au palier 2 (2 %) — CA 130000 €, encaissé 95 %");
        JsonNode band = decisions.get(0).path("band");
        assertThat(band.path("name").asText()).isEqualTo("palier-2");
        assertThat(band.path("from").asText()).isEqualTo("palier-1");
        assertThat(band.path("move").asText()).isEqualTo("rise");
    }

    @Test
    void anUnknownAboveAnInDecidesNothingThenTheValueDecides() {
        insert(NONE, "h1");   // known: in no band
        update("130000, 30, 2, 95, NULL", "h2");   // palier-2 says nothing on its objectif, palier-1 holds
        assertThat(decisions(TYPE)).as("unknown, not palier-1").isEmpty();
        assertThat(kept()).as("still no band").isNull();

        update(P2, "h3");
        List<JsonNode> decisions = decisions(TYPE);
        assertThat(decisions).hasSize(1);
        assertThat(decisions.get(0).path("band").path("name").asText()).isEqualTo("palier-2");
        assertThat(decisions.get(0).path("band").path("from").asText()).isEqualTo("hors-palier");
    }

    @Test
    void theStartingPointIsSilent() {
        exec("INSERT INTO " + TABLE + " (tenant_id, _row_hash, commercial, ca, taux_marge, taux_avoirs, taux_encaisse, "
            + "objectif) VALUES (1, 'h1', 'V-01', " + P2 + ")");
        RowWatchFixture.baselining(adminDs, T, "bp-table");
        baseline.runFor(process("bp-table"));
        assertThat(kept()).isEqualTo("INSIDE:palier-2");

        update("140000, 30, 2, 95, 100000", "h2");
        assertThat(decisions(TYPE)).isEmpty();
    }

    @Test
    void aReapplyChangingOnlyAMessageKeepsWhatWasSeen() {
        insert(P1, "h1");
        manifest("silent", "{commercial} monte au palier 2");
        update("95000, 23, 4, 75, 100000", "h2");
        assertThat(decisions(TYPE)).as("still palier-1").hasSize(1);
        update(P2, "h3");

        assertThat(messages(decisions(TYPE))).containsExactly("V-01 entre au palier 1 (1 %) — CA 90000 €, encaissé 75 %",
            "V-01 monte au palier 2");
    }

    @Test
    void aDeletedRowIsForgottenSilentlyUnderDecide() {
        manifest("decide", PALIER_2);
        insert(P2, "h1");
        assertThat(kept()).isEqualTo("INSIDE:palier-2");
        long id = scalar(adminDs, "SELECT id FROM " + TABLE + " WHERE commercial = 'V-01'");
        exec("DELETE FROM " + TABLE + " WHERE id = " + id);   // a snapshot run removed it: no event
        sweep.sweepFor(process("bp-table"));
        assertThat(kept()).as("forgotten").isNull();
        assertThat(decisions(TYPE)).as("no descent decided").hasSize(1);

        // the same row back: the same id, the same subject
        write("INSERT INTO " + TABLE + " (id, tenant_id, _row_hash, commercial, ca, taux_marge, taux_avoirs, "
            + "taux_encaisse, objectif) VALUES (" + id + ", 1, 'h2', 'V-01', " + P1 + ")", "h2");
        List<JsonNode> decisions = decisions(TYPE);
        assertThat(decisions).hasSize(2);
        assertThat(decisions.get(1).path("band").path("name").asText()).isEqualTo("palier-1");
        assertThat(decisions.get(1).path("band").path("from").asText()).isEqualTo("hors-palier");
        assertThat(decisions.get(1).path("band").path("move").asText()).isEqualTo("rise");
    }

    /**
     * A row gone at an evaluation: the consumer found it by its event's version, then it went before it was read. Under
     * {@code descent: decide} too it is forgotten in silence — no value is left to prove a descent — and its return
     * rises from the default.
     */
    @Test
    void aRowGoneAtAnEvaluationIsForgottenSilentlyUnderDecide() {
        manifest("decide", PALIER_2);
        insert(P1, "h1");
        assertThat(kept()).isEqualTo("INSIDE:palier-1");
        long id = scalar(adminDs, "SELECT id FROM " + TABLE + " WHERE commercial = 'V-01'");
        UUID bp = process("bp-table");
        exec("DELETE FROM " + TABLE + " WHERE id = " + id);

        Jdbc.transaction(adminDs, "BandProcessIT.gone", (Jdbc.TxBody) c -> {
            ProcessConsumer.Rule rule = RowWatchStore.storedProcess(c, 1, bp).map(ProcessConsumer.Rule::of).orElseThrow();
            RowEntryWriter.evaluate(c, json, Instant::now, 1, List.of(RowEntryWriter.Evaluation.onRow(rule, id, 4242, TABLE,
                "_row_hash")), RowEntryWriter.tableRows(TABLE, 1));
        });
        assertThat(kept()).as("forgotten").isNull();
        assertThat(decisions(TYPE)).as("no descent decided, nothing from the default").hasSize(1);

        // the same row back: the same id, the same subject
        write("INSERT INTO " + TABLE + " (id, tenant_id, _row_hash, commercial, ca, taux_marge, taux_avoirs, "
            + "taux_encaisse, objectif) VALUES (" + id + ", 1, 'h2', 'V-01', " + P1 + ")", "h2");
        List<JsonNode> decisions = decisions(TYPE);
        assertThat(decisions).hasSize(2);
        JsonNode band = decisions.get(1).path("band");
        assertThat(band.path("name").asText()).isEqualTo("palier-1");
        assertThat(band.path("from").asText()).isEqualTo("hors-palier");
        assertThat(band.path("move").asText()).isEqualTo("rise");
    }

    // ── the baseline, and what a baseline parks ─

    @Test
    void aBaselineKeepsEachSubjectsBand() {
        row("V-02", P2);
        row("V-03", P1);
        row("V-04", "130000, 30, 2, 95, NULL");   // palier-2 reads a null objectif: unknown
        row("V-05", NONE);
        RowWatchFixture.baselining(adminDs, T, "bp-table");
        baseline.runFor(process("bp-table"));

        assertThat(keptAll()).as("nothing for the row in no band").containsExactly("INSIDE:palier-1", "INSIDE:palier-2",
            "UNKNOWN:");
        assertThat(decisions(TYPE)).as("a baseline is silent").isEmpty();
    }

    @Test
    void parkedDuringTheBaselineDecidesByBand() {
        row("V-01", NONE);
        RowWatchFixture.baselining(adminDs, T, "bp-table");
        RowBaseline worker = (RowBaseline) ClientProxy.unwrap(baseline);
        RowBaseline.Run run = worker.start(worker.claim(process("bp-table")).orElseThrow());
        Step step;
        do { step = worker.page(run); } while (step == Step.MORE);

        update(P2, "h2");   // read outside, enters palier-2 before the flip: parked
        assertThat(decisions(TYPE)).isEmpty();

        do { step = worker.drain(run); } while (step == Step.MORE);
        assertThat(worker.flip(run)).isEqualTo(Step.DONE);

        List<JsonNode> decisions = decisions(TYPE);
        assertThat(decisions).hasSize(1);
        JsonNode band = decisions.get(0).path("band");
        assertThat(band.path("name").asText()).isEqualTo("palier-2");
        assertThat(band.path("from").asText()).isEqualTo("hors-palier");
        assertThat(band.path("move").asText()).isEqualTo("rise");
        assertThat(kept()).isEqualTo("INSIDE:palier-2");
    }

    // ── a table on an Entity joining two metrics ─

    private void entity(String descent) throws Exception {
        fixture = new EntityFormulaFixture(adminDs, entities, registry, metrics, cards);
        fixture.seed(List.of(T));
        fixture.apply(commercial(TAUX));
        exec("INSERT INTO core.process_manifest (tenant_id, name, yaml_text, scope, on_table, emit_type) VALUES (" + T
            + ", 'bp-entity', '" + onEntity(descent).replace("'", "''") + "', 'ventes', 'connector.v_efcommercial', '"
            + ENTITY_TYPE + "')");
        RowWatchFixture.observeAll(adminDs);
        matchIndexes.ensureReverse(matchIndexes.reverse(matchIndexes.storedEntityHubwide("connector.v_efcommercial")
            .orElseThrow()));
        exec("INSERT INTO connector.t_ef_commerciaux (tenant_id, matricule, commercial) VALUES (" + T + ", 'M-1', 'V-01')");
    }

    private void sale(String ligne, String montant) {
        exec("INSERT INTO connector.t_ef_ventes (tenant_id, ligne, commercial, montant_ht) VALUES (" + T + ", '" + ligne
            + "', 'V-01', " + montant + ")");
    }

    private void paid(String piece, String montant) {
        exec("INSERT INTO connector.t_ef_encaissements (tenant_id, piece, commercial, montant) VALUES (" + T + ", '"
            + piece + "', 'V-01', " + montant + ")");
    }

    /** One publication of {@code metric}, its joins' watch, the baselines it started and the fan-out it queued. */
    private void publish(String metric) {
        MetricBuilds.publish(adminDs, refreshes, materializer, T, metric);
        long event = scalar(adminDs, "SELECT max(id) FROM core.event_outbox WHERE event_type = 'metric.published' AND "
            + "entity_key = '" + metric + "' AND tenant_id = " + T);
        joins.onPublished(T, metric, event);
        baseline.runAll();
        fanOut.drain(500);
        baseline.runAll();
    }

    /** Each metric the decision cites, by name: the columns of its values. */
    private static Map<String, List<String>> cited(JsonNode decision) {
        Map<String, List<String>> out = new HashMap<>();
        for (JsonNode m : decision.path("evidence").path("metrics"))
            out.put(m.path("name").asText(), m.path("values").findValuesAsText("column"));
        return out;
    }

    @Test
    void onAnEntityJoiningAMetricTheEvidenceCitesTheLinesShown() throws Exception {
        entity("silent");
        sale("L-1", "50000");
        paid("P-1", "10000");
        publish(SALES);
        publish(PAYMENTS);
        assertThat(decisions(ENTITY_TYPE)).as("the first results are a baseline: no band").isEmpty();

        sale("L-2", "60000");   // ca 110000: palier-2
        publish(SALES);

        List<JsonNode> decisions = decisions(ENTITY_TYPE);
        assertThat(messages(decisions)).containsExactly("V-01 au palier 2, avoirs 0");
        assertThat(cited(decisions.get(0))).as("encaisse is read by palier-1 only, which lost")
            .containsOnlyKeys(SALES).containsEntry(SALES, List.of("ca", "avoirs"));
        // #2411: the row's own values, each joined value cited once, under its metric
        assertThat(decisions.get(0).path("evidence").path("row").path("values").findValuesAsText("column"))
            .contains("commercial").doesNotContain("ca", "avoirs");
    }

    @Test
    void aDescentIntoNoBandCitesEveryBandsMetrics() throws Exception {
        entity("decide");
        sale("L-1", "110000");
        paid("P-1", "10000");
        publish(SALES);
        publish(PAYMENTS);
        assertThat(decisions(ENTITY_TYPE)).as("the first results are a baseline: palier-2").isEmpty();

        exec("DELETE FROM connector.t_ef_ventes WHERE ligne = 'L-1'");
        sale("L-2", "30000");   // ca 30000, encaisse 10000: no band
        publish(SALES);

        List<JsonNode> decisions = decisions(ENTITY_TYPE);
        assertThat(messages(decisions)).containsExactly("V-01 sort");
        JsonNode decision = decisions.get(0);
        assertThat(decision.path("band").path("membership")).isEqualTo(membership("palier-2", "palier-1"));
        assertThat(cited(decision)).as("every OUTSIDE has its proof").containsOnlyKeys(SALES, PAYMENTS)
            .containsEntry(SALES, List.of("ca")).containsEntry(PAYMENTS, List.of("encaisse"));
        for (JsonNode m : decision.path("evidence").path("metrics"))
            assertThat(m.path("values").get(0).has("value")).isTrue();
    }
}
