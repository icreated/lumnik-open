package io.lumnik.hub.process.watch;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.scalar;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.process.ProcessRuleEvaluator.Verdict;
import io.lumnik.hub.process.RowEntry;
import io.lumnik.hub.process.watch.WatchTransition.Anchor;
import io.lumnik.hub.process.watch.WatchTransition.Change;
import io.lumnik.hub.process.watch.WatchTransition.Row;
import io.lumnik.hub.process.watch.WatchTransition.Watch;
import io.lumnik.hub.sql.TenantRlsScope;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SequencedMap;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #2211 V108: a metric watch and its subject rows, written and read under enforced row-level security, isolated per
 * tenant, gone with their Process.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class ProcessWatchStoreIT {

    private static final String NAME = "v108-watch-it";
    private static final List<String> KEYS = List.of("article", "warehouse");
    private static final WatchFingerprint FP = WatchFingerprintTest.fingerprint(WatchFingerprintTest.COVERAGE,
        WatchFingerprintTest.when("coverage_days < 15"));
    private static final Watch OBSERVING = new Watch(Watch.State.OBSERVING, null, FP, 5L, null, 5L, 50L);

    @Inject AgroalDataSource defaultDs;
    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject @DataSource("readonly") AgroalDataSource readonlyDs;

    private UUID p1;
    private UUID p2;

    @BeforeEach
    void seed() {
        clean();
        p1 = process(1);
        p2 = process(2);
    }

    @AfterEach
    void clean() {
        execSql(adminDs, "DELETE FROM core.process_manifest WHERE name = '" + NAME + "'");   // cascades
    }

    private UUID process(long tenant) {
        return Jdbc.queryOne(adminDs, "ProcessWatchStoreIT.process", "INSERT INTO core.process_manifest "
                + "(tenant_id, name, yaml_text, scope, on_table, emit_type) VALUES (?, ?, 'x', 'supply', "
                + "'connector.metric_coverage_by_article', 'decision.low-coverage') RETURNING id",
            ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, NAME);
            }, rs -> rs.getObject(1, UUID.class)).orElseThrow();
    }

    /** The body in a transaction of the default pool, the tenant set: row-level security is enforced. */
    private <T> T as(long tenant, Jdbc.TxFunction<T> body) {
        return Jdbc.transaction(defaultDs, "ProcessWatchStoreIT.as", c -> {
            TenantRlsScope.applyToOwnTransaction(c, tenant);
            return body.apply(c);
        });
    }

    /** {@link #as} for a body that returns nothing. */
    private void run(long tenant, Jdbc.TxBody body) {
        Jdbc.transaction(defaultDs, "ProcessWatchStoreIT.run", c -> {
            TenantRlsScope.applyToOwnTransaction(c, tenant);
            body.run(c);
        });
    }

    /** The watch {@code named} reads, from {@code asTenant}'s transaction. */
    private Optional<Watch> lock(long asTenant, long named, UUID process) {
        return as(asTenant, c -> ProcessWatchStore.lock(c, named, process));
    }

    private Map<String, Row> rows(long asTenant, long named, UUID process) {
        return as(asTenant, c -> ProcessWatchStore.rows(c, named, process));
    }

    private void save(long tenant, UUID process, Watch w) {
        run(tenant, c -> ProcessWatchStore.save(c, tenant, process, w));
    }

    private void apply(long tenant, UUID process, Change... changes) {
        run(tenant, c -> ProcessWatchStore.apply(c, tenant, process, List.of(changes)));
    }

    private static Map<String, Object> point(String article) {
        Map<String, Object> p = new HashMap<>();
        p.put("article", article);
        p.put("warehouse", "LYON");
        p.put("coverage_days", 8);
        return p;
    }

    private static WatchSubject subject(String article) {
        return WatchSubject.of(KEYS, point(article));
    }

    /** A rise of {@code s} from no band, last there at {@code since}, into {@code band} (null: a {@code when}). */
    private static Change.Decide rise(WatchSubject s, String article, Long since, String band) {
        return new Change.Decide(s, point(article), RowEntry.Move.RISE, Optional.empty(),
            new RowEntry.Observed(0, List.of(Verdict.TRUE)), since, Optional.of(new RowEntry.Kept(RowEntry.State.INSIDE,
                band)));
    }

    private long count(String table, UUID process) {
        return scalar(adminDs, "SELECT count(*) FROM core." + table + " WHERE process_id = '" + process + "'");
    }

    @Test
    void a_saved_watch_reads_back_equal() {
        save(1, p1, OBSERVING);
        // jsonb hands the fingerprint back reordered: equal still (the record compares the JSON), or every restart
        // would re-baseline
        assertThat(lock(1, 1, p1)).contains(OBSERVING);

        Watch suspended = new Watch(Watch.State.SUSPENDED, "coverage_days is no longer a column of coverage_by_article",
            FP, 5L, "the condition changed", 5L, 50L);
        save(1, p1, suspended);
        assertThat(lock(1, 1, p1)).contains(suspended);
        assertThat(count("process_watch", p1)).isEqualTo(1);
    }

    @Test
    void a_fresh_watch_reads_back_equal() {
        save(1, p1, Watch.fresh(FP));
        assertThat(lock(1, 1, p1)).contains(Watch.fresh(FP));
    }

    /**
     * #2304 V127: a watch's period reads back equal too, or an evaluation that changed nothing would write — and in
     * its order: arrays, which jsonb keeps, where an object's keys come back sorted (mois before trimestre).
     */
    @Test
    void a_watch_with_its_period_reads_back_equal() {
        SequencedMap<String, Anchor> anchors = new LinkedHashMap<>();
        anchors.put("trimestre", new Anchor("the quarter to date", LocalDate.parse("2026-10-01")));
        anchors.put("mois", new Anchor("the month to date", LocalDate.parse("2026-11-01")));
        SequencedMap<String, LocalDate> started = new LinkedHashMap<>();
        started.put("trimestre", LocalDate.parse("2026-10-01"));
        started.put("mois", LocalDate.parse("2026-11-01"));
        Watch rolled = new Watch(Watch.State.OBSERVING, null, FP, 5L, null, 7L, 70L, anchors, 7L, started);
        save(1, p1, rolled);
        Watch read = lock(1, 1, p1).orElseThrow();
        assertThat(read).isEqualTo(rolled);
        assertThat(read.anchors().sequencedKeySet()).containsExactly("trimestre", "mois");
        assertThat(read.periodStarted().sequencedKeySet()).containsExactly("trimestre", "mois");
        assertThat(scalar(adminDs, "SELECT count(*) FROM core.process_watch WHERE process_id = '" + p1 + "' AND "
            + "anchors = '[{\"entry\": \"trimestre\", \"rule\": \"the quarter to date\", \"start\": \"2026-10-01\"}, "
            + "{\"entry\": \"mois\", \"rule\": \"the month to date\", \"start\": \"2026-11-01\"}]' AND "
            + "period_generation = 7 AND period_started = '[{\"entry\": \"trimestre\", \"start\": \"2026-10-01\"}, "
            + "{\"entry\": \"mois\", \"start\": \"2026-11-01\"}]'")).as("[{entry, rule, start: YYYY-MM-DD}]")
            .isEqualTo(1);

        save(1, p1, OBSERVING);
        assertThat(lock(1, 1, p1)).contains(OBSERVING);
        assertThat(scalar(adminDs, "SELECT count(*) FROM core.process_watch WHERE process_id = '" + p1 + "' AND "
            + "anchors IS NULL AND period_generation IS NULL AND period_started IS NULL"))
            .as("no period: nothing stored").isEqualTo(1);
    }

    @Test
    void changes_land_as_rows() {
        save(1, p1, OBSERVING);
        WatchSubject b = subject("B");
        WatchSubject cc = subject("C");
        WatchSubject d = subject("D");
        apply(1, p1, new Change.Put(b, new Row(Row.State.UNKNOWN, null)), rise(cc, "C", 7L, null),
            new Change.Put(d, new Row(Row.State.OUTSIDE, 6L)));
        assertThat(rows(1, 1, p1)).isEqualTo(Map.of(
            b.digest(), new Row(Row.State.UNKNOWN, null),
            cc.digest(), new Row(Row.State.INSIDE, 7L),
            d.digest(), new Row(Row.State.OUTSIDE, 6L)));
        assertThat(scalar(adminDs, "SELECT count(*) FROM core.process_watch_subject WHERE subject_digest = '"
            + b.digest() + "' AND subject = '" + b.canonical() + "'::jsonb")).as("the subject, whole").isEqualTo(1);

        apply(1, p1, new Change.Put(b, new Row(Row.State.INSIDE, null)), new Change.Delete(cc.digest()));
        assertThat(rows(1, 1, p1)).isEqualTo(Map.of(
            b.digest(), new Row(Row.State.INSIDE, null),
            d.digest(), new Row(Row.State.OUTSIDE, 6L)));

        run(1, c -> ProcessWatchStore.clear(c, 1, p1));
        assertThat(rows(1, 1, p1)).isEmpty();
    }

    @Test
    void aRowKeepsItsBand() {
        save(1, p1, OBSERVING);
        WatchSubject b = subject("B");
        apply(1, p1, new Change.Put(b, new Row(Row.State.INSIDE, null, "palier-2")));
        assertThat(rows(1, 1, p1)).isEqualTo(Map.of(b.digest(), new Row(Row.State.INSIDE, null, "palier-2")));
        apply(1, p1, new Change.Put(b, new Row(Row.State.INSIDE, null)));
        assertThat(rows(1, 1, p1).get(b.digest()).band()).as("a rewrite without a band clears it").isNull();
    }

    @Test
    void aDecideWritesTheBandReachedOrDeletesTheRow() {
        save(1, p1, OBSERVING);
        WatchSubject b = subject("B");
        apply(1, p1, rise(b, "B", 4L, "palier-1"));
        assertThat(rows(1, 1, p1)).isEqualTo(Map.of(b.digest(), new Row(Row.State.INSIDE, 4L, "palier-1")));
        apply(1, p1, new Change.Decide(b, point("B"), RowEntry.Move.DESCENT,
            Optional.of(new RowEntry.Kept(RowEntry.State.INSIDE, "palier-1")),
            new RowEntry.Observed(2, List.of(Verdict.FALSE, Verdict.FALSE)), null, Optional.empty()));
        assertThat(rows(1, 1, p1)).as("a descent into no band deletes the row").isEmpty();
    }

    @Test
    void theDatabaseRefusesABandOutside() {
        save(1, p1, OBSERVING);
        WatchSubject d = subject("D");
        apply(1, p1, new Change.Put(d, new Row(Row.State.OUTSIDE, 6L)));
        assertThatThrownBy(() -> execSql(adminDs, "UPDATE core.process_watch_subject SET band = 'x' "
            + "WHERE process_id = '" + p1 + "' AND subject_digest = '" + d.digest() + "'"))
            .hasMessageContaining("process_watch_subject_band_check");
    }

    @Test
    void a_long_key_is_a_row() {
        save(1, p1, OBSERVING);
        WatchSubject longKey = subject("x".repeat(10_000));
        apply(1, p1, new Change.Put(longKey, new Row(Row.State.UNKNOWN, null)));
        assertThat(rows(1, 1, p1)).containsOnlyKeys(longKey.digest());
    }

    @Test
    void the_obligation_outlives_a_save() {
        save(1, p1, Watch.fresh(FP));
        run(1, c -> ProcessWatchStore.requireRecheck(c, 1, p1));
        save(1, p1, OBSERVING);
        String open = "SELECT count(*) FROM core.process_watch WHERE process_id = '" + p1
            + "' AND recheck_due_at IS NOT NULL";
        assertThat(scalar(adminDs, open)).isEqualTo(1);
        run(1, c -> ProcessWatchStore.rechecked(c, 1, p1));
        assertThat(scalar(adminDs, open)).isZero();
    }

    @Test
    void a_recheck_needs_its_watch() {
        assertThatThrownBy(() -> run(1, c -> ProcessWatchStore.requireRecheck(c, 1, p1)))
            .hasMessageContaining("a recheck needs its watch");
    }

    @Test
    void another_tenant_sees_nothing() {
        save(1, p1, OBSERVING);
        apply(1, p1, new Change.Put(subject("B"), new Row(Row.State.INSIDE, null)));
        // naming tenant 1 from tenant 2's transaction: the policy, not the predicate, hides the rows
        assertThat(lock(2, 1, p1)).isEmpty();
        assertThat(rows(2, 1, p1)).isEmpty();
        assertThat(lock(2, 2, p1)).isEmpty();
        assertThat(rows(1, 1, p1)).hasSize(1);
    }

    @Test
    void with_check_refuses_another_tenants_rows() {
        assertThatThrownBy(() -> as(1, c -> Jdbc.update(c, "ProcessWatchStoreIT.foreign",
            "INSERT INTO core.process_watch (process_id, tenant_id, state, fingerprint) VALUES (?, 2, 'UNKNOWN', '{}')",
            ps -> ps.setObject(1, p2))))
            .satisfies(e -> assertThat(Jdbc.sqlStateOf(e)).isEqualTo("42501"));
    }

    @Test
    void a_watch_of_another_tenants_process_is_refused() {
        assertThatThrownBy(() -> execSql(adminDs, "INSERT INTO core.process_watch (process_id, tenant_id, state, "
            + "fingerprint) VALUES ('" + p1 + "', 2, 'UNKNOWN', '{}')"))
            .satisfies(e -> assertThat(Jdbc.sqlStateOf(e)).isEqualTo("23503"));
        save(1, p1, OBSERVING);
        assertThatThrownBy(() -> execSql(adminDs, "INSERT INTO core.process_watch_subject (process_id, tenant_id, "
            + "subject_digest, subject, state) VALUES ('" + p1 + "', 2, 'd', '{}', 'INSIDE')"))
            .satisfies(e -> assertThat(Jdbc.sqlStateOf(e)).isEqualTo("23503"));
    }

    @Test
    void the_checks_hold() {
        String watch = "INSERT INTO core.process_watch (process_id, tenant_id, state, reason, fingerprint, "
            + "baseline_generation, last_generation, last_request_seq) VALUES ('" + p1 + "', 1, ";
        for (String values : List.of("'SUSPENDED', null, '{}', null, null, null)",
            "'OBSERVING', null, '{}', 1, 1, null)", "'OBSERVING', null, '{}', null, 1, 10)",
            "'OBSERVING', 'why', '{}', 1, 1, 10)", "'WATCHING', null, '{}', null, null, null)"))
            assertThatThrownBy(() -> execSql(adminDs, watch + values)).as(values)
                .satisfies(e -> assertThat(Jdbc.sqlStateOf(e)).isEqualTo("23514"));
        save(1, p1, OBSERVING);
        String subject = "INSERT INTO core.process_watch_subject (process_id, tenant_id, subject_digest, subject, state, "
            + "last_outside_generation) VALUES ('" + p1 + "', 1, 'd', '{}', ";
        for (String values : List.of("'OUTSIDE', null)", "'UNKNOWN', 3)", "'GONE', null)"))
            assertThatThrownBy(() -> execSql(adminDs, subject + values)).as(values)
                .satisfies(e -> assertThat(Jdbc.sqlStateOf(e)).isEqualTo("23514"));
    }

    @Test
    void readonly_reads_neither() throws SQLException {
        for (String table : List.of("core.process_watch", "core.process_watch_subject"))
            try (Connection c = readonlyDs.getConnection(); Statement st = c.createStatement()) {
                assertThatThrownBy(() -> st.executeQuery("SELECT count(*) FROM " + table)).as(table)
                    .isInstanceOfSatisfying(SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("42501"));
            }
    }

    @Test
    void removing_the_process_removes_its_watch() {
        save(1, p1, OBSERVING);
        apply(1, p1, new Change.Put(subject("B"), new Row(Row.State.INSIDE, null)));
        execSql(adminDs, "DELETE FROM core.process_manifest WHERE id = '" + p1 + "'");
        assertThat(count("process_watch", p1)).isZero();
        assertThat(count("process_watch_subject", p1)).isZero();
    }
}
