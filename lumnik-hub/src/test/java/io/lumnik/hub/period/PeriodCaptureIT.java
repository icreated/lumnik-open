package io.lumnik.hub.period;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.scalar;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.ask.SchemaCardStore;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.period.CloseSnapshot.Subject;
import io.lumnik.hub.period.CloseSnapshotStore.Refused;
import io.lumnik.hub.period.PeriodRequest.TierRequest;
import io.lumnik.hub.entity.EntityRegistry;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.metric.MetricMaterializer;
import io.lumnik.hub.metric.MetricRefreshStore;
import io.lumnik.hub.metric.MetricViewCompiler;
import io.lumnik.hub.testsupport.EntityFormulaFixture;
import io.lumnik.hub.testsupport.MetricBuilds;
import io.lumnik.hub.testsupport.ScopeMove;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #2302: closing a period reads every subject in one snapshot, evaluates each tier's condition on the captured row —
 * never a Process's remembered state — resolves the tier, cites each figure as a decision does, and writes the close.
 * An Entity of orders joins what each customer owes (a materialised metric); three tiers on its rows, and one on the
 * metric's groups.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class PeriodCaptureIT {

    private static final long T = PeriodSourceFixture.T;
    private static final String METRIC = PeriodSourceFixture.METRIC;

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject PeriodSourceFixture source;
    @Inject PeriodCapture capture;
    @Inject CloseSnapshotStore store;
    @Inject EntityViewCompiler entities;
    @Inject EntityRegistry registry;
    @Inject MetricViewCompiler metrics;
    @Inject MetricRefreshStore refreshes;
    @Inject MetricMaterializer materializer;
    @Inject SchemaCardStore cards;

    private EntityFormulaFixture formulas;

    @BeforeEach
    void seed() throws Exception {
        source.seed();
    }

    @AfterEach
    void clean() {
        if (formulas != null) {
            execSql(adminDs, "DELETE FROM core.close_snapshot_subject WHERE name = 'pc-ef'");
            execSql(adminDs, "DELETE FROM core.close_snapshot WHERE name = 'pc-ef'");
            execSql(adminDs, "DELETE FROM core.process_manifest WHERE name = 'pc-ef-taux'");
            formulas.drop();
            formulas = null;
        }
        source.clean();
    }

    private void owes(String client, String amount) {
        source.owes(client, amount);
    }

    private void publish() {
        source.publish();
    }

    private static PeriodRequest rows(String name) {
        return new PeriodRequest(name, List.of(new TierRequest("gold", "pc-gold"), new TierRequest("silver", "pc-silver")),
            "standard", null, null);
    }

    private CloseSnapshot close(PeriodRequest r) {
        return capture.close(T, 7L, r, scope -> true);
    }

    private static Map<Object, Subject> bySubject(CloseSnapshot close, String key) {
        return close.subjects().stream().collect(Collectors.toMap(s -> s.subject().get(key), Function.identity()));
    }

    /**
     * Each order's tier on the day: C-1 owes 1500 (gold), C-2 500 (silver), C-3 50 (standard). C-4 owed 1500, its gold
     * watch took it inside; its invoice then lost its balance: the watch still holds it INSIDE, the close says UNKNOWN —
     * the tier is unresolved, never the remembered gold.
     */
    @Test
    void eachSubjectsTierIsEvaluatedOnTheCapturedRowNeverTheWatchsMemory() {
        owes("C-1", "1500");
        owes("C-2", "500");
        owes("C-3", "50");
        owes("C-4", "1500");
        publish();
        owes("C-4", "NULL");
        publish();
        assertThat(scalar(adminDs, "SELECT count(*) FROM core.process_row_subject s JOIN core.process_manifest m ON "
            + "m.id = s.process_id WHERE m.name = 'pc-gold' AND s.state = 'INSIDE' AND s.subject::text LIKE '%O-4%'"))
            .as("the gold watch still holds O-4 inside").isEqualTo(1);

        CloseSnapshot written = close(rows("pc-q3"));

        CloseSnapshot read = store.find(T, "pc-q3").orElseThrow();
        assertThat(read.subjectCount()).isEqualTo(4);
        Map<Object, Subject> subjects = bySubject(read, "commande");
        assertThat(subjects.get("O-1").tier()).isEqualTo("gold");
        assertThat(subjects.get("O-2").tier()).isEqualTo("silver");
        assertThat(subjects.get("O-3").tier()).isEqualTo("standard");
        assertThat(subjects.get("O-4").tier()).as("unresolved").isNull();
        assertThat(subjects.get("O-4").membership()).containsEntry("gold", "UNKNOWN").containsEntry("silver", "UNKNOWN");
        assertThat(subjects.get("O-2").membership()).containsEntry("gold", "OUTSIDE").containsEntry("silver", "INSIDE");

        Map<String, Object> echu = subjects.get("O-1").values().stream().filter(v -> "echu".equals(v.get("column")))
            .findFirst().orElseThrow();
        assertThat(new BigDecimal(echu.get("value").toString())).isEqualByComparingTo("1500");
        assertThat(echu).containsEntry("unit", "EUR").containsEntry("metric", METRIC)
            .containsEntry("definition", "sum(solde), by client");
        assertThat(subjects.get("O-1").values()).extracting(v -> v.get("column")).containsExactly("echu", "echeance");
        // an Entity's own figure: as a decision writes it (microseconds, UTC), its column's description as definition
        assertThat(subjects.get("O-1").values().get(1)).containsEntry("value", "2026-07-01T00:00:00.123456Z")
            .containsEntry("definition", "Échéance de la commande").containsEntry("unit", null);

        // pc_other is joined, never published, and read by no tier: it neither holds the close back nor is cited
        assertThat(read.metrics()).singleElement().satisfies(m -> {
            assertThat(m).containsEntry("name", METRIC).containsEntry("title", "Échu");
            assertThat(((Number) m.get("generation")).longValue()).isEqualTo(scalar(adminDs,
                "SELECT id FROM core.metric_generation WHERE tenant_id = " + T + " AND metric = '" + METRIC + "' AND current"));
        });
        assertThat(read.freshness()).extracting(f -> f.get("table")).contains("connector.t_pc_commandes");
        assertThat(read.freshness()).allSatisfy(f -> assertThat(f).containsKeys("last_run", "run_in_progress", "coverage_at"));
        assertThat(read.closedBy()).isEqualTo(7L);
        assertThat(read.tiers()).extracting(CloseSnapshot.Tier::process).containsExactly("pc-gold", "pc-silver");
        assertThat(written.closedAt()).isEqualTo(read.closedAt());
    }

    /** A metric's groups, a tier on its published points: values cited as a decision on the metric cites them. */
    @Test
    void aMetricsGroupsAreClosedOnItsPublishedPoints() {
        owes("C-1", "1500");
        owes("C-2", "500");
        publish();
        CloseSnapshot read = capture.close(T, null, new PeriodRequest("pc-m", List.of(new TierRequest("gold", "pc-m-gold")),
            "standard", null, null), scope -> true);
        Map<Object, Subject> subjects = bySubject(read, "client");
        assertThat(subjects.get("C-1").tier()).isEqualTo("gold");
        assertThat(subjects.get("C-2").tier()).isEqualTo("standard");
        assertThat(subjects.get("C-1").values()).singleElement().satisfies(v -> assertThat(v)
            .containsEntry("column", "echu").containsEntry("unit", "EUR").containsEntry("metric", METRIC));
        assertThat(read.source()).isEqualTo(new CloseSnapshot.Source("metric", METRIC));
    }

    /**
     * #2304: a close on a metric's periods entry cites each periodic figure as a decision does — its definition
     * followed by both windows, the complete days and the coverage, and the window as an object — through the same
     * values.
     */
    @Test
    void aCloseOnAPeriodsMetricCitesTheWindow() throws Exception {
        source.periods();
        CloseSnapshot read = capture.close(T, null, new PeriodRequest("pc-c", List.of(new TierRequest("baisse",
            "pc-croissance")), "stable", null, null), scope -> true);
        Map<Object, Subject> subjects = bySubject(read, "client");
        assertThat(subjects.get("C-1").tier()).as("100 against 150").isEqualTo("baisse");
        assertThat(subjects.get("C-2").tier()).as("80 against 50").isEqualTo("stable");
        String window = "; current [2026-10-01, 2026-11-10), previous [2026-07-01, 2026-08-10), 40 complete days, "
            + "coverage 2026-11-10T17:00:00Z";
        Map<String, Object> windowObject = Map.of("entry", "trimestre", "current_start", "2026-10-01",
            "current_end", "2026-11-10", "previous_start", "2026-07-01", "previous_end", "2026-08-10",
            "coverage_as_of", "2026-11-10T17:00:00Z");
        List<Map<String, Object>> values = subjects.get("C-1").values();
        assertThat(values).extracting(v -> v.get("column"))
            .containsExactly("trimestre_ca_current", "trimestre_ca_previous");
        assertThat(values.get(0)).containsEntry("definition", "sum(montant), by client; over date_piece, the quarter "
            + "to date (Europe/Paris): ca over the current window" + window)
            .containsEntry("unit", "EUR").containsEntry("metric", PeriodSourceFixture.PERIODS_METRIC);
        assertThat(values.get(1)).containsEntry("definition", "sum(montant), by client; over date_piece, the previous "
            + "quarter to the same day (Europe/Paris): ca over the previous window" + window);
        for (Map<String, Object> v : values) {
            @SuppressWarnings("unchecked")
            Map<String, Object> w = (Map<String, Object>) v.get("window");
            assertThat(w).containsAllEntriesOf(windowObject);
            assertThat(new BigDecimal(w.get("days").toString())).isEqualByComparingTo("40");
        }
        assertThat(new BigDecimal(values.get(0).get("value").toString())).isEqualByComparingTo("100");
    }

    /**
     * #2330: a close on a metric whose cited value reads an {@code open: coverage} duration names the coverage its
     * open lines were counted to, as a decision does; one whose values read none does not.
     */
    @Test
    void aCloseCitingAnOpenDurationNamesTheCoverage() throws Exception {
        source.periods();
        capture.close(T, null, new PeriodRequest("pc-nw", List.of(new TierRequest("baisse", "pc-croissance")), "stable",
            null, null), scope -> true);
        source.waits();   // applies the sales again: the periods metric is no longer current
        capture.close(T, null, new PeriodRequest("pc-w", List.of(new TierRequest("attente", "pc-attente")), "stable",
            null, null), scope -> true);

        assertThat(store.find(T, "pc-w").orElseThrow().metrics()).singleElement().satisfies(m ->
            assertThat(m.get("coverage_as_of")).isEqualTo("2026-11-10T17:00:00Z"));
        assertThat(store.find(T, "pc-nw").orElseThrow().metrics()).singleElement().satisfies(m ->
            assertThat(m).doesNotContainKey("coverage_as_of"));

        // #2362: a formula's parts serve a decision's « Pourquoi »; a close keeps its definition alone
        Map<String, Object> doubled = bySubject(store.find(T, "pc-w").orElseThrow(), "client").get("C-1").values()
            .stream().filter(v -> "attente_double".equals(v.get("column"))).findFirst().orElseThrow();
        assertThat((String) doubled.get("definition")).startsWith("formula(attente_totale * 2); attente_totale = ");
        assertThat(doubled).doesNotContainKey("parts");
    }

    /**
     * #2304: a close on an Entity joining a window cites each value read with the window of the generation it reads —
     * its rule, then the window, and a {@code window} object — and so does the formula over it, which carries exactly
     * that window. A client who sold nothing meets no group, and reads the generation's window all the same.
     */
    @Test
    void aCloseOnAJoinedWindowCitesTheWindowOfItsGeneration() throws Exception {
        source.windowed();
        CloseSnapshot read = capture.close(T, null, new PeriodRequest("pc-cw", List.of(new TierRequest("baisse",
            "pc-client")), "stable", null, null), scope -> true);
        Map<Object, Subject> subjects = bySubject(read, "client");
        assertThat(subjects.get("C-1").tier()).as("100 against 150").isEqualTo("baisse");
        assertThat(subjects.get("C-2").tier()).as("80 against 50").isEqualTo("stable");
        String window = "; current [2026-10-01, 2026-11-10), previous [2026-07-01, 2026-08-10), 40 complete days, "
            + "coverage 2026-11-10T17:00:00Z";
        for (String client : List.of("C-1", "C-2", "C-9")) {
            Map<String, Map<String, Object>> values = subjects.get(client).values().stream()
                .collect(Collectors.toMap(v -> (String) v.get("column"), Function.identity()));
            assertThat(values.keySet()).containsExactlyInAnyOrder("ca_trim", "ca_trim_prec", "jours_trim", "recul");
            for (Map<String, Object> v : values.values()) {
                assertThat((String) v.get("definition")).as(client + " " + v.get("column")).endsWith(window);
                // #2369: a joined value's and a formula's parts serve a decision; a close keeps the definition alone
                assertThat(v).as(client + " " + v.get("column")).doesNotContainKey("parts");
                @SuppressWarnings("unchecked")
                Map<String, Object> w = (Map<String, Object>) v.get("window");
                assertThat(w).as(client + " " + v.get("column")).containsEntry("entry", "trimestre")
                    .containsEntry("current_start", "2026-10-01").containsEntry("previous_end", "2026-08-10")
                    .containsEntry("coverage_as_of", "2026-11-10T17:00:00Z");
            }
            assertThat((String) values.get("ca_trim").get("definition")).startsWith("sum(montant), by client; over date_piece, the quarter to date (Europe/Paris)")
                .contains("ca over the current window");
            assertThat((String) values.get("recul").get("definition")).startsWith("formula(ca_trim - ca_trim_prec)")
                .contains("ca_trim ← pc_croissance: ");
            assertThat(values.get("recul")).containsEntry("metric", null).containsEntry("unit", "EUR");
        }
        assertThat(new BigDecimal(subjects.get("C-1").values().stream().filter(v -> "recul".equals(v.get("column")))
            .findFirst().orElseThrow().get("value").toString())).isEqualByComparingTo("-50");
        assertThat(subjects.get("C-9").values().stream().filter(v -> "ca_trim".equals(v.get("column"))).findFirst()
            .orElseThrow()).as("no sale, no group: the window's side reads 0").satisfies(v ->
            assertThat(new BigDecimal(v.get("value").toString())).isEqualByComparingTo("0"));
    }

    /** A current generation the view cannot join (built before V122) reads nothing: not ready, never a close of nulls. */
    @Test
    void aGenerationTheViewCannotJoinIsNotReady() {
        owes("C-1", "1500");
        publish();
        execSql(adminDs, "UPDATE core.metric_generation SET joinable = false WHERE metric = '" + METRIC + "'");
        assertThatThrownBy(() -> close(rows("pc-q3"))).isInstanceOf(Refused.class)
            .hasMessage("not ready: metric pc_echu has no result yet");
    }

    @Test
    void aMetricSourceNotComputedYetIsNotReady() {
        assertThatThrownBy(() -> capture.close(T, null, new PeriodRequest("pc-m", List.of(new TierRequest("gold",
            "pc-m-gold")), "standard", null, null), scope -> true)).isInstanceOf(Refused.class)
            .hasMessage("not ready: metric pc_echu has no result yet");
    }

    /** #2870: nothing will compute it: a close that says « not yet » would be waited for in vain. */
    @Test
    void anInvalidMetricSaysWhy() {
        owes("C-1", "1500");
        publish();
        execSql(adminDs, "DELETE FROM core.metric_generation WHERE metric = '" + METRIC + "'");
        execSql(adminDs, "UPDATE core.metric_manifest SET status = 'invalid', invalid_reason = 'no column solde' WHERE name = '"
            + METRIC + "'");
        assertThatThrownBy(() -> close(rows("pc-q3"))).isInstanceOf(Refused.class)
            .hasMessage("not ready: metric pc_echu is invalid: no column solde");
    }

    @Test
    void aMissingDefinitionOrAMissingViewIsNotReady() {
        owes("C-1", "1500");
        publish();
        execSql(adminDs, "DROP VIEW " + PeriodSourceFixture.VIEW);
        assertThatThrownBy(() -> close(rows("pc-q3"))).isInstanceOf(Refused.class)
            .hasMessage("not ready: the view of entity pccommande cannot be read");
    }

    @Test
    void aStoredDefinitionNotFoundIsNotReady() {
        owes("C-1", "1500");
        publish();
        execSql(adminDs, "DELETE FROM core.metric_definition WHERE name = '" + METRIC + "'");
        assertThatThrownBy(() -> close(rows("pc-q3"))).isInstanceOf(Refused.class)
            .hasMessageStartingWith("not ready: the definition of metric pc_echu (version ");
    }

    /** A bound caller learns nothing of a Process it does not hold: no state, no scope, no source — « no process ». */
    @Test
    void aProcessOfAScopeNotHeldIsNoProcessWhateverItsState() {
        owes("C-1", "1500");
        publish();
        execSql(adminDs, "UPDATE core.process_manifest SET enabled = false WHERE name = 'pc-gold'");
        assertThatThrownBy(() -> capture.close(T, 7L, rows("pc-q3"), "desk"::equals)).isInstanceOf(Refused.class)
            .hasMessage("no process pc-gold").satisfies(e -> assertThat(((Refused) e).status()).isEqualTo(404));
    }

    @Test
    void tiersOfTwoScopesAPlainTableOrAnotherTenantsProcessAreRefused() {
        owes("C-1", "1500");
        publish();
        // a Process's scope and source are its manifest's: the columns follow it
        execSql(adminDs, "UPDATE core.process_manifest SET scope = 'desk', yaml_text = replace(yaml_text, "
            + "'scope: credit', 'scope: desk') WHERE name = 'pc-silver'");
        assertThatThrownBy(() -> close(rows("pc-q3"))).isInstanceOf(Refused.class)
            .hasMessage("tiers have different scopes: pc-gold is credit, pc-silver is desk");
        execSql(adminDs, "UPDATE core.process_manifest SET scope = 'credit', on_table = 'connector.t_pc_commandes', "
            + "yaml_text = replace(replace(yaml_text, 'scope: desk', 'scope: credit'), 'table: connector.v_pccommande', "
            + "'table: connector.t_pc_commandes') WHERE name = 'pc-silver'");
        assertThatThrownBy(() -> close(new PeriodRequest("pc-q3", List.of(new TierRequest("silver", "pc-silver")),
            "standard", null, null))).isInstanceOf(Refused.class)
            .hasMessageStartingWith("process pc-silver watches table connector.t_pc_commandes");
        execSql(adminDs, "INSERT INTO core.process_manifest (tenant_id, name, yaml_text, scope, on_table, emit_type) "
            + "SELECT 2, 'pc-t2', yaml_text, scope, on_table, emit_type FROM core.process_manifest WHERE name = 'pc-gold'");
        assertThatThrownBy(() -> close(new PeriodRequest("pc-q3", List.of(new TierRequest("gold", "pc-t2")), "standard",
            null, null))).isInstanceOf(Refused.class).hasMessage("no process pc-t2");
    }

    /**
     * A figure the message or the fields show is kept, {@code _disputed} too: a decision keeps it in its own
     * {@code disputed} field, a close has none, so the close cites it among its values (Codex's review of #2309).
     */
    @Test
    void theDisputedCountAMessageShowsIsKept() {
        execSql(adminDs, "UPDATE core.process_manifest SET yaml_text = replace(replace(yaml_text, "
            + "'message: \"{client} : {echu} €\"', 'message: \"{client} : {_disputed} ligne(s) contestée(s)\"'), "
            + "'emit: {', 'emit: { fields: [_disputed],') WHERE name = 'pc-m-gold'");
        owes("C-1", "1500");
        publish();
        CloseSnapshot read = capture.close(T, null, new PeriodRequest("pc-m", List.of(new TierRequest("gold",
            "pc-m-gold")), "standard", null, null), scope -> true);
        assertThat(bySubject(read, "client").get("C-1").values()).anySatisfy(v -> assertThat(v)
            .containsEntry("column", "_disputed").containsEntry("unit", null).containsEntry("definition", null)
            .satisfies(x -> assertThat(((Number) x.get("value")).longValue()).isZero()));
    }

    @Test
    void aJoinedMetricWithNoResultIsNotReady() {
        assertThatThrownBy(() -> close(rows("pc-q3"))).isInstanceOf(Refused.class)
            .hasMessage("not ready: metric pc_echu has no result yet")
            .satisfies(e -> assertThat(((Refused) e).status()).isEqualTo(409));
        assertThat(store.find(T, "pc-q3")).isEmpty();
    }

    @Test
    void aDisabledTierTiersOnTwoSourcesOrAScopeNotHeldAreRefusedBeforeAnyRead() {
        owes("C-1", "1500");
        publish();
        execSql(adminDs, "UPDATE core.process_manifest SET enabled = false WHERE name = 'pc-silver'");
        assertThatThrownBy(() -> close(rows("pc-q3"))).isInstanceOf(Refused.class)
            .hasMessage("process pc-silver is disabled; a period reads enabled rules");
        execSql(adminDs, "UPDATE core.process_manifest SET enabled = true WHERE name = 'pc-silver'");

        assertThatThrownBy(() -> close(new PeriodRequest("pc-q3", List.of(new TierRequest("gold", "pc-gold"),
            new TierRequest("m", "pc-m-gold")), "standard", null, null))).isInstanceOf(Refused.class)
            .hasMessageStartingWith("tiers watch different sources: pc-gold watches entity pccommande");

        assertThatThrownBy(() -> close(new PeriodRequest("pc-q3", List.of(new TierRequest("gold", "nope")), "standard",
            null, null))).isInstanceOf(Refused.class).hasMessage("no process nope");

        assertThatThrownBy(() -> capture.close(T, 7L, rows("pc-q3"), scope -> false)).isInstanceOf(Refused.class)
            .hasMessage("no process pc-gold").satisfies(e -> assertThat(((Refused) e).status()).isEqualTo(404));
        assertThat(store.find(T, "pc-q3")).isEmpty();
    }

    @Test
    void moreSubjectsThanAPeriodHoldsIsRefusedAndNoneIsAFact() {
        owes("C-1", "1500");
        publish();
        int max = capture.maxSubjects(3);
        try {
            assertThatThrownBy(() -> close(rows("pc-q3"))).isInstanceOf(Refused.class)
                .hasMessage("a period holds at most 3 subjects; entity pccommande has more");
        } finally {
            capture.maxSubjects(max);
        }
        execSql(adminDs, "DELETE FROM connector.t_pc_commandes WHERE tenant_id = " + T);
        assertThat(close(rows("pc-empty")).subjects()).isEmpty();
        assertThat(store.find(T, "pc-empty").orElseThrow().subjectCount()).isZero();
    }

    private static final String TAUX_PROCESS = """
        apiVersion: apps.lumnik.io/v1
        kind: Process
        metadata: { name: pc-ef-taux }
        spec:
          scope: ventes
          on: { event: data.row.changed, table: connector.v_efcommercial }
          when: [ "taux_encaisse>=90" ]
          emit: { type: decision.pc-ef-taux, message: "{commercial} : {taux_encaisse} %", key: matricule }
        """;

    /** The commercial whose collection rate a tier reads: V-01 sold 100000, took 2000 back, was paid 85750 (87.5 %). */
    private void commercialOnAFormula() throws Exception {
        formulas = new EntityFormulaFixture(adminDs, entities, registry, metrics, cards);
        formulas.seed(List.of(T));
        formulas.apply(EntityFormulaFixture.commercial(EntityFormulaFixture.TAUX));
        execSql(adminDs, "INSERT INTO core.process_manifest (tenant_id, name, yaml_text, scope, on_table, emit_type) VALUES ("
            + T + ", 'pc-ef-taux', '" + TAUX_PROCESS.replace("'", "''") + "', 'ventes', 'connector.v_efcommercial', "
            + "'decision.pc-ef-taux')");
        execSql(adminDs, "INSERT INTO connector.t_ef_commerciaux (tenant_id, matricule, commercial) VALUES (" + T
            + ", 'M-1', 'V-01')");
        execSql(adminDs, "INSERT INTO connector.t_ef_ventes (tenant_id, ligne, commercial, montant_ht) VALUES (" + T
            + ", 'L-1', 'V-01', 100000), (" + T + ", 'L-2', 'V-01', -2000)");
        execSql(adminDs, "INSERT INTO connector.t_ef_encaissements (tenant_id, piece, commercial, montant) VALUES (" + T
            + ", 'P-1', 'V-01', 85750)");
    }

    private static PeriodRequest formulaTier() {
        return new PeriodRequest("pc-ef", List.of(new TierRequest("gold", "pc-ef-taux")), "standard", null, null);
    }

    @Test
    void aCloseCitesAFormulaAndEveryMetricItRead() throws Exception {
        commercialOnAFormula();
        long sales = MetricBuilds.publish(adminDs, refreshes, materializer, T, EntityFormulaFixture.SALES);
        long payments = MetricBuilds.publish(adminDs, refreshes, materializer, T, EntityFormulaFixture.PAYMENTS);

        close(formulaTier());

        CloseSnapshot read = store.find(T, "pc-ef").orElseThrow();
        assertThat(read.metrics()).extracting(m -> m.get("name"))
            .containsExactlyInAnyOrder(EntityFormulaFixture.SALES, EntityFormulaFixture.PAYMENTS);
        assertThat(read.metrics()).extracting(m -> ((Number) m.get("generation")).longValue())
            .containsExactlyInAnyOrder(sales, payments);
        Subject v01 = bySubject(read, "matricule").get("M-1");
        assertThat(v01.tier()).as("87.5 is under 90").isEqualTo("standard");
        Map<String, Map<String, Object>> values = v01.values().stream()
            .collect(Collectors.toMap(v -> (String) v.get("column"), Function.identity()));
        assertThat(values).containsOnlyKeys("commercial", "taux_encaisse", "encaisse", "ca", "avoirs");
        assertThat(new BigDecimal(values.get("taux_encaisse").get("value").toString())).isEqualByComparingTo("87.5");
        assertThat(values.get("taux_encaisse")).containsEntry("unit", "%").containsEntry("metric", null)
            .containsEntry("definition", "formula(round((encaisse / (ca - avoirs)) * 100, 1)); "
                + "encaisse ← ef_encaisse: sum(montant), by commercial; "
                + "ca ← ef_ventes: sum(greatest(montant_ht, 0)), by commercial; "
                + "avoirs ← ef_ventes: sum(-least(montant_ht, 0)), by commercial")
            .doesNotContainKey("parts");   // #2369: as the joined values', and the metric's (#2362)
        assertThat(values.get("ca")).containsEntry("metric", EntityFormulaFixture.SALES).containsEntry("unit", "EUR");
        assertThat(values.get("avoirs")).containsEntry("metric", EntityFormulaFixture.SALES);
        assertThat(values.get("encaisse")).containsEntry("metric", EntityFormulaFixture.PAYMENTS);

        // a later run is a later result: the close keeps the ones it read
        execSql(adminDs, "INSERT INTO connector.t_ef_encaissements (tenant_id, piece, commercial, montant) VALUES (" + T
            + ", 'P-2', 'V-01', 3626)");
        MetricBuilds.publish(adminDs, refreshes, materializer, T, EntityFormulaFixture.PAYMENTS);
        CloseSnapshot again = store.find(T, "pc-ef").orElseThrow();
        assertThat(again.metrics()).isEqualTo(read.metrics());
        assertThat(bySubject(again, "matricule").get("M-1").values()).isEqualTo(v01.values());
    }

    @Test
    void aCloseRefusesAFormulaWhoseMetricHasNoResult() throws Exception {
        commercialOnAFormula();
        MetricBuilds.publish(adminDs, refreshes, materializer, T, EntityFormulaFixture.SALES);

        assertThatThrownBy(() -> close(formulaTier())).isInstanceOf(Refused.class)
            .hasMessage("not ready: metric ef_encaisse has no result yet")
            .satisfies(e -> assertThat(((Refused) e).status()).isEqualTo(409));
        assertThat(store.find(T, "pc-ef")).isEmpty();
    }

    @Test
    void aFormulaOverAMatchColumnDoesNotCiteTheMatchKey() throws Exception {
        commercialOnAFormula();
        String withKeyFormula = EntityFormulaFixture.commercial(EntityFormulaFixture.TAUX
            + "  plafond_x1: { formula: \"plafond * 1\", unit: EUR }\n").replace("match: [matricule]", "match: [matricule, plafond]");
        formulas.apply(withKeyFormula);
        execSql(adminDs, "UPDATE connector.t_ef_commerciaux SET plafond = 500 WHERE tenant_id = " + T);
        execSql(adminDs, "UPDATE core.process_manifest SET yaml_text = '"
            + TAUX_PROCESS.replace("{taux_encaisse} %\"", "{taux_encaisse} % {plafond_x1}\"").replace("'", "''")
            + "' WHERE tenant_id = " + T + " AND name = 'pc-ef-taux'");
        MetricBuilds.publish(adminDs, refreshes, materializer, T, EntityFormulaFixture.SALES);
        MetricBuilds.publish(adminDs, refreshes, materializer, T, EntityFormulaFixture.PAYMENTS);

        close(formulaTier());

        Subject v01 = bySubject(store.find(T, "pc-ef").orElseThrow(), "matricule").get("M-1");
        assertThat(v01.values()).extracting(v -> v.get("column")).contains("plafond_x1").doesNotContain("plafond", "matricule");
    }

    /** #2729: a close is stored in its tiers' scope: refused once the Entity they judge has left it. */
    @Test
    void anEntityThatLeftTheTiersScopeIsNotClosedThere() {
        execSql(adminDs, "UPDATE connector.entity_manifest SET scopes = '{finance}' WHERE lower(name) = 'pccommande'");

        assertThatThrownBy(() -> close(rows("pc-left"))).isInstanceOf(CloseSnapshotStore.Refused.class)
            .hasMessageContaining("not in the 'credit' scope");
    }

    /**
     * #2761 review: a close is written whole in the scope the Entity is in, or refused: a move committed under it left
     * its lines in a scope where the same close, asked just after, answers 409.
     */
    @Test
    void anEntityMovedWhileItsPeriodIsClosedWaitsForTheClose() throws Exception {
        publish();
        assertThat(ScopeMove.waits(adminDs, "LOCK TABLE core.close_snapshot IN SHARE MODE", () -> close(rows("pc-moved")),
            c -> Jdbc.update(c, "move", "UPDATE connector.entity_manifest SET scopes = '{finance}' WHERE name = 'pccommande'",
                _ -> {}))).isTrue();

        execSql(adminDs, "UPDATE connector.entity_manifest SET scopes = '{finance}' WHERE name = 'pccommande'");
        assertThatThrownBy(() -> close(rows("pc-after"))).isInstanceOf(Refused.class).hasMessageContaining("not in the 'credit' scope");
    }

    @Test
    void aMetricMovedWhileItsPeriodIsClosedWaitsForTheClose() throws Exception {
        publish();
        PeriodRequest onMetric = new PeriodRequest("pc-metric-moved", List.of(new TierRequest("gold", "pc-m-gold")), "standard",
            null, null);
        assertThat(ScopeMove.waits(adminDs, "LOCK TABLE core.close_snapshot IN SHARE MODE", () -> close(onMetric),
            c -> Jdbc.update(c, "move", "UPDATE core.metric_manifest SET scope = 'finance' WHERE name = '" + METRIC + "'",
                _ -> {}))).isTrue();
    }
}
