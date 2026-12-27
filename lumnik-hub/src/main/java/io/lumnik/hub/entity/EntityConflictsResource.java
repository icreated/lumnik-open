package io.lumnik.hub.entity;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lumnik.common.security.RequiresPermission;
import io.lumnik.common.security.ScopeGrants;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.tenant.CallerBound;
import io.lumnik.common.text.Text;
import io.lumnik.hub.api.ApiErrors;
import io.lumnik.hub.sql.TemporalText;
import io.lumnik.hub.tenant.RequireTenant;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.narayana.jta.QuarkusTransactionException;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceException;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

import static io.lumnik.hub.sql.SqlIdentifiers.quoteIdent;

/**
 * The aggregated conflict ledger: every fused-entity row with a source conflict or a lookup ambiguity, across
 * all entities the caller may read. Read-only on the default (RLS-enforced) datasource; scope
 * rule identical to the unit read, but the aggregate SKIPS a non-granted entity silently —
 * it shows what you are allowed to see, it never refuses. An entity that could not be read — its compiled view is
 * missing (probed for BEFORE it is queried), broken, or took longer than the statement timeout — is never passed
 * off as one with no conflict (#2745): the aggregate goes on with the others and names it in {@link #NOT_READ}, and a
 * read of that entity alone is a 503. Each entity is read in its OWN short transaction, because a
 * failed statement on Postgres aborts the transaction it runs in (#929). Only that read and its
 * commit are set aside so: any other failure, the probe's included, surfaces, so a database that cannot
 * answer is a 500 and never an empty "no conflicts".
 *
 * <p>Performance posture (spec 2026-08-13, amended): the compiled view's heavy jsonb_agg is
 * already conditional, so the filter is the jsonb-native {@code _conflicts <> '{}'::jsonb}
 * (no per-row text serialization); the remaining global limit is pushed into each per-entity
 * query; a local statement_timeout bounds a scan over a frozen giant.
 */
@CallerBound
@Path("/api/entities/conflicts")
@Produces(MediaType.APPLICATION_JSON)
@RequiresPermission("lm_user")
public class EntityConflictsResource {

  private static final Logger LOG = Logger.getLogger(EntityConflictsResource.class);

  static final int STATEMENT_TIMEOUT_MS = 5000;

  /**
   * The response header that names the entities whose conflicts are unknown, percent-encoded and separated by commas;
   * absent when all were read. A header, because the body is a list of rows and stays one.
   */
  static final String NOT_READ = "X-Lumnik-Not-Read";

  private static final String STATEMENT_CANCELLED = "57014";

  @Inject EntityRegistry registry;
  @Inject EntityManager em;

  @Inject ObjectMapper mapper;   // the Quarkus-managed one: one JSON behavior app-wide

  /**
   * Every readable entity's conflicts, or with {@code entity} only that one's — the whole limit spent on it.
   * A named entity answers like the other entity doors: 404 unknown, the uniform 403 outside the caller's scopes;
   * a blank name ({@code entity=}) names nothing and is a 400.
   */
  @GET
  public Response list(@QueryParam("limit") @DefaultValue("100") int limit, @QueryParam("entity") String entity) {
    if (entity == null) return answer(conflicts(registry.all(RequireTenant.current()), limit));
    if (Text.blank(entity)) return ApiErrors.badRequest("entity must not be blank");
    EntityManifest m = registry.find(RequireTenant.current(), entity);
    if (m == null) return ApiErrors.notFound("entity " + entity + " not found");
    if (!ScopeGrants.allowsAny(m.scopes())) return ApiErrors.scopeNotGranted();
    Conflicts read = conflicts(List.of(m), limit);
    if (!read.unread().isEmpty()) {
      return ApiErrors.status(503, "the conflicts of " + m.name() + " are unknown: " + read.unread().get(m.name())).build();
    }
    return answer(read);
  }

  /** @param unread why each entity of the caller that could not be read was not, by its name */
  private record Conflicts(List<Map<String, Object>> rows, Map<String, String> unread) {}

  private static Response answer(Conflicts read) {
    Response.ResponseBuilder answer = Response.ok(read.rows());
    if (!read.unread().isEmpty()) {
      answer.header(NOT_READ, read.unread().keySet().stream()
          .map(name -> URLEncoder.encode(name, StandardCharsets.UTF_8)).collect(Collectors.joining(",")));
    }
    return answer.build();
  }

  private Conflicts conflicts(List<EntityManifest> entities, int limit) {
    int budget = Math.min(Math.max(limit, 1), 1000);
    List<Map<String, Object>> out = new ArrayList<>();
    Map<String, String> unread = new LinkedHashMap<>();
    for (EntityManifest m : entities) {
      if (out.size() >= budget) break;
      if (!ScopeGrants.allowsAny(m.scopes())) continue; // silent skip BEFORE any DB touch
      AtomicBoolean readDone = new AtomicBoolean();
      try {
        // Its own transaction is also what binds the RLS tenant (SET LOCAL) for this read.
        out.addAll(QuarkusTransaction.requiringNew().call(() -> {
          List<Map<String, Object>> rows = read(m, budget - out.size());
          readDone.set(true);
          return rows;
        }));
      } catch (UnreadableView e) {
        LOG.warnf(e.getCause(), "entity conflicts: '%s' not read — %s", m.name(), e.getMessage());
        unread.put(m.name(), e.getMessage());
      } catch (QuarkusTransactionException e) {
        // QuarkusTransaction rethrows the read's own exceptions as-is but wraps what commit()
        // throws, and also a failed begin or rollback: only a failure after the read completed is
        // this entity's commit.
        if (!readDone.get()) throw e;
        LOG.warnf(e, "entity conflicts: '%s' not read — its commit failed", m.name());
        unread.put(m.name(), UNREADABLE);
      }
    }
    return new Conflicts(out, unread);
  }

