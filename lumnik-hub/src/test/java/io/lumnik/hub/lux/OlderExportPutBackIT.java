package io.lumnik.hub.lux;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.csv.CsvFullRefresh;
import io.lumnik.hub.lux.LuxChain.Chain;
import io.lumnik.hub.lux.LuxTrustReader.MetricTarget;
import io.lumnik.hub.lux.LuxTrustReader.TrustRead;
import io.lumnik.hub.metric.MetricFreshness;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

import static io.lumnik.common.json.Mappers.reading;
import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2840: yesterday's export put back over today's gives yesterday's rows, so the figure, its date and its coverage are
 * yesterday's: they were shown as today's, confirmed. The hub says the step back, on the run and in Lux, and today's
 * export put again brings everything back.
 */
@QuarkusTest
class OlderExportPutBackIT {

    private static final long TENANT = 1L;
    private static final String OLD = "code,status\nA1,open\nA2,overdue\n";
    private static final String NEW = "code,status\nA1,overdue\nA2,overdue\n";
    private static final Instant YESTERDAY = LuxChain.FIRST_FILE;
    private static final Instant TODAY = Instant.now().minusSeconds(600).truncatedTo(ChronoUnit.SECONDS);

    @Inject LuxChain chains;
    @Inject LuxTrustReader reader;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    private Chain c;

    @BeforeEach
    void yesterdayThenToday() throws IOException {
        Path dir = Files.createTempDirectory(Path.of("target"), "older-export");
        c = chains.csv(TENANT, "older" + System.nanoTime(), dir, LuxChain.inTwelveHours(), null, OlderExportPutBackIT::as);
        deliver(NEW, TODAY);
        chains.publish(c);
    }

    @AfterEach
    void drop() {
        chains.dropAll();
    }

    private static RequestSpecification as(RequestSpecification spec) {
        return spec.headers(TestIdentity.tenantAndUser(TENANT));
    }

    private void deliver(String csv, Instant mtime) {
        chains.deliver(c, csv, mtime);
        chains.run(c);
    }

    /** The current result's date, and Lux's reading of it. */
    private Instant asOf() {
        return asOf(c);
    }

    private Instant asOf(Chain chain) {
        return Jdbc.queryOne(adminDs, "as_of", "SELECT as_of FROM core.metric_generation WHERE metric = ? AND current",
            ps -> ps.setString(1, chain.metric()), rs -> Jdbc.instant(rs, 1)).orElseThrow();
    }

    /** What the end of a run and the sweep do for {@code chain}'s metric: the hook may have done it already, or not yet. */
    private void judge(Chain chain) {
        Jdbc.transaction(adminDs, "judge", (Jdbc.TxFunction<MetricFreshness.Verdict>) conn -> {
            int version = Jdbc.queryOne(conn, "version", "SELECT definition_version FROM core.metric_generation "
                + "WHERE metric = ? AND current", ps -> ps.setString(1, chain.metric()), rs -> rs.getInt(1)).orElseThrow();
            Jdbc.update(conn, "nothing owed", "DELETE FROM core.metric_refresh WHERE metric = ?",
                ps -> ps.setString(1, chain.metric()));
            return MetricFreshness.judge(conn, TENANT, chain.metric(), version,
                MetricFreshness.live(conn, TENANT, chain.entity()).orElseThrow());
        });
    }

    private TrustRead trust() {
        long generation = Jdbc.queryOne(adminDs, "generation", "SELECT id FROM core.metric_generation WHERE metric = ? "
            + "AND current", ps -> ps.setString(1, c.metric()), rs -> rs.getLong(1)).orElseThrow();
        MetricTarget target = new MetricTarget(c.metric(), c.entity(), generation, asOf(), null);
        return Jdbc.transaction(adminDs, "trust", (Jdbc.TxFunction<TrustRead>) conn -> {
            Jdbc.repeatableRead(conn);
            return reader.read(conn, TENANT, target);
        });
    }

