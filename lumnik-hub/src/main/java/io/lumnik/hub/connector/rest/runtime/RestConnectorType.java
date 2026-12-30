package io.lumnik.hub.connector.rest.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lumnik.common.text.Text;
import io.lumnik.hub.connector.api.ConnectorType;
import io.lumnik.hub.connector.api.ItemReader;
import io.lumnik.hub.connector.api.ItemWriter;
import io.lumnik.hub.connector.api.types.*;
import io.lumnik.hub.connector.exceptions.ConfigValidationException;
import io.lumnik.hub.connector.mapping.MappingEngine;
import io.lumnik.hub.connector.mapping.writer.MultiTargetWriter;
import io.lumnik.hub.connector.registry.ConnectorTypeId;
import io.lumnik.hub.connector.repository.ConnectorEndpointRepository;
import io.lumnik.hub.connector.rest.RestHttpClient;
import io.lumnik.hub.connector.rest.Urls;
import io.lumnik.hub.connector.rest.auth.SecretRedactor;
import io.lumnik.hub.connector.rest.auth.AuthProviderRegistry;
import io.lumnik.hub.connector.rest.pagination.PaginationFactory;
import io.lumnik.hub.connector.rest.reliability.RateLimiterRegistry;
import io.lumnik.hub.connector.secret.SecretRefs;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * ConnectorType registration for the REST connector.
 *
 * <p>Registered in the {@link io.lumnik.hub.connector.registry.ConnectorTypeRegistry} via the
 * {@link ConnectorTypeId} qualifier; the connector engine drives it like any other type.
 *
 * <p>The paginated fetch + write runs entirely through the engine's chunk loop: {@link #reader(ConnectorContext)}
 * returns a {@link RestEndpointReader} (one endpoint = one chunk, full pagination in-memory) and
 * {@link #writer(ConnectorContext)} a {@link RestEndpointWriter} (hybrid JSONB write via MultiTargetWriter).
 * This is the only execution path — the former direct {@code RestConnectorRuntime} path was retired.
 */
@ConnectorTypeId(RestConnectorType.KIND)
@ApplicationScoped
public class RestConnectorType implements ConnectorType {

    public static final String KIND = "rest-generic";

    @Inject ConnectorEndpointRepository epRepo;
    @Inject AuthProviderRegistry authReg;
    @Inject PaginationFactory paginationFactory;
    @Inject RateLimiterRegistry rateRegistry;
    @Inject RestHttpClient http;
    @Inject MultiTargetWriter multiTargetWriter;
    @Inject MappingEngine mappingEngine;
    @Inject ObjectMapper mapper;
    @Inject SecretRefs secrets;

    @Override
    public String id() { return KIND; }

    @Override
    public WritePerformanceProfile defaultWriteProfile() { return new WritePerformanceProfile.Safe(); }

    @Override
    public Set<TriggerMode> supportedTriggerModes() { return Set.of(TriggerMode.MANUAL, TriggerMode.POLL); }

    /**
     * The one spelling of "this config can address a source at all". Static because apply is not
     * the only door: the flat connector CRUD persists a config without running this class at all,
     * so whatever composes a request from a stored row must be able to refuse it by the same name.
     */
    public static String requireBaseUrl(Map<String, Object> config) {
        Object baseUrl = config.get("base_url");
        if (!(baseUrl instanceof String s) || s.isBlank())
            throw new ConfigValidationException("rest-generic requires 'base_url'");
        Urls.whyNotAbsolute(s).ifPresent(why -> {
            throw new ConfigValidationException("rest-generic 'base_url' " + why);
        });
        return s;
    }

    @Override
    public void validateConfig(Map<String, Object> config) {
        requireBaseUrl(config);
        // auth is OPTIONAL — an omitted auth block means `none` at runtime (e.g. 10-offset-none.yaml).
        // When present, auth.kind is validated cross-field by RestConnectorValidator/AuthBlockValidator.
    }

    /** What the request asks for beside its method and path, a query or a body included: each names other rows. */
    private static final List<String> REQUEST = List.of("base_url", "graphql_path", "query", "variables", "body", "header", "soap_action");

    @Override
    public Map<String, Object> place(Map<String, Object> config, String method, String path, UnaryOperator<String> secrets) {
        Map<String, Object> place = new HashMap<>();
        place.put("method", Text.blank(method) ? "GET" : method);
        place.put("path", path);
        for (String part : REQUEST) place.put(part, config.get(part));
        place.put("headers", headers(config.get("headers")));
        if (config.get("target") instanceof Map<?, ?> target) place.put("target.table", target.get("table"));
        // one answer may hold several lists; how the pages follow each other, and how large they are, changes no row
        if (config.get("pagination") instanceof Map<?, ?> pages) place.put("pagination.response_path", pages.get("response_path"));
        // the stored mark is of one field, asked through one parameter; a full read has none
        if (config.get("incremental") instanceof Map<?, ?> mark && "watermark".equals(mark.get("mode"))) {
            for (String part : List.of("param", "watermark_path")) place.put("incremental." + part, mark.get(part));
        }
        return place;
    }

    /** The declared headers, sorted: one may choose a company. One that carries a credential chooses no rows. */
    private static List<String> headers(Object declared) {
        if (!(declared instanceof List<?> list)) return List.of();
        return list.stream().filter(Map.class::isInstance).map(h -> (Map<?, ?>) h)
            .filter(h -> !SecretRedactor.isSecretHeaderName(String.valueOf(h.get("name"))))
            .map(h -> String.valueOf(h.get("name")).toLowerCase(Locale.ROOT) + ": " + h.get("value") + " " + h.get("value_env"))
            .sorted().toList();
    }

    /**
     * ItemReader bridge for the connector engine.
     *
     * <p>One endpoint = one chunk: {@link RestEndpointReader} runs the full pagination loop in-memory
     * (auth + pagination + rate-limit + retry + http) and emits every item in a single
     * {@link ReadResult.HasMore}, then short-circuits to end-of-stream on the next call — letting
     * {@code ConnectorEngine.runSync} ingest a {@code rest-generic} connector through the standard loop.
     *
     * <p>The endpoint row is resolved HERE, not inside {@code read()}: the engine builds the reader
     * inside a transaction but runs the read outside one, so a lookup during the read would miss the
     * tenant GUC and, on an RLS-enforced datasource, find nothing.
     */
    @Override
    public ItemReader<?> reader(ConnectorContext ctx) {
        return new RestEndpointReader(epRepo.findById(ctx.endpointId()),
            authReg, paginationFactory, rateRegistry, http, mapper, secrets);
    }

    /** ItemWriter bridge: writes the collected batch via the runtime's hybrid JSONB write path, through the endpoint's mapping when it has one (#1617). */
    @Override
    public ItemWriter<?> writer(ConnectorContext ctx) {
        return new RestEndpointWriter(multiTargetWriter, mappingEngine, mapper);
    }
}
