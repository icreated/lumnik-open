package io.lumnik.hub.workflow.entry;

import io.lumnik.hub.connector.domain.Connector;
import io.lumnik.hub.connector.domain.ConnectorEndpoint;
import io.lumnik.hub.workflow.entry.EntryWriters.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2232: which table an endpoint writes, and whether that writer sees a document come back to content it already had
 * (export-on-workflow-entry spec §5) — decided from the endpoint's effective config, type by type.
 */
class EntryWritersTest {

    private static final UUID E = UUID.fromString("00000000-0000-0000-0000-000000002232");

    private static Path classify(String type, Map<String, Object> config) {
        Optional<Path> p = EntryWriters.classify(E, "loading", "default", type, config);
        assertThat(p).isPresent();
        return p.get();
    }

    @Test
    void a_csv_glob_does_not_see_a_return() {
        Path p = classify("csv-file", Map.of("transport", Map.of("kind", "local", "path", "in/*.csv"), "name", "loading"));
        assertThat(p.table()).isEqualTo("connector.t_loading");
        assertThat(p.seesReturns()).isFalse();
        assertThat(p.why()).isEqualTo("reads several files, or a remote one not declared a snapshot, without a key");
    }

    @Test
    void a_remote_csv_declared_a_snapshot_is_a_full_refresh() {
        // #2270: a document that comes back to a content it already had is seen again, as on one local file
        Path p = classify("csv-file", Map.of("transport", Map.of("kind", "sftp", "path", "/export/loading.csv"),
            "refresh", Map.of("snapshot", true), "name", "loading"));
        assertThat(p.seesReturns()).isTrue();
        assertThat(p.why()).isNull();
    }

    @Test
    void a_csv_on_one_local_file_is_a_full_refresh() {
        Path p = classify("csv-file", Map.of("transport", Map.of("kind", "local", "path", "in/loading.csv"),
            "name", "loading"));
        assertThat(p.table()).isEqualTo("connector.t_loading");
        assertThat(p.seesReturns()).isTrue();
    }

    @Test
    void a_csv_on_s3_does_not_see_a_return() {
        Path p = classify("csv-file", Map.of("transport", Map.of("kind", "s3", "path", "loading.csv"), "name", "loading"));
        assertThat(p.seesReturns()).isFalse();
    }

    @Test
    void a_jdbc_table_is_keyed_and_named_by_its_target() {
        Path p = classify("jdbc-generic", Map.of("name", "LOADING", "target", "loading", "pk_columns", List.of("id")));
        assertThat(p.table()).isEqualTo("connector.t_loading");
        assertThat(p.seesReturns()).isTrue();
    }

    @Test
    void a_kafka_topic_does_not_see_a_return() {
        Path p = classify("kafka", Map.of("name", "loading"));
        assertThat(p.table()).isEqualTo("connector.t_loading");
        assertThat(p.seesReturns()).isFalse();
        assertThat(p.why()).isEqualTo("a topic is written without a key");
    }

    @Test
    void a_rest_target_is_keyed_by_its_unique_key() {
        Path p = classify("rest-generic", Map.of("target", Map.of("table", "ext.lab", "unique_key", "$.id")));
        assertThat(p.table()).isEqualTo("ext.lab");
        assertThat(p.seesReturns()).isTrue();
    }

    @Test
    void a_one_shot_import_writes_its_hybrid_target_not_a_csv_table_and_without_a_key() {
        Path p = classify("csv-file", Map.of("kind", "local", "path", "x.csv", "dormant", true,
            "target", Map.of("kind", "hybrid", "table", "ext.import")));
        assertThat(p.table()).isEqualTo("ext.import");
        assertThat(p.keyed()).isFalse();
        assertThat(p.why()).startsWith("a one-shot load is written without a key");
    }

    /** #2704: an import first loaded before it keeps the key it was given. */
    @Test
    void a_one_shot_import_loaded_before_is_keyed() {
        Path p = classify("csv-file", Map.of("kind", "local", "path", "x.csv", "dormant", true,
            "target", Map.of("kind", "hybrid", "table", "ext.import", "unique_key", "$.id")));
        assertThat(p.table()).isEqualTo("ext.import");
        assertThat(p.seesReturns()).isTrue();
    }

    @Test
    void an_endpoint_naming_no_table_writes_nothing_known() {
        assertThat(EntryWriters.classify(E, "c", "e", "rest-generic", Map.of("path", "/x"))).isEmpty();
    }

    /** #2391: the table a run starts on, as the writer spells it — a mixed-case name kept as written. */
    @ParameterizedTest
    @CsvSource({"csv-file, Loading_Mixed", "jdbc-generic, Loading_Mixed"})
    void a_run_s_table_is_its_name_as_written(String type, String name) {
        assertThat(EntryWriters.tableOf(connector(type, Map.of()), endpoint(Map.of("name", name))))
            .isEqualTo("connector.t_" + name);
    }

    /** #2391: a run's start reads this before any row; a name that is not a text leaves the table not known. */
    @ParameterizedTest
    @MethodSource("namesThatAreNotText")
    void a_name_that_is_not_a_text_leaves_the_table_not_known(String type, Object name) {
        assertThat(EntryWriters.tableOf(connector(type, Map.of()), endpoint(Map.of("name", name)))).isNull();
    }

    static Stream<Arguments> namesThatAreNotText() {
        return Stream.of("csv-file", "jdbc-generic", "rest-generic").flatMap(type -> Stream.of(
            Arguments.of(type, 42), Arguments.of(type, List.of("a")), Arguments.of(type, Map.of("a", "b"))));
    }

    @Test
    void a_connection_naming_no_table_leaves_it_not_known() {
        assertThat(EntryWriters.tableOf(connector("rest-generic", Map.of()), endpoint(Map.of("path", "/x")))).isNull();
    }

    private static Connector connector(String type, Map<String, Object> config) {
        Connector c = new Connector();
        c.setName("c");
        c.setTypeId(type);
        c.setConfig(config);
        return c;
    }

    private static ConnectorEndpoint endpoint(Map<String, Object> config) {
        ConnectorEndpoint e = new ConnectorEndpoint();
        e.setName("e");
        e.setConfig(config);
        return e;
    }
}
