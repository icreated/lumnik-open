package io.lumnik.hub.process;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.scalar;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.process.RowEntry.State;
import io.lumnik.hub.process.RowWatchStore.Phase;
import io.lumnik.hub.process.RowWatchStore.Watch;
import io.lumnik.hub.sql.TenantRlsScope;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.sql.Connection;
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

    private Optional<State> hold(long tenant, UUID process, RowSubject s) {
        Optional<State> held = as(tenant, c -> RowWatchStore.hold(c, tenant, process, s));
        return held;
    }

    private void keep(long tenant, UUID process, RowSubject s, Optional<State> next) {
        as(tenant, c -> { RowWatchStore.keep(c, tenant, process, s, next); return null; });
    }

    private boolean baselineWrite(long tenant, UUID process, RowSubject s, State state) {
        Integer written = as(tenant, c -> RowWatchStore.baseline(c, tenant, process, Map.of(s, state)));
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

    private Map<String, State> subjects(long asTenant, long named, UUID process) {
        return as(asTenant, c -> RowWatchStore.subjects(c, named, process));
    }

    @Test
    void a_reset_starts_a_baseline_with_a_new_token_and_forgets_what_was_kept() {
        UUID first = reset(1, p1);
        keep(1, p1, O2, Optional.of(State.INSIDE));
        as(1, c -> { RowWatchStore.park(c, 1, p1, O3, 41); return null; });

        UUID second = reset(1, p1);

        assertThat(second).isNotEqualTo(first);
        assertThat(watch(1, 1, p1))
            .contains(new Watch(Phase.BASELINING, "fp", "applied", second));
        assertThat(subjects(1, 1, p1)).isEmpty();
        assertThat(parked(1, 1, p1)).isEmpty();
    }

    @Test
    void a_subject_held_reads_what_was_kept() {
        reset(1, p1);
        assertThat(hold(1, p1, O2)).isEmpty();
        keep(1, p1, O2, Optional.of(State.INSIDE));
        assertThat(hold(1, p1, O2)).contains(State.INSIDE);
        assertThat(scalar(adminDs, "SELECT count(*) FROM core.process_row_subject WHERE process_id = '" + p1
            + "' AND subject = '" + O2.json() + "'::jsonb")).as("the subject, whole").isEqualTo(1);
        keep(1, p1, O2, Optional.empty());
        assertThat(hold(1, p1, O2)).as("re-armed").isEmpty();
    }

    @Test
    void a_baseline_writes_only_what_is_absent() {
        reset(1, p1);
        keep(1, p1, O2, Optional.of(State.INSIDE));
        assertThat(baselineWrite(1, p1, O2, State.UNKNOWN)).isFalse();
        assertThat(baselineWrite(1, p1, O3, State.UNKNOWN)).isTrue();
        assertThat(subjects(1, 1, p1)).isEqualTo(Map.of(O2.digest(), State.INSIDE, O3.digest(), State.UNKNOWN));
    }

    @Test
    void a_watch_is_found_by_its_process_name() {
        UUID token = reset(1, p1);
        Optional<RowWatchStore.Shared> shared = as(1, c -> RowWatchStore.shareByName(c, 1, NAME));
        long revision = scalar(adminDs, "SELECT revision FROM core.process_manifest WHERE id = '" + p1 + "'");
        assertThat(shared).contains(new RowWatchStore.Shared(p1, new Watch(Phase.BASELINING, "fp", "applied", token), revision));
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
                () -> as(1, c -> { RowWatchStore.park(c, 1, p1, O2, 42); return null; }));
            Thread.sleep(500);
            assertThat(parker).as("waits for the replay's delete").isNotDone();
            replay.commit();
            parker.get(10, TimeUnit.SECONDS);
        }
        assertThat(parked(1, 1, p1)).extracting(RowWatchStore.Parked::eventId).containsExactly(42L);
    }

    @Test
    void another_tenant_sees_nothing_and_writes_nothing() {
        reset(1, p1);
        keep(1, p1, O2, Optional.of(State.INSIDE));
        as(1, c -> { RowWatchStore.park(c, 1, p1, O3, 41); return null; });
        // naming tenant 1 from tenant 2's transaction: the policy, not the predicate, hides the rows
        assertThat(watch(2, 1, p1)).isEmpty();
        assertThat(subjects(2, 1, p1)).isEmpty();
        assertThat(parked(2, 1, p1)).isEmpty();
        assertThatThrownBy(() -> as(2, c -> { RowWatchStore.keep(c, 1, p1, O3, Optional.of(State.INSIDE)); return null; }))
            .as("the policy's WITH CHECK")
            .isInstanceOf(RuntimeException.class);
        assertThat(watch(2, 2, p2)).as("tenant 2 has no watch of its own yet").isEqualTo(Optional.empty());
    }

    @Test
    void everything_goes_with_its_process() {
        reset(1, p1);
        keep(1, p1, O2, Optional.of(State.INSIDE));
        as(1, c -> { RowWatchStore.park(c, 1, p1, O3, 41); return null; });
        execSql(adminDs, "DELETE FROM core.process_manifest WHERE id = '" + p1 + "'");
        for (String t : List.of("process_row_watch", "process_row_subject", "process_row_parked"))
            assertThat(scalar(adminDs, "SELECT count(*) FROM core." + t + " WHERE process_id = '" + p1 + "'")).as(t).isZero();
    }
}
