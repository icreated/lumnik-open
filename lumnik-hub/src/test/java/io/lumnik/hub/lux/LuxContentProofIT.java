package io.lumnik.hub.lux;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.api.types.RunStatus;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.lux.LuxChain.Chain;
import io.lumnik.hub.lux.LuxTrustReader.MetricTarget;
import io.lumnik.hub.lux.LuxTrustReader.TrustRead;
import io.lumnik.hub.metric.Availability;
import io.lumnik.hub.metric.MetricFreshness;
import io.lumnik.hub.metric.MetricReader;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2336: which content a result holds, proved by its mutation digest against the live one — per table, per joined
 * result — and each joined result followed by the id the digest names. Each case from real runs ({@link LuxChain});
 * every read is checked against the materialiser's own comparison ({@link #read}).
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class LuxContentProofIT {

    private static final Function<RequestSpecification, RequestSpecification> AS =
        r -> r.headers(TestIdentity.tenantAndUser(1));

    @Inject LuxChain chains;
    @Inject LuxTrustReader trust;
    @Inject MetricReader reader;
    @Inject @DataSource("admin") AgroalDataSource admin;

    @TempDir Path dir;

    @AfterEach
    void drop() {
        chains.dropAll();
    }

    /** Codex's case: after G, only B delivers into the table A and B both write. */
    @Test
    void anotherEndpointDeliversAfterTheResult() {
        Chain a = chains.csv(1L, name(), dir, LuxChain.inTwelveHours(), null, AS);
        Chain b = chains.secondWriter(a, dir, LuxChain.inTwelveHours(), AS);
        chains.publish(a);
        MetricTarget g = target(a);
        chains.deliver(b, "code,status\nB1,open\nB2,overdue\n", Instant.now().minusSeconds(60));
        assertThat(chains.run(b)).isInstanceOf(RunStatus.Completed.class);

        TrustRead behind = read(1L, g);

        assertThat(behind.state()).isEqualTo(TrustState.UNKNOWN);
        TrustReason moved = only(behind, "table:connector." + a.table());
        assertThat(moved.code()).isEqualTo("result.behind");
        assertThat(moved.path()).containsExactly("metric:" + a.metric(), "entity:" + a.entity(),
            "table:connector." + a.table());

        chains.publish(a);
        TrustRead confirmed = read(1L, target(a));

        assertThat(confirmed.state()).isEqualTo(TrustState.ATTESTED);
        assertThat(codes(confirmed)).containsExactly("delivery.healthy", "delivery.healthy");
    }

    /** A run rewrites a row of the same file, its {@code mtime} kept: the table moved, the coverage did not. */
    @Test
    void aCorrectionWithTheSameCoverageIsBehind() {
        Chain c = chains.csv(1L, name(), dir, LuxChain.inTwelveHours(), null, AS);
        chains.publish(c);
        MetricTarget g = target(c);
        chains.deliver(c, "code,status\nA1,open\nA2,open\n", LuxChain.FIRST_FILE);
        assertThat(chains.run(c)).isInstanceOf(RunStatus.Completed.class);

        TrustRead behind = read(1L, g);

        assertThat(codes(behind)).contains("result.behind");
        assertThat(only(behind, "table:connector." + c.table()).code()).isEqualTo("result.behind");

        chains.publish(c);
        TrustRead confirmed = read(1L, target(c));

        assertThat(confirmed.state()).isEqualTo(TrustState.ATTESTED);
        assertThat(confirmed.attestedUntil()).isNotNull().isEqualTo(behind.attestedUntil());
    }

    /**
     * #2721: the export renames a column the Entity reads. Loaded, the column was empty and Lux confirmed a share of
     * zero. The run is refused, the result stays and is not confirmed; the right file confirms again. A column added to
     * the file refuses nothing.
     */
    @Test
    void aRenamedColumnRefusesTheRunAndTheRightFileConfirmsAgain() {
        Chain c = chains.csv(1L, name(), dir, LuxChain.inTwelveHours(), null, AS);
        chains.publish(c);
        assertThat(share(c)).isEqualTo("0.5");
        chains.deliver(c, "code,state\nA1,open\nA2,overdue\n", Instant.now().minusSeconds(120));

        assertThat(chains.run(c)).isInstanceOfSatisfying(RunStatus.Failed.class, failed ->
            assertThat(failed.toString()).contains(c.file().getFileName().toString()).contains("'status'"));

        chains.publish(c);
        assertThat(share(c)).as("the last figure stays").isEqualTo("0.5");
        assertThat(read(1L, target(c)).state()).isNotEqualTo(TrustState.ATTESTED);

        chains.deliver(c, "code,status,note\nA1,overdue,x\nA2,overdue,y\n", Instant.now().minusSeconds(60));
        assertThat(chains.run(c)).isInstanceOf(RunStatus.Completed.class);
        chains.publish(c);

        assertThat(share(c)).isEqualTo("1");
        assertThat(read(1L, target(c)).state()).isEqualTo(TrustState.ATTESTED);
    }

    /** The share as the Entity's rows give it: what the metric publishes. */
    private String share(Chain c) {
        return Jdbc.queryOne(admin, "LuxContentProofIT.share", "SELECT trim_scale(count(*) FILTER (WHERE status = 'overdue')"
            + "::numeric / count(*)) FROM connector." + c.table() + " WHERE tenant_id = ?", ps -> ps.setLong(1, c.tenant()),
            rs -> rs.getString(1)).orElseThrow();
    }

    /** The same file read again mutates nothing: G holds everything. */
    @Test
    void anUnchangedFileIsNotBehind() {
        Chain c = chains.csv(1L, name(), dir, LuxChain.inTwelveHours(), null, AS);
        chains.publish(c);
        MetricTarget g = target(c);
        assertThat(chains.run(c)).isInstanceOf(RunStatus.Completed.class);

        TrustRead r = read(1L, g);

        assertThat(codes(r)).doesNotContain("result.behind");
        assertThat(r.state()).isEqualTo(TrustState.ATTESTED);
    }

    /** A Running run's committed chunks are not in the digest until it ends: the hub's own rule. */
    @Test
    void aRunningRunIsNotBehindUntilItEnds() {
        Chain c = chains.csv(1L, name(), dir, null, null, AS);
        chains.publish(c);
        MetricTarget g = target(c);
        UUID run = running(c);

        assertThat(codes(read(1L, g))).doesNotContain("result.behind");

        execSql(admin, "UPDATE connector.connector_run SET status = 'Completed', ended_at = now() WHERE id = '" + run + "'");

        assertThat(only(read(1L, g), "table:connector." + c.table()).code()).isEqualTo("result.behind");
    }

    /** A joined metric publishes again, nothing new beneath it: G read another result of it. */
    @Test
    void aJoinedResultRepublishedWithTheSameAsOfIsBehind() {
        Chain j = chains.joinable(1L, name(), dir, null, null, null, AS);
        long first = chains.publish(j);
        Chain m = chains.joinable(1L, name(), dir, null, null, j, AS);
        chains.publish(m);
        MetricTarget g = target(m);
        Instant asOf = asOf(first);

        long second = chains.publish(j);

        assertThat(second).isNotEqualTo(first);
        assertThat(asOf(second)).isNotNull().isEqualTo(asOf);
        TrustRead r = read(1L, g);
        assertThat(r.state()).isEqualTo(TrustState.UNKNOWN);
        TrustReason moved = only(r, "metric:" + j.metric());
        assertThat(moved.code()).isEqualTo("result.behind");
        assertThat(moved.path()).containsExactly("metric:" + m.metric(), "entity:" + m.entity(), "metric:" + j.metric());
    }

    /**
     * G read the joined metric's current result, then that metric's own source moved and it was not computed again:
     * G's digest still names that result, so G itself is not behind; the result it read is.
     */
    @Test
    void aJoinedResultBehindItsOwnSourcesIsBehind() {
        Chain j = chains.joinable(1L, name(), dir, null, null, null, AS);
        chains.publish(j);
        Chain m = chains.joinable(1L, name(), dir, null, null, j, AS);
        chains.publish(m);
        MetricTarget g = target(m);
        chains.deliver(j, "code,status\nA1,open\nA2,overdue\nA3,open\n", Instant.now().minusSeconds(60));
        assertThat(chains.run(j)).isInstanceOf(RunStatus.Completed.class);

        TrustRead r = read(1L, g);

        assertThat(digestMoved(1L, g)).as("G's own digest").contains(false);
        assertThat(r.state()).isEqualTo(TrustState.UNKNOWN);
        TrustReason behind = only(r, "table:connector." + j.table());
        assertThat(behind.code()).isEqualTo("result.behind");
        assertThat(behind.path()).containsExactly("metric:" + m.metric(), "entity:" + m.entity(),
            "metric:" + j.metric(), "entity:" + j.entity(), "table:connector." + j.table());
    }

    /** A joined metric the tenant no longer reads: nothing beneath it can be named, never trusted by default. */
    @Test
    void aJoinedMetricTheTenantNoLongerReadsIsUnknown() {
        Chain j = chains.joinable(1L, name(), dir, null, null, null, AS);
        chains.publish(j);
        Chain m = chains.joinable(1L, name(), dir, null, null, j, AS);
        chains.publish(m);
        execSql(admin, "UPDATE core.metric_manifest SET owner_tenant_id = 2 WHERE name = '" + j.metric() + "'");

        TrustRead r = read(1L, target(m));

        assertThat(r.state()).isEqualTo(TrustState.UNKNOWN);
        TrustReason none = only(r, "metric:" + j.metric());
        assertThat(none.code()).isEqualTo("attestation.none");
        assertThat(none.path()).containsExactly("metric:" + m.metric(), "entity:" + m.entity(), "metric:" + j.metric());
    }

    @Test
    void aJoinedMetricsLateSourceIsLate() {
        Chain j = chains.joinable(1L, name(), dir, "07:00", "Europe/Paris", null, AS);
        chains.publish(j);
        Chain m = chains.joinable(1L, name(), dir, null, null, j, AS);
        chains.publish(m);
        chains.judgedLastOnMonday(j.endpoint(), "2026-11-30T06:00:00Z", true);   // 07:00 in Paris
        chains.sweep(Instant.now());

        TrustRead r = read(1L, target(m));

        assertThat(r.state()).isEqualTo(TrustState.LATE);
        TrustReason missed = only(r, endpoint(j));
        assertThat(missed.code()).isEqualTo("delivery.missed");
        assertThat(missed.path()).containsExactly("metric:" + m.metric(), "entity:" + m.entity(),
            "metric:" + j.metric(), "entity:" + j.entity(), "table:connector." + j.table(), endpoint(j));
        assertThat(only(r, endpoint(m)).code()).isEqualTo("expectation.none");
    }

    /** The joined metric's last computation failed: the result G read of it is an older one. */
    @Test
    void aJoinedMetricsFailedComputationIsFailed() {
        Chain j = chains.joinable(1L, name(), dir, null, null, null, AS);
        chains.publish(j);
        Chain m = chains.joinable(1L, name(), dir, null, null, j, AS);
        chains.publish(m);
        execSql(admin, "INSERT INTO core.metric_refresh (tenant_id, metric, request_seq, definition_version, reason, "
            + "requested_at, next_attempt_at, last_error) SELECT 1, name, nextval('core.metric_request_seq'), "
            + "definition_version, 'run', now(), now() + interval '1 hour', 'the build failed' "
            + "FROM core.metric_manifest WHERE name = '" + j.metric() + "'");

        TrustRead r = read(1L, target(m));

        assertThat(r.state()).isEqualTo(TrustState.FAILED);
        TrustReason failed = only(r, "metric:" + j.metric());
        assertThat(failed.code()).isEqualTo("metric.computation-failed");
        assertThat(failed.path()).containsExactly("metric:" + m.metric(), "entity:" + m.entity(), "metric:" + j.metric());
    }

    @Test
    void aJoinTooDeepIsUnknown() {
        Chain fourth = chains.joinable(1L, name(), dir, null, null, null, AS);
        chains.publish(fourth);
        Chain third = chains.joinable(1L, name(), dir, null, null, fourth, AS);
        chains.publish(third);
        Chain second = chains.joinable(1L, name(), dir, null, null, third, AS);
        chains.publish(second);
        Chain first = chains.joinable(1L, name(), dir, null, null, second, AS);
        chains.publish(first);

        TrustRead r = read(1L, target(first));

        assertThat(r.state()).isEqualTo(TrustState.UNKNOWN);
        TrustReason deep = only(r, "metric:" + fourth.metric());
        assertThat(deep.code()).isEqualTo("attestation.depth");
        assertThat(deep.path()).containsExactly("metric:" + first.metric(), "entity:" + first.entity(),
            "metric:" + second.metric(), "entity:" + second.entity(), "metric:" + third.metric(),
            "entity:" + third.entity(), "metric:" + fourth.metric());
        assertThat(codes(r)).containsExactly("expectation.none", "expectation.none", "expectation.none",
            "attestation.depth");
    }

    /** A result from before the ledger has no digest: nothing proves what it holds. */
    @Test
    void aResultWithoutDigestIsUnproven() {
        Chain c = chains.csv(1L, name(), dir, null, null, AS);
        long g = chains.publish(c);
        execSql(admin, "UPDATE core.metric_generation SET mutations = NULL WHERE id = " + g);

        TrustRead r = read(1L, target(c));

        assertThat(r.state()).isEqualTo(TrustState.UNKNOWN);
        TrustReason unproven = only(r, "metric:" + c.metric());
        assertThat(unproven.code()).isEqualTo("result.unproven");
        assertThat(unproven.path()).containsExactly("metric:" + c.metric());
    }

    /**
     * A stored digest the hub cannot read: {@code evaluation.error} on the result, never compared as « same » — and
     * everything beneath is still judged: its own stream, and a joined metric's late source, the joined results as they
     * stand (which one G read is what the digest no longer says).
     */
    @Test
    void anUnreadableDigestIsAnErrorAndTheRestStillCounts() {
        Chain j = chains.joinable(1L, name(), dir, "07:00", "Europe/Paris", null, AS);
        chains.publish(j);
        Chain m = chains.joinable(1L, name(), dir, null, null, j, AS);
        long g = chains.publish(m);
        chains.judgedLastOnMonday(j.endpoint(), "2026-11-30T06:00:00Z", true);   // 07:00 in Paris
        chains.sweep(Instant.now());
        MetricTarget t = target(m);
        execSql(admin, "UPDATE core.metric_generation SET mutations = '[]'::jsonb WHERE id = " + g);

        TrustRead r = trustOf(1L, t);

        assertThat(r.state()).isEqualTo(TrustState.LATE);
        TrustReason error = only(r, "metric:" + m.metric());
        assertThat(error.code()).isEqualTo("evaluation.error");
        assertThat(error.path()).containsExactly("metric:" + m.metric());
        assertThat(only(r, endpoint(m)).code()).isEqualTo("expectation.none");
        TrustReason missed = only(r, endpoint(j));
        assertThat(missed.code()).isEqualTo("delivery.missed");
        assertThat(missed.path()).containsExactly("metric:" + m.metric(), "entity:" + m.entity(),
            "metric:" + j.metric(), "entity:" + j.entity(), "table:connector." + j.table(), endpoint(j));
        assertThat(codes(r)).doesNotContain("result.behind");
    }

    /** A date with no result to read it from: nothing proves what that result holds, never trusted by default. */
    @Test
    void aTargetWithoutItsResultIsUnproven() {
        Chain c = chains.csv(1L, name(), dir, LuxChain.inTwelveHours(), null, AS);
        chains.publish(c);
        MetricTarget t = target(c);

        TrustRead r = trustOf(1L, new MetricTarget(t.metric(), t.entity(), null, t.asOf(), null));

        assertThat(r.state()).isEqualTo(TrustState.UNKNOWN);
        TrustReason unproven = only(r, "metric:" + c.metric());
        assertThat(unproven.code()).isEqualTo("result.unproven");
        assertThat(unproven.path()).containsExactly("metric:" + c.metric());
    }

    /**
     * G's digest has a {@code joined} entry the live one lacks, though no metric of it moved: not equal as
     * {@code jsonb}, behind on the entity whose reads it records.
     */
    @Test
    void aJoinedEntryNoMetricNamesIsBehindOnTheEntity() {
        Chain c = chains.csv(1L, name(), dir, null, null, AS);
        long g = chains.publish(c);
        execSql(admin, "UPDATE core.metric_generation SET mutations = mutations || '{\"joined\": {}}'::jsonb WHERE id = "
            + g);

        TrustRead r = read(1L, target(c));

        TrustReason behind = only(r, "entity:" + c.entity());
        assertThat(behind.code()).isEqualTo("result.behind");
        assertThat(behind.path()).containsExactly("metric:" + c.metric(), "entity:" + c.entity());
    }

    /**
     * A newer result published since the business read deleted G's row: the verdict still speaks of G, and G is not
     * the result the hub holds now.
     */
    @Test
    void aResultPublishedSinceIsBehind() {
        Chain c = chains.csv(1L, name(), dir, null, null, AS);
        chains.publish(c);
        MetricTarget g = target(c);
        chains.publish(c);

        TrustRead r = trustOf(1L, g);

        TrustReason behind = only(r, "metric:" + c.metric());
        assertThat(behind.code()).isEqualTo("result.behind");
        assertThat(behind.path()).containsExactly("metric:" + c.metric());
    }

    /**
     * Lux and the materialiser never disagree on whether G holds the content ({@link #read} checks every case above):
     * the same digest is not behind, a moved one is; when the tenant reads no such entity, nothing is compared.
     */
    @Test
    void luxAndTheMaterialiserAgree() {
        Chain c = chains.csv(1L, name(), dir, null, null, AS);
        chains.publish(c);
        MetricTarget g = target(c);
        assertThat(codes(read(1L, g))).doesNotContain("result.behind");

        chains.deliver(c, "code,status\nA1,open\nA2,overdue\nA3,overdue\n", Instant.now().minusSeconds(60));
        assertThat(chains.run(c)).isInstanceOf(RunStatus.Completed.class);
        assertThat(codes(read(1L, g))).contains("result.behind");

        TrustRead other = read(2L, g);
        assertThat(codes(other)).containsExactly("attestation.none");
        assertThat(other.reasons().get(0).component()).isEqualTo("entity:" + c.entity());
    }

    private static String name() {
        return "lux" + Long.toString(System.nanoTime() & Long.MAX_VALUE, 36);
    }

    /** The result the business verdict read: the chain's current generation, as {@link MetricReader} serves it. */
    private MetricTarget target(Chain c) {
        Availability a = reader.read(c.tenant(), c.metric(), 2, Optional.empty()).materialized().orElseThrow();
        return new MetricTarget(c.metric(), c.entity(), a.generation(), a.asOf(), a.lastError());
    }

    /** The trust of {@code t}, read as {@link LuxService} reads it: in one {@code REPEATABLE READ} transaction. */
    private TrustRead trustOf(long tenant, MetricTarget t) {
        return Jdbc.transaction(admin, "LuxContentProofIT.read", (Jdbc.TxFunction<TrustRead>) c -> {
            Jdbc.repeatableRead(c);
            return trust.read(c, tenant, t);
        });
    }

    /**
     * The trust of {@code t}, checked against the materialiser: G's own {@code result.behind} is present exactly when
     * G's {@code mutations} are not the live digest as {@code jsonb} — what {@code MetricFreshness.judge} compares. G's
     * own reasons are those no joined result stands above: one {@code entity:} node at most on their path (a joined
     * result's reasons run under its own entity, its digest compared with its own live one). When the tenant reads
     * no such entity, nothing is compared: {@code attestation.none} on it, never {@code result.behind}.
     */
    private TrustRead read(long tenant, MetricTarget t) {
        TrustRead r = trustOf(tenant, t);
        boolean behind = r.reasons().stream().anyMatch(x -> "result.behind".equals(x.code())
            && x.path().stream().filter(n -> n.startsWith("entity:")).count() <= 1);
        Optional<Boolean> moved = digestMoved(tenant, t);
        if (moved.isEmpty()) {
            assertThat(behind).as("nothing compared").isFalse();
            assertThat(r.reasons()).anyMatch(x -> "attestation.none".equals(x.code())
                && ("entity:" + t.entity()).equals(x.component()));
        } else {
            assertThat(behind).as("Lux and the materialiser agree, among " + r.reasons()).isEqualTo(moved.get());
        }
        return r;
    }

    /**
     * The materialiser's comparison for G ({@code MetricFreshness.judge}'s): whether G's {@code mutations} are not the
     * live digest as {@code jsonb}; empty when the tenant reads no such entity, so nothing is compared.
     */
    private Optional<Boolean> digestMoved(long tenant, MetricTarget t) {
        return Jdbc.transaction(admin, "LuxContentProofIT.moved",
            (Jdbc.TxFunction<Optional<Boolean>>) c -> MetricFreshness.live(c, tenant, t.entity()).map(live ->
                Jdbc.queryOne(c, "LuxContentProofIT.compare", "SELECT (mutations = ?::jsonb) IS FALSE "
                    + "FROM core.metric_generation WHERE id = ? AND tenant_id = ?", ps -> {
                        ps.setString(1, live.mutations().json());
                        ps.setLong(2, t.generation());
                        ps.setLong(3, tenant);
                    }, rs -> rs.getBoolean(1)).orElseThrow()));
    }

    private Instant asOf(long generation) {
        return Jdbc.queryOne(admin, "LuxContentProofIT.asOf", "SELECT as_of FROM core.metric_generation WHERE id = ?",
            ps -> ps.setLong(1, generation), rs -> Jdbc.instant(rs, 1)).orElseThrow();
    }

    /** A run of the chain's endpoint still Running, which has mutated its table: its id. */
    private UUID running(Chain c) {
        UUID run = Jdbc.queryOne(admin, "LuxContentProofIT.running", "INSERT INTO connector.connector_run (tenant_id, "
            + "connector_id, endpoint_id, status, sync_mode, triggered_by, started_at) VALUES (1, ?, ?, 'Running', "
            + "'Incremental', 'test', now()) RETURNING id", ps -> {
                ps.setObject(1, c.connector());
                ps.setObject(2, c.endpoint());
            }, rs -> rs.getObject(1, UUID.class)).orElseThrow();
        execSql(admin, "INSERT INTO connector.run_table_mutation (tenant_id, run_id, table_schema, table_name, "
            + "rows_written) VALUES (1, '" + run + "', 'connector', '" + c.table() + "', 1)");
        return run;
    }

    private static List<String> codes(TrustRead r) {
        return r.reasons().stream().map(TrustReason::code).toList();
    }

    private static TrustReason only(TrustRead r, String component) {
        List<TrustReason> on = r.reasons().stream().filter(x -> component.equals(x.component())).toList();
        assertThat(on).as("the reasons on " + component + " among " + r.reasons()).hasSize(1);
        return on.get(0);
    }

    private static String endpoint(Chain c) {
        return "endpoint:" + c.name() + "/default";
    }
}
