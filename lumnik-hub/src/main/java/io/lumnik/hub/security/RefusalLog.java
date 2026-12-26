package io.lumnik.hub.security;

import io.lumnik.common.error.Throwables;
import io.quarkus.security.spi.runtime.AuthenticationFailureEvent;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import org.jboss.logging.Logger;
import org.jose4j.jwt.consumer.ErrorCodes;
import org.jose4j.jwt.consumer.InvalidJwtException;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeSet;
import java.util.function.Consumer;

/**
 * The refusals said before any door runs (#2732): the platform gate's, a token the OIDC layer does not take, one without
 * the claims the hub needs, SCIM's. One {@code WARN} each, never a token nor a query string; a path as it came, cut at
 * {@link #PATH} characters, a control character never written.
 *
 * <p>Whoever is refused chooses how often, and nothing before these gates counts them. Past {@link #LINES} in a minute a
 * kind is counted instead, and the count written with its next line; each kind has its own, so a flood without a token
 * never hides the caller who holds one and tries the doors.
 */
@ApplicationScoped
public class RefusalLog {

    private static final Logger LOG = Logger.getLogger(RefusalLog.class);
    private static final int LINES = 120;
    private static final int PATH = 200;
    private static final Duration MINUTE = Duration.ofMinutes(1);

    private final int lines;
    private final Consumer<String> out;
    private final Map<String, Window> windows = new HashMap<>();

    private static final class Window {
        Instant start;
        int written;
        int left;
    }

    public RefusalLog() {
        this(LINES, LOG::warn);
    }

    RefusalLog(int lines, Consumer<String> out) {
        this.lines = lines;
        this.out = out;
    }

    /** The platform gate's: {@code user} is the token's {@code user_id}, null when it has none. */
    public void platform(int status, String method, String target, Long user, Collection<String> roles, String required) {
        write(String.valueOf(status), Instant.now(), "Platform API refused: " + method + " " + path(target) + " status="
            + status + " user=" + (user == null ? "-" : user) + " actual=" + new TreeSet<>(roles) + " required=" + required);
    }

    /**
     * A token refused before any door. Quarkus writes a line of its own for each, with no limit: its category is set to
     * {@code ERROR} in {@code application.properties}, so this one says why.
     */
    void token(@Observes AuthenticationFailureEvent refused) {
        String why = Throwables.causeChain(refused.getAuthenticationFailure()).stream()
            .filter(InvalidJwtException.class::isInstance).map(t -> why((InvalidJwtException) t)).findFirst()
            .orElse("invalid token");
        String door = refused.getEventProperties().get(RoutingContext.class.getName()) instanceof RoutingContext request
            ? request.request().method() + " " + path(request.request().uri()) + " " : "";
        write("token", Instant.now(), "JWT auth rejected: " + door + "status=401 " + why);
    }

    private static String why(InvalidJwtException jwt) {
        if (jwt.hasExpired()) return "expired token";
        if (jwt.hasErrorCode(ErrorCodes.AUDIENCE_INVALID) || jwt.hasErrorCode(ErrorCodes.AUDIENCE_MISSING))
            return "token for another audience";
        if (jwt.hasErrorCode(ErrorCodes.ISSUER_INVALID) || jwt.hasErrorCode(ErrorCodes.ISSUER_MISSING))
            return "token of another issuer";
        return "invalid token";
    }

    /** A token taken, without what the hub reads in it: {@code reason} is the hub's own words. */
    public void claims(String reason) {
        write("claims", Instant.now(), "JWT auth rejected: " + reason);
    }

    public void scim(String method, String path, String reason) {
        write("scim", Instant.now(), "SCIM auth refused: " + method + " " + path(path) + " reason=" + reason);
    }

    /** A target up to its query, never parsed: what a caller sends need not be an address, and is refused all the same. */
    private static String path(String target) {
        int end = 0;
        while (end < target.length() && target.charAt(end) != '?' && target.charAt(end) != '#') end++;
        return end > PATH ? target.substring(0, PATH) + "…" : target.substring(0, end);
    }

    synchronized void write(String kind, Instant at, String line) {
        line = line.replaceAll("\\p{Cntrl}", "?");
        Window w = windows.computeIfAbsent(kind, _ -> new Window());
        if (w.start == null || !at.isBefore(w.start.plus(MINUTE))) {
            if (w.left > 0) out.accept(kind + ": " + w.left + " more refusals since " + w.start + " were not written");
            w.start = at;
            w.written = 0;
            w.left = 0;
        }
        if (w.written++ < lines) out.accept(line);
        else w.left++;
    }
}
