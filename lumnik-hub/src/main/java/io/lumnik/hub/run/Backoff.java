package io.lumnik.hub.run;

/**
 * The backoff a failed metric computation and a paused export queue both follow (#2234, spec §15.4): 1 minute after
 * the first failure, then twice as long after each further one, up to 1 hour. One formula, or the two drift apart.
 */
public final class Backoff {

    private Backoff() {}

    /**
     * The SQL expression of the next attempt's time, {@code failuresBefore} being a SQL expression (a column, a literal,
     * {@code ?::int}) that counts the failures before this one: 0 gives 1 minute.
     *
     * <p>2^6 min is past the cap already: the exponent stops there, or 1 min * 2^failures would leave interval's range
     * (22008) near 38 failures, numeric's (22003) further on, and least() computes both arguments.
     */
    public static String nextAttemptAt(String failuresBefore) {
        return "now() + least(interval '1 minute' * power(2, least(" + failuresBefore + ", 6)), interval '1 hour')";
    }
}
