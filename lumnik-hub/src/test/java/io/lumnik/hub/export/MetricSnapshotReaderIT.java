package io.lumnik.hub.export;

import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.export.MetricSnapshotReader.MetricSnapshot;
import io.lumnik.hub.export.format.ColumnFormatterRegistry;
import io.quarkus.agroal.DataSource;
import io.quarkus.arc.ClientProxy;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * #2242: one generation of a metric, read in one snapshot with its id, and rendered as the Export's CSV. The order is
 * total — the declared order, then every key of the result — so the same points always give the same bytes.
 */
@QuarkusTest
class MetricSnapshotReaderIT {

    static final List<String> KEYS = List.of("supplier", "article", "warehouse");

    @Inject MetricExportFixture fixture;
    @Inject MetricSnapshotReader reader;
    @Inject ColumnFormatterRegistry formatters;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    @BeforeEach
    void metric() throws Exception {
        fixture.create();
    }

    @AfterEach
    void clean() {
        ClientProxy.unwrap(reader).betweenReads(c -> {});
        fixture.clean();
    }

    /** The manifest's shape and order, read from an Export of the fixture's metric. */
    Optional<MetricSnapshot> read(long tenant, String columns, String order, String filter) {
        String yaml = """
            apiVersion: apps.lumnik.io/v1
            kind: Export
            metadata:
              name: exp2242-read
            spec:
              scope: purchasing
              source:
                metric: exp2242_coverage
              columns: [%s]
              order: [%s]
            %s  format:
                kind: csv
              destination:
                kind: sftp
                host: sftp.example
                user: lumnik
                path: /inbound/c-${generation}.csv
                key_env: K
                host_key_fingerprint: "SHA256:AAAA"
              mode: snapshot
            """.formatted(columns, order, filter == null ? "" : "  filter: [" + filter + "]\n");
        ExportManifest m = new ExportManifestParser().parse(yaml);
        return reader.read(tenant, MetricExportFixture.METRIC, fixture.version(),
            SnapshotShape.of(m, formatters.compile(m), Map.of()), m.order(),
            KEYS, m.format());
    }

    static String csv(MetricSnapshot s) {
        return new String(s.bytes(), StandardCharsets.UTF_8);
    }

    @Test
    void readsTheCurrentGenerationAndItsRows() {
        fixture.rows(1, "('1', 'SUP-A', 'A-2', 'LYON', 5)", "('2', 'SUP-A', 'A-1', 'LYON', 10)",
            "('3', 'SUP-B', 'B-1', 'PARIS', 7)");
        long g = fixture.publish(1);
        MetricSnapshot s = read(1, "article, warehouse, stock", "article", "{column: supplier, equals: SUP-A}")
            .orElseThrow();
        assertThat(s.generation()).isEqualTo(g);
        assertThat(csv(s)).isEqualTo("\"article\",\"warehouse\",\"stock\"\r\n\"A-1\",\"LYON\",\"10\"\r\n"
            + "\"A-2\",\"LYON\",\"5\"\r\n");
        assertThat(s.stats().rowCount()).isEqualTo(2);
        assertThat(s.stats().byteCount()).isEqualTo(s.bytes().length);
    }

    /**
     * #2508: the shape was resolved against one definition of the metric, the view compiled from another — the metric
     * applied after the run read it. Its conversions would read the new figures in the old unit: nothing is read.
     */
    @Test
    void aViewCompiledFromAnotherDefinitionThanTheShapesIsNeverRead() {
        fixture.rows(1, "('1', 'SUP-A', 'A-2', 'LYON', 5)");
        fixture.publish(1);
        ExportManifest m = new ExportManifestParser().parse("""
            apiVersion: apps.lumnik.io/v1
            kind: Export
            metadata:
              name: exp2242-read
            spec:
              scope: purchasing
              source:
                metric: exp2242_coverage
              columns: [article]
              order: [article]
              format:
                kind: csv
              destination:
                kind: sftp
                host: sftp.example
                user: lumnik
                path: /inbound/c-${generation}.csv
                key_env: K
                host_key_fingerprint: "SHA256:AAAA"
              mode: snapshot
            """);
        assertThatThrownBy(() -> reader.read(1, MetricExportFixture.METRIC, fixture.version() + 1,
            SnapshotShape.of(m, formatters.compile(m), Map.of()), m.order(), KEYS, m.format()))
            .hasMessage("metric exp2242_coverage was applied while this run started: run it again");
    }

