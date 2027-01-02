package io.lumnik.hub.health;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.lumnik.common.tenant.CallerBound;
import io.lumnik.hub.ask.ReadonlyHardening;
import io.lumnik.hub.entity.StoredViewUpgrade;
import io.lumnik.hub.manifest.ModuleStatus;
import io.lumnik.hub.manifest.ModuleManifestRegistry;
import io.lumnik.hub.search.SearchCapability;
import io.lumnik.hub.search.SearchGate;
import io.lumnik.hub.security.StoredKeys;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;

import org.jboss.logging.Logger;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.IntSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;

@CallerBound
@Path("/api/platform/health")
@Produces(MediaType.APPLICATION_JSON)
public class PlatformHealthResource {

    private static final Logger LOG = Logger.getLogger(PlatformHealthResource.class);

    @Inject ModuleManifestRegistry registry;
    @Inject SearchGate searchGate;
    @Inject ReadonlyHardening hardening;
    @Inject StoredKeys keys;
    @Inject StoredViewUpgrade views;

    @GET
    public HealthResponse get() {
        List<ModuleStatus> statuses = registry.statuses();
        Map<String, ModuleHealth> modules = statuses.stream()
            .collect(Collectors.toMap(s -> s.manifest().id(), PlatformHealthResource::health));
        ModuleStatus rag = statuses.stream().filter(s -> "rag".equals(s.manifest().id())).findFirst().orElse(null);
        return new HealthResponse("ok", modules, searchHealth(), ask(rag, hardening::stillOpen), keys(keys.wrong()), views(views::left));
    }

    /** #2890: the views an earlier hub compiled and this one has not yet: read past row-level security, they give every tenant. */
    static ViewsHealth views(IntSupplier asked) {
        try {
            int left = asked.getAsInt();
            return left == 0 ? new ViewsHealth("ok", null) : new ViewsHealth("pending", left);
        } catch (RuntimeException e) {   // the rest of the health still answers
            LOG.warn("the views left to compile again could not be counted", e);
            return new ViewsHealth("unknown", null);
        }
    }

    /** #2884: the keys that are not the ones the hub's data was stored with, by their environment names. */
    static KeysHealth keys(Optional<List<String>> wrong) {
        return wrong.map(keys -> keys.isEmpty() ? new KeysHealth("ok", null) : new KeysHealth("wrong", keys))
            .orElse(new KeysHealth("unknown", null));
    }

    /**
     * #1987: analytic Ask rides the rag module, so absence and an operator's switch come first, as for Search; then it is
     * switched off while the readonly role holds a privilege it must not. The hub itself stays "ok" and readiness is not
     * touched — ingestion, views and the rest still serve. Which privileges stays in the log.
     */
    static AskHealth ask(ModuleStatus rag, Supplier<List<String>> stillOpen) {
        if (rag == null) return new AskHealth("not_installed", null);
        if (!rag.active()) return new AskHealth("inactive", rag.inactiveReason());
        List<String> open = stillOpen.get();
        if (open.isEmpty()) return new AskHealth("ok", null);
        // a check that could not run (pool, password, network) is not a privilege to revoke
        return new AskHealth("inactive", ReadonlyHardening.CHECK_FAILED.equals(open)
            ? "readonly-role-check-failed" : "readonly-role-not-hardened");
    }

    /** Every installed module is listed; an inactive one says so and why (D3). */
    static ModuleHealth health(ModuleStatus s) {
        return new ModuleHealth(s.active() ? "ok" : "inactive", s.manifest().version(), s.inactiveReason());
    }

    /** #703's own health scope (design doc §5): a Search outage never affects root readiness — the
     *  entire point of this field existing separately from `platform`. */
    private SearchHealth searchHealth() {
        SearchCapability cap = searchGate.capability();
        return switch (cap.state()) {
            case AVAILABLE -> new SearchHealth("ok", false, null);
            case UNAVAILABLE -> new SearchHealth("not_installed", false, null);
            case DEGRADED -> new SearchHealth("degraded", false, cap.reason());
        };
    }

    public record HealthResponse(String platform, Map<String, ModuleHealth> modules, SearchHealth search, AskHealth ask,
                                 KeysHealth keys, ViewsHealth views) {}

    public record ViewsHealth(String status, @JsonInclude(JsonInclude.Include.NON_NULL) Integer left) {}

    public record KeysHealth(String status, @JsonInclude(JsonInclude.Include.NON_NULL) List<String> wrong) {}

    public record ModuleHealth(String status, String version,
                               @JsonInclude(JsonInclude.Include.NON_NULL) String reason) {}

    public record SearchHealth(String status, boolean affectsReadiness, String error) {}

    public record AskHealth(String status, @JsonInclude(JsonInclude.Include.NON_NULL) String reason) {}
}