    private static List<String> doubts(TrustRead t) {
        return t.reasons().stream().filter(r -> r.state() != TrustState.ATTESTED).map(TrustReason::code).toList();
    }

    /** {@code data as of} of the table, as an Entity's view reads it. */
    private Instant tableAsOf() {
        return Jdbc.transaction(adminDs, "table_as_of", (Jdbc.TxFunction<Instant>) conn -> {
            Jdbc.query(conn, "tenant", "SELECT set_config('app.current_tenant', '1', true)", ps -> { }, rs -> 1);
            return Jdbc.queryOne(conn, "table_as_of", "SELECT connector.table_as_of('connector." + c.table()
                + "'::regclass)", ps -> { }, rs -> Jdbc.instant(rs, 1)).orElseThrow();
        });
    }

    private Object stepBackOfTheLastRun() {
        return as(given()).get("/api/platform/runs?limit=1&endpoint=" + c.endpoint()).then().statusCode(200)
            .extract().path("[0].coverageStepBackFrom");
    }

    @Test
    void theDateGoesBackWithTheFileAndComesBackWithTheNext() {
        assertThat(tableAsOf()).isEqualTo(TODAY);
        assertThat(asOf()).isEqualTo(TODAY);
        assertThat(trust().state()).isEqualTo(TrustState.ATTESTED);
        assertThat(trust().accepted()).isEmpty();
        assertThat(stepBackOfTheLastRun()).isNull();

        deliver(OLD, YESTERDAY);

        assertThat(tableAsOf()).isEqualTo(YESTERDAY);
        assertThat(doubts(trust())).as("today's figure over yesterday's rows").contains(ReasonCodes.RESULT_BEHIND);
        assertThat(stepBackOfTheLastRun()).isEqualTo(TODAY.toString());

        chains.publish(c);

        assertThat(asOf()).as("the figure is yesterday's, and says so").isEqualTo(YESTERDAY);
        TrustRead back = trust();
        assertThat(back.state()).isEqualTo(TrustState.ATTESTED);
        assertThat(back.accepted()).singleElement().satisfies(r -> {
            assertThat(r.code()).isEqualTo(ReasonCodes.DELIVERY_STEPPED_BACK);
            assertThat(r.holds()).isEqualTo(YESTERDAY);
            assertThat(r.held()).isEqualTo(TODAY);
            assertThat(r.component()).isEqualTo("endpoint:" + c.name() + "/default");
        });

        deliver(NEW, TODAY);
        chains.publish(c);

        assertThat(tableAsOf()).isEqualTo(TODAY);
        assertThat(asOf()).isEqualTo(TODAY);
        assertThat(trust().state()).isEqualTo(TrustState.ATTESTED);
        assertThat(trust().accepted()).isEmpty();
    }

    /** The same rows in an older export: no build is owed, and the result's date still goes back. */
    @Test
    void anOlderExportOfTheSameRowsMovesTheDateAlone() {
        deliver(NEW, YESTERDAY);

        judge(c);
        assertThat(asOf()).isEqualTo(YESTERDAY);
        assertThat(trust().state()).isEqualTo(TrustState.ATTESTED);
    }

    /** A result dated by an older hub, its older export already back: the next check moves its date, with no new run. */
    @Test
    void aResultDatedBeforeTheUpgradeIsDatedAgainWithNoRun() {
        deliver(OLD, YESTERDAY);
        chains.publish(c);
        execSql(adminDs, "UPDATE core.metric_generation SET as_of = '" + TODAY + "' WHERE metric = '" + c.metric()
            + "' AND current");

        judge(c);

        assertThat(asOf()).isEqualTo(YESTERDAY);
    }

