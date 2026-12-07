package io.lumnik.hub.period;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.scalar;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.period.CloseSnapshot.Subject;
import io.lumnik.hub.period.CloseSnapshotStore.Refused;
import io.lumnik.hub.period.PeriodRequest.TierRequest;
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

    @BeforeEach
    void seed() throws Exception {
        source.seed();
    }

    @AfterEach
    void clean() {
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
            "standard", null);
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
            "standard", null), scope -> true);
        Map<Object, Subject> subjects = bySubject(read, "client");
        assertThat(subjects.get("C-1").tier()).isEqualTo("gold");
        assertThat(subjects.get("C-2").tier()).isEqualTo("standard");
        assertThat(subjects.get("C-1").values()).singleElement().satisfies(v -> assertThat(v)
            .containsEntry("column", "echu").containsEntry("unit", "EUR").containsEntry("metric", METRIC));
        assertThat(read.source()).isEqualTo(new CloseSnapshot.Source("metric", METRIC));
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
            "pc-m-gold")), "standard", null), scope -> true)).isInstanceOf(Refused.class)
            .hasMessage("not ready: metric pc_echu has no result yet");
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
            "standard", null))).isInstanceOf(Refused.class)
            .hasMessageStartingWith("process pc-silver watches table connector.t_pc_commandes");
        execSql(adminDs, "INSERT INTO core.process_manifest (tenant_id, name, yaml_text, scope, on_table, emit_type) "
            + "SELECT 2, 'pc-t2', yaml_text, scope, on_table, emit_type FROM core.process_manifest WHERE name = 'pc-gold'");
        assertThatThrownBy(() -> close(new PeriodRequest("pc-q3", List.of(new TierRequest("gold", "pc-t2")), "standard",
            null))).isInstanceOf(Refused.class).hasMessage("no process pc-t2");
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
            "pc-m-gold")), "standard", null), scope -> true);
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
            new TierRequest("m", "pc-m-gold")), "standard", null))).isInstanceOf(Refused.class)
            .hasMessageStartingWith("tiers watch different sources: pc-gold watches entity pccommande");

        assertThatThrownBy(() -> close(new PeriodRequest("pc-q3", List.of(new TierRequest("gold", "nope")), "standard",
            null))).isInstanceOf(Refused.class).hasMessage("no process nope");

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
}