  /** One entity's disputed rows, inside the transaction {@link #list(int)} opened for it. */
  private List<Map<String, Object>> read(EntityManifest m, int remaining) {
    if (!viewExists(m.name())) throw new UnreadableView("its view is missing, apply the entity again", null);
    setStatementTimeout();
    try {
      return collect(m, remaining);
    } catch (PersistenceException e) {
      throw new UnreadableView(STATEMENT_CANCELLED.equals(Jdbc.sqlStateOf(e))
          ? "the read took longer than " + STATEMENT_TIMEOUT_MS / 1000 + " s" : UNREADABLE, e);
    }
  }

  private static final String UNREADABLE = "its view cannot be read, the hub's log says why";

  /**
   * This entity's view failed to read (missing, rights revoked, dependency broken, the statement timeout): the
   * one database failure, with its commit, that the aggregate sets aside (#929). Its message is served: it says why in
   * the hub's words. A programming error is not a {@link PersistenceException} and surfaces (#890).
   */
  private static final class UnreadableView extends RuntimeException {
    UnreadableView(String why, PersistenceException cause) {
      super(why, cause);
    }
  }

  /** Bare, unquoted view table name for the {@code information_schema.views} probe — NOT {@link EntityViewCompiler#viewName}, which returns the quoted, schema-qualified form for use in SQL. */
  private static String bareViewName(String entityName) {
    return "v_" + entityName.toLowerCase(Locale.ROOT);
  }

  /** True when the compiled view exists right now, so a missing view is said missing, not unreadable. */
  private boolean viewExists(String entityName) {
    return !em.createNativeQuery(
            "SELECT 1 FROM information_schema.views WHERE table_schema = 'connector' AND table_name = ?1")
        .setParameter(1, bareViewName(entityName))
        .getResultList()
        .isEmpty();
  }

  /** Runs the per-entity fused query; the view is expected to exist (probed by the caller). */
  private List<Map<String, Object>> collect(EntityManifest m, int remaining) {
    // A resolution: entity declares no match: columns; its view groups by the identity it exposes, or, for a
    // row nothing has resolved yet, by its source handle (#928).
    List<String> keys = m.resolution() != null
        ? List.of("coalesce(" + quoteIdent("_entity_id") + "::text, " + quoteIdent("_handle") + ")")
        : m.match().stream().map(c -> quoteIdent(c)).toList();
    StringBuilder sql = new StringBuilder("SELECT ");
    for (String k : keys) sql.append(k).append("::text, ");
    sql.append(quoteIdent("_conflicts")).append("::text FROM ")
       .append(EntityViewCompiler.viewName(m.name()))
       .append(" WHERE ").append(quoteIdent("_conflicts")).append(" <> '{}'::jsonb ORDER BY ")
       .append(String.join(", ", keys));
    List<Map<String, Object>> out = new ArrayList<>();
    for (Object r : em.createNativeQuery(sql.toString()).setMaxResults(remaining).getResultList()) {
      Object[] arr = (Object[]) r; // always >= 2 selected columns (key + _conflicts)
      out.add(row(m.name(), keys.size(), arr));
    }
    return out;
  }

  /** SET LOCAL is transaction-scoped; issued once per entity transaction, and only for an entity actually scanned. */
  private void setStatementTimeout() {
    em.runWithConnection((Connection c) -> {
      Jdbc.update(c, "EntityConflictsResource.setStatementTimeout", "SET LOCAL statement_timeout = " + STATEMENT_TIMEOUT_MS,
          ps -> {});
      // A ledger value of a date column is text written in the session's zone: UTC, as every read (#1325).
      TemporalText.utcSession(c);
    });
  }

  private Map<String, Object> row(String entity, int keyCount, Object[] arr) {
    StringBuilder key = new StringBuilder();
    for (int i = 0; i < keyCount; i++) {
      if (i > 0) key.append('/');
      key.append(arr[i]);
    }
    JsonNode conflicts;
    try {
      conflicts = mapper.readTree((String) arr[keyCount]);
    } catch (Exception e) {
      throw new RuntimeException("EntityConflictsResource: unreadable _conflicts ledger for '" + entity + "': " + e, e);
    }
    List<String> columns = new ArrayList<>();
    conflicts.fieldNames().forEachRemaining(columns::add);
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("entity", entity);
    // A match: key can be null: JSON null, never the text "null". A resolution: key never is (its handle stands in).
    row.put("key", arr[0] == null ? null : key.toString());
    row.put("columns", columns);
    row.put("conflicts", conflicts);
    return row;
  }
}
