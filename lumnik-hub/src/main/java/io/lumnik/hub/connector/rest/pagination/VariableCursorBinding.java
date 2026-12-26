package io.lumnik.hub.connector.rest.pagination;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.lumnik.common.json.Mappers;
import io.lumnik.common.text.Text;
import io.lumnik.hub.connector.exceptions.ConfigValidationException;
import io.lumnik.hub.connector.rest.RestRequest;
import io.lumnik.hub.json.JsonNodes;

/**
 * GraphQL cursor binding: the relay cursor is written into the POST body's
 * {@code variables.<name>} instead of a query parameter. Used when a relay
 * pagination block declares {@code cursor_binding: variable}.
 */
public final class VariableCursorBinding implements CursorBinding {

    private static final ObjectMapper M = Mappers.reading().build();
    private static final String VARIABLES = "variables";

    private final String variableName;

    public VariableCursorBinding(String variableName) {
        this.variableName = variableName;
    }

    @Override
    public RestRequest bind(RestRequest req, String value) {
        JsonNode parsed;
        try {
            parsed = Text.blank(req.body()) ? M.createObjectNode() : M.readTree(req.body());
        } catch (JsonProcessingException e) {
            throw new ConfigValidationException(refusal("is not valid JSON"), e);   // the parser's text quotes the body
        }
        // Explicit check for a clearer message than a raw ClassCastException on the cast below.
        if (!(parsed instanceof ObjectNode root)) {
            throw new ConfigValidationException(refusal("is " + JsonNodes.kindOf(parsed) + ", not a JSON object"));
        }
        ObjectNode vars = (root.has(VARIABLES) && root.get(VARIABLES).isObject())
            ? (ObjectNode) root.get(VARIABLES)
            : root.putObject(VARIABLES);
        vars.put(variableName, value);
        try {
            return req.withBody(M.writeValueAsString(root));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("request body could not be written as JSON", e);
        }
    }

    /** The endpoint's body, which the cursor cannot be written into: its configuration, refused (#2683). */
    private String refusal(String why) {
        return "Failed to inject GraphQL cursor variable '" + variableName + "': the request body " + why;
    }
}
