package io.lumnik.hub.api;

import io.lumnik.common.error.Throwables;
import io.vertx.core.json.Json;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import org.jboss.logging.Logger;

import java.sql.SQLException;
import java.util.Map;

/**
 * A NUL character in a request is the caller's to correct, on every door (#2747): PostgreSQL stores none, whether in a
 * parameter ({@code 22021}) or escaped in JSON ({@code 22P05}), and its refusal came back as a 500 with an error id.
 *
 * <p>Read where a failure no mapper took becomes that 500, not in an {@code ExceptionMapper}: a mapper answers for every
 * exception of its type, and must then answer the others too. Here any other failure goes on to Quarkus' own handler,
 * its log line, its error id and its body unchanged.
 */
@ApplicationScoped
public class NulCharacterRefusal {

    private static final Logger LOG = Logger.getLogger(NulCharacterRefusal.class);

    /**
     * What PostgreSQL's refusal of a NUL holds, by its SQLSTATE and whatever its language: both states cover other
     * characters too, which are not the caller's.
     */
    private static final Map<String, String> NUL = Map.of("22021", "0x00", "22P05", "\\u0000");

    public static final String REFUSAL = "the request holds a NUL character (\\u0000), which the hub cannot store: remove it";

    void on(@Observes Router router) {
        // before Quarkus' failure handler, which answers every failure and passes none on
        router.route().order(Integer.MIN_VALUE).failureHandler(NulCharacterRefusal::answer);
    }

    private static boolean holdsNul(Throwable failure) {
        return Throwables.causeChain(failure).stream().anyMatch(t -> t instanceof SQLException e && e.getSQLState() != null
            && NUL.containsKey(e.getSQLState()) && String.valueOf(e.getMessage()).contains(NUL.get(e.getSQLState())));
    }

    private static void answer(RoutingContext failed) {
        if (failed.response().ended() || !holdsNul(failed.failure())) {
            failed.next();
            return;
        }
        LOG.infof("%s %s refused: a NUL character", failed.request().method(), failed.normalizedPath().replace("\0", "\\0"));
        failed.response().setStatusCode(400).putHeader("Content-Type", "application/json")
            .end(Json.encode(ApiErrors.error(REFUSAL)));
    }
}
