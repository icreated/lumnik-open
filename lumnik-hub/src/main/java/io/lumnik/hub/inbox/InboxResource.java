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
import io.lumnik.common.tenant.CallerBound;
import io.lumnik.extraction.spi.ask.DataAsOfHeldBy;
import io.lumnik.hub.api.ApiErrors;
import io.lumnik.hub.api.ScopeGuardedUpsert;
import io.lumnik.hub.event.DecisionOutbox;
import io.lumnik.hub.inbox.DecisionExplainer.Explained;
import io.lumnik.hub.inbox.DecisionExplainer.Refused;
import io.lumnik.hub.metric.HeldByNames;
import io.lumnik.hub.process.MetricDecisionEvidence;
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

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The inbox — the human surface over decision.* events (the fruit of declared kind:Process
 * attention rules). A READ of the outbox tail, not a consumer: no cursor. App state at rung 1
 * is a fold over the log: an ack is an {@code annotation.decision.acked} event, never a state
 * row. Tenant-bound, scope-bound for a caller holding {@code scope:*} roles (#1209), and narrowed
 * to the open app's scope when the PWA names it (#2220). An open decision stays until acked;
 * an acked one goes one outbox retention after its ack (#2294).
 */
@CallerBound
@Path("/api/inbox")
@Produces(MediaType.APPLICATION_JSON)
@RequiresPermission("lm_user")
public class InboxResource {

    private static final Logger LOG = Logger.getLogger(InboxResource.class);
    @Inject ObjectMapper mapper;   // the Quarkus-managed one: one JSON behavior app-wide
    @Inject DecisionExplainer explainer;
    @Inject HeldByNames heldByNames;

    @Inject
    @DataSource("admin")
    AgroalDataSource adminDs;

    /** {@code evidence} is what a decision cites: a metric's (#2213), a missed delivery's (#2274), a Workflow's
     *  (#2283); absent for any other. {@code band} is the band a band-table Process's decision entered
     *  (#2301), as its payload wrote it; absent for any other. */
    public record InboxEntry(long id, String occurredAt, String type, String process, String message,
                             String entity, String entityKey, boolean acked,
                             @JsonInclude(JsonInclude.Include.NON_NULL) @JsonRawValue String evidence,
                             @JsonInclude(JsonInclude.Include.NON_NULL) @JsonRawValue String band) {}

    /**
     * One decision (#2222): the list's entry and the {@code reading} of its evidence's condition — derived when read,
     * never stored, absent when there is none to give. {@code explainable} (#2327) is the one rule of whether the model
     * can be asked about it — an entry's condition, a descent's band — which {@code lm} and the app read rather than
     * guess; always there, true or false. {@code dataAsOfHeldBy} (#2400) names the source holding the date of the metric
     * result it cites — frozen in its evidence as ids at emission, named now — for a caller who may read that source;
     * absent otherwise. Never a name in the payload: the decision is read by people of other scopes.
     */
    public record InboxDetail(@JsonUnwrapped InboxEntry entry,
                              @JsonInclude(JsonInclude.Include.NON_NULL) JsonNode reading,
                              boolean explainable,
                              @JsonInclude(JsonInclude.Include.NON_NULL) DataAsOfHeldBy dataAsOfHeldBy) {}

    /**
     * Who sees a decision (#1209, #2294): the scopes it was born with, {@code visible_scopes}, which its emitter wrote
     * from its source as it stood — a Process's or a Workflow's scope, a connector's tags. Never today's manifests: a
     * source re-scoped, retagged or deleted takes none of its decisions along.
     *
     * <p>One rule, {@link ScopeGrants#allowsAll}'s: a bound caller ({@code grants}) sees a decision whose scopes are
     * non-empty and all held; an unbound one ({@code grants} null) sees every decision of its tenant. The open app's
     * scope ({@code appScope}, null outside one) keeps the decisions born in it. {@code {}} is scopeless: out of a
     * bound caller's and an app's reach.
     *
     * <p>Each case is its own text: an unbound read tests no scope, a bound one tests its grants, an app its scope. One
     * text for all ({@code ? IS NULL OR …}) would end up with one generic plan, which cannot use
     * idx_event_outbox_decision_scopes, since it must also hold for NULL.
     */
    record Visibility(Set<String> grants, String appScope) {

        /**
         * Appended to a read of {@code d}; {@link #bind} fills its parameters. Both tests are ones
         * idx_event_outbox_decision_scopes (V132) answers, so a scope's few decisions are found without walking the
         * others': {@code &&} keeps the decisions sharing a scope with the grants, {@code <@} then keeps those whose
         * every scope is held. Overlapping is never empty: together they are {@code allowsAll}'s rule.
         */
        String sql() {
            return (grants == null ? "" : "AND d.visible_scopes && ?::text[] AND d.visible_scopes <@ ?::text[] ")
                + (appScope == null ? "" : "AND d.visible_scopes @> ARRAY[?::text] ");
        }

        /** Binds {@link #sql}'s parameters from {@code first}; returns the next parameter's index. */
        int bind(PreparedStatement ps, int first) throws SQLException {
            int at = first;
            if (grants != null) {
                ScopeGuardedUpsert.bindGrants(ps, at, grants);
                at += 2;
            }
            if (appScope != null) ps.setString(at++, appScope);
            return at;
        }
    }

    /** What the caller sees: the scopes it holds (null when unbound), narrowed to the open app's when it names one. */
    private static Visibility visibility(String appScope) {
        return new Visibility(ScopeGrants.granted().orElse(null), appScope);
    }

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
        Visibility seen = visibilityFor(query);
        List<InboxEntry> out = Jdbc.query(adminDs, "InboxResource.list", listSql(all, seen),
            ps -> {
                ps.setLong(1, tenant);
                int at = seen.bind(ps, 2);
                ps.setString(at, source);
                ps.setString(at + 1, source);
                ps.setString(at + 2, type);
                ps.setString(at + 3, type);
                ps.setInt(at + 4, lim);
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
        return find(tenant, visibilityFor(uri.getQueryParameters()), id)
            .map(e -> Response.ok(inDetail(tenant, e)).build())
            .orElseGet(() -> notInTheInbox(id));
    }

    /** The entry's detail: its evidence read once, for the reading, the flag and the source of its date. */
    private InboxDetail inDetail(long tenant, InboxEntry e) {
        JsonNode evidence = DecisionReading.tree(e.evidence());
        return new InboxDetail(e, evidence == null ? null : DecisionReading.of(evidence), explainable(e, evidence),
            heldBy(tenant, evidence));
    }

    /**
     * The source holding the date of the data a decision cites, as its evidence froze it at emission (ids only): the
     * result's on a metric decision ({@code evidence.metric.as_of_held_by}), the row's on a decision about a row
     * ({@code evidence.row}, #2411). Named now as the caller may be told it; null for a decision citing none, one from
     * before, or one of another shape.
     */
    private DataAsOfHeldBy heldBy(long tenant, JsonNode evidence) {
        if (evidence == null) return null;
        JsonNode dated = evidence.path("metric").isObject() ? evidence.get("metric") : evidence.path("row");
        if (!dated.path("as_of").isTextual()) return null;
        return heldByNames.shown(tenant, HeldByNames.parse(dated.get(MetricDecisionEvidence.HELD_BY)));
    }

    /** The flag never fails the detail: whatever goes wrong reading it, the decision is not offered an explanation. */
    private static boolean explainable(InboxEntry e, JsonNode evidence) {
        try {
            return ExplanationCheck.explainable(evidence, e.band());
        } catch (RuntimeException ex) {
            LOG.debugf(ex, "decision %d: explainable read as false", e.id());
            return false;
        }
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
        Optional<InboxEntry> decision = find(tenant, visibilityFor(query), id);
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
     * What a read may see: narrowed to the open app's {@code scope=} when it names one (#2220) — malformed a 400, one
     * the caller does not hold the uniform 403, both thrown.
     */
    private static Visibility visibilityFor(MultivaluedMap<String, String> query) {
        String scope = ApiErrors.orBadRequest(() -> ApiErrors.once(query, "scope"));
        if (scope == null) return visibility(null);
        if (!ScopeGrants.IDENTIFIER.matcher(scope).matches())
            throw new WebApplicationException(ApiErrors.badRequest("scope must be a lowercase identifier"));
        if (!ScopeGrants.allows(scope)) throw new WebApplicationException(ApiErrors.scopeNotGranted());
        return visibility(scope);
    }

    /**
     * One decision of the tenant the caller sees — the detail's read and the ack's check alike. A foreign, an
     * out-of-scope and a nonexistent id are the same empty answer: no cross-tenant, no cross-scope leak.
     */
    private Optional<InboxEntry> find(long tenant, Visibility seen, long id) {
        return Jdbc.queryOne(adminDs, "InboxResource.find",
            selectDecisions("EXISTS (" + DecisionOutbox.ackMatch("d") + ")", seen) + "AND d.id = ?",
            ps -> {
                ps.setLong(1, tenant);
                ps.setLong(seen.bind(ps, 2), id);
            },
            this::shape);
    }

    private static Response notInTheInbox(long id) {
        return ApiErrors.notFound("no decision " + id + " in your inbox");
    }

    /**
     * The inbox read (binds: tenant, then {@code seen}'s, the source filter twice, the type filter twice, limit) —
     * package-private so its plan can be pinned.
     */
    static String listSql(boolean all, Visibility seen) {
        // Default fold: NOT EXISTS already guarantees every returned row is un-acked, so `acked`
        // is a constant false there — skip the redundant per-row EXISTS. Only ?all=true computes it.
        return selectDecisions(all ? "EXISTS (" + DecisionOutbox.ackMatch("d") + ")" : "false", seen)
             + "AND (?::text IS NULL OR d.source = ?) AND (?::text IS NULL OR d.event_type = ?) "
             + (all ? "" : "AND NOT EXISTS (" + DecisionOutbox.ackMatch("d") + ") ")
             + "ORDER BY d.id DESC LIMIT ?";
    }

    /** The decisions a read walks (binds: tenant, then {@code seen}'s), each with what {@link #shape} reads. */
    private static String selectDecisions(String ackedExpr, Visibility seen) {
        // a decision's evidence as the outbox holds it: its text, never re-read (590.00 stays 590.00, #2213);
        // the hub writes it as an object, anything else is a hand-written payload, listed without it
        return "SELECT d.id, d.event_type, d.source, d.entity, d.entity_key, d.payload, d.occurred_at, "
             + "CASE WHEN jsonb_typeof(d.payload->'evidence') = 'object' THEN (d.payload->'evidence')::text END AS evidence, "
             + "CASE WHEN jsonb_typeof(d.payload->'band') = 'object' THEN (d.payload->'band')::text END AS band, "
             + ackedExpr + " AS acked "
             + "FROM core.event_outbox d WHERE d.tenant_id = ? AND d.event_type LIKE '" + DecisionOutbox.DECISION_PREFIX + "%' "
             + seen.sql();
    }

    @POST
    @Path("/{id}/ack")
    public Response ack(@PathParam("id") long id) {
        long tenant = RequireTenant.current();
        Long userId = TenantContextFilter.currentUser();
        String by = userId != null ? String.valueOf(userId) : "unknown";

        // Verify then emit — two autocommit statements, each its own connection (they never
        // shared a transaction). Honest verification: the id must be THIS tenant's decision, born in
        // scopes the caller holds, read as the detail reads it — the app's scope aside.
        Optional<InboxEntry> decision = find(tenant, visibility(null), id);
        if (decision.isEmpty()) return notInTheInbox(id);

        // 0 rows on re-ack (dedup) — same honest 200 either way
        DecisionOutbox.ack(adminDs, tenant, id, by, decision.get().entity(), decision.get().entityKey());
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
            rs.getBoolean("acked"), rs.getString("evidence"), rs.getString("band"));
    }
}
