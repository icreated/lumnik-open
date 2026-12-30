package io.lumnik.hub.connector.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.NullNode;
import io.lumnik.hub.connector.api.ConnectorType;
import io.lumnik.hub.connector.csv.CsvFileConnectorType;
import io.lumnik.hub.connector.jdbc.JdbcConnectorType;
import io.lumnik.hub.connector.rest.runtime.RestConnectorType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** #2832: what makes a source another source, per connector type, and what does not. */
class CursorPlaceTest {

    private static final Map<String, Object> JDBC = Map.of("url", "jdbc:postgresql://erp:5432/test?ssl=true",
        "user", "lumnik", "schema", "public", "name", "fact", "mode", "full", "pk_columns", List.of("k"));
    private static final Map<String, Object> REST = Map.of("base_url", "https://api.erp", "target",
        Map.of("table", "ext.a", "unique_key", "$.id"), "pagination", Map.of("kind", "none"));
    private static final Map<String, Object> CSV = Map.of("name", "orders",
        "transport", Map.of("kind", "sftp", "host", "files", "user", "u", "path", "/in/*.csv", "password_env", "PW"));

    private static List<String> moved(ConnectorType type, Map<String, Object> config, String key, Object value) {
        return CursorPlace.moved(place(type, config, "/orders"), place(type, with(config, key, value), "/orders"));
    }

    private static JsonNode place(ConnectorType type, Map<String, Object> config, String path) {
        return place(type, config, "GET", path);
    }

    private static JsonNode place(ConnectorType type, Map<String, Object> config, String method, String path) {
        return CursorPlace.of(type, config, method, path, _ -> null);
    }

    private static Map<String, Object> with(Map<String, Object> config, String key, Object value) {
        Map<String, Object> changed = new HashMap<>(config);
        changed.put(key, value);
        return changed;
    }

    @ParameterizedTest
    @CsvSource({
        "jdbc:postgresql://erp:5432/prod?ssl=true, true",
        "jdbc:postgresql://replica:5432/test,      true",
        "jdbc:postgresql://erp:5432/test,          false",
        "jdbc:postgresql://erp:5432/test?user=x@y&password=z, false",
        "jdbc:postgresql://replica:5432/erp@test, true"})
    void a_jdbc_url_is_its_database_not_its_settings(String url, boolean another) {
        assertThat(moved(new JdbcConnectorType(), JDBC, "url", url)).isEqualTo(another ? List.of("url") : List.of());
    }

    @Test
    void a_jdbc_url_that_carries_a_user_moves_with_its_database_only() {
        Map<String, Object> oracle = with(JDBC, "url", "jdbc:oracle:thin:scott/tiger@//erp:1521/TEST");
        assertThat(moved(new JdbcConnectorType(), oracle, "url", "jdbc:oracle:thin:scott/lion@//erp:1521/TEST")).isEmpty();
        assertThat(moved(new JdbcConnectorType(), oracle, "url", "jdbc:oracle:thin:scott/tiger@//erp:1521/PROD"))
            .containsExactly("url");
    }

    /** An {@code @} in a database's name is no user, and a {@code ?} in a password starts no settings. */
    @Test
    void a_jdbc_url_is_cut_where_its_driver_cuts_it() {
        JdbcConnectorType jdbc = new JdbcConnectorType();
        assertThat(moved(jdbc, with(JDBC, "url", "jdbc:postgresql://test:5432/erp@2026"), "url", "jdbc:postgresql://prod:5432/erp@2026"))
            .containsExactly("url");
        Map<String, Object> oracle = with(JDBC, "url", "jdbc:oracle:thin:scott/ti?ger@//erp:1521/TEST?oracle.net.CONNECT_TIMEOUT=5");
        assertThat(moved(jdbc, oracle, "url", "jdbc:oracle:thin:scott/ti?ger@//erp:1521/PROD")).containsExactly("url");
        assertThat(moved(jdbc, oracle, "url", "jdbc:oracle:thin:scott/li?on@//erp:1521/TEST")).isEmpty();
    }

    @Test
    void a_jdbc_table_is_its_schema_its_name_and_its_hub_table() {
        JdbcConnectorType jdbc = new JdbcConnectorType();
        assertThat(moved(jdbc, JDBC, "schema", "prod")).containsExactly("schema");
        assertThat(moved(jdbc, JDBC, "target", "fact_b")).containsExactly("target");
        assertThat(moved(jdbc, JDBC, "target", "fact")).as("the default, written").isEmpty();
        assertThat(moved(jdbc, JDBC, "user", "other")).isEmpty();
        assertThat(moved(jdbc, JDBC, "promote", List.of())).isEmpty();
    }

