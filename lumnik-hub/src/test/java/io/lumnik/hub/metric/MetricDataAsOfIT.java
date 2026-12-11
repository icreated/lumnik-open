package io.lumnik.hub.metric;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.api.types.RunStatus;
import io.lumnik.hub.connector.api.types.RunTrigger;
import io.lumnik.hub.connector.domain.Connector;
import io.lumnik.hub.connector.domain.ConnectorEndpoint;
import io.lumnik.hub.connector.repository.ConnectorEndpointRepository;
import io.lumnik.hub.connector.repository.ConnectorRepository;
import io.lumnik.hub.connector.runtime.ConnectorEngine;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.metric.MetricViewCompiler.MetricApplyResult;
import io.lumnik.hub.testsupport.MetricBuilds;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.transaction.UserTransaction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.runInTxAsSystem;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2343 end to end: a source's expected file does not come. Its run still ends {@code Completed}, IN 0, and the
 * metric's « data as of » stays at the file its numbers were computed from — never the end of a run that read
 * nothing. A real csv-file full refresh over a local file, a real build, and the sweep that judges the second run: a
 * run that wrote nothing names no table, so its own hook judges no metric. The scheduled triggers are off in
 * {@code %test}; the test calls {@code sweep()} itself, as {@code MetricSweepIT} does.
 */
@QuarkusTest
class MetricDataAsOfIT {

    private static final String NAME = "dataasof2343";
    private static final String TABLE = "t_" + NAME;
    private static final String ENTITY = "AcmeStock2343";
    private static final String METRIC = "metric2343_stock";
    /** When the stock file was written: what a run that reads it to its end attests. */
    private static final Instant WRITTEN = Instant.parse("2026-11-29T23:00:00Z");

    @Inject ConnectorEngine engine;
    @Inject ConnectorRepository connectors;
    @Inject ConnectorEndpointRepository endpoints;
    @Inject EntityViewCompiler entities;
    @Inject MetricViewCompiler compiler;
    @Inject MetricRefreshStore refreshes;
    @Inject MetricMaterializer materializer;
    @Inject MetricMaterializeScheduler scheduler;
    @Inject UserTransaction utx;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    @BeforeEach
    @AfterEach
    void clean() {
        sql("DELETE FROM core.event_outbox WHERE event_type = 'metric.published' AND source = 'metric:" + METRIC + "'");
        MetricBuilds.drop(adminDs, METRIC);   // its views, its manifest (with its generations) and its definition
        sql("DROP VIEW IF EXISTS connector.v_" + ENTITY.toLowerCase());
        sql("DELETE FROM connector.entity_manifest WHERE name = '" + ENTITY.toLowerCase() + "'");
        sql("DELETE FROM connector.connector WHERE name = 'stock-" + NAME + "'");   // cascades to its runs
        sql("DROP TABLE IF EXISTS connector." + TABLE);
        sql("DELETE FROM connector.dynamic_table WHERE table_schema = 'connector' AND table_name = '" + TABLE + "'");
    }

    @Test
    void aFileThatDidNotComeMovesNoDate(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("stock.csv");
        Files.writeString(file, "code,segment\nA1,retail\nA2,pro\n");
        Files.setLastModifiedTime(file, FileTime.from(WRITTEN));
        UUID connector = seed(file.toString());
        assertThat(run(connector)).isInstanceOf(RunStatus.Completed.class);
        Instant built = buildMetric();

        assertThat(run(connector)).isInstanceOf(RunStatus.Completed.class);
        UUID second = latestRun(connector);
        assertThat(column(second, "records_in")).isEqualTo("0");
        assertThat(column(second, "files_unchanged")).as("the file found is the one last read").isEqualTo("1");
        scheduler.sweep();
        assertThat(watermark()).as("advanced: the run changed no row, the generation names it as read")
            .contains(second.toString());

        assertThat(asOf()).as("the file did not come: the date stays").isEqualTo(built);
        assertThat(built).as("the date is when the file was written, not when a run ended").isEqualTo(WRITTEN);
    }

