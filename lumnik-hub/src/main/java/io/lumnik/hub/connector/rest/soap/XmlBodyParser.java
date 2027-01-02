package io.lumnik.hub.connector.rest.soap;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.xml.XmlFactory;
import com.fasterxml.jackson.dataformat.xml.XmlMapper;
import io.lumnik.common.text.Text;
import io.lumnik.hub.connector.exceptions.ConnectorException;
import io.lumnik.hub.connector.rest.DottedPath;
import io.lumnik.hub.connector.rest.RestResponse;
import io.lumnik.hub.connector.rest.ResponseStatusGuard;
import io.lumnik.hub.connector.rest.runtime.BodyParser;

import javax.xml.stream.XMLInputFactory;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * Converts a SOAP XML response into a {@link JsonNode} so the existing JsonPath pagination/items
 * machinery runs unchanged. Two deterministic normalizations (the "minimum of C"):
 * <ol>
 *   <li><b>Namespace-prefix strip</b> — {@code soap:Body} → {@code Body}, so JsonPaths stay clean.</li>
 *   <li><b>Force-list at {@code response_path}</b> — the classic "one element → object, many → array"
 *       trap. The node at {@code response_path} is coerced to a list, always — the XML twin of
 *       {@code JsonPaths}' silent-data-loss guard. v1 supports a plain dotted path (no JsonPath
 *       operators) for the force-list; the row extraction itself still uses full JsonPath.
 *       <b>v1 boundary:</b> only the TERMINAL path segment is coerced — if an intermediate
 *       wrapper segment is itself repeated (an array mid-walk), the force-list is a no-op for
 *       that branch.</li>
 * </ol>
 */
public final class XmlBodyParser implements BodyParser {

    // Explicit XXE protection: disable DTD and external-entity resolution so a malicious SOAP
    // response cannot trigger file-read or SSRF via entity expansion. The default Woodstox impl
    // already rejects DTDs, but this makes the guard explicit and implementation-independent.
    private static final XmlMapper XML;
    static {
        XMLInputFactory xif = XMLInputFactory.newInstance();
        xif.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, Boolean.FALSE);
        xif.setProperty(XMLInputFactory.SUPPORT_DTD, Boolean.FALSE);
        XML = XmlMapper.builder(new XmlFactory(xif)).build();
    }

    private final String responsePath;
    private final Collection<String> named;

    /** @param named the paths the manifest names beside {@code responsePath}: {@link DottedPath#emptyList} */
    public XmlBodyParser(String responsePath, Collection<String> named) {
        this.responsePath = responsePath;
        this.named = named;
    }

    @Override
    public RestResponse reparse(RestResponse raw) {
        // SoapFaultValidator (inside the retry boundary) has already handled real SOAP Faults. Any
        // non-2xx that survives here is an infrastructure error, and the transient/permanent split
        // it needs is the one every request shape needs — so it is read from the shared guard rather
        // than kept as a second copy that could drift from it.
        ResponseStatusGuard.refuseNonSuccess(raw);
        return raw.withXml(body -> {
            if (Text.blank(body)) return JsonNodeFactory.instance.objectNode();   // no answer, never an empty list
            JsonNode tree = strippedTree(body);
            if (tree == null) {
                // the Content-Type, never the body nor the parser's text, which the run showed (#2680), as XmlRestBodyParser
                throw new ConnectorException("SOAP response is not valid XML (" + raw.contentTypeLabel() + ")");
            }
            if (tree instanceof ObjectNode obj) DottedPath.forceList(obj, responsePath);
            return DottedPath.emptyList(tree, responsePath, named);
        });
    }

    /** Parse XML → JSON with namespace prefixes stripped; null when the body is not XML. Shared with {@link SoapFaultValidator}. */
    public static JsonNode strippedTree(String body) {
        if (Text.blank(body)) return JsonNodeFactory.instance.objectNode();
        JsonNode parsed;
        try {
            parsed = XML.readTree(body);
        } catch (JsonProcessingException notXml) {
            return null;
        }
        return stripNamespaces(parsed);   // its own defect is the hub's, never "not XML"
    }

    /** Recursively rename {@code prefix:local} keys to {@code local}. Last-writer-wins on a collision. */
    private static JsonNode stripNamespaces(JsonNode node) {
        if (node instanceof ObjectNode obj) {
            ObjectNode out = JsonNodeFactory.instance.objectNode();
            List<Map.Entry<String, JsonNode>> entries = new ArrayList<>();
            obj.fields().forEachRemaining(entries::add);
            for (Map.Entry<String, JsonNode> e : entries) {
                String key = e.getKey();
                int colon = key.indexOf(':');
                String local = colon >= 0 ? key.substring(colon + 1) : key;
                out.set(local, stripNamespaces(e.getValue()));
            }
            return out;
        }
        if (node instanceof ArrayNode arr) {
            ArrayNode out = JsonNodeFactory.instance.arrayNode();
            arr.forEach(child -> out.add(stripNamespaces(child)));
            return out;
        }
        return node;
    }

}