    @Test
    void noCurrentGenerationIsEmpty() {
        assertThat(read(1, "article", "article", null)).isEmpty();
    }

    @Test
    void anotherTenantsGenerationIsNeverRead() {
        fixture.rows(1, "('1', 'SUP-A', 'A-1', 'LYON', 10)");
        fixture.publish(1);
        assertThat(read(2, "article", "article", null)).isEmpty();
    }

    @Test
    void anEmptyResultIsHeaderOnly() {
        fixture.rows(1, "('1', 'SUP-A', 'A-1', 'LYON', 10)");
        fixture.publish(1);
        MetricSnapshot s = read(1, "article, stock", "article", "{column: supplier, equals: SUP-Z}").orElseThrow();
        assertThat(csv(s)).isEqualTo("\"article\",\"stock\"\r\n");
        assertThat(s.stats().rowCount()).isZero();
    }

    @Test
    void partialOrderTiesAreBrokenByTheKeys() {
        fixture.rows(1, "('1', 'SUP-A', 'A-2', 'LYON', 5)", "('2', 'SUP-A', 'A-1', 'PARIS', 5)");
        fixture.publish(1);
        // stock ties; the keys (supplier, article, warehouse), none of them exported but one, decide: A-1 before A-2
        String first = csv(read(1, "stock, warehouse", "stock", null).orElseThrow());
        assertThat(first).isEqualTo("\"stock\",\"warehouse\"\r\n\"5\",\"PARIS\"\r\n\"5\",\"LYON\"\r\n");
        assertThat(csv(read(1, "stock, warehouse", "stock", null).orElseThrow())).isEqualTo(first);
    }

    @Test
    void anOrderOnOneKeyIsMadeTotalByTheOthers() {
        fixture.rows(1, "('1', 'SUP-B', 'B-1', 'LYON', 1)", "('2', 'SUP-A', 'A-1', 'LYON', 2)");
        fixture.publish(1);
        assertThat(csv(read(1, "warehouse, stock", "warehouse", null).orElseThrow()))
            .isEqualTo("\"warehouse\",\"stock\"\r\n\"LYON\",\"2\"\r\n\"LYON\",\"1\"\r\n");
    }

    @Test
    void pointsStoredInAnotherOrderRenderTheSameBytes() {
        fixture.rows(1, "('1', 'SUP-A', 'A-1', 'LYON', 5)", "('2', 'SUP-A', 'A-2', 'LYON', 5)",
            "('3', 'SUP-B', 'B-1', 'LYON', 5)");
        long g = fixture.publish(1);
        MetricSnapshot before = read(1, "stock, warehouse", "stock", null).orElseThrow();
        // the same points, written back in the reverse order of their keys: a heap scan now meets them reversed
        execSql(adminDs, "WITH gone AS (DELETE FROM core.metric_point WHERE generation_id = " + g + " RETURNING *) "
            + "INSERT INTO core.metric_point SELECT * FROM gone ORDER BY group_key::text DESC");
        MetricSnapshot after = read(1, "stock, warehouse", "stock", null).orElseThrow();
        assertThat(after.stats().sha256Hex()).isEqualTo(before.stats().sha256Hex());
    }

    @Test
    void theNameAndTheRowsAreOneGeneration() {
        fixture.rows(1, "('1', 'SUP-A', 'A-1', 'LYON', 10)");
        long first = fixture.publish(1);
        // a newer result is published (and the first one deleted) between the generation read and the rows read
        ClientProxy.unwrap(reader).betweenReads(c -> {
            fixture.rows(1, "('2', 'SUP-A', 'A-2', 'LYON', 3)");
            fixture.publish(1);
        });
        MetricSnapshot s = read(1, "article, stock", "article", null).orElseThrow();
        assertThat(s.generation()).isEqualTo(first);
        assertThat(csv(s)).isEqualTo("\"article\",\"stock\"\r\n\"A-1\",\"10\"\r\n");
        assertThat(fixture.current(1)).isNotEqualTo(first);
    }
}
