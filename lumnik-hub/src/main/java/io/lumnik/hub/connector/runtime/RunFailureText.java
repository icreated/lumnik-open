package io.lumnik.hub.connector.runtime;

import io.lumnik.common.error.Throwables;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.text.Text;
import io.lumnik.hub.connector.exceptions.AuthoredRunFailure;
import io.lumnik.hub.connector.exceptions.ConnectorException;
import io.lumnik.hub.connector.mapping.MappingValidationException;
import io.lumnik.hub.connector.rest.OutboundFailure;
import io.lumnik.hub.connector.rest.auth.AuthConfigException;
import io.lumnik.hub.connector.transport.s3.S3Failure;
import io.lumnik.hub.sql.SqlFailureText;
import software.amazon.awssdk.core.exception.SdkException;

import java.io.InterruptedIOException;
import java.nio.channels.ClosedByInterruptException;
import java.sql.SQLException;
import java.util.List;

/**
 * The sentence a failed connector run serves (#2683), the exports' contract ({@code ExportFailureText}) — fail-closed:
 * <ol>
 *   <li>an interrupt anywhere in the chain — a cancel, or the hub shutting down — is {@link #INTERRUPTED}: no hub
 *       defect (#2688);</li>
 *   <li>an {@link AuthoredRunFailure} anywhere in the chain, as written — a code label in it given to the log
 *       ({@link Jdbc#forReader}, #2262);</li>
 *   <li>a {@link SQLException} in the chain: the database's structural sentence kept, its row values withheld (#1648),
 *       behind the words of the outermost family above it — a writer's context — and no other link's: a SQL cause
 *       does not make a stranger's message the hub's (review of #2689);</li>
 *   <li>a link of the hub's typed refusals ({@link #FAMILIES}), as the hub wrote it — {@link SqlFailureText#ownMessage}
 *       on it — with the words of the family nearest the root beneath it, which often knows why: never a library's
 *       text;</li>
 *   <li>an AWS SDK failure: a service's answer in its status and S3 error code, a client failure by its kind
 *       ({@link S3Failure});</li>
 *   <li>anything else, the generic sentence: a library's message can quote a value, a host, a key — the whole exception
 *       stays in the hub's log and the run's {@code error_stack}, which no API returns.</li>
 * </ol>
 * The order matters: an authored failure may hold a SQLException beneath it (the row-event gate's), and a family wraps
 * every SQL failure a writer labels ({@code Jdbc.failureText}). Read on failure paths only: a failed chunk, the engine's
 * defect net, an unknown connector type, a fan-out's aggregate.
 */
public final class RunFailureText {

    /**
     * The hub's typed refusals, whose words are the hub's own: {@code RunFailureFamilyWordsTest} reads the source so a
     * family is never built with a caught exception's text.
     */
    public static final List<Class<? extends RuntimeException>> FAMILIES =
        List.of(ConnectorException.class, MappingValidationException.class, AuthConfigException.class);

    /** What a run says when its worker was interrupted mid-chunk: a cancel, or the hub shutting down — no hub defect. */
    public static final String INTERRUPTED = "the run's worker was interrupted: a cancel, or the hub shutting down";

    private RunFailureText() {}

    public static String of(Throwable failure) {
        List<Throwable> chain = Throwables.causeChain(failure);
        if (interrupted(chain)) return INTERRUPTED;
        for (Throwable t : chain) {
            if (t instanceof AuthoredRunFailure && Text.present(t.getMessage())) return Jdbc.forReader(t.getMessage());
        }
        for (Throwable t : chain) {
            if (t instanceof SQLException) return sqlSentence(chain);
        }
        for (int i = 0; i < chain.size(); i++) {
            String own = familyWords(chain.get(i));
            if (own == null) continue;
            String why = deepestFamilyWords(chain.subList(i + 1, chain.size()));
            return why == null || own.contains(why) ? own : own + " — " + why;
        }
        for (Throwable t : chain) {
            if (t instanceof SdkException aws) return "S3 failed: " + S3Failure.describe(aws);
        }
        return Jdbc.INTERNAL_STEP;
    }

    /**
     * An interrupt anywhere in {@code failure}'s chain — the JDK's, NIO's, or an I/O library's own kind of it, which may
     * have absorbed the thread's flag — never a timeout: the JDK files a socket's under InterruptedIOException, and the
     * S3 client's HTTP library a connect's (#2853).
     */
    public static boolean interrupted(Throwable failure) {
        return interrupted(Throwables.causeChain(failure));
    }

    private static boolean interrupted(List<Throwable> chain) {
        for (Throwable t : chain) {
            if (t instanceof InterruptedException || t instanceof ClosedByInterruptException
                    || (t instanceof InterruptedIOException && !OutboundFailure.isTimeout(t))) return true;
        }
        return false;
    }

    /** The diagnostic behind the outermost family above the first SQLException, else the diagnostic alone. */
    private static String sqlSentence(List<Throwable> chain) {
        for (Throwable t : chain) {
            if (t instanceof SQLException) break;
            if (familyWords(t) != null) return SqlFailureText.withCause(t);
        }
        return SqlFailureText.rootMessage(chain.getFirst());
    }

    /**
     * The family nearest the root beneath another: a writer that labels a refusal it caught ({@code Jdbc.failureText}
     * over a scope refusal) says what stopped, the refusal says why — both the hub's words.
     */
    private static String deepestFamilyWords(List<Throwable> beneath) {
        for (int i = beneath.size() - 1; i >= 0; i--) {
            String own = familyWords(beneath.get(i));
            if (own != null) return own;
        }
        return null;
    }

    /** A family link's own words for a reader, {@code null} for any other link or a family with none. */
    private static String familyWords(Throwable t) {
        for (Class<? extends RuntimeException> family : FAMILIES) {
            if (family.isInstance(t)) return SqlFailureText.ownMessage(t);
        }
        return null;
    }
}
