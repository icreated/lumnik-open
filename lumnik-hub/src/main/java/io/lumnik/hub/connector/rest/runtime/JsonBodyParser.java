package io.lumnik.hub.connector.rest.runtime;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import io.lumnik.common.text.Text;
import io.lumnik.hub.connector.exceptions.ConnectorException;
import io.lumnik.hub.connector.rest.RestResponse;
import java.io.IOException;
import java.util.Locale;

/**
 * The body is already JSON, parsed by {@link RestResponse#of} — which stands an empty object in for a body it
 * could not parse. Such a body is refused here (#1644): an XML answer, or an HTML login page served with a 200,
 * read as {@code {}} would run Completed with no rows. The refusal names the Content-Type, never the body.
 */
public final class JsonBodyParser implements BodyParser {
    public static final JsonBodyParser INSTANCE = new JsonBodyParser();
    private JsonBodyParser() {}

    @Override
    public RestResponse reparse(RestResponse raw) {
        raw.requireReadable();   // a pre-flight comes here without the status guard
        String body = raw.body();
        boolean emptyObject = raw.json().isObject() && raw.json().isEmpty();
        if (Text.blank(body) || !emptyObject || isLiterallyEmptyObject(body)) return raw;
        if (holdsMoreThanOneValue(body)) {
            throw new ConnectorException("the response holds text after its JSON value (" + raw.contentTypeLabel() + "): the hub"
                + " reads one JSON document, and would lose what follows it");
        }
        // An XML answer has a reading of its own (#1755): the refusal says how to ask for it.
        String hint = raw.header("Content-Type").filter(t -> t.toLowerCase(Locale.ROOT).contains("xml")).isPresent()
            ? "; an endpoint answering XML declares response_format: xml" : "";
        throw new ConnectorException("the response is not JSON (" + raw.contentTypeLabel() + ") — rest-generic reads JSON" + hint);
    }

    /** Whether {@code body}, refused as a whole, begins with a JSON value: two documents glued, a warning printed after one. */
    private static boolean holdsMoreThanOneValue(String body) {
        try (JsonParser json = JSON.createParser(body)) {
            if (json.nextToken() == null || !json.currentToken().isStructStart()) return false;
            json.skipChildren();   // walked, never built: an answer may weigh tens of megabytes
            return !json.isClosed() && json.currentToken().isStructEnd();
        } catch (IOException notJson) {
            return false;
        }
    }

    private static final JsonFactory JSON = new JsonFactory();

    /** {@code {}}, spaces allowed: the only body that parses to an empty object; anything else read so was the stand-in. */
    private static boolean isLiterallyEmptyObject(String body) {
        String s = body.strip();
        return s.length() >= 2 && s.charAt(0) == '{' && s.charAt(s.length() - 1) == '}' && s.substring(1, s.length() - 1).isBlank();
    }
}
