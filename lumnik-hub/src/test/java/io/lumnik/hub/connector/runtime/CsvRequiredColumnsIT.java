package io.lumnik.hub.connector.runtime;

import io.agroal.api.AgroalDataSource;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.runInTxAsSystem;
import static io.lumnik.hub.testsupport.EventItSupport.scalar;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2721: a file whose header lacks a column the mapping reads is refused before any of its rows is written, whole run
 * through the engine. Loaded, the column was empty from that day on with the run Completed.
 */
@QuarkusTest
class CsvRequiredColumnsIT {

    @Inject ConnectorEngine engine;
    @Inject ConnectorRepository connectors;
    @Inject ConnectorEndpointRepository endpoints;
    @Inject UserTransaction utx;

    @Inject
    @DataSource("admin")
    AgroalDataSource adminDs;

    @BeforeEach
    void dropTable() {
        execSql(adminDs, "DROP TABLE IF EXISTS connector.t_required_columns");
        execSql(adminDs, "DELETE FROM connector.dynamic_table WHERE table_name = 't_required_columns'");
    }

    /** Two files of a folder: the one that lacks the column stops the run, and nothing is lost once it is corrected. */
    @Test
    void a_file_of_a_folder_that_lacks_the_column_is_refused_and_the_right_one_is_read_next() throws Exception {
        Path dir = Files.createTempDirectory("required_columns_");
        dir.toFile().deleteOnExit();
        Files.writeString(dir.resolve("a.csv"), "code,days,note\n1,10,x\n");
        Files.writeString(dir.resolve("b.csv"), "code,days_late,note\n2,20,y\n");
        UUID connector = persistCsvConnector(dir, Map.of("has_header", true));

        RunStatus refused = engine.runSync(connector, new RunTrigger.Manual(1L));

        assertThat(refused).isInstanceOf(RunStatus.Failed.class);
        assertThat(refused.toString()).contains("b.csv").contains("no column 'days', which the mapping reads");
        assertThat(scalar(adminDs, "SELECT count(*) FROM information_schema.columns WHERE table_name = 't_required_columns' "
            + "AND column_name = 'days_late'")).as("nothing of the refused file is written").isZero();

        Files.writeString(dir.resolve("b.csv"), "code,days,note\n2,20,y\n");
        assertThat(engine.runSync(connector, new RunTrigger.Manual(1L))).isInstanceOf(RunStatus.Completed.class);
        assertThat(scalar(adminDs, "SELECT sum(days) FROM connector.t_required_columns")).isEqualTo(30L);
    }

    @Test
    void a_column_declared_optional_may_be_missing_and_an_added_one_is_loaded() throws Exception {
        Path dir = Files.createTempDirectory("required_columns_");
        dir.toFile().deleteOnExit();
        Files.writeString(dir.resolve("a.csv"), "code,days,added\n1,10,z\n");
        UUID connector = persistCsvConnector(dir, Map.of("has_header", true, "optional_columns", List.of("note")));

        assertThat(engine.runSync(connector, new RunTrigger.Manual(1L))).isInstanceOf(RunStatus.Completed.class);
        assertThat(scalar(adminDs, "SELECT count(*) FROM connector.t_required_columns WHERE added = 'z'")).isEqualTo(1L);
    }

    // ── helpers ──────────────────────────────────────────────────────────────────

    @SafeVarargs
    private UUID persistCsvConnector(Path dir, Map<String, Object> parser, Map<String, Object>... dataset) {
        return runInTxAsSystem(utx, () -> {
            Map<String, Object> transport = Map.of("kind", "local", "path", dir.toAbsolutePath() + "/*.csv");
            Map<String, Object> cfg = new HashMap<>();
            cfg.put("kind", "csv-file");
            cfg.put("transport", transport);
            cfg.put("parser", parser);
            cfg.put("mapping", Map.of("dataset", List.of(dataset), "cell", List.of(Map.of("parse-number", Map.of("column", "days")),
                Map.of("clean", Map.of("columns", List.of("note"))))));

            Connector c = new Connector();
            c.setTenantId(1L);
            c.setName("required-columns-" + System.nanoTime());
            c.setTypeId("csv-file");
            c.setConfig(cfg);
            connectors.persist(c);
            connectors.flush();

            ConnectorEndpoint ep = new ConnectorEndpoint();
            ep.setTenantId(1L);
            ep.setConnectorId(c.getId());
            ep.setName("default");
            ep.setMethod("GET");
            ep.setPath(transport.get("path").toString());
            ep.setEnabled(true);
            ep.setConfig(Map.of("name", "required_columns"));
            endpoints.persist(ep);
            endpoints.flush();

            return c.getId();
        });
    }

  /** #2713: 700 rows of 1 200 went to the dead letters, and the first Code was lost in the others. */
  @Test
  void a_file_that_repeats_a_column_name_is_refused_and_its_columns_named_in_the_manifest_are_read() throws Exception {
    Path dir = Files.createTempDirectory("required_columns_");
    dir.toFile().deleteOnExit();
    Files.writeString(dir.resolve("a.csv"), "Code ,days,Code\n\"ACME\nParis\",2,A0\n,2,A00\n"
        + IntStream.rangeClosed(1, 1_198).mapToObj(i -> "C1,2,A" + i + "\n").collect(Collectors.joining()));

    RunStatus refused = engine.runSync(persistCsvConnector(dir, Map.of("has_header", true)), new RunTrigger.Manual(1L));

    assertThat(refused).isInstanceOf(RunStatus.Failed.class);
    assertThat(refused.toString()).contains("a.csv: its header row gives columns 1 and 3 the same name");

    UUID named = persistCsvConnector(dir, Map.of("has_header", false, "columns", List.of("client", "days", "article")),
        Map.of("filter-where", Map.of("column", "client", "regex", "(?s)(?!\\s*Code\\s*$).*")));   // the header line is a row like another
    assertThat(engine.runSync(named, new RunTrigger.Manual(1L))).isInstanceOf(RunStatus.Completed.class);
    assertThat(scalar(adminDs, "SELECT count(*) FROM connector.t_required_columns WHERE article LIKE 'A%'"))
        .isEqualTo(1_200L);
    assertThat(scalar(adminDs, "SELECT count(*) FROM connector.t_required_columns")).isEqualTo(1_200L);
  }
}
