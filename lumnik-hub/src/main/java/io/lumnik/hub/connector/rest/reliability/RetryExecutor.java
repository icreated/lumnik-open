package io.lumnik.hub.connector.rest.reliability;

import io.lumnik.hub.connector.exceptions.TransientFailureException;
import io.lumnik.hub.connector.rest.RestResponse;
import java.io.IOException;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.Optional;
import java.util.Random;
import java.util.regex.Pattern;

public class RetryExecutor {

    private final RetryPolicy policy;
    private final ResponseValidator validator;
    private final Random rng = new Random();

    /** Backwards-compatible constructor — delegates to the two-arg form with a no-op validator. */
    public RetryExecutor(RetryPolicy policy) {
        this(policy, new NoopResponseValidator());
    }

    public RetryExecutor(RetryPolicy policy, ResponseValidator validator) {
        this.policy    = policy;
        this.validator = validator;
    }

    @FunctionalInterface
    public interface Call {
        RestResponse run() throws Exception;
    }

    // S3776: a retry state machine — the four outcomes (transient-failure retry, status-based retry,
    // network-error retry, non-retryable rethrow) read most clearly inline; extracting them would force
    // sentinel returns across method boundaries. Delay/retry-after/sleep are already factored out.
    /** What says whether a 2xx is data — read by the caller too, which redacts a refused body more for a pre-flight's sample (#1393). */
    public ResponseValidator validator() {
        return validator;
    }

    @SuppressWarnings("java:S3776")
    public RestResponse execute(Call call) throws Exception {
        Exception lastEx = null;
        for (int attempt = 1; attempt <= policy.maxAttempts(); attempt++) {
            try {
                RestResponse r = call.run();
                try {
                    validator.validate(r);
                } catch (TransientFailureException tfe) {
                    lastEx = tfe;
                    if (attempt == policy.maxAttempts()) throw tfe;
                    sleepFor(computeDelay(attempt, 0));
                    continue;
                }
                if (!policy.retryOn().contains(r.status())) return r;
                if (attempt == policy.maxAttempts()) return r;
                long asked = retryAfterMillis(r.header("Retry-After"), Instant.now());
                if (asked > LONGEST_WAIT.toMillis()) throw asksTooLong(r.status(), asked);
                sleepFor(computeDelay(attempt, asked));
            } catch (IOException ex) {   // never an interrupt: a cancel or the hub's shutdown (#2741) is no other attempt
                lastEx = ex;
                if (!policy.retriesNetworkFailure(ex) || attempt == policy.maxAttempts()) throw ex;
                sleepFor(computeDelay(attempt, -1));
            }
        }
        if (lastEx != null) throw lastEx;
        throw new IllegalStateException("unreachable");
    }

    /**
     * The longest wait a {@code Retry-After} may ask of a run (#2741): past it the run fails and says so, rather than
     * hold its place among the scheduled runs for hours.
     */
    static final Duration LONGEST_WAIT = Duration.ofMinutes(5);

    private static TransientFailureException asksTooLong(int status, long askedMillis) {
        Duration asked = Duration.ofMillis(askedMillis);
        String wait = asked.toDays() > 365 ? "more than a year"
            : asked.toHours() >= 2 ? asked.toHours() + " hours" : asked.toSeconds() + " seconds";
        return new TransientFailureException("the source answered HTTP " + status + " and asks to wait " + wait
            + " before the next call; a run waits " + LONGEST_WAIT.toMinutes() + " minutes at most — run the connector "
            + "again after that", null);
    }

    private static final Pattern SECONDS = Pattern.compile("\\+?[0-9]+");

    /**
     * The wait a {@code Retry-After} header asks, in milliseconds: a number of seconds, or an HTTP date (RFC 9110
     * §10.2.3) read against {@code now} — a date already past is an immediate retry. {@code -1} when the header is
     * absent or reads as neither, which leaves the backoff to decide.
     */
    static long retryAfterMillis(Optional<String> header, Instant now) {
        if (header.isEmpty()) return -1L;
        String value = header.get().trim();
        try {
            return Math.multiplyExact(Long.parseLong(value), 1000L);
        } catch (ArithmeticException hugeNumber) {
            return value.startsWith("-") ? -1L : Long.MAX_VALUE;
        } catch (NumberFormatException notSeconds) {
            if (SECONDS.matcher(value).matches()) return Long.MAX_VALUE;   // a number no long holds, never a date
            try {
                Instant at = Instant.from(DateTimeFormatter.RFC_1123_DATE_TIME.parse(value));
                return Math.max(0L, Duration.between(now, at).toMillis());
            } catch (DateTimeException notADate) {
                return -1L;
            }
        }
    }

    private long computeDelay(int attempt, long retryAfterMs) {
        if (retryAfterMs >= 0) return retryAfterMs;
        long base = switch (policy.backoff()) {
            case "exponential" -> (long) (policy.initialDelay().toMillis() * Math.pow(2, attempt - 1.0));
            case "linear"      -> policy.initialDelay().toMillis() * attempt;
            case "constant"    -> policy.initialDelay().toMillis();
            default            -> policy.initialDelay().toMillis();
        };
        base = Math.min(base, policy.maxDelay().toMillis());
        double j = 1.0 + (rng.nextDouble() * 2.0 - 1.0) * policy.jitter();
        return (long) (base * j);
    }

    private void sleepFor(long ms) throws InterruptedException {
        if (ms > 0) Thread.sleep(ms);
    }
}
