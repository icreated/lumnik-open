package io.lumnik.hub.api.event;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.security.TenantWide;
import io.lumnik.common.tenant.CallerBound;
import io.lumnik.hub.event.EventPatterns;
import io.lumnik.hub.event.EventOutboxRow;
import io.lumnik.hub.event.EventOutboxRow.Position;
import io.lumnik.hub.tenant.RequireTenant;
import io.quarkus.agroal.DataSource;
import io.quarkus.security.identity.SecurityIdentity;
import io.smallrye.common.annotation.Blocking;
import io.smallrye.mutiny.Multi;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.sse.OutboundSseEvent;
import jakarta.ws.rs.sse.Sse;
import org.eclipse.microprofile.jwt.JsonWebToken;
import org.jboss.logging.Logger;
import org.jboss.resteasy.reactive.RestStreamElementType;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * SSE endpoint that polls core.event_outbox and streams matching events to the TUI or other SSE
 * consumers. It reads on the admin datasource (BYPASSRLS) — so the query itself must scope by
 * tenant, exactly as its sibling {@code InboxResource} does on the same datasource. The caller's
 * tenant is resolved ONCE on the request thread ({@link RequireTenant#current()}) and bound into
 * every poll: the tick loop runs on worker threads where no tenant is bound, so it could not resolve
 * it itself.
 *
 * <p>Deliberately tenant-scoped. A cross-tenant, whole-deployment stream is a legitimate future
 * operator capability, but it is the {@code lm_superadmin} shape — the role this product reserves
 * for cross-tenant reads ({@code TenantListResource}). When that is wanted, add a variant gated
 * {@code @RequiresPermission("lm_superadmin")} that passes a cross-tenant marker to {@link
 * #fetchSince}; do NOT widen this per-tenant door, which every {@code lm_integrator} can reach.
 *
 * <p>{@link TenantWide}: the stream carries every scope's events — what a webhook receives, pulled
 * instead of pushed — so a caller bound to a scope is refused it, as the subscriptions are (#1207).
 *
 * <p>One stream is one request, judged once: it ends with the caller's token, and after {@link #LIFE} at the latest,
 * whatever the token's own life (#2736). The next one is judged again: an archived account is refused, and a role taken
 * away is seen as soon as the token says so. Each event carries its position as its {@code id}, and one is sent alone at the start
 * and past events the topics leave out: a client that gives
 * the last back ({@code Last-Event-ID}, as a browser does by itself) misses nothing of the time between.
 *
 * Path: GET /api/platform/events/stream?topic=connector.run.*
 */
@TenantWide
@CallerBound
@Path("/api/platform/events/stream")
public class EventStreamResource {

  private static final Logger LOG = Logger.getLogger(EventStreamResource.class);

  /** The longest one stream lives: the bundled realm's token, for an IdP whose tokens live hours. */
  static final Duration LIFE = Duration.ofMinutes(5);

  /**
   * The largest payload sent, in bytes. An event is one line, its payload a JSON text inside JSON, so up to twice as long:
   * under the 1 MiB {@code lm} reads of an event ({@code maxSSEData}). A larger one is said by its size, never left to end
   * the client's stream: it would ask for the same event again, for ever (#2769 review).
   */
  static final int PAYLOAD = 500_000;

  private static final Pattern POSITION = Pattern.compile("(\\d{1,18})-(\\d{1,18})");

  @Inject
  @DataSource("admin")
  AgroalDataSource dataSource;

  @Inject
  SecurityIdentity identity;

  @GET
  @Blocking
  @Produces(MediaType.SERVER_SENT_EVENTS)
  @RestStreamElementType(MediaType.APPLICATION_JSON)
  public Multi<OutboundSseEvent> stream(@QueryParam("topic") List<String> topics,
      @HeaderParam("Last-Event-ID") String lastEventId, @Context Sse sse) {
    List<Pattern> patterns = (topics == null ? List.<String>of() : topics).stream()
        .map(EventStreamResource::topicToPattern)
        .toList();
    // Resolve on the REQUEST thread: the tick lambda below runs on worker threads where no tenant
    // is bound, so it cannot resolve it itself. (Why the predicate is the isolation —
    // BYPASSRLS datasource — is on fetchSince, next to the WHERE.)
    long tenant = RequireTenant.current();
    // Carry on from the position the client gives back. Without one, start at the horizon (#1570), resolved eagerly here on
    // the request thread so an event settling before the first tick is still delivered: what was decided before is
    // history, what is still settling is shown when it settles — a few events committed a moment earlier may show with it.
    // A null start (UNINITIALISED) means the horizon could not be read: never ORIGIN by itself, which would replay the
    // tenant's whole history to a live client.
    Position start = position(lastEventId).orElseGet(this::startingPoint);
    AtomicReference<Position> cursor = new AtomicReference<>(start);
    Multi<OutboundSseEvent> from = start == null ? Multi.createFrom().empty() : Multi.createFrom().item(at(sse, start));

    Multi<OutboundSseEvent> live = Multi.createFrom().ticks().every(Duration.ofSeconds(1))
        .onOverflow().drop()
        .flatMap(tick -> {
          Position since = cursor.get();
          if (since == null) {
            // Eager resolve failed (transient DB error): retry it, still tailing from "now", never
            // from the origin. Emit nothing until it succeeds, then the next tick tails from there.
            cursor.set(startingPoint());
            return Multi.createFrom().empty();
          }
          Poll poll = fetchSince(tenant, since, patterns);
          cursor.set(poll.cursor());
          List<OutboundSseEvent> out = new ArrayList<>();
          for (Shown e : poll.events()) out.add(sse.newEventBuilder().id(id(e.at()))
              .mediaType(MediaType.APPLICATION_JSON_TYPE).data(Map.class, e.body()).build());
          // read further than what was shown, the topics leaving the rest out: said too, or each stream would start over
          // from the last match, further behind each time
          Position shown = poll.events().isEmpty() ? since : poll.events().getLast().at();
          if (!poll.cursor().equals(shown)) out.add(at(sse, poll.cursor()));
          return Multi.createFrom().iterable(out);
        });
    return Multi.createBy().concatenating().streams(from, live).select().first(life());
  }

  /** What is left of the caller's token, {@link #LIFE} at most; never none, which would end nothing. */
  private Duration life() {
    long expires = identity.getPrincipal() instanceof JsonWebToken token ? token.getExpirationTime() : 0;
    if (expires <= 0) return LIFE;   // dev-bypass: no token
    Duration left = Duration.between(Instant.now(), Instant.ofEpochSecond(expires));
    if (left.compareTo(LIFE) > 0) return LIFE;
    return left.isPositive() ? left : Duration.ofMillis(1);
  }

  /** A position alone, no event with it. */
  private static OutboundSseEvent at(Sse sse, Position p) {
    return sse.newEventBuilder().id(id(p)).comment("at").build();
  }

  private static String id(Position p) {
    return p.xact() + "-" + p.id();
  }

  /** A position this door gave; empty for any other text, and the stream then starts from now. */
  private Optional<Position> position(String lastEventId) {
    if (lastEventId == null) return Optional.empty();
    Matcher m = POSITION.matcher(lastEventId.strip());
    if (!m.matches()) return Optional.empty();
    Position asked = new Position(Long.parseLong(m.group(1)), Long.parseLong(m.group(2)));
    return ofThisCluster(asked) ? Optional.of(asked) : Optional.empty();
  }

  /**
   * Whether this cluster may have given the position: one past the next transaction was given by another, whose dump was
   * restored here (#2277), and nothing would ever come after it. Equal is the horizon of an idle cluster. Unread, it is
   * taken: the polls that follow fail too, and hold it.
   */
  private boolean ofThisCluster(Position asked) {
    try {
      return Jdbc.exists(dataSource, "EventStreamResource.position", "SELECT 1 WHERE ? <= " + EventOutboxRow.NEXT_XACT,
          ps -> ps.setLong(1, asked.xact()));
    } catch (RuntimeException e) {
      LOG.debugf(e, "event stream: could not judge the position asked");
      return true;
    }
  }

  /** One event shown, at its position. */
  private record Shown(Position at, Map<String, Object> body) {}

  /** A poll's matching events and the cursor to resume from — the last row actually scanned. */
  private record Poll(List<Shown> events, Position cursor) {}

  /**
   * Compile a client-supplied topic glob to an anchored regex. Only {@code *} is a wildcard; every
   * other character — including regex metacharacters like {@code [ ( \ +} an integrator can put in a
   * {@code ?topic=} query — is matched literally. The old {@code replace(".","\\.")} escaped only the
   * dot, so any other metacharacter reached {@code Pattern.compile} and a malformed topic threw a
   * {@code PatternSyntaxException} (a client-triggerable 500) or matched unintendedly. Splitting on
   * {@code *} and {@link Pattern#quote quoting} each literal segment cannot throw.
   */
  static Pattern topicToPattern(String topic) {
    String[] parts = topic.split("\\*", -1);   // -1 keeps trailing empties, so `a*` and `*` work
    StringBuilder regex = new StringBuilder("^");
    for (int i = 0; i < parts.length; i++) {
      if (i > 0) regex.append(".*");           // the `*` that separated parts[i-1] from parts[i]
      if (!parts[i].isEmpty()) regex.append(Pattern.quote(parts[i]));
    }
    return Pattern.compile(regex.append("$").toString());
  }

  /**
   * The live tail's starting point — every transaction below the horizon is decided — or {@code null}
   * if it could not be resolved. The caller treats null as UNINITIALISED and retries; it must NOT be
   * {@link Position#ORIGIN}, which would replay the tenant's whole history to a live subscriber.
   */
  private Position startingPoint() {
    try {
      return Jdbc.queryOne(dataSource, "EventStreamResource.startingPoint", EventOutboxRow.HORIZON,
              ps -> {}, rs -> new Position(rs.getLong(1), 0)).orElse(null);
    } catch (RuntimeException e) {
      // Could not resolve a starting point — return the UNINITIALISED sentinel so the loop retries and
      // keeps tailing from "now", rather than starting from the origin (a full replay) or crashing the
      // subscription. (Jdbc.queryOne rethrows SQL failures as runtime.)
      LOG.debugf(e, "event stream: could not resolve its starting point, will retry next tick");
      return null;
    }
  }

  private Poll fetchSince(long tenant, Position since, List<Pattern> patterns) {
    List<Shown> out = new ArrayList<>();
    // event_outbox schema (V24, V85): id, tenant_id, org_id, event_type, source, entity, entity_key,
    // payload, dedup_key, occurred_at, created_at, xact_id. Never a wall-clock cursor: created_at is
    // the TRANSACTION time (now()), so a whole transaction's rows share it and a cursor that reached
    // that instant would skip the tied siblings forever. tenant_id FIRST: this runs on the admin
    // (BYPASSRLS) datasource, so the predicate — not RLS — is what isolates tenants.
    //
    // id is assigned at INSERT but a row becomes visible at COMMIT, so a long transaction can commit a
    // lower id after a higher one: an id cursor moved past it and the tail never showed it (#1570). The
    // cursor is now (xact_id, id), the order the durable consumers read too, and a poll reads only
    // what is decided (EventOutboxRow.DECIDED) — rides V85's (tenant_id, xact_id, id) index.
    String sql = "SELECT id, xact_id, event_type, created_at, octet_length(payload::text) AS size, " +
                 "CASE WHEN octet_length(payload::text) <= " + PAYLOAD + " THEN payload::text END AS payload " +
                 "FROM core.event_outbox " +
                 "WHERE tenant_id = ? AND " + EventOutboxRow.DECIDED + " AND (xact_id, id) > (?, ?) " +
                 "ORDER BY xact_id, id LIMIT 500";
    Position last = since;
    try (Connection c = dataSource.getConnection();
         PreparedStatement ps = c.prepareStatement(sql)) {
      ps.setLong(1, tenant);
      ps.setLong(2, since.xact());
      ps.setLong(3, since.id());
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          last = new Position(rs.getLong("xact_id"), rs.getLong("id"));  // advance over EVERY scanned row
          String eventType = rs.getString("event_type");
          if (eventType.equals(EventPatterns.INTERNAL)
              || !patterns.isEmpty() && patterns.stream().noneMatch(p -> p.matcher(eventType).matches())) {
            continue;
          }
          String payload = rs.getString("payload");
          Map<String, Object> body = new LinkedHashMap<>();
          body.put("topic", eventType);
          body.put("payload", payload == null ? "{}" : payload);
          if (payload == null) body.put("payloadOmitted", rs.getLong("size"));
          body.put("capturedAt", Jdbc.instant(rs, "created_at").toString());
          out.add(new Shown(last, body));
        }
      }
    } catch (SQLException e) {
      // Transient DB error — return an empty batch and DON'T advance the cursor, so the next tick
      // retries the same window. Logged at debug so a persistent failure is diagnosable without
      // spamming a line every second, and without crashing the stream.
      LOG.debugf(e, "event stream: poll failed for tenant %d, empty batch (cursor held at %s)", tenant, since);
      return new Poll(List.of(), since);
    }
    return new Poll(out, last);
  }
}
