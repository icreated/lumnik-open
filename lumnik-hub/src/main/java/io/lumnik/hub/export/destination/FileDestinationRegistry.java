package io.lumnik.hub.export.destination;

import io.lumnik.hub.audit.AuditRecorder;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import java.util.Map;

@ApplicationScoped
public class FileDestinationRegistry {

    @Inject Instance<FileDestinationFactory> factories;

    public FileDestination build(Map<String, Object> cfg) {
        return factory(cfg).build(cfg);
    }

    /** {@link FileDestinationFactory#buildAfterLost}. */
    public FileDestination buildAfterLost(Map<String, Object> cfg) {
        return factory(cfg).buildAfterLost(cfg);
    }

    private FileDestinationFactory factory(Map<String, Object> cfg) {
        if (cfg == null)
            throw new IllegalArgumentException("destination config must not be null — there is no default destination kind");
        String kind = (String) cfg.get("kind");
        if (kind == null)
            throw new IllegalArgumentException("destination config must declare 'kind'");
        for (FileDestinationFactory f : factories) {
            if (f.kind().equals(kind)) return f;
        }
        throw new IllegalArgumentException("Unknown destination kind: " + kind);
    }

    /** The SHA-256 of the destination address of {@code cfg} (#2242): what "the same destination" means. */
    public String addressSha256(Map<String, Object> cfg) {
        String kind = cfg == null ? null : (String) cfg.get("kind");
        for (FileDestinationFactory f : factories) {
            if (f.kind().equals(kind)) return addressSha256(f, cfg);
        }
        throw new IllegalArgumentException("Unknown destination kind: " + kind);
    }

    /** {@link #addressSha256(Map)} through one factory: its kind, then its address. */
    public static String addressSha256(FileDestinationFactory factory, Map<String, Object> cfg) {
        return AuditRecorder.sha256(factory.kind() + "\n" + factory.address(cfg));
    }
}
