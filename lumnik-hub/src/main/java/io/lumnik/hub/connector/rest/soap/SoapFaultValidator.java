package io.lumnik.hub.connector.rest.soap;

import com.fasterxml.jackson.databind.JsonNode;
import io.lumnik.common.text.Text;
import io.lumnik.hub.connector.exceptions.ConnectorException;
import io.lumnik.hub.connector.rest.RestResponse;
import io.lumnik.hub.connector.rest.reliability.ResponseValidator;

import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Fails a page permanently when the SOAP body carries a {@code <Fault>} ({@code $.Body.Fault} after
 * namespace strip). Unlike the GraphQL validator, it inspects EVERY status — SOAP 1.1 faults arrive
 * with HTTP 500, and a fault is a business error that must not be retried. A non-XML body (e.g. an
 * HTML 5xx page) is NOT a fault and is left to {@code RetryExecutor}'s status-based retry.
 */
public final class SoapFaultValidator implements ResponseValidator {

    @Override
    public void validate(RestResponse response) {
        String body = response.body();
        if (Text.blank(body)) return;
        JsonNode tree = XmlBodyParser.strippedTree(body);
        if (tree == null) return; // not parseable SOAP XML → defer to status-based retry
        JsonNode fault = tree.path("Body").path("Fault");
        if (fault.isMissingNode() || fault.isNull()) return;
        // Its faultstring, detail or Reason are the service's words, never served (#2683): its code when SOAP defines it.
        List<String> codes = Stream.of(fault.path("faultcode"), fault.path("Code").path("Value"),
                fault.path("Code").path("Subcode").path("Value"))
            .map(SoapFaultValidator::localCode).filter(CODES::contains).toList();
        throw new ConnectorException("the SOAP service answered a Fault" + (codes.isEmpty() ? "" : " (code " + String.join(", ", codes) + ")"));
    }

    /**
     * A code element's text — under {@code ""} when it carries attributes ({@code xsi:type}), padding stripped — its
     * namespace prefix and a 1.1 dotted subcode dropped.
     */
    private static String localCode(JsonNode element) {
        String raw = (element.isObject() ? element.path("") : element).asText("").strip();
        return raw.substring(raw.indexOf(':') + 1).split("\\.", 2)[0];
    }

    /** SOAP 1.1's and 1.2's own fault codes, and the ones OASIS WS-Security defines — 1.1's faultcode or 1.2's subcode. */
    private static final Set<String> CODES = Set.of(
        "VersionMismatch", "MustUnderstand", "DataEncodingUnknown", "Client", "Server", "Sender", "Receiver",
        "UnsupportedSecurityToken", "UnsupportedAlgorithm", "InvalidSecurity", "InvalidSecurityToken",
        "FailedAuthentication", "FailedCheck", "SecurityTokenUnavailable", "MessageExpired");
}
