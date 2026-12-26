package io.lumnik.hub.connector.rest.pagination;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lumnik.hub.connector.exceptions.ConfigValidationException;
import io.lumnik.hub.connector.rest.RestRequest;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class VariableCursorBindingTest {

    private static final ObjectMapper M = new ObjectMapper();

    @Test
    void writes_cursor_into_variables_preserving_others() throws Exception {
        RestRequest req = RestRequest.post("http://x/graphql",
            "{\"query\":\"query($after:String){x}\",\"variables\":{\"first\":100}}");

        RestRequest out = new VariableCursorBinding("after").bind(req, "CUR");

        JsonNode body = M.readTree(out.body());
        assertEquals("CUR", body.path("variables").path("after").asText());
        assertEquals(100, body.path("variables").path("first").asInt());
        assertEquals("POST", out.method());
    }

    @Test
    void creates_variables_object_when_absent() throws Exception {
        RestRequest req = RestRequest.post("http://x/graphql", "{\"query\":\"q\"}");

        RestRequest out = new VariableCursorBinding("after").bind(req, "CUR");

        assertEquals("CUR", M.readTree(out.body()).path("variables").path("after").asText());
    }

    @Test
    void non_object_body_fails_with_a_clear_message() {
        // A non-object JSON body (here an array) must fail with an actionable message — not a cryptic
        // ClassCastException cause — while preserving the variable-name context.
        RestRequest req = RestRequest.post("http://x/graphql", "[1,2,3]");

        // The endpoint's configuration, refused in its own words: what a failed run serves (#2683).
        ConfigValidationException ex = assertThrows(ConfigValidationException.class,
            () -> new VariableCursorBinding("after").bind(req, "CUR"));

        assertTrue(ex.getMessage().contains("after"), () -> "context lost: " + ex.getMessage());
        assertTrue(ex.getMessage().contains("is a list, not a JSON object"), () -> "no clear reason: " + ex.getMessage());
    }

    @Test
    void a_body_that_is_not_json_is_refused_without_quoting_it() {
        RestRequest req = RestRequest.post("http://x/graphql", "{ query: secret-looking-text");

        ConfigValidationException ex = assertThrows(ConfigValidationException.class,
            () -> new VariableCursorBinding("after").bind(req, "CUR"));

        assertTrue(ex.getMessage().contains("after") && ex.getMessage().contains("not valid JSON"), ex::getMessage);
        assertFalse(ex.getMessage().contains("secret-looking-text"), ex::getMessage);
    }
}
