package io.lumnik.hub.process;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.scalar;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.process.RowEntry.Kept;
import io.lumnik.hub.process.RowEntry.State;
import io.lumnik.hub.process.RowWatchStore.Phase;
import io.lumnik.hub.process.RowWatchStore.Watch;
import io.lumnik.hub.sql.TenantRlsScope;
import io.lumnik.hub.testsupport.TestThreads;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #2287 V121: what a Process on rows keeps — its watch, its subjects, what it parks during a baseline — written and
 * read under enforced row-level security, isolated per tenant, gone with their Process.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class RowWatchStoreIT {

    private static final String NAME = "v121-row-watch-it";
    private static final RowSubject O2 = RowSubject.ofMatch(List.of("O-2"));
    private static final RowSubject O3 = RowSubject.ofMatch(List.of("O-3"));
    private static final Optional<Kept> INSIDE = Optional.of(new Kept(State.INSIDE, null));
    private static final Kept UNKNOWN = new Kept(State.UNKNOWN, null);

    @Inject AgroalDataSource defaultDs;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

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
        return Jdbc.queryOne(adminDs, "RowWatchStoreIT.process", "INSERT INTO core.process_manifest "
                + "(tenant_id, name, yaml_text, scope, on_table, emit_type) VALUES (?, ?, 'x', 'credit', "
                + "'connector.v_commande', 'decision.encours') RETURNING id",
            ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, NAME);
            }, rs -> rs.getObject(1, UUID.class)).orElseThrow();
    }

    /** The body in a transaction of the default pool, the tenant set: row-level security is enforced. */
    private <T> T as(long tenant, Jdbc.TxFunction<T> body) {
        return Jdbc.transaction(defaultDs, "RowWatchStoreIT.as", c -> {
            TenantRlsScope.applyToOwnTransaction(c, tenant);
            return body.apply(c);
        });
    }

    private UUID reset(long tenant, UUID process) {
        return as(tenant, c -> RowWatchStore.reset(c, tenant, process, "fp", "applied"));
    }

    private Optional<Kept> hold(long tenant, UUID process, RowSubject s) {
        Optional<Kept> held = as(tenant, c -> RowWatchStore.hold(c, tenant, process, s));
        return held;
    }

    private void keep(long tenant, UUID process, RowSubject s, Optional<Kept> next) {
        as(tenant, c -> { RowWatchStore.keep(c, tenant, process, s, next); return null; });
    }

    private boolean baselineWrite(long tenant, UUID process, RowSubject s, Kept kept) {
        Integer written = as(tenant, c -> RowWatchStore.baseline(c, tenant, process, Map.of(s, kept)));
        return written == 1;
    }

    private Optional<Watch> watch(long asTenant, long named, UUID process) {
        Optional<Watch> w = as(asTenant, c -> RowWatchStore.lock(c, named, process));
        return w;
    }

    /** The parked subjects, taken off the parking as a replay takes them. */
    private List<RowWatchStore.Parked> parked(long asTenant, long named, UUID process) {
        List<RowWatchStore.Parked> parked = as(asTenant, c -> RowWatchStore.unpark(c, named, process, 10));
        return parked;
    }

    private Map<String, Kept> subjects(long asTenant, long named, UUID process) {
        return as(asTenant, c -> RowWatchStore.subjects(c, named, process));
    }

    @Test
    void a_reset_starts_a_baseline_with_a_new_token_and_forgets_what_was_kept() {
        UUID first = reset(1, p1);
        keep(1, p1, O2, INSIDE);
        as(1, c -> { RowWatchStore.park(c, 1, p1, O3, 41); return null; });

        UUID second = reset(1, p1);

        assertThat(second).isNotEqualTo(first);
        assertThat(watch(1, 1, p1))
            .contains(new Watch(Phase.BASELINING, "fp", "applied", second, List.of(), null, null));
        assertThat(subjects(1, 1, p1)).isEmpty();
        assertThat(parked(1, 1, p1)).isEmpty();
    }

    /**
     * #2304: a deciding run carries the event that started it — a replay forgets nothing, a rearm what a reset forgets;
     * a replay owed meanwhile keeps the first event that asked; a reset is silent again and keeps the anchors.
     */
    @Test
    void a_deciding_run_carries_its_event_and_a_reset_is_silent_again() {
        reset(1, p1);
        keep(1, p1, O2, INSIDE);
        as(1, c -> { RowWatchStore.replay(c, 1, p1, "fp", "the window changed", 51); return null; });
        assertThat(watch(1, 1, p1)).get().extracting(Watch::phase, Watch::cause, Watch::runEvent, Watch::replayEvent)
            .containsExactly(Phase.BASELINING, "the window changed", 51L, null);
        assertThat(subjects(1, 1, p1)).as("a replay forgets nothing").containsOnlyKeys(O2.digest());

        as(1, c -> {
            RowWatchStore.oweReplay(c, 1, p1, 52);
            RowWatchStore.oweReplay(c, 1, p1, 53);
            return null;
        });
        assertThat(watch(1, 1, p1).orElseThrow().replayEvent()).as("the first event that asked").isEqualTo(52L);

        as(1, c -> { RowWatchStore.rearm(c, 1, p1, "fp", "a new period", 54); return null; });
        assertThat(watch(1, 1, p1)).get().extracting(Watch::cause, Watch::runEvent, Watch::replayEvent)
            .containsExactly("a new period", 54L, null);
        assertThat(subjects(1, 1, p1)).as("a rearm forgets the subjects").isEmpty();

        List<RowAnchor> anchors = List.of(new RowAnchor("m", "e", LocalDate.parse("2026-10-01")));
        as(1, c -> { RowWatchStore.anchor(c, 1, p1, anchors); return null; });
        reset(1, p1);
        assertThat(watch(1, 1, p1)).get().extracting(Watch::runEvent, Watch::replayEvent, Watch::anchors)
            .containsExactly(null, null, anchors);
    }

    @Test
    void a_subject_held_reads_what_was_kept() {
        reset(1, p1);
        assertThat(hold(1, p1, O2)).isEmpty();
        keep(1, p1, O2, INSIDE);
        assertThat(hold(1, p1, O2)).isEqualTo(INSIDE);
        assertThat(scalar(adminDs, "SELECT count(*) FROM core.process_row_subject WHERE process_id = '" + p1
            + "' AND subject = '" + O2.json() + "'::jsonb")).as("the subject, whole").isEqualTo(1);
        keep(1, p1, O2, Optional.empty());
        assertThat(hold(1, p1, O2)).as("re-armed").isEmpty();
    }

    @Test
    void a_baseline_writes_only_what_is_absent() {
        reset(1, p1);
        keep(1, p1, O2, INSIDE);
        assertThat(baselineWrite(1, p1, O2, UNKNOWN)).isFalse();
        assertThat(baselineWrite(1, p1, O3, UNKNOWN)).isTrue();
        assertThat(subjects(1, 1, p1)).isEqualTo(Map.of(O2.digest(), INSIDE.get(), O3.digest(), UNKNOWN));
    }

    /**
     * #2301 V130: a subject inside a band table keeps the band it is in — kept, held, and written by a baseline. The
     * database refuses a band on a subject that is not inside.
     */
    @Test
    void keepsTheBandOfAnInsideSubject() {
        reset(1, p1);
        Kept palier2 = new Kept(State.INSIDE, "palier-2");
        keep(1, p1, O2, Optional.of(palier2));
        assertThat(hold(1, p1, O2)).contains(palier2);

        Kept palier1 = new Kept(State.INSIDE, "palier-1");
        assertThat(baselineWrite(1, p1, O3, palier1)).isTrue();
        assertThat(subjects(1, 1, p1)).isEqualTo(Map.of(O2.digest(), palier2, O3.digest(), palier1));

        assertThatThrownBy(() -> execSql(adminDs, "UPDATE core.process_row_subject SET state = 'UNKNOWN' WHERE "
                + "process_id = '" + p1 + "' AND subject_digest = '" + O2.digest() + "'"))
            .as("a band is kept inside only")
            .hasRootCauseInstanceOf(SQLException.class)
            .rootCause().satisfies(e -> assertThat(((SQLException) e).getSQLState()).isEqualTo("23514"));
    }

    @Test
    void a_watch_is_found_by_its_process_name() {
        UUID token = reset(1, p1);
        Optional<RowWatchStore.Shared> shared = as(1, c -> RowWatchStore.shareByName(c, 1, NAME));
        long revision = scalar(adminDs, "SELECT revision FROM core.process_manifest WHERE id = '" + p1 + "'");
        assertThat(shared).contains(new RowWatchStore.Shared(p1, new Watch(Phase.BASELINING, "fp", "applied", token, List.of(), null,
            null), revision));
        Optional<RowWatchStore.Shared> other = as(1, c -> RowWatchStore.shareByName(c, 1, "no-such-process"));
        assertThat(other).isEmpty();
    }

    @Test
    void a_subject_is_parked_once_with_its_first_event() {
        reset(1, p1);
        as(1, c -> { RowWatchStore.park(c, 1, p1, O2, 41); return null; });
        as(1, c -> { RowWatchStore.park(c, 1, p1, O2, 42); return null; });
        as(1, c -> { RowWatchStore.park(c, 1, p1, O3, 43); return null; });
        assertThat(parked(1, 1, p1))
            .extracting(RowWatchStore.Parked::subject, RowWatchStore.Parked::eventId)
            .containsExactly(tuple(O2, 41L), tuple(O3, 43L));
    }

    /**
     * #2287 code review: a replay takes its subjects off the parking before it reads their rows, so an evaluation that
     * parks one again meanwhile waits for the replay, then parks it anew — the change it carries is not lost.
     */
    @Test
    void a_subject_parked_again_during_its_replay_is_parked_anew() throws Exception {
        reset(1, p1);
        as(1, c -> { RowWatchStore.park(c, 1, p1, O2, 41); return null; });
        try (Connection replay = defaultDs.getConnection()) {
            replay.setAutoCommit(false);
            TenantRlsScope.applyToOwnTransaction(replay, 1);
            assertThat(RowWatchStore.unpark(replay, 1, p1, 10)).hasSize(1);
            CompletableFuture<Void> parker = CompletableFuture.runAsync(
                () -> as(1, c -> { RowWatchStore.park(c, 1, p1, O2, 42); return null; }), TestThreads.OWN);
            Thread.sleep(500);
            assertThat(parker).as("waits for the replay's delete").isNotDone();
            replay.commit();
            parker.get(10, TimeUnit.SECONDS);
        }
        assertThat(parked(1, 1, p1)).extracting(RowWatchStore.Parked::eventId).containsExactly(42L);
    }

    /**
     * #2323: one call takes at most {@code limit} subjects, whatever the statistics say. The statistics are taken with
     * one parked subject on a compacted table, and more are written after: the plan the one-row estimate gives must not
     * read the page's subquery again for each row, each read skipping what the last took (#2304's claim did).
     */
    @Test
    void unpark_takes_no_more_than_its_limit_on_the_statistics_of_one_row() {
        reset(1, p1);
        execSql(adminDs, "DELETE FROM core.process_row_parked");
        execSql(adminDs, "VACUUM FULL core.process_row_parked");
        as(1, c -> { RowWatchStore.park(c, 1, p1, RowSubject.ofMatch(List.of("P-0")), 1); return null; });
        execSql(adminDs, "ANALYZE core.process_row_parked");
        as(1, c -> {
            for (int i = 1; i <= 30; i++) RowWatchStore.park(c, 1, p1, RowSubject.ofMatch(List.of("P-" + i)), 1 + i);
            return null;
        });

        List<RowWatchStore.Parked> taken = as(1, c -> RowWatchStore.unpark(c, 1, p1, 5));
        assertThat(taken).hasSize(5);
    }

    @Test
    void another_tenant_sees_nothing_and_writes_nothing() {
        reset(1, p1);
        keep(1, p1, O2, INSIDE);
        as(1, c -> { RowWatchStore.park(c, 1, p1, O3, 41); return null; });
        // naming tenant 1 from tenant 2's transaction: the policy, not the predicate, hides the rows
        assertThat(watch(2, 1, p1)).isEmpty();
        assertThat(subjects(2, 1, p1)).isEmpty();
        assertThat(parked(2, 1, p1)).isEmpty();
        assertThatThrownBy(() -> as(2, c -> { RowWatchStore.keep(c, 1, p1, O3, INSIDE); return null; }))
            .as("the policy's WITH CHECK")
            .isInstanceOf(RuntimeException.class);
        assertThat(watch(2, 2, p2)).as("tenant 2 has no watch of its own yet").isEqualTo(Optional.empty());
    }

    @Test
    void everything_goes_with_its_process() {
        reset(1, p1);
        keep(1, p1, O2, INSIDE);
        as(1, c -> { RowWatchStore.park(c, 1, p1, O3, 41); return null; });
        execSql(adminDs, "DELETE FROM core.process_manifest WHERE id = '" + p1 + "'");
        for (String t : List.of("process_row_watch", "process_row_subject", "process_row_parked"))
            assertThat(scalar(adminDs, "SELECT count(*) FROM core." + t + " WHERE process_id = '" + p1 + "'")).as(t).isZero();
    }
}
