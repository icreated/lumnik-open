package io.lumnik.hub.connector.rest.pagination;

import io.lumnik.hub.connector.exceptions.ConnectorException;
import io.lumnik.hub.connector.rest.RestRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The first request of a REST read carries the endpoint's declared method, whatever the pagination kind (#2114). */
class DeclaredMethodTest {

    static List<Map<String, Object>> configs() {
        return List.of(
            Map.of("kind", "none", "response_path", "$.data"),
            Map.of("kind", "cursor", "cursor_param", "after", "cursor_path", "$.next", "response_path", "$.data"),
            Map.of("kind", "page", "page_param", "page", "response_path", "$.data"),
            Map.of("kind", "offset", "offset_param", "offset", "limit_param", "limit", "limit", 2,
                "response_path", "$.data"),
            Map.of("kind", "link-header", "response_path", "$.data"),
            Map.of("kind", "relay", "cursor_param", "after", "cursor_path", "$.end",
                "has_more_path", "$.more", "response_path", "$.data"),
            Map.of("kind", "body-link", "link_path", "$.next", "response_path", "$.data"));
    }

    @ParameterizedTest
    @MethodSource("configs")
    void the_first_request_uses_the_declared_method(Map<String, Object> pagination) {
        PaginationStrategy strategy = new PaginationFactory().build(pagination);
        RestRequest first = strategy.first(new EndpointConfig("http://api", "POST", "/items", Map.of()), null);
        assertEquals("POST", first.method(), String.valueOf(pagination.get("kind")));
    }

    @Test
    void no_declared_method_reads_with_get() {
        assertEquals("GET", PaginationSupport.baseRequest(new EndpointConfig("http://api", null, "/items", Map.of())).method());
        assertEquals("GET", PaginationSupport.baseRequest(new EndpointConfig("http://api", " ", "/items", Map.of())).method());
    }

    /**
     * Read-only entry: a stored row that names a writing method is refused before anything is sent. A method is
     * matched as written, never normalised: lower case or padding is refused too, as the apply refuses it.
     */
    @ParameterizedTest
    @ValueSource(strings = {"PUT", "PATCH", "DELETE", "post", "CONNECT", " POST", "GET ", "PO ST"})
    void a_read_sends_only_get_or_post(String method) {
        var cfg = new EndpointConfig("http://api", method, "/items", Map.of());
        var refused = assertThrows(ConnectorException.class, () -> PaginationSupport.baseRequest(cfg));
        assertEquals("endpoint method must be GET or POST: a read never sends another", refused.getMessage());   // never the value
    }
}
