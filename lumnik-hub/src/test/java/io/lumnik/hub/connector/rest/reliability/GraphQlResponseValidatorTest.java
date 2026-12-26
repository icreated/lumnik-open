package io.lumnik.hub.connector.rest.reliability;

import io.lumnik.hub.connector.rest.RestResponse;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class GraphQlResponseValidatorTest {

    private final GraphQlResponseValidator validator = new GraphQlResponseValidator();

    private RestResponse resp(String body) {
        return RestResponse.of(200, Map.of(), body);
    }

    @Test
    void throws_when_errors_present() {
        RuntimeException ex = assertThrows(RuntimeException.class, () ->
            validator.validate(resp("{\"errors\":[{\"message\":\"boom\"}],\"data\":null}")));
        // #2683: the source's message is its own, never served
        assertEquals("GraphQL response carried 1 error(s)", ex.getMessage());
    }

    @Test
    void passes_when_no_errors() {
        assertDoesNotThrow(() -> validator.validate(resp("{\"data\":{\"x\":1}}")));
    }

    @Test
    void passes_when_errors_is_empty_array() {
        assertDoesNotThrow(() -> validator.validate(resp("{\"errors\":[],\"data\":{}}")));
    }

    @Test
    void throws_on_invalid_json() {
        // An HTML proxy/WAF error page returned with HTTP 200 must not read as a silent empty batch.
        RuntimeException ex = assertThrows(RuntimeException.class, () ->
            validator.validate(resp("<html><body>502 Bad Gateway</body></html>")));
        // #2680: the Content-Type, never the body nor Jackson's text, which the run showed as the cause's line
        assertEquals("GraphQL response is not valid JSON (no Content-Type)", ex.getMessage());
        assertNull(ex.getCause());
    }

    @Test
    void throws_on_empty_body() {
        RuntimeException ex = assertThrows(RuntimeException.class, () -> validator.validate(resp("")));
        assertTrue(ex.getMessage().contains("empty"));
    }

    @Test
    void throws_when_neither_data_nor_errors() {
        // Valid JSON, but not a GraphQL envelope (e.g. graphql_path pointing at a REST endpoint).
        RuntimeException ex = assertThrows(RuntimeException.class, () ->
            validator.validate(resp("{\"items\":[1,2,3]}")));
        assertTrue(ex.getMessage().contains("envelope"));
    }

    @Test
    void does_not_throw_on_retryable_5xx_so_retry_can_happen() {
        // 503 with an HTML body must NOT become a permanent failure — RetryExecutor runs the
        // GraphQL validator BEFORE its status-based retry, so throwing here would block the retry.
        RestResponse r = RestResponse.of(503, Map.of(), "<html>503 Service Unavailable</html>");
        assertDoesNotThrow(() -> validator.validate(r));
    }

    @Test
    void does_not_throw_on_rate_limit_429() {
        assertDoesNotThrow(() -> validator.validate(RestResponse.of(429, Map.of(), "")));
    }

    /** #2683: a code GraphQL servers share is said; one the source made up — anything — is not. */
    @Test
    void a_known_error_code_is_said_and_an_unknown_one_is_not() {
        RuntimeException known = assertThrows(RuntimeException.class, () -> validator.validate(resp(
            "{\"errors\":[{\"message\":\"token SENTINEL-7f3 expired\",\"extensions\":{\"code\":\"UNAUTHENTICATED\"}},{\"message\":\"x\"}],\"data\":null}")));
        assertEquals("GraphQL response carried 2 error(s), the first coded UNAUTHENTICATED", known.getMessage());

        RuntimeException unknown = assertThrows(RuntimeException.class, () -> validator.validate(resp(
            "{\"errors\":[{\"message\":\"m\",\"extensions\":{\"code\":\"SENTINEL-7f3\"}}],\"data\":null}")));
        assertEquals("GraphQL response carried 1 error(s)", unknown.getMessage());

        // graphql-java and Spring for GraphQL classify instead (code-review of #2683 3/4)
        RuntimeException classified = assertThrows(RuntimeException.class, () -> validator.validate(resp(
            "{\"errors\":[{\"message\":\"SENTINEL-7f3\",\"extensions\":{\"classification\":\"UNAUTHORIZED\"}}],\"data\":null}")));
        assertEquals("GraphQL response carried 1 error(s), the first coded UNAUTHORIZED", classified.getMessage());
    }

    /** #2683: an envelope the hub refuses is said by its shape, never quoted. */
    @Test
    void a_malformed_envelope_is_said_by_its_shape_never_quoted() {
        assertEquals("GraphQL response is a list, not a JSON object", assertThrows(RuntimeException.class,
            () -> validator.validate(resp("[{\"id\":\"SENTINEL-7f3\"}]"))).getMessage());
        assertEquals("GraphQL response 'errors' is an object, not a list", assertThrows(RuntimeException.class,
            () -> validator.validate(resp("{\"errors\":{\"message\":\"SENTINEL-7f3\"}}"))).getMessage());
        assertEquals("GraphQL response has no errors and null/absent data (malformed envelope)", assertThrows(RuntimeException.class,
            () -> validator.validate(resp("{\"data\":null,\"note\":\"SENTINEL-7f3\"}"))).getMessage());
    }
}
