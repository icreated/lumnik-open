package io.lumnik.hub.period;

import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.period.CloseSnapshot.Source;
import io.lumnik.hub.period.CloseSnapshot.Subject;
import io.lumnik.hub.period.CloseSnapshot.Tier;
import io.lumnik.hub.period.CloseSnapshotStore.Refused;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * #2302: a close written whole once, read back with every digit, never overwritten; a correction names the close it
 * replaces, once, in the same scope. As lumnik_app, under the tenant's RLS, as the store runs.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class CloseSnapshotStoreIT {

    private static final long TENANT = 4401;
    private static final long OTHER = 4402;

    @Inject CloseSnapshotStore store;
    @Inject AgroalDataSource appDs;                          // lumnik_app, as the store
    @Inject @DataSource("admin") AgroalDataSource adminDs;   // the owner, for the cleanup

    @AfterEach
    void clean() throws SQLException {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
            st.execute("DELETE FROM core.close_snapshot_subject WHERE tenant_id IN (4401, 4402)");
            // children before parents: a chain's successors reference their targets
            for (int i = 0; i < 5; i++)
                st.execute("DELETE FROM core.close_snapshot s WHERE tenant_id IN (4401, 4402) AND NOT EXISTS "
                    + "(SELECT 1 FROM core.close_snapshot r WHERE r.tenant_id = s.tenant_id AND r.replaces = s.name)");
        }
    }

    private static Map<String, Object> value(String column, Object value, String unit, String definition) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("column", column);
        v.put("value", value);
        v.put("unit", unit);
        v.put("definition", definition);
        v.put("metric", "bonus_ventes");
        return v;
    }

    private static CloseSnapshot close(String name, String scope, String replaces, List<Subject> subjects) {
        return new CloseSnapshot(name, scope, new Source("entity", "ScenarioCommercial"),
            List.of(new Tier("gold", "bonus-gold", 3L), new Tier("silver", "bonus-silver", 2L)), "standard",
            List.of(Map.of("name", "bonus_ventes", "generation", 417, "definition_version", 2)),
            List.of(Map.of("connector", "scenario-ventes", "run_in_progress", false)),
            Instant.parse("2026-09-30T18:00:00Z"), 7L, replaces, null, subjects.size(), subjects);
    }

    private static List<Subject> twoSubjects() {
        Map<String, String> gold = new LinkedHashMap<>();
        gold.put("gold", "INSIDE");
        gold.put("silver", "INSIDE");
        Map<String, String> unknown = new LinkedHashMap<>();
        unknown.put("gold", "UNKNOWN");
        unknown.put("silver", "INSIDE");
        return List.of(
            new Subject(Map.of("commercial", "V-02"), "gold", gold,
                List.of(value("ca", new BigDecimal("125000.00"), "EUR", "sum(montant_ht), by commercial"))),
            new Subject(Map.of("commercial", "V-01"), null, unknown,
                List.of(value("taux_marge", null, "%", "formula(round((marge / ca) * 100, 1)); …"))));
    }

    @Test
    void aCloseReadsBackWholeWithEveryDigit() {
        store.insert(TENANT, close("bonus-q3", "desk", null, twoSubjects()));

        CloseSnapshot read = store.find(TENANT, "bonus-q3").orElseThrow();
        assertThat(read.scope()).isEqualTo("desk");
        assertThat(read.source()).isEqualTo(new Source("entity", "ScenarioCommercial"));
        assertThat(read.tiers()).containsExactly(new Tier("gold", "bonus-gold", 3L), new Tier("silver", "bonus-silver", 2L));
        assertThat(read.defaultTier()).isEqualTo("standard");
        assertThat(read.closedAt()).isEqualTo(Instant.parse("2026-09-30T18:00:00Z"));
        assertThat(read.closedBy()).isEqualTo(7L);
        assertThat(read.replaces()).isNull();
        assertThat(read.replacedBy()).isNull();
        assertThat(read.subjectCount()).isEqualTo(2);
        assertThat(read.subjects()).hasSize(2);
        Subject first = read.subjects().get(0);
        assertThat(first.tier()).isEqualTo("gold");
        assertThat(first.values().get(0).get("value")).isEqualTo(new BigDecimal("125000.00"));   // the scale kept
        Subject second = read.subjects().get(1);
        assertThat(second.tier()).as("unresolved").isNull();
        assertThat(second.membership()).containsEntry("gold", "UNKNOWN").containsEntry("silver", "INSIDE");
        assertThat(second.values().get(0)).containsEntry("value", null);
        assertThat(store.find(OTHER, "bonus-q3")).as("another tenant's").isEmpty();
    }

    @Test
    void aNameIsNeverOverwritten() {
        store.insert(TENANT, close("bonus-q3", "desk", null, twoSubjects()));
        assertThatThrownBy(() -> store.insert(TENANT, close("bonus-q3", "desk", null, List.of())))
            .isInstanceOf(Refused.class).hasMessage("period bonus-q3 exists")
            .satisfies(e -> assertThat(((Refused) e).status()).isEqualTo(409));
        assertThat(store.find(TENANT, "bonus-q3").orElseThrow().subjects()).hasSize(2);
    }

    @Test
    void aCorrectionReplacesOnceInTheSameScopeAndChains() {
        store.insert(TENANT, close("q3", "desk", null, twoSubjects()));
        assertThatThrownBy(() -> store.insert(TENANT, close("q3-fix", "desk", "nope", List.of())))
            .isInstanceOf(Refused.class).hasMessage("no period nope")
            .satisfies(e -> assertThat(((Refused) e).status()).isEqualTo(404));
        assertThatThrownBy(() -> store.insert(TENANT, close("q3-fix", "stock", "q3", List.of())))
            .isInstanceOf(Refused.class).hasMessage("a correction keeps the scope of the period it replaces")
            // the door answers 404 to a caller who does not hold it: another scope's close is not shown to exist
            .satisfies(e -> assertThat(((Refused) e).targetScope()).isEqualTo("desk"));

        store.insert(TENANT, close("q3-fix", "desk", "q3", List.of()));
        assertThatThrownBy(() -> store.insert(TENANT, close("q3-fix2", "desk", "q3", List.of())))
            .isInstanceOf(Refused.class).hasMessage("period q3 was already replaced by q3-fix");
        store.insert(TENANT, close("q3-fix2", "desk", "q3-fix", List.of()));   // the newest of the chain

        assertThat(store.find(TENANT, "q3").orElseThrow().replacedBy()).isEqualTo("q3-fix");
        assertThat(store.find(TENANT, "q3-fix").orElseThrow()).extracting(CloseSnapshot::replaces,
            CloseSnapshot::replacedBy).containsExactly("q3", "q3-fix2");
        assertThat(store.list(TENANT)).extracting(CloseSnapshot::name).contains("q3", "q3-fix", "q3-fix2");
        assertThat(store.list(TENANT)).allSatisfy(c -> assertThat(c.subjects()).isEmpty());
    }

    @Test
    void anotherTenantsCloseCannotBeReplaced() {
        store.insert(OTHER, close("q3", "desk", null, List.of()));
        assertThatThrownBy(() -> store.insert(TENANT, close("q3-fix", "desk", "q3", List.of())))
            .isInstanceOf(Refused.class).hasMessage("no period q3");
    }

    /** Two closes of one name, at once: the constraint keeps one, the other is told the name exists. */
    @Test
    void aRaceOnOneNameWritesOne() throws Exception {
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<String>> results = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                Callable<String> attempt = () -> {
                    go.await();
                    try {
                        store.insert(TENANT, close("race", "desk", null, twoSubjects()));
                        return "written";
                    } catch (Refused r) {
                        return r.status() + " " + r.getMessage();
                    }
                };
                results.add(pool.submit(attempt));
            }
            go.countDown();
            List<String> outcomes = new ArrayList<>();
            for (Future<String> f : results) outcomes.add(f.get());
            assertThat(outcomes).containsExactlyInAnyOrder("written", "409 period race exists");
        } finally {
            pool.shutdownNow();
        }
        assertThat(store.find(TENANT, "race").orElseThrow().subjects()).hasSize(2);
    }

    /**
     * Two corrections of one close at once, deterministic: the first holds its insert uncommitted, the second passes
     * the check (nothing committed yet) and waits on the unique index; the first commits, the second loses on the
     * constraint and is told by which close the target was replaced — as the check would have said.
     */
    @Test
    void aRaceOnOneTargetIsLostOnTheConstraintAndSaysByWhich() throws Exception {
        store.insert(TENANT, close("q3", "desk", null, List.of()));
        try (Connection holder = appDs.getConnection(); Statement st = holder.createStatement()) {
            st.execute("BEGIN");
            st.execute("SET LOCAL app.current_tenant = '" + TENANT + "'");
            long holderPid;
            try (ResultSet rs = st.executeQuery("SELECT pg_backend_pid()")) {
                rs.next();
                holderPid = rs.getLong(1);
            }
            st.execute("INSERT INTO core.close_snapshot (tenant_id, name, scope, source, tiers, default_tier, metrics, "
                + "freshness, closed_at, replaces, subjects) VALUES (" + TENANT + ", 'q3-a', 'desk', "
                + "'{\"kind\":\"entity\",\"name\":\"E\"}', '[]', 'standard', '[]', '[]', now(), 'q3', 0)");
            ExecutorService pool = Executors.newSingleThreadExecutor();
            try {
                Future<String> second = pool.submit(() -> {
                    try {
                        store.insert(TENANT, close("q3-b", "desk", "q3", List.of()));
                        return "written";
                    } catch (Refused r) {
                        return r.status() + " " + r.getMessage();
                    }
                });
                boolean committed = false;
                try {
                    awaitBlockedBy(holderPid);
                    st.execute("COMMIT");
                    committed = true;
                } finally {
                    if (!committed) st.execute("ROLLBACK");   // never hand the pool an open transaction
                }
                assertThat(second.get(30, TimeUnit.SECONDS)).isEqualTo("409 period q3 was already replaced by q3-a");
            } finally {
                pool.shutdownNow();
            }
        }
        assertThat(store.find(TENANT, "q3-b")).isEmpty();
    }

    /**
     * Waits until a session is blocked by {@code holder}: the race is then certain. By pid — another role's query text
     * is hidden from the owner in pg_stat_activity, its blockers are not.
     */
    private void awaitBlockedBy(long holder) throws Exception {
        for (int i = 0; i < 200; i++) {
            try (Connection c = adminDs.getConnection(); Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT count(*) FROM pg_stat_activity WHERE "
                     + holder + " = ANY (pg_blocking_pids(pid))")) {
                rs.next();
                if (rs.getLong(1) > 0) return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("the second correction never waited on the first");
    }

    /** What a close writes is a stored form of its own: keys that a rename of a Java name cannot move. */
    @Test
    void theStoredFormNamesItsOwnKeys() throws SQLException {
        store.insert(TENANT, close("q3", "desk", null, List.of()));
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT tiers::text, source::text FROM core.close_snapshot "
                 + "WHERE tenant_id = " + TENANT + " AND name = 'q3'")) {
            rs.next();
            assertThat(rs.getString(1)).isEqualTo("[{\"name\": \"gold\", \"process\": \"bonus-gold\", "
                + "\"process_revision\": 3}, {\"name\": \"silver\", \"process\": \"bonus-silver\", "
                + "\"process_revision\": 2}]");
            assertThat(rs.getString(2)).isEqualTo("{\"kind\": \"entity\", \"name\": \"ScenarioCommercial\"}");
        }
    }

    /** The cut is kept to the microsecond PostgreSQL holds: what is read back is what the record says. */
    @Test
    void theCutReadsBackAsTheRecordHoldsIt() {
        Instant nanos = Instant.parse("2026-09-30T18:00:00.123456789Z");
        CloseSnapshot c = new CloseSnapshot("q3", "desk", new Source("entity", "E"), List.of(new Tier("gold", "g", 1L)),
            "standard", List.of(), List.of(), nanos, null, null, null, 0, List.of());
        assertThat(c.closedAt()).isEqualTo(Instant.parse("2026-09-30T18:00:00.123456Z"));
        store.insert(TENANT, c);
        assertThat(store.find(TENANT, "q3").orElseThrow().closedAt()).isEqualTo(c.closedAt());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "  ", " desk", "desk ", "de sk"})
    void aScopeOutsideTheRuleIsRefused(String scope) {
        assertThatThrownBy(() -> close("q3", scope, null, List.of())).isInstanceOf(IllegalArgumentException.class);
    }

    /** More subjects than one batch, the last one partial: every subject written, read back in order. */
    @Test
    void manySubjectsCrossTheBatchesInOrder() {
        List<Subject> many = new ArrayList<>();
        for (int i = 0; i < 2500; i++)
            many.add(new Subject(Map.of("commercial", "V-" + i), "standard", Map.of("gold", "OUTSIDE"), List.of()));
        store.insert(TENANT, close("q3", "desk", null, many));
        List<Subject> read = store.find(TENANT, "q3").orElseThrow().subjects();
        assertThat(read).hasSize(2500);
        assertThat(read.get(0).subject()).containsEntry("commercial", "V-0");
        assertThat(read.get(2499).subject()).containsEntry("commercial", "V-2499");
    }

    /** A failure after the header leaves nothing: the close is written whole, or not at all. */
    @Test
    void aFailureAfterTheHeaderWritesNothing() {
        Map<String, Object> unwritable = new LinkedHashMap<>();
        unwritable.put("commercial", new Object());   // no JSON form: the subjects fail after the header
        List<Subject> subjects = List.of(new Subject(unwritable, "gold", Map.of("gold", "INSIDE"), List.of()));
        assertThatThrownBy(() -> store.insert(TENANT, close("broken", "desk", null, subjects)))
            .isInstanceOf(IllegalStateException.class);
        assertThat(store.find(TENANT, "broken")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "  ", " q3 ", "Q3", "q3!", "a-name-much-longer-than-sixty-three-characters-is-refused-by-the-rule"})
    void aNameOutsideTheRuleIsNeverFoundNorWritten(String name) {
        assertThat(store.find(TENANT, name)).isEmpty();
        assertThatThrownBy(() -> close(name, "desk", null, List.of())).isInstanceOf(IllegalArgumentException.class);
    }
}
