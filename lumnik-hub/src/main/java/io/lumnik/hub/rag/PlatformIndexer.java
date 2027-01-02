package io.lumnik.hub.rag;

import io.lumnik.extraction.spi.ExtractedChunk;
import io.lumnik.extraction.spi.ExtractionSink;
import io.lumnik.hub.hook.HookBinding;
import io.lumnik.hub.hook.HookRegistry;
import io.lumnik.hub.manifest.ModuleManifest;
import io.lumnik.hub.manifest.ModuleManifestRegistry;
import io.lumnik.hub.rag.chunk.HookChunkBuilder;
import io.lumnik.hub.rag.chunk.ManifestChunkBuilder;
import io.lumnik.hub.rag.chunk.OpenApiChunkBuilder;
import io.lumnik.llm.spi.EmbeddingPort;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.PreDestroy;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

@ApplicationScoped
public class PlatformIndexer {

    private static final Logger LOG = Logger.getLogger(PlatformIndexer.class);

    @Inject ModuleManifestRegistry manifestRegistry;
    @Inject Instance<EmbeddingPort> embeddingPorts;
    @Inject HookRegistry hookRegistry;
    @Inject ManifestChunkBuilder manifestChunkBuilder;
    @Inject OpenApiChunkBuilder openApiChunkBuilder;
    @Inject HookChunkBuilder hookChunkBuilder;

    @Inject Instance<ExtractionSink> sinks;
    @Inject StoredChunks storedChunks;

    @ConfigProperty(name = "lumnik.rag.index-on-startup", defaultValue = "true")
    boolean indexOnStartup;

    private final Set<String> initializedSinks = ConcurrentHashMap.newKeySet();
    private final AtomicInteger lastChunkCount = new AtomicInteger(0);
    private final AtomicReference<Instant> lastIndexedAt = new AtomicReference<>();

    void onStart(@Observes @Priority(10) StartupEvent ev) {
        if (indexOnStartup) reindex();
    }

    /** Whether this hub has an embedding model: none on Open, nor with {@code lumnik.ai.enabled=false}. */
    public boolean hasModel() {
        return !embeddingPorts.isUnsatisfied();
    }

    public void reindex() {
        // No embedding model (Open, or lumnik.ai.enabled=false): there is nothing to index with, and
        // the status must not claim otherwise. Not a warning: it is a state, not a fault.
        if (!hasModel()) {
            LOG.info("Platform index skipped: no embedding model is available");
            return;
        }
        List<ExtractedChunk> chunks = new ArrayList<>();
        chunks.addAll(chunksFromManifests());
        chunks.addAll(openApiChunkBuilder.buildFromClasspath());
        chunks.addAll(chunksFromHooks());

        int sinkCount = 0;
        for (ExtractionSink sink : sinks) {
            if (!ensureInit(sink)) continue;
            try {
                sink.index(0L, "system", List.of("system"), chunks);
                sinkCount++;
            } catch (Exception e) {
                LOG.errorf(e, "Sink '%s' failed during index — continuing with others", sink.name());
            }
        }
        // Recorded only when a sink took the chunks: `indexed` is a claim about the corpus.
        if (sinkCount > 0) {
            lastChunkCount.set(chunks.size());
            lastIndexedAt.set(Instant.now());
        }
        LOG.infof("Platform index: %d chunks across %d sink(s)", chunks.size(), sinkCount);
    }

    public RagStatusDto status() {
        // Truthful self-description: read the LIVE embedding port, never constants — the old
        // hardcoded "ollama" kept reassuring after a rebinding (audit P2). No port (open
        // edition) is answered honestly with "none".
        String provider = embeddingPorts.isUnsatisfied() ? "none" : embeddingPorts.get().name();
        String model    = embeddingPorts.isUnsatisfied() ? "none" : embeddingPorts.get().model();
        var rag = manifestRegistry.statuses().stream()
            .filter(st -> "rag".equals(st.manifest().id())).findFirst();
        // Switched off is not absent: the module is installed and keeps its chunks, so the store is
        // counted whenever the module is there. No module (Open): nothing to count (#1895).
        return new RagStatusDto(
            lastIndexedAt.get() != null,
            lastChunkCount.get(),
            lastIndexedAt.get(),
            provider,
            model,
            rag.map(st -> ModuleManifestRegistry.AI_SWITCHED_OFF.equals(st.inactiveReason())).orElse(false),
            rag.isPresent() ? storedChunks.countVisible() : null
        );
    }

    private synchronized boolean ensureInit(ExtractionSink sink) {
        if (initializedSinks.contains(sink.name())) return true;
        try {
            sink.init();
            initializedSinks.add(sink.name());
            return true;
        } catch (Exception e) {
            LOG.errorf(e, "Sink '%s' failed init — will be skipped this run", sink.name());
            return false;
        }
    }

    // Package-private for tests. PlatformIndexer is @ApplicationScoped so its
    // state persists across test methods; tests call this to reset between cases.
    void resetInitState() {
        initializedSinks.clear();
    }

    @PreDestroy
    void onStop() {
        for (ExtractionSink sink : sinks) {
            if (initializedSinks.contains(sink.name())) {
                try { sink.close(); } catch (Exception _) {}
            }
        }
    }

    private List<ExtractedChunk> chunksFromManifests() {
        List<ExtractedChunk> result = new ArrayList<>();
        // the system corpus tells the chat what this hub OFFERS: active modules only (D2)
        for (ModuleManifest m : manifestRegistry.active()) {
            String displayName = m.displayName() != null
                ? m.displayName().getOrDefault("en", m.id()) : m.id();
            String schema = m.schema() != null ? m.schema() : "";
            List<String> perms = m.permissions() != null
                ? m.permissions().stream().map(ModuleManifest.ManifestPermission::id).toList()
                : List.of();
            List<String> events = m.eventsPublished() != null ? m.eventsPublished() : List.of();
            result.addAll(manifestChunkBuilder.build(m.id(), displayName, schema, perms, events));
        }
        return result;
    }

    private List<ExtractedChunk> chunksFromHooks() {
        List<ExtractedChunk> result = new ArrayList<>();
        // The platform corpus is every tenant's: only a hook that runs for every tenant is described there (#1992).
        for (var h : hookRegistry.allBindings().stream().filter(HookBinding::isGlobal).toList()) {
            String moduleId = h.module() != null ? h.module() : "platform";
            String lifecycle = h.events() != null && !h.events().isEmpty()
                ? h.events().stream().map(Enum::name).collect(Collectors.joining(","))
                : (h.actionPhase() != null ? h.actionPhase().name() : "UNKNOWN");
            String trigger = h.targetClassName() != null ? h.targetClassName()
                : h.action() != null ? h.action() : "";
            result.addAll(hookChunkBuilder.build(h.id(), moduleId, lifecycle, trigger, List.of()));
        }
        return result;
    }

}
