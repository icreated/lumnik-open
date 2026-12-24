package io.lumnik.hub.api.connector.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.json.Mappers;
import io.lumnik.common.text.Text;
import io.lumnik.hub.connector.domain.Connector;
import io.lumnik.hub.connector.registry.ConnectorTypeId;
import io.lumnik.hub.connector.rest.runtime.RestEndpointReader;
import io.lumnik.hub.connector.repository.ConnectorEndpointRepository;
import io.lumnik.hub.connector.repository.ConnectorRepository;
import io.lumnik.hub.connector.rest.pagination.preset.PaginationPresetRegistry;
import io.lumnik.hub.json.JsonNodes;
import io.lumnik.hub.validator.rest.EndpointsBlockValidator;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

@ApplicationScoped
@ConnectorTypeId("rest-generic")
public class RestConnectorApplyHandler implements ConnectorApplyHandler {

    private static final ObjectMapper JSON = Mappers.reading().build();

    private static final String KIND_REST_GENERIC = "rest-generic";
    private static final String BASE_URL = "base_url";
    private static final String HEADERS = "headers";
    private static final String AUTH = "auth";
    private static final String TLS = "tls";
    private static final String HTTP_VERSION = "http_version";
    private static final String DEFAULTS = "defaults";

    @Inject ConnectorRepository connRepo;
    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject ConnectorEndpointRepository epRepo;
    @Inject PaginationPresetRegistry presets;

    @Override public String kind() { return KIND_REST_GENERIC; }

    @Override
    public ApplyResult apply(JsonNode doc, long tenant) {
        JsonNode meta = doc.path("metadata");
        String name = meta.path("name").asText();
        JsonNode spec = doc.path("spec");

        String typeId = meta.path("connector_type").asText(KIND_REST_GENERIC);
        Connector conn = ApplyUpsert.connector(adminDs, connRepo, tenant, name, typeId, meta, spec,
            c -> buildConnectorConfig(c, meta, spec));

        int applied = applyEndpoints(conn, tenant, spec.path("endpoints"));
        return new ApplyResult(name, conn.getId(), applied);
    }

    private Map<String, Object> buildConnectorConfig(Connector conn, JsonNode meta, JsonNode spec) {
        Map<String, Object> connCfg = new HashMap<>(conn.getConfig() != null ? conn.getConfig() : Map.of());
        // Every key an endpoint reads is dropped first, then written again from this manifest (#1481): the stored
        // config cannot tell which of them yesterday's defaults or spec-level knobs wrote, so a key the new manifest
        // no longer writes used to survive and run. The defaults block is a PASSTHROUGH — it stores its fields, never
        // itself. Copied FIRST, so every checked spec-level key put below wins over it (#1471) — validation refuses
        // those keys in defaults, and this keeps a manifest stored before that from overriding spec.
        connCfg.keySet().removeAll(EndpointsBlockValidator.ENDPOINT_KEYS);
        spec.path(DEFAULTS).fields().forEachRemaining(
            e -> connCfg.put(e.getKey(), JSON.convertValue(e.getValue(), Object.class)));
        connCfg.put("kind", meta.path("connector_type").asText(KIND_REST_GENERIC));
        if (!spec.path(BASE_URL).isMissingNode()) {
            connCfg.put(BASE_URL, spec.path(BASE_URL).asText());
        }
        ApplyUpsert.putOrRemove(connCfg, AUTH, spec.path(AUTH), Map.class);
        // Only a real, non-blank string — an explicit null would persist NullNode.asText() == "null"
        // and build base_url + "null" at runtime.
        String graphqlPath = JsonNodes.textOrNull(spec.path("graphql_path"));
        if (graphqlPath != null) {
            connCfg.put("graphql_path", graphqlPath);
        }
        // The runtime rate limiter reads this off the connector config (RestEndpointReader);
        // without the copy the validated spec-level knob silently falls back to 100/s.
        String rateLimit = JsonNodes.textOrNull(spec.path("default_rate_limit"));
        if (rateLimit != null) {
            connCfg.put("default_rate_limit", rateLimit);
        }
        ApplyUpsert.putOrRemove(connCfg, HEADERS, spec.path(HEADERS), List.class);
        // #1609: the connector's trust in an internal CA, read by every run and pre-flight (CaTrust).
        ApplyUpsert.putOrRemove(connCfg, TLS, spec.path(TLS), Map.class);
        // #1859: the protocol the connector speaks; absent on a re-apply, the client negotiates again.
        ApplyUpsert.putOrRemove(connCfg, HTTP_VERSION, spec.path(HTTP_VERSION), String.class);
        return connCfg;
    }

    private int applyEndpoints(Connector conn, long tenant, JsonNode endpoints) {
        if (!endpoints.isArray()) return 0;
        int applied = 0;
        for (JsonNode epNode : endpoints) {
            String epName = epNode.path("id").asText();
            if (Text.blank(epName)) continue;
            upsertEndpoint(conn, tenant, epName, epNode);
            applied++;
        }
        return applied;
    }

    @SuppressWarnings("unchecked") // JSON.convertValue(..., Map.class) — raw Map is the Jackson contract here
    private void upsertEndpoint(Connector conn, long tenant, String epName, JsonNode epNode) {
        Map<String, Object> epCfg = new HashMap<>();
        epNode.fields().forEachRemaining(e -> {
            if (List.of("id", "method", "path").contains(e.getKey())) return;
            if ("pagination".equals(e.getKey())) {
                epCfg.put("pagination", JSON.convertValue(presets.expand(e.getValue()), Map.class));
            } else {
                epCfg.put(e.getKey(), JSON.convertValue(e.getValue(), Object.class));
            }
        });

        // kafka's mechanism one level down (#551): this flattens with convertValue(..., Object.class),
        // which keeps a NullNode as a null ENTRY. It bites harder here than at the connector level —
        // EffectiveConfig lays the endpoint config OVER the connector's with putAll, so a null entry
        // does not merely sit in the row, it ERASES the connector-level value of the same name.
        epCfg.values().removeIf(Objects::isNull);

        // SOAP and GraphQL send POST whatever the row says; storing GET made a pre-flight that
        // composed nothing print METHOD GET for them. Recognised by the engine's own predicates.
        String defaultMethod = RestEndpointReader.isSoapEndpoint(epCfg) || RestEndpointReader.isGraphQlEndpoint(epCfg)
            ? "POST" : "GET";
        ApplyUpsert.endpoint(epRepo, conn, tenant, epName,
            epNode.path("method").asText(defaultMethod), epNode.path("path").asText(), epCfg);
    }
}
