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

    public Optional<EventCatalog.EventDescriptor> find(String type) {
        return events.stream().filter(e -> e.type().equals(type)).findFirst();
    }
}