    @Test
    void a_rest_source_is_its_whole_request_and_its_table() {
        RestConnectorType rest = new RestConnectorType();
        assertThat(moved(rest, REST, "base_url", "https://prod.erp")).containsExactly("base_url");
        assertThat(moved(rest, REST, "query", "{ items { id } }")).containsExactly("query");
        assertThat(moved(rest, REST, "target", Map.of("table", "ext.b", "unique_key", "$.id"))).containsExactly("target.table");
        assertThat(moved(rest, REST, "pagination", Map.of("kind", "page"))).isEmpty();
        assertThat(CursorPlace.moved(place(rest, REST, "/a"), place(rest, REST, "/b"))).containsExactly("path");
        assertThat(CursorPlace.moved(place(rest, REST, null, "/a"), place(rest, REST, "POST", "/a"))).containsExactly("method");
        assertThat(CursorPlace.moved(place(rest, REST, null, "/a"), place(rest, REST, "GET", "/a"))).as("none is GET").isEmpty();
    }

    /** The same answer may hold two lists, and a mark is of one field: what is read of it is the source too, never how much. */
    @Test
    void a_rest_source_is_the_list_it_reads_and_the_field_its_mark_is_of() {
        RestConnectorType rest = new RestConnectorType();
        Map<String, Object> current = with(REST, "pagination", Map.of("kind", "offset", "limit", 50, "response_path", "$.current"));
        assertThat(moved(rest, current, "pagination", Map.of("kind", "offset", "limit", 50, "response_path", "$.archive")))
            .containsExactly("pagination.response_path");
        assertThat(moved(rest, current, "pagination", Map.of("kind", "page", "size", 10, "response_path", "$.current"))).isEmpty();

        Map<String, Object> mark = Map.of("mode", "watermark", "param", "since", "watermark_path", "$.updated");
        Map<String, Object> marked = with(REST, "incremental", mark);
        assertThat(moved(rest, marked, "incremental", with(mark, "watermark_path", "$.created"))).containsExactly("incremental.watermark_path");
        assertThat(moved(rest, marked, "incremental", with(mark, "param", "created_since"))).containsExactly("incremental.param");
        assertThat(moved(rest, marked, "incremental", with(mark, "lookback", "1h"))).isEmpty();
        assertThat(moved(rest, marked, "incremental", Map.of("mode", "full"))).as("a full read has no mark").isEmpty();
    }

    /** A header may choose the company the source answers for; a credential, wherever it is written, chooses no rows. */
    @Test
    void a_rest_source_is_its_headers_too_and_never_its_credentials() {
        RestConnectorType rest = new RestConnectorType();
        Map<String, Object> test = with(REST, "headers", List.of(Map.of("name", "X-Company", "value", "test")));
        assertThat(moved(rest, test, "headers", List.of(Map.of("name", "X-Company", "value", "prod")))).containsExactly("headers");
        assertThat(moved(rest, test, "headers", List.of(Map.of("name", "X-Company", "value_env", "COMPANY")))).containsExactly("headers");
        assertThat(moved(rest, test, "headers", List.of(Map.of("name", "X-Api-Key", "value", "k"),
            Map.of("name", "x-company", "value", "test")))).isEmpty();
        assertThat(moved(rest, REST, "soap_action", "urn:other")).containsExactly("soap_action");
        assertThat(moved(rest, with(REST, "base_url", "https://u:old@api.erp"), "base_url", "https://u:new@api.erp")).isEmpty();
        assertThat(CursorPlace.moved(place(rest, REST, "/a?api_key=OLD&kind=1"), place(rest, REST, "/a?api_key=NEW&kind=1"))).isEmpty();
        assertThat(CursorPlace.moved(place(rest, REST, "/a?api_key=OLD&kind=1"), place(rest, REST, "/a?api_key=OLD&kind=2")))
            .containsExactly("path");
    }

    @Test
    void files_are_where_their_transport_finds_them() {
        CsvFileConnectorType csv = new CsvFileConnectorType();
        assertThat(moved(csv, CSV, "transport", Map.of("kind", "sftp", "host", "prod", "user", "u", "path", "/in/*.csv",
            "password_env", "OTHER"))).containsExactly("transport.host");
        assertThat(moved(csv, CSV, "name", "orders_b")).containsExactly("name");
        assertThat(moved(csv, CSV, "parser", Map.of("encoding", "UTF-8"))).isEmpty();
        assertThat(moved(csv, Map.of("name", "orders", "path", "b/*.csv"), "path", "a/*.csv")).as("the older form")
            .containsExactly("transport.path");
    }

    /** Stored before #2832, or by a build that named other parts: nothing says it moved. */
    @Test
    void a_position_that_names_no_place_cannot_tell() {
        JsonNode now = place(new JdbcConnectorType(), JDBC, "/orders");
        assertThat(CursorPlace.moved(null, now)).isEmpty();
        assertThat(CursorPlace.moved(NullNode.instance, now)).isEmpty();
        assertThat(CursorPlace.moved(now, now)).isEmpty();
    }

    /** A place shows no address: the cursor row is read by whoever reads the database. */
    @Test
    void a_place_is_hashes() {
        assertThat(place(new JdbcConnectorType(), JDBC, "/orders").toString()).doesNotContain("erp").doesNotContain("fact");
    }
}
