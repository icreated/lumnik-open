package io.lumnik.hub.inbox;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonRawValue;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.ratelimit.RateLimited;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.security.RequiresPermission;
import io.lumnik.common.security.ScopeGrants;
import io.lumnik.hub.api.ApiErrors;
import io.lumnik.hub.api.ScopeGuardedUpsert;
import io.lumnik.hub.inbox.DecisionExplainer.Explained;
import io.lumnik.hub.inbox.DecisionExplainer.Refused;
import io.lumnik.hub.tenant.RequireTenant;
import io.lumnik.hub.tenant.TenantContextFilter;
import io.lumnik.llm.spi.ModelUnavailableException;
import io.quarkus.agroal.DataSource;
import jakarta.inject.Inject;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.jboss.logging.Logger;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The inbox — the human surface over decision.* events (the fruit of declared kind:Process
 * attention rules). A READ of the outbox tail, not a consumer: no cursor. App state at rung 1
 * is a fold over the log: an ack is an {@code annotation.decision.acked} event, never a state
 * row. Tenant-bound, scope-bound for a caller holding {@code scope:*} roles (#1209), and narrowed
 * to the open app's scope when the PWA names it (#2220). History is bounded by the outbox
 * retention purge — the inbox shows what retention keeps.
 */
@Path("/api/inbox")
@Produces(MediaType.APPLICATION_JSON)
@RequiresPermission("lm_user")
public class InboxResource {

    private static final Logger LOG = Logger.getLogger(InboxResource.class);
    @Inject ObjectMapper mapper;   // the Quarkus-managed one: one JSON behavior app-wide
    @Inject DecisionExplainer explainer;

    @Inject
    @DataSource("admin")
    AgroalDataSource adminDs;

    /** {@code evidence} is what a decision cites: a metric's (#2213), a missed delivery's (#2274), a Workflow's
     *  (#2283); absent for any other. */
    public record InboxEntry(long id, String occurredAt, String type, String process, String message,
                             String entity, String entityKey, boolean acked,
                             @JsonInclude(JsonInclude.Include.NON_NULL) @JsonRawValue String evidence) {}

    /**
     * One decision (#2222): the list's entry and the {@code reading} of its evidence's condition — derived when read,
     * never stored, absent when there is none to give.
     */
    public record InboxDetail(@JsonUnwrapped InboxEntry entry,
                              @JsonInclude(JsonInclude.Include.NON_NULL) JsonNode reading) {}

    /**
     * A decision is its scope's (#1209): the scope of the kind:Process ({@code process:<name>}) or
     * kind:Workflow ({@code workflow:<name>}) that raised it, read from the manifest as it stands. So
     * the inbox of a bound caller, or of an app, is the decisions of the sources in its scopes —
     * resolved once per request, then one array test per decision walked. A decision whose manifest
     * is gone is no source's any more: only an unbound user outside an app sees it.
     *
     * <p>A connector's decision ({@code connector:<name>}, #2274) is its tags', by {@code ConnectorScope}'s rule —
     * {@link ScopeGrants#allowsAll}, asked here, not restated in SQL: a bound caller holds every tag, a connector with
     * none is out of their reach; an app's scope keeps the connectors that carry it.
     */
    private static final String SOURCES_IN =
        "SELECT 'process:' || name FROM core.process_manifest WHERE tenant_id = ? AND scope = ANY (?) "
        + "UNION ALL SELECT 'workflow:' || name FROM core.workflow_manifest WHERE tenant_id = ? AND scope = ANY (?)";

    private record Tagged(String name, List<String> tags) {}

    /**
     * The sources of the decisions a caller sees: the open app's scope ({@code appScope}, null outside one) or else
     * the scopes the caller holds. Unbound and outside an app: null, every source.
     */
    private Set<String> sourcesIn(long tenant, String appScope) {
        Set<String> granted = ScopeGrants.granted().orElse(null);
        if (granted == null && appScope == null) return null;
        Set<String> scopes = appScope != null ? Set.of(appScope) : granted;
        Set<String> sources = new HashSet<>(Jdbc.query(adminDs, "InboxResource.sourcesIn", SOURCES_IN, ps -> {
            Array array = ps.getConnection().createArrayOf("text", scopes.toArray());
            ps.setLong(1, tenant);
            ps.setArray(2, array);
            ps.setLong(3, tenant);
            ps.setArray(4, array);
        }, rs -> rs.getString(1)));
        for (Tagged c : Jdbc.query(adminDs, "InboxResource.sourcesIn", "SELECT name, tags FROM connector.connector "
                + "WHERE tenant_id = ?", ps -> ps.setLong(1, tenant),
            rs -> new Tagged(rs.getString(1), List.of((String[]) rs.getArray(2).getArray())))) {
            if (ScopeGrants.allowsAll(c.tags()) && (appScope == null || c.tags().contains(appScope))) {
                sources.add("connector:" + c.name());
            }
        }
        return Set.copyOf(sources);
    }

    /** Appended to a read of {@code d}: binds {@link #sourcesIn}'s answer twice ({@code bindGrants}), null for every source. */
    private static final String IN_SOURCES = "AND (?::text[] IS NULL OR d.source = ANY (?::text[])) ";

    /**
     * {@code process=} and {@code type=} narrow the query, not the page (#1356): filtered after the
     * fact, a page would answer about the tenant's newest N decisions rather than what was asked.
     * {@code process} is what a decision shows as its process — a kind:Process name, or
     * {@code workflow:<name>} for a kind:Workflow's. The scope binding applies either way.
     *
     * <p>{@code scope=} is the open app's (#2220): the pile is that scope's decisions, as the app's other
     * tabs keep to it. Refused like Search's: malformed is a 400, a scope the caller does not hold the
     * uniform 403. Absent, as from {@code lm inbox}, the pile is every scope the caller holds.
     */
    @GET
    public Response list(@QueryParam("limit") @DefaultValue("50") int limit,
                         @QueryParam("all") @DefaultValue("false") boolean all,
                         @Context UriInfo uri) {
        long tenant = RequireTenant.current();
        int lim = Math.min(Math.max(limit, 1), 200);
        MultivaluedMap<String, String> query = uri.getQueryParameters();
        String process = ApiErrors.orBadRequest(() -> ApiErrors.once(query, "process"));
        String type = ApiErrors.orBadRequest(() -> ApiErrors.once(query, "type"));
        String source = process == null ? null : sourceOf(process);
        Set<String> sources = sourcesFor(tenant, query);
        List<InboxEntry> out = Jdbc.query(adminDs, "InboxResource.list", listSql(all),
            ps -> {
                ps.setLong(1, tenant);
                ScopeGuardedUpsert.bindGrants(ps, 2, sources);
                ps.setString(4, source);
                ps.setString(5, source);
                ps.setString(6, type);
                ps.setString(7, type);
                ps.setInt(8, lim);
            },
            this::shape);
        return Response.ok(out).build();
    }

    /**
     * One decision by id (#2222), under the same rule as the list: {@code scope=} is the open app's, ruled alike,
     * and an id outside the caller's tenant, grants or app answers as one that does not exist.
     */
    @GET
    @Path("/{id}")
    public Response detail(@PathParam("id") long id, @Context UriInfo uri) {
        long tenant = RequireTenant.current();
        return find(tenant, sourcesFor(tenant, uri.getQueryParameters()), id)
            .map(e -> Response.ok(new InboxDetail(e, DecisionReading.of(e.evidence()))).build())
            .orElseGet(() -> notInTheInbox(id));
    }

    private static final Set<String> LANGS = Set.of("en", "fr");

    /**
     * One decision put into a sentence or two by the model, on request (#2223): its scope and id answered exactly as the
     * detail's, {@code lang=} {@code en} (the default) or {@code fr}. The sentence, or the reason the check refused it —
     * a refusal is an outcome, never its text; {@code 503} when no model is there (Open, the AI off) or it fails. Nothing
     * is kept, and no transaction is held across the model's call.
     */
    @POST
    @Path("/{id}/explanation")
    @RateLimited("decision-explanation")
    public Response explanation(@PathParam("id") long id, @Context UriInfo uri) {
        long tenant = RequireTenant.current();
        MultivaluedMap<String, String> query = uri.getQueryParameters();
        String asked = ApiErrors.orBadRequest(() -> ApiErrors.once(query, "lang"));
        if (asked != null && !LANGS.contains(asked)) return ApiErrors.badRequest("lang must be en or fr");
        String lang = asked == null ? "en" : asked;
        Optional<InboxEntry> decision = find(tenant, sourcesFor(tenant, query), id);
        if (decision.isEmpty()) return notInTheInbox(id);
        if (!explainer.available()) return ApiErrors.status(503, "no model").build();
        try {
            return switch (explainer.explain(tenant, decision.get(), lang)) {
                case Explained e -> Response.ok(Map.of("text", e.text(), "lang", lang)).build();
                case Refused r -> Response.ok(Map.of("refused", r.reason())).build();
            };
        } catch (ModelUnavailableException e) {
            LOG.warnf("decision %d of tenant %d: no explanation, %s", id, tenant, e.getMessage());
            return ApiErrors.status(503, "model unavailable").build();
        }
    }

    /**
     * The sources a read may walk: the open app's {@code scope=} when it names one (#2220) — malformed a 400, one the
     * caller does not hold the uniform 403, both thrown — else the caller's grants; null for every source.
     */
    private Set<String> sourcesFor(long tenant, MultivaluedMap<String, String> query) {
        String scope = ApiErrors.orBadRequest(() -> ApiErrors.once(query, "scope"));
        if (scope == null) return sourcesIn(tenant, null);
        if (!ScopeGrants.IDENTIFIER.matcher(scope).matches())
            throw new WebApplicationException(ApiErrors.badRequest("scope must be a lowercase identifier"));
        if (!ScopeGrants.allows(scope)) throw new WebApplicationException(ApiErrors.scopeNotGranted());
        return sourcesIn(tenant, scope);
    }

    /**
     * One decision of the tenant among {@code sources} — the detail's read and the ack's check alike. A foreign, an
     * out-of-scope and a nonexistent id are the same empty answer: no cross-tenant, no cross-scope leak.
     */
    private Optional<InboxEntry> find(long tenant, Set<String> sources, long id) {
        return Jdbc.queryOne(adminDs, "InboxResource.find", selectDecisions("EXISTS (" + ackMatch() + ")") + "AND d.id = ?",
            ps -> {
                ps.setLong(1, tenant);
                ScopeGuardedUpsert.bindGrants(ps, 2, sources);
                ps.setLong(4, id);
            },
            this::shape);
    }

    private static Response notInTheInbox(long id) {
        return ApiErrors.notFound("no decision " + id + " in your inbox");
    }

    /**
     * The inbox read (binds: tenant, the caller's sources twice, the source filter twice, the type
     * filter twice, limit) — package-private so its plan can be pinned.
     */
    static String listSql(boolean all) {
        // Default fold: NOT EXISTS already guarantees every returned row is un-acked, so `acked`
        // is a constant false there — skip the redundant per-row EXISTS. Only ?all=true computes it.
        return selectDecisions(all ? "EXISTS (" + ackMatch() + ")" : "false")
             + "AND (?::text IS NULL OR d.source = ?) AND (?::text IS NULL OR d.event_type = ?) "
             + (all ? "" : "AND NOT EXISTS (" + ackMatch() + ") ")
             + "ORDER BY d.id DESC LIMIT ?";
    }

    /** The decisions a read walks (binds: tenant, the sources twice), each with what {@link #shape} reads. */
    private static String selectDecisions(String ackedExpr) {
        // a decision's evidence as the outbox holds it: its text, never re-read (590.00 stays 590.00, #2213);
        // the hub writes it as an object, anything else is a hand-written payload, listed without it
        return "SELECT d.id, d.event_type, d.source, d.entity, d.entity_key, d.payload, d.occurred_at, "
             + "CASE WHEN jsonb_typeof(d.payload->'evidence') = 'object' THEN (d.payload->'evidence')::text END AS evidence, "
             + ackedExpr + " AS acked "
             + "FROM core.event_outbox d WHERE d.tenant_id = ? AND d.event_type LIKE 'decision.%' "
             + IN_SOURCES;
    }

    /**
     * "Acked" is looked up by the key ack() writes: one uq_event_outbox_dedup probe, whose one row then has its type
     * checked, so no other writer's key can ever ack a decision.
     */
    private static String ackMatch() {
        return "SELECT 1 FROM core.event_outbox a WHERE a.tenant_id = d.tenant_id "
             + "AND a.dedup_key = '" + ACK_KEY + "' || d.id AND a.event_type = '" + ACK_TYPE + "'";
    }

    private static final String ACK_TYPE = "annotation.decision.acked";
    private static final String ACK_KEY = "ack:";   // + decision id: the ack's dedup key
    private static final String ACK_SQL =
        "INSERT INTO core.event_outbox "
        + "(tenant_id, event_type, source, entity, entity_key, payload, dedup_key, occurred_at, created_at) "
        + "VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, NOW(), NOW()) "
        + "ON CONFLICT (tenant_id, dedup_key) WHERE dedup_key IS NOT NULL DO NOTHING";

    @POST
    @Path("/{id}/ack")
    public Response ack(@PathParam("id") long id) {
        long tenant = RequireTenant.current();
        Long userId = TenantContextFilter.currentUser();
        String by = userId != null ? String.valueOf(userId) : "unknown";

        // Verify then emit — two autocommit statements, each its own connection (they never
        // shared a transaction). Honest verification: the id must be THIS tenant's decision, in a
        // scope the caller holds, read as the detail reads it.
        Optional<InboxEntry> decision = find(tenant, sourcesIn(tenant, null), id);
        if (decision.isEmpty()) return notInTheInbox(id);

        Jdbc.update(adminDs, "InboxResource.ack", ACK_SQL, ps -> {
            ps.setLong(1, tenant);
            ps.setString(2, ACK_TYPE);
            ps.setString(3, "user:" + by);
            ps.setString(4, decision.get().entity());
            ps.setString(5, decision.get().entityKey());
            ps.setString(6, mapper.writeValueAsString(Map.of("decision_id", id, "by", by)));
            ps.setString(7, ACK_KEY + id);
        });   // 0 rows on re-ack (dedup) — same honest 200 either way
        return Response.ok(Map.of("acked", true)).build();
    }

    /**
     * What a decision shows as its process, and back (#1356): a kind:Process decision's source is
     * {@code process:<name>} and shows the name; a kind:Workflow's is {@code workflow:<name>} and shows
     * as is. One rule, both directions, so the filter matches what the PROCESS column says.
     */
    private static final String PROCESS_SOURCE = "process:";

    private static String processOf(String source) {
        return source != null && source.startsWith(PROCESS_SOURCE) ? source.substring(PROCESS_SOURCE.length()) : source;
    }

    private static String sourceOf(String process) {
        return process.startsWith("workflow:") || process.startsWith("connector:") ? process : PROCESS_SOURCE + process;
    }

    /** Shape one outbox row; a non-object payload degrades to source-derived fallbacks, never a 500. */
    private InboxEntry shape(ResultSet rs) throws SQLException {
        String type = rs.getString("event_type");
        String source = rs.getString("source");
        String process = processOf(source);
        String message = "";
        String payload = rs.getString("payload");
        if (payload != null) {
            try {
                JsonNode n = mapper.readTree(payload);
                // Only a scalar overrides the fallback: asText() on an object/array node returns "",
                // which would silently erase the source-derived process / empty message.
                JsonNode pn = n.get("process");
                // ProcessConsumer writes the same name it puts in the source: the filter still matches.
                if (pn != null && pn.isValueNode()) process = pn.asText();
                JsonNode mn = n.get("message");
                if (mn != null && mn.isValueNode()) message = mn.asText();
            } catch (Exception e) {
                LOG.debugf("inbox: unparseable payload for event %s — using fallbacks", type);
            }
        }
        return new InboxEntry(
            rs.getLong("id"),
            Jdbc.instant(rs, "occurred_at").toString(),
            type, process, message,
            rs.getString("entity"), rs.getString("entity_key"),
            rs.getBoolean("acked"), rs.getString("evidence"));
    }
}
