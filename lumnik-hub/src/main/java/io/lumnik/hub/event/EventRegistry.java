package io.lumnik.hub.event;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import io.lumnik.hub.json.ClasspathSchema;
import io.lumnik.hub.manifest.HubYaml;
import io.quarkus.runtime.Startup;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.util.*;

@Startup
@ApplicationScoped
public class EventRegistry {

    private static final Logger LOG = Logger.getLogger(EventRegistry.class);
    private static final YAMLMapper YAML_MAPPER = HubYaml.mapper();

    private List<EventCatalog.EventDescriptor> events = List.of();

    @PostConstruct
    public void scan() {
        ClasspathSchema schema = ClasspathSchema.load("META-INF/schemas/events-schema.json");
        YAMLMapper yaml = YAML_MAPPER;
        List<EventCatalog.EventDescriptor> all = new ArrayList<>();
        try {
            Enumeration<URL> urls = Thread.currentThread().getContextClassLoader()
                                          .getResources("META-INF/events.yaml");
            int yamlCount = 0;
            while (urls.hasMoreElements()) {
                URL url = urls.nextElement();
                yamlCount++;
                try (InputStream in = url.openStream()) {
                    JsonNode doc = yaml.readTree(in);
                    schema.requireValid(doc, "events.yaml at " + url);
                    String module = doc.get("module").asText();
                    for (JsonNode e : doc.get("events")) {
                        Map<String, String> payload = new LinkedHashMap<>();
                        if (e.has("payload"))
                            e.get("payload").fields().forEachRemaining(
                                f -> payload.put(f.getKey(), f.getValue().asText()));
                        all.add(new EventCatalog.EventDescriptor(
                            module,
                            e.get("type").asText(),
                            e.get("description").asText(),
                            Map.copyOf(payload)));
                    }
                }
            }
            events = List.copyOf(all);
            LOG.infof("Events loaded: %d event types from %d events.yaml files", events.size(), yamlCount);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to scan events.yaml files", e);
        }
    }

    public List<EventCatalog.EventDescriptor> all() { return events; }

    /**
     * The beginnings of the types a manifest names: a Process's or a Workflow's decisions, a Workflow's entries and its
     * undeclared states. Each is followed by that name, so the beginning alone is no type.
     */
    private static final List<String> NAMED_BY_A_MANIFEST =
        List.of(DecisionOutbox.DECISION_PREFIX, EventPatterns.ENTERED_PREFIX, EventPatterns.UNDECLARED_PREFIX);

    /**
     * What a subscription answers for a {@code pattern} no event of this hub can match (#2896): a sentence, or nothing. A
     * warning, never a refusal: an operator's hook may publish a type of its own.
     */
    public Optional<String> nothingPublishes(String pattern) {
        boolean known = events.stream().map(EventCatalog.EventDescriptor::type)
            .filter(t -> !NAMED_BY_A_MANIFEST.contains(t + "."))
            .anyMatch(t -> EventPatterns.matches(pattern, t));
        boolean named = NAMED_BY_A_MANIFEST.stream()
            .anyMatch(n -> !pattern.equals(n) && (pattern.startsWith(n) || EventPatterns.matches(pattern, n)));
        return known || named ? Optional.empty() : Optional.of("no event of this hub matches '" + pattern
            + "': nothing will arrive, unless a hook of yours publishes it. GET /api/platform/events lists the types;"
            + " a Process or a Workflow adds its own, decision.* and workflow.*");
    }

    public Optional<EventCatalog.EventDescriptor> find(String type) {
        return events.stream().filter(e -> e.type().equals(type)).findFirst();
    }
}
