package io.lumnik.hub.connector.runtime;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.tenant.TenantContext;
import io.lumnik.hub.connector.api.types.RunStatus;
import io.lumnik.hub.connector.api.types.RunTrigger;
import io.lumnik.hub.connector.domain.Connector;
import io.lumnik.hub.connector.domain.ConnectorEndpoint;
import io.lumnik.hub.connector.repository.ConnectorEndpointRepository;
import io.lumnik.hub.connector.repository.ConnectorRepository;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.transaction.UserTransaction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2248: what a {@code csv-file} run attests of its source, for an {@code over_time} series. A new version of a file
 * read to its end attests when it was written (its modification time), even when it holds only its header; a file
 * found as last read, or no file, attests nothing — a feed that stopped delivering never fills periods with zeros.
 */
@QuarkusTest
class CsvSourceCoverageIT {

    private static final Instant T1 = Instant.parse("2026-11-29T23:00:00Z");
    private static final Instant T2 = Instant.parse("2026-11-30T23:00:00Z");

    @Inject ConnectorEngine engine;
    @Inject ConnectorRepository connectors;
    @Inject ConnectorEndpointRepository endpoints;
    @Inject UserTransaction utx;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    @Test
    void aFileReadToItsEndAttestsWhenItWasWritten(@TempDir Path dir) throws Exception {
        Path file = write(dir.resolve("orders.csv"), T1, "A1,x", "A2,y");
        UUID id = seed(file.toString());
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);
        assertThat(latest(id, "source_coverage_at")).isEqualTo(T1);
    }

    @Test
    void aFileFoundAsLastReadAttestsNothing(@TempDir Path dir) throws Exception {
        Path file = write(dir.resolve("orders.csv"), T1, "A1,x");
        UUID id = seed(file.toString());
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);

        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);
        assertThat(latest(id, "files_unchanged")).isEqualTo("1");
        assertThat(latest(id, "source_coverage_at")).as("the same version says nothing new").isNull();
    }

    @Test
    void aNewFileWithOnlyItsHeaderAttestsWhenItWasWritten(@TempDir Path dir) throws Exception {
        Path file = write(dir.resolve("orders.csv"), T1);
        UUID id = seed(file.toString());
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);
        assertThat(latest(id, "records_in")).isEqualTo("0");
        assertThat(latest(id, "source_coverage_at")).as("no order: still observed").isEqualTo(T1);

        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);
        assertThat(newest(id)).as("read again, it attests no later").isEqualTo(T1);
    }

    @Test
    void aPathThatMatchesNoFileAttestsNothing(@TempDir Path dir) {
        UUID id = seed(dir.resolve("orders-*.csv").toString());
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);
        assertThat(latest(id, "source_coverage_at")).isNull();
    }

    @Test
    void aDropFolderAttestsTheNewestFileItRead(@TempDir Path dir) throws Exception {
        write(dir.resolve("orders-1.csv"), T1, "A1,x");
        write(dir.resolve("orders-2.csv"), T2, "A2,y");
        UUID id = seed(dir.resolve("orders-*.csv").toString());
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);
        assertThat(latest(id, "source_coverage_at")).isEqualTo(T2);

        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);
        assertThat(latest(id, "source_coverage_at")).as("no new file").isNull();
    }

    @Test
    void aFileWrittenAfterTheRunStartedAttestsTheStart(@TempDir Path dir) throws Exception {
        Path file = write(dir.resolve("orders.csv"), Instant.now().plus(1, ChronoUnit.DAYS), "A1,x");
        UUID id = seed(file.toString());
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);
        assertThat(latest(id, "source_coverage_at")).isEqualTo(latest(id, "started_at"));
    }

    /** Writes {@code rows} under a {@code code,label} header, modified at {@code at}. */
    private static Path write(Path file, Instant at, String... rows) throws Exception {
        Files.writeString(file, "code,label\n" + String.join("\n", rows) + (rows.length > 0 ? "\n" : ""));
        Files.setLastModifiedTime(file, FileTime.from(at));
        return file;
    }

    private UUID seed(String path) {
        String table = "coverage_" + Long.toHexString(System.nanoTime());
        return TenantContext.callAsSystem(() -> {
            try {
                utx.begin();
                var c = new Connector();
                c.setTenantId(1L);
                c.setName("coverage-" + System.nanoTime());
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
                ep.setConfig(Map.of("name", table));
                endpoints.persist(ep);
                utx.commit();
                return c.getId();
            } catch (Exception e) {
                try { utx.rollback(); } catch (Exception ignored) { /* no transaction to roll back */ }
                throw new RuntimeException(e);
            }
        });
    }

    private RunStatus run(UUID id) {
        return engine.runSync(id, new RunTrigger.Manual(1L));
    }

    /** {@code column} of the connector's latest run, as text ({@code timestamptz} as an ISO instant). */
    private Object latest(UUID id, String column) {
        return Jdbc.queryOne(adminDs, "CsvSourceCoverageIT.latest", "SELECT " + column + " FROM connector.connector_run "
            + "WHERE connector_id = ? ORDER BY started_at DESC LIMIT 1", ps -> ps.setObject(1, id),
            rs -> rs.getMetaData().getColumnTypeName(1).startsWith("timestamp") ? Jdbc.instant(rs, 1)
                : rs.getString(1)).orElse(null);
    }

    /** The newest instant any of the connector's runs attested. */
    private Instant newest(UUID id) {
        return Jdbc.queryOne(adminDs, "CsvSourceCoverageIT.newest", "SELECT max(source_coverage_at) FROM "
            + "connector.connector_run WHERE connector_id = ?", ps -> ps.setObject(1, id), rs -> Jdbc.instant(rs, 1))
            .orElse(null);
    }
}