    /**
     * #2351: a file whose encoding is not declared is read to its end on a guess, so the run ends Partial. It still
     * attests the file it read: the date is when the file was written, not when the run started.
     */
    @Test
    void aFileReadOnAGuessedEncodingIsDatedByItsFile(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("stock.csv");
        // a DOS code page, exported by a legacy ERP: its accents sit in 0x80-0x9F, which only a guess can read (#1885)
        Files.write(file, "code,segment\nA1,détail à prix réduit\nA2,pro\n".getBytes(Charset.forName("IBM850")));
        Files.setLastModifiedTime(file, FileTime.from(WRITTEN));
        UUID connector = seed(file.toString());
        assertThat(run(connector)).as("the encoding was guessed").isInstanceOf(RunStatus.Partial.class);

        assertThat(buildMetric()).isEqualTo(WRITTEN);
    }

    /** The Entity over the table and the materialized Metric over it, built once: the date its generation carries. */
    private Instant buildMetric() {
        MetricOverTimeITSupport.entity(entities, """
            kind: Entity
            name: AcmeStock2343
            scopes: [desk]
            match: [code]
            sources:
              - table: t_dataasof2343
                map: { code: code, segment: segment }
            """);
        String yaml = """
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: metric2343_stock
            spec:
              scope: desk
              title: Stock lines
              source:
                entity: AcmeStock2343
              materialize: true
              by: [segment]
              measures:
                n: { count: rows }
            """;
        assertThat(compiler.apply(MetricManifestParser.INSTANCE.parse(yaml), yaml, null, 1L))
            .isInstanceOf(MetricApplyResult.Applied.class);
        MetricOverTimeITSupport.build(adminDs, refreshes, materializer, METRIC);
        return asOf();
    }

    private UUID seed(String path) {
        return runInTxAsSystem(utx, () -> {
            var c = new Connector();
            c.setTenantId(1L);
            c.setName("stock-" + NAME);
            c.setTypeId("csv-file");
            c.setConfig(Map.of("kind", "csv-file", "transport", Map.of("kind", "local", "path", path),
                "parser", Map.of("has_header", true)));
            connectors.persist(c);
            connectors.flush();
            var ep = new ConnectorEndpoint();
            ep.setConnectorId(c.getId());
            ep.setTenantId(1L);
            ep.setName("default");
            ep.setMethod("GET");
            ep.setPath(path);
            ep.setEnabled(true);
            ep.setConfig(Map.of("name", NAME));
            endpoints.persist(ep);
            return c.getId();
        });
    }

    private RunStatus run(UUID connector) {
        return engine.runSync(connector, new RunTrigger.Manual(1L));
    }

    private UUID latestRun(UUID connector) {
        return Jdbc.queryOne(adminDs, "MetricDataAsOfIT.latest", "SELECT id FROM connector.connector_run "
            + "WHERE connector_id = ? ORDER BY started_at DESC LIMIT 1", ps -> ps.setObject(1, connector),
            rs -> rs.getObject(1, UUID.class)).orElseThrow();
    }

    private String column(UUID run, String column) {
        return Jdbc.queryOne(adminDs, "MetricDataAsOfIT.column", "SELECT " + column + "::text FROM "
            + "connector.connector_run WHERE id = ?", ps -> ps.setObject(1, run), rs -> rs.getString(1)).orElse(null);
    }

    /** The current generation's {@code as_of}: what {@code lm metric get}, a decision and an Export read. */
    private Instant asOf() {
        return Jdbc.queryOne(adminDs, "MetricDataAsOfIT.asOf", "SELECT as_of FROM core.metric_generation "
            + "WHERE tenant_id = 1 AND metric = ? AND current", ps -> ps.setString(1, METRIC),
            rs -> Jdbc.instant(rs, 1)).orElseThrow();
    }

    private String watermark() {
        return Jdbc.queryOne(adminDs, "MetricDataAsOfIT.watermark", "SELECT watermark::text FROM "
            + "core.metric_generation WHERE tenant_id = 1 AND metric = ? AND current", ps -> ps.setString(1, METRIC),
            rs -> rs.getString(1)).orElseThrow();
    }

    private void sql(String s) {
        execSql(adminDs, s);
    }
}
