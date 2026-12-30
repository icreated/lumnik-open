package io.lumnik.hub.connector.rest.pagination;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lumnik.hub.connector.exceptions.ConfigValidationException;
import io.lumnik.hub.connector.exceptions.ConnectorException;
import io.lumnik.hub.connector.rest.RestRequest;
import io.lumnik.hub.connector.rest.RestResponse;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A JSON request body on a REST endpoint, and {@code param_binding: body} (#2121): Odoo 19's JSON-2 API reads its
 * {@code offset} and {@code limit} from the body only, and ignores them in the query string.
 */
class BodyBindingTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final EndpointConfig SEARCH_READ = new EndpointConfig("https://odoo.test", "POST",
        "/json/2/res.partner/search_read", Map.of("body", Map.of("domain", List.of(), "fields", List.of("name"))));

    @SuppressWarnings("unchecked")
    private static Map<String, Object> body(RestRequest req) throws Exception {
        return JSON.readValue(req.body(), Map.class);
    }

    private static RestResponse rows(int n) {
        return RestResponse.of(200, Map.of(), "[" + String.join(",", Collections.nCopies(n, "{}")) + "]");
    }

    @Test
    void the_body_is_sent_as_json() throws Exception {
        RestRequest first = new NonePaginationStrategy(Map.of("response_path", "$")).first(SEARCH_READ, null);

        assertThat(body(first)).isEqualTo(Map.of("domain", List.of(), "fields", List.of("name")));
        assertThat(first.method()).isEqualTo("POST");
        assertThat(PaginationSupport.withJsonContentType(first).headers()).containsEntry("Content-Type", "application/json");
    }

    @Test
    void a_declared_content_type_wins_in_any_case_and_xml_is_left_alone() {
        RestRequest declared = RestRequest.post("https://x", "{}").withHeader("content-type", "application/json; charset=utf-8");
        assertThat(PaginationSupport.withJsonContentType(declared).headers())
            .containsOnlyKeys("content-type");

        RestRequest soap = RestRequest.post("https://x", "<soap:Envelope/>");
        assertThat(PaginationSupport.withJsonContentType(soap).headers()).isEmpty();
    }

    @Test
    void a_body_bound_page_on_a_get_is_refused_even_without_a_declared_body() {
        OffsetPaginationStrategy s = new OffsetPaginationStrategy(Map.of("param_binding", "body",
            "offset_param", "offset", "limit_param", "limit", "response_path", "$"));
        EndpointConfig get = new EndpointConfig("https://x", "GET", "/p", Map.of());

        assertThatThrownBy(() -> s.first(get, null)).isInstanceOf(ConnectorException.class).hasMessageContaining("POST");
    }

    @Test
    void page_and_size_of_one_name_are_refused_in_the_body() {
        assertThatThrownBy(() -> new PagePaginationStrategy(Map.of("param_binding", "body",
                "page_param", "page", "size_param", "page", "response_path", "$")))
            .isInstanceOf(ConfigValidationException.class);
    }

    @Test
    void a_missing_offset_param_is_named() {
        assertThatThrownBy(() -> new OffsetPaginationStrategy(Map.of("param_binding", "body",
                "limit_param", "limit", "response_path", "$")))
            .isInstanceOf(ConfigValidationException.class).hasMessageContaining("offset_param");
    }

    @Test
    void a_body_on_a_get_is_refused() {
        EndpointConfig get = new EndpointConfig("https://odoo.test", "GET", "/x", Map.of("body", Map.of("a", 1)));

        assertThatThrownBy(() -> new NonePaginationStrategy(Map.of("response_path", "$")).first(get, null))
            .isInstanceOf(ConnectorException.class).hasMessageContaining("POST");
    }

    @Test
    void offset_and_limit_go_into_the_body_not_the_query() throws Exception {
        OffsetPaginationStrategy s = new OffsetPaginationStrategy(Map.of("param_binding", "body",
            "offset_param", "offset", "limit_param", "limit", "limit", "2", "response_path", "$"));

        RestRequest first = s.first(SEARCH_READ, null);
        assertThat(body(first)).containsEntry("offset", 0).containsEntry("limit", 2).containsKey("fields");
        assertThat(first.queryParams()).isEmpty();

        RestRequest second = s.next(rows(2), first);
        assertThat(body(second)).containsEntry("offset", 2).containsEntry("limit", 2).containsKey("domain");
        RestRequest third = s.next(rows(1), second);
        assertThat(body(third)).as("from the rows answered").containsEntry("offset", 3);
        assertThat(s.next(rows(0), third)).isNull();
    }

    @Test
    void page_and_size_go_into_the_body() throws Exception {
        PagePaginationStrategy s = new PagePaginationStrategy(Map.of("param_binding", "body",
            "page_param", "page", "size_param", "size", "size", "2", "response_path", "$"));

        RestRequest first = s.first(SEARCH_READ, null);
        assertThat(body(first)).containsEntry("page", 1).containsEntry("size", 2);
        assertThat(body(s.next(rows(2), first))).containsEntry("page", 2);
        assertThat(first.queryParams()).isEmpty();
    }

    @Test
    void the_query_stays_the_default() {
        OffsetPaginationStrategy s = new OffsetPaginationStrategy(Map.of(
            "offset_param", "offset", "limit_param", "limit", "limit", "2", "response_path", "$"));

        assertThat(s.first(SEARCH_READ, null).queryParams()).containsEntry("offset", "0");
    }

    @Test
    void an_unknown_binding_is_refused() {
        assertThatThrownBy(() -> new OffsetPaginationStrategy(Map.of("param_binding", "header",
                "offset_param", "offset", "limit_param", "limit", "response_path", "$")))
            .isInstanceOf(ConfigValidationException.class);
    }
}