    /** A file read under a guessed encoding ends {@code Partial} each time: its step back is told all the same. */
    @Test
    void aSourceWhoseRunsEndPartialStepsBackToo() {
        execSql(adminDs, "UPDATE connector.connector_run SET status = 'Partial' WHERE endpoint_id = '" + c.endpoint() + "'");

        deliver(NEW, YESTERDAY);
        execSql(adminDs, "UPDATE connector.connector_run SET status = 'Partial' WHERE endpoint_id = '" + c.endpoint() + "'");

        judge(c);
        assertThat(asOf()).isEqualTo(YESTERDAY);
        assertThat(trust().accepted()).extracting(TrustReason::code).containsExactly(ReasonCodes.DELIVERY_STEPPED_BACK);
    }

    /** A metric whose Entity joins this one is dated by it: its date goes back too, the joined result being the same. */
    @Test
    void theDateOfAMetricThatJoinsItGoesBackToo() throws IOException {
        Path dir = Files.createTempDirectory(Path.of("target"), "older-export-joined");
        Chain joined = chains.joinable(TENANT, "olderj" + System.nanoTime(), dir, null, null, null, OlderExportPutBackIT::as);
        chains.publish(joined);
        Chain outer = chains.joinable(TENANT, "oldero" + System.nanoTime(), dir, null, null, joined, OlderExportPutBackIT::as);
        chains.deliver(outer, OLD, TODAY);
        chains.run(outer);
        chains.publish(outer);
        assertThat(asOf(outer)).as("dated by the joined result").isEqualTo(LuxChain.FIRST_FILE);
        Instant older = LuxChain.FIRST_FILE.minusSeconds(86_400);

        chains.deliver(joined, OLD, older);
        chains.run(joined);
        judge(joined);

        judge(outer);
        assertThat(asOf(outer)).isEqualTo(older);
    }

    /** {@code connector.whole_file_source} is {@link CsvFullRefresh#isFullRefresh}, whatever the stored config. */
    @Test
    void sqlAndJavaAgreeOnWhichSourceIsOneFile() throws Exception {
        for (String config : List.of(
                "{'transport': {'kind': 'local', 'path': 'a.csv'}}", "{'transport': {'path': 'a.csv'}}",
                "{'path': 'a.csv'}", "{'path': 'in/*.csv'}", "{'path': '  '}", "{}",
                "{'transport': {'kind': 'local', 'path': 'in/a?.csv'}}", "{'transport': {'kind': 'local'}}",
                "{'transport': {'kind': 'local', 'path': 7}}", "{'transport': {'kind': null, 'path': 'a.csv'}}",
                "{'transport': {'kind': 'sftp', 'path': '/in/a.csv'}}",
                "{'transport': {'kind': 'sftp', 'path': '/in/a.csv'}, 'refresh': {'snapshot': true}}",
                "{'transport': {'kind': 'sftp', 'path': '/in/a.csv'}, 'refresh': {'snapshot': 'true'}}",
                "{'transport': {'kind': 'sftp', 'path': '/in/*.csv'}, 'refresh': {'snapshot': true}}",
                "{'transport': {'kind': 's3', 'path': 'a.csv'}, 'refresh': {'snapshot': true}}",
                "{'transport': {'kind': 'local', 'path': 'a.csv'}, 'refresh': 'x'}")) {
            String json = config.replace('\'', '"');
            @SuppressWarnings("unchecked")
            Map<String, Object> map = reading().build().readValue(json, Map.class);
            boolean sql = Jdbc.queryOne(adminDs, "whole_file_source", "SELECT connector.whole_file_source('csv-file', "
                + "?::jsonb)", ps -> ps.setString(1, json), rs -> rs.getBoolean(1)).orElseThrow();
            assertThat(sql).as(json).isEqualTo(CsvFullRefresh.isFullRefresh(map));
        }
        assertThat(Jdbc.queryOne(adminDs, "whole_file_source", "SELECT connector.whole_file_source('jdbc-generic', "
            + "'{\"path\": \"a.csv\"}')", ps -> { }, rs -> rs.getBoolean(1)).orElseThrow()).isFalse();
    }
}
