package io.lumnik.hub.lux;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.api.types.RunStatus;
import io.lumnik.hub.connector.api.types.RunTrigger;
import io.lumnik.hub.connector.delivery.DeliverySweeps;
import io.lumnik.hub.connector.delivery.ExpectedDeliverySweep;
import io.lumnik.hub.connector.mapping.hooks.TestCarryHook;
import io.lumnik.hub.connector.runtime.ConnectorEngine;
import io.lumnik.hub.metric.MetricMaterializer;
import io.lumnik.hub.metric.MetricRefreshStore;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.MetricBuilds;
import io.lumnik.hub.testsupport.TestLocalPaths;
import io.lumnik.hub.testsupport.YamlBody;
import io.quarkus.agroal.DataSource;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * The chain a vital reads (#2336), built as an integrator builds it: a csv-file connector over a local file, the
 * Entity over the table it writes, and a one-row materialised metric {@code <name>_share} over the Entity, each in scope
 * {@code <name>} — or, for a chain an Entity joins ({@link #joinable}), a metric grouped by code, in the scope of the
 * chain it joins. The doors are called as {@code as} says; the file is driven by its content and {@code mtime}, the
 * runs by the engine, the build by {@link MetricBuilds}. Every chain begun is dropped by {@link #dropAll}, a chain whose
 * building failed half-way included.
 */
@ApplicationScoped
public class LuxChain {

    /**
     * The file every chain reads first: written an hour ago, so that an expected delivery is met — an old file is no
     * delivery (#2718). {@link #judgedLastOnMonday} moves it back with the observation.
     */
    public static final Instant FIRST_FILE = Instant.now().minusSeconds(3600).truncatedTo(ChronoUnit.SECONDS);

    private static final String FIRST_CSV = "code,status\nA1,open\nA2,overdue\n";

    /** The row a chain's failing first run stops on: in its second chunk of 500, once the first has landed. */
    private static final String FAILING_ROW = "700";

    /**
     * One chain: {@code connector}, {@code endpoint} and {@code file} null when no connector writes {@code table}
     * ({@link #unwritten}); {@code expects} whether the connector declares an expected delivery; {@code scope} the one
     * its connector, Entity and metric carry.
     */
    public record Chain(long tenant, String name, UUID connector, UUID endpoint, Path file, boolean expects,
                        String table, String entity, String metric, String scope) {}

    @Inject ConnectorEngine engine;
    @Inject ExpectedDeliverySweep sweeper;
    @Inject MetricRefreshStore refreshes;
    @Inject MetricMaterializer materializer;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    /** Every chain begun, registered before any step that can fail, until {@link #dropAll}. */
    private final List<Chain> begun = new CopyOnWriteArrayList<>();

    /**
     * The connector ({@code expects} by {@code expectsBy} in {@code zone}, none when {@code expectsBy} is null; UTC
     * when {@code zone} is), its first file read ({@link #FIRST_FILE}) so its table exists, then the Entity and the
     * metric over it. Not built: {@link #publish} builds it.
     */
    public Chain csv(long tenant, String name, Path dir, String expectsBy, String zone,
                     Function<RequestSpecification, RequestSpecification> as) {
        return oneFile(named(tenant, name, dir.resolve(name + ".csv"), expectsBy != null, name), expectsBy, zone, null,
            false, as);
    }

    /**
     * As {@link #csv}, its metric grouped by {@code code} so that an Entity may join it (#2349), and its Entity joining
     * the metric of {@code joins} when not null — on {@code code}, its {@code lines} read as {@code <joins' name>_lines}
     * — all in that chain's scope: an Entity joins a metric of exactly its own scope.
     */
    public Chain joinable(long tenant, String name, Path dir, String expectsBy, String zone, Chain joins,
                          Function<RequestSpecification, RequestSpecification> as) {
        String scope = joins == null ? name : joins.scope();
        return oneFile(named(tenant, name, dir.resolve(name + ".csv"), expectsBy != null, scope), expectsBy, zone, joins,
            true, as);
    }

    /**
     * A second writer of {@code c}'s table: a csv-file connector over a drop folder ({@code <dir>/<NAME>/*.csv}, which
     * only adds rows), named as {@code c} in upper case so that its table is {@code c}'s, its first file read. Since
     * #1199 a connector's first write refuses a table another one writes; a sharing registered before that keeps
     * working, and this one is registered so, as {@code c}'s registration copied for it. The chain it returns has
     * {@code c}'s table, Entity and metric.
     */
    public Chain secondWriter(Chain c, Path dir, String expectsBy,
                              Function<RequestSpecification, RequestSpecification> as) {
        String name = c.name().toUpperCase(Locale.ROOT);
        Path folder = dir.resolve(name);
        Chain b = connector(new Chain(c.tenant(), name, null, null, folder.resolve("a.csv"), expectsBy != null, c.table(),
            c.entity(), c.metric(), c.scope()), TestLocalPaths.relative(folder) + "/*.csv", "", expectsBy, null, as);
        execSql(adminDs, "INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, "
            + "schema_inferred, connector_id) SELECT tenant_id, mapping_id, table_schema, table_name, schema_inferred, '"
            + b.connector() + "' FROM connector.dynamic_table WHERE connector_id = '" + c.connector() + "'");
        createDirectories(folder);
        deliver(b, "code,status\nB1,open\n", FIRST_FILE);
        assertThat(run(b)).isInstanceOf(RunStatus.Completed.class);
        return b;
    }

    /** The connector of {@code named}, its first file read ({@link #FIRST_FILE}) so its table exists, then the rest. */
    private Chain oneFile(Chain named, String expectsBy, String zone, Chain joins, boolean keyed,
                          Function<RequestSpecification, RequestSpecification> as) {
        Chain c = connector(named, TestLocalPaths.relative(named.file()), "", expectsBy, zone, as);
        deliver(c, FIRST_CSV, FIRST_FILE);
        assertThat(run(c)).isInstanceOf(RunStatus.Completed.class);
        entityAndMetric(c, joins, keyed, as);
        return c;
    }

    /**
     * As {@link #csv}, over a drop folder ({@code <dir>/<name>/*.csv}: a glob lands each chunk as it reads it, where one
     * file is a full refresh that lands whole or not at all), whose first run fails on row {@link #FAILING_ROW}. Its
     * first chunk is written, so the table and the endpoint's write are recorded; nothing is attested.
     */
    public Chain csvFailedFirst(long tenant, String name, Path dir, String expectsBy, String zone,
                                Function<RequestSpecification, RequestSpecification> as) {
        Path folder = dir.resolve(name);
        Chain c = connector(named(tenant, name, folder.resolve("a.csv"), expectsBy != null, name),
            TestLocalPaths.relative(folder) + "/*.csv", "  mapping:\n    cell:\n      - test-carry: { column: code }\n",
            expectsBy, zone, as);
        StringBuilder csv = new StringBuilder("row_no,code,status\n");
        for (int i = 1; i <= 1200; i++) csv.append(i).append(",A").append(i).append(",open\n");
        createDirectories(folder);
        deliver(c, csv.toString(), FIRST_FILE);
        TestCarryHook.failWhen = FAILING_ROW;
        try {
            assertThat(run(c)).isInstanceOf(RunStatus.Failed.class);
        } finally {
            TestCarryHook.failWhen = null;
        }
        entityAndMetric(c, null, false, as);
        return c;
    }

    /**
     * A table made by hand and recorded for {@code tenant} as a writer records one, which no connector writes; the
     * Entity and the metric over it, as {@link #csv}.
     */
    public Chain unwritten(long tenant, String name, Function<RequestSpecification, RequestSpecification> as) {
        Chain c = named(tenant, name, null, false, name);
        begun.add(c);
        try {
            EntitySourceTableFixture.create(adminDs, tenant, c.table(), "v_" + c.entity(), "code", "status");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        entityAndMetric(c, null, false, as);
        return c;
    }

    /** The chain's file holds {@code csv}, written at {@code mtime}. */
    public void deliver(Chain c, String csv, Instant mtime) {
        try {
            Files.writeString(c.file(), csv);
            Files.setLastModifiedTime(c.file(), FileTime.from(mtime));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * One run of the connector, and for a connector that expects a delivery, the judgment at the end of a run that
     * completed ({@code DeliveryRunHook}, asynchronous) awaited: nothing judges behind a test's back afterwards. A run
     * that failed announces no completion, and nothing judges at its end.
     */
    public RunStatus run(Chain c) {
        RunStatus status = engine.runSync(c.connector(), new RunTrigger.Manual(1L));
        if (c.expects() && (status instanceof RunStatus.Completed || status instanceof RunStatus.Partial)) {
            await().atMost(Duration.ofSeconds(20)).until(() -> replayedItsLastRun(c.endpoint()));
        }
        return status;
    }

    /** One build of the metric for the chain's tenant, published: the generation's id. */
    public long publish(Chain c) {
        return MetricBuilds.publish(adminDs, refreshes, materializer, c.tenant(), c.metric());
    }

    /** One pass of the expected-delivery sweep at {@code now}. */
    public void sweep(Instant now) {
        DeliverySweeps.sweep(sweeper, now);
    }

    /**
     * A deadline twelve hours from now, in UTC: a test that expects {@code delivery.healthy} never runs across one,
     * whenever it runs.
     */
    public static String inTwelveHours() {
        return LocalTime.now(ZoneOffset.UTC).plusHours(12).format(DateTimeFormatter.ofPattern("HH:mm"));
    }

    /**
     * {@code endpoint}'s observation, last judged at {@code judged} on Monday 30 November: every deadline since has
     * passed, and the files read so far were written the day before it. With {@code forgetRuns}, the next judgment
     * replays all its runs, nothing credited; without, it has none left to replay.
     */
    public void judgedLastOnMonday(UUID endpoint, String judged, boolean forgetRuns) {
        execSql(adminDs, "UPDATE connector.delivery_observation SET baseline_at = '" + judged + "'::timestamptz - "
            + "interval '1 hour', last_judged = '" + judged + "'"
            + (forgetRuns ? ", replayed_started_at = NULL, replayed_id = NULL, consumed_at = NULL" : "")
            + " WHERE endpoint_id = '" + endpoint + "'");
        execSql(adminDs, "UPDATE connector.connector_run SET source_coverage_at = '2026-11-29T06:00:00Z' "
            + "WHERE endpoint_id = '" + endpoint + "' AND source_coverage_at IS NOT NULL");
    }

    /**
     * Every chain begun, its decisions and its results gone, by their names: the last begun first, so a chain whose
     * Entity joins another's metric goes before it.
     */
    public void dropAll() {
        for (Chain c : begun.reversed()) {
            execSql(adminDs, "DELETE FROM core.event_outbox WHERE source = 'metric:" + c.metric() + "'");
            execSql(adminDs, "DELETE FROM core.metric_join_memory WHERE metric = '" + c.metric() + "'");
            MetricBuilds.drop(adminDs, c.metric());
            execSql(adminDs, "DROP VIEW IF EXISTS connector.v_" + c.entity());
            execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name = '" + c.entity() + "'");
            execSql(adminDs, "DELETE FROM core.event_outbox WHERE event_type = 'decision.freshness." + c.name() + "'");
            execSql(adminDs, "DELETE FROM connector.connector WHERE tenant_id = " + c.tenant() + " AND name = '"
                + c.name() + "'");
            execSql(adminDs, "DROP TABLE IF EXISTS connector." + c.table());
            execSql(adminDs, "DELETE FROM connector.dynamic_table WHERE table_schema = 'connector' AND table_name = '"
                + c.table() + "'");
        }
        begun.clear();
    }

    private static Chain named(long tenant, String name, Path file, boolean expects, String scope) {
        return new Chain(tenant, name, null, null, file, expects, "t_" + name, name + "_item", name + "_share", scope);
    }

    private static void createDirectories(Path folder) {
        try {
            Files.createDirectories(folder);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * {@code named} registered, then its connector applied over {@code path} with {@code spec} lines after its own: the
     * chain with the connector's and its endpoint's ids.
     */
    private Chain connector(Chain named, String path, String spec, String expectsBy, String zone,
                            Function<RequestSpecification, RequestSpecification> as) {
        begun.add(named);
        String expects = expectsBy == null ? ""
            : "  expects: { every: day, by: '" + expectsBy + "'" + (zone == null ? "" : ", zone: " + zone) + " }\n";
        String yaml = """
            apiVersion: connectors.lumnik.io/v1
            kind: Connector
            metadata:
              name: %s
              connector_type: csv-file
              tenant: %d
              scopes: [%s]
            spec:
              transport:
                kind: local
                path: %s
              parser: { has_header: true }
              after_process: none
            %s""".formatted(named.name(), named.tenant(), named.scope(), path, spec + expects);
        UUID connector = UUID.fromString(apply(as, "/api/platform/connectors/apply", yaml).extract().path("connectorId"));
        UUID endpoint = Jdbc.queryOne(adminDs, "LuxChain.endpoint", "SELECT id FROM connector.connector_endpoint "
            + "WHERE connector_id = ?", ps -> ps.setObject(1, connector), rs -> rs.getObject(1, UUID.class)).orElseThrow();
        return new Chain(named.tenant(), named.name(), connector, endpoint, named.file(), named.expects(), named.table(),
            named.entity(), named.metric(), named.scope());
    }

    /** The Entity over the chain's table, joining {@code joins}' metric when not null; its metric, by code when keyed. */
    private void entityAndMetric(Chain c, Chain joins, boolean keyed,
                                 Function<RequestSpecification, RequestSpecification> as) {
        String join = joins == null ? "" : """
            joins:
              - metric: %s
                on: { code: code }
                map: { lines: %s_lines }
            """.formatted(joins.metric(), joins.name());
        apply(as, "/api/entities/apply", """
            kind: Entity
            name: %s
            scopes: [%s]
            match: [code]
            sources:
              - table: %s
                map: { code: code, status: status }
            """.formatted(c.entity(), c.scope(), c.table()) + join);
        applyMetric(c, keyed, as);
    }

    /**
     * The chain's metric applied, by {@code code} when {@code keyed}: each apply is a new definition version, the same
     * text applied again too.
     */
    public void applyMetric(Chain c, boolean keyed, Function<RequestSpecification, RequestSpecification> as) {
        apply(as, "/api/metrics/apply", """
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: %s
            spec:
              scope: %s
              title: Overdue share
              source:
                entity: %s
              materialize: true
            %s  measures:
                lines: { count: rows }
                overdue: { count: rows, where: [status=overdue] }
                share: { formula: "overdue / lines", unit: ratio }
            """.formatted(c.metric(), c.scope(), c.entity(), keyed ? "  by: [code]\n" : ""));
    }

    private static ValidatableResponse apply(
            Function<RequestSpecification, RequestSpecification> as, String door, String yaml) {
        return as.apply(given().config(YamlBody.CONFIG)).contentType("application/yaml").body(yaml)
            .when().post(door).then().statusCode(200);
    }

    /** Whether the endpoint's observation has replayed its newest run: the judgment at that run's end is done. */
    private boolean replayedItsLastRun(UUID endpoint) {
        Optional<Boolean> replayed = Jdbc.queryOne(adminDs, "LuxChain.replayed", "SELECT o.replayed_id = "
            + "(SELECT r.id FROM connector.connector_run r WHERE r.endpoint_id = o.endpoint_id "
            + "ORDER BY r.started_at DESC, r.id DESC LIMIT 1) FROM connector.delivery_observation o WHERE o.endpoint_id = ?",
            ps -> ps.setObject(1, endpoint), rs -> rs.getBoolean(1));
        return replayed.orElse(false);
    }
}
