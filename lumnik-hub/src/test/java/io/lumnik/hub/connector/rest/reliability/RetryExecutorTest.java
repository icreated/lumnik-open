package io.lumnik.hub.connector.rest.reliability;

import io.lumnik.hub.connector.exceptions.TransientFailureException;
import io.lumnik.hub.connector.rest.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import java.io.EOFException;
import java.security.cert.CertificateException;
import javax.net.ssl.SSLHandshakeException;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class RetryExecutorTest {

    RetryPolicy P = new RetryPolicy(3, "exponential", Duration.ofMillis(10), Duration.ofMillis(100),
        0.0, Set.of(429, 500, 502, 503, 504, 408), true);

    @Test
    void retries_5xx_then_succeeds() throws Exception {
        AtomicInteger n = new AtomicInteger();
        RestResponse r = new RetryExecutor(P).execute(() -> {
            int call = n.incrementAndGet();
            return RestResponse.of(call < 3 ? 503 : 200, Map.of(), "{}");
        });
        assertEquals(200, r.status());
        assertEquals(3, n.get());
    }

    @Test
    void no_retry_on_4xx_other_than_429_408() throws Exception {
        AtomicInteger n = new AtomicInteger();
        RestResponse r = new RetryExecutor(P).execute(() -> {
            n.incrementAndGet();
            return RestResponse.of(400, Map.of(), "{}");
        });
        assertEquals(400, r.status());
        assertEquals(1, n.get());
    }

    @Test
    void respects_retry_after_on_429() throws Exception {
        AtomicInteger n = new AtomicInteger();
        long t0 = System.currentTimeMillis();
        new RetryExecutor(P).execute(() -> {
            int call = n.incrementAndGet();
            return RestResponse.of(call < 2 ? 429 : 200, Map.of("Retry-After", List.of("0")), "{}");
        });
        long elapsed = System.currentTimeMillis() - t0;
        assertTrue(elapsed < 1000, "Retry-After: 0 means immediate retry; got " + elapsed + "ms");
    }

    /** #1609: a certificate the trust refuses stays refused — retrying it only delays the run's failure. */
    @Test
    void a_refused_certificate_is_not_retried() {
        AtomicInteger n = new AtomicInteger();
        SSLHandshakeException refused = new SSLHandshakeException("PKIX path building failed");
        refused.initCause(new CertificateException("unable to find valid certification path"));
        assertThrows(SSLHandshakeException.class, () -> new RetryExecutor(P).execute(() -> {
            n.incrementAndGet();
            throw refused;
        }));
        assertEquals(1, n.get());
    }

    /** A handshake the network cut is transient, like any other network failure. */
    @Test
    void a_handshake_cut_by_the_network_is_retried() {
        AtomicInteger n = new AtomicInteger();
        SSLHandshakeException cut = new SSLHandshakeException("Remote host terminated the handshake");
        cut.initCause(new EOFException("SSL peer shut down incorrectly"));
        assertThrows(SSLHandshakeException.class, () -> new RetryExecutor(P).execute(() -> {
            n.incrementAndGet();
            throw cut;
        }));
        assertEquals(3, n.get());
    }

    // ── Retry-After: seconds, or an HTTP date (RFC 9110 §10.2.3) ──

    static final Instant NOW = Instant.parse("2026-10-21T07:28:00Z");

    @Test
    void retryAfter_inSeconds_isThatWait() {
        assertEquals(120_000L, RetryExecutor.retryAfterMillis(Optional.of(" 120 "), NOW));
    }

    @Test
    void retryAfter_asAnHttpDate_isTheWaitUntilThatDate() {
        assertEquals(90_000L, RetryExecutor.retryAfterMillis(Optional.of("Wed, 21 Oct 2026 07:29:30 GMT"), NOW));
    }

    @Test
    void retryAfter_asADateAlreadyPast_isAnImmediateRetry() {
        assertEquals(0L, RetryExecutor.retryAfterMillis(Optional.of("Wed, 21 Oct 2026 07:00:00 GMT"), NOW));
    }

    @Test
    void retryAfter_absentOrUnreadable_leavesTheBackoff() {
        assertEquals(-1L, RetryExecutor.retryAfterMillis(Optional.empty(), NOW));
        assertEquals(-1L, RetryExecutor.retryAfterMillis(Optional.of("soon"), NOW));
        assertEquals(-1L, RetryExecutor.retryAfterMillis(Optional.of("-99999999999999999999"), NOW));
    }

    /** #2741: slept as sent, a day's wait held the run, its lock and one of the hub's four scheduled places. */
    @ParameterizedTest
    @ValueSource(strings = {"86400", "301", "9223372036854775807", "9223372036854775808",
        "+99999999999999999999", "9999999999999999999999999999999999999999", "Fri, 21 Oct 2095 07:28:00 GMT"})
    @Timeout(5)
    void aWaitLongerThanARunMayTakeFailsAndSaysSo(String retryAfter) {
        AtomicInteger n = new AtomicInteger();
        TransientFailureException refused = assertThrows(TransientFailureException.class, () -> new RetryExecutor(P).execute(() -> {
            n.incrementAndGet();
            return RestResponse.of(429, Map.of("Retry-After", List.of(retryAfter)), "{}");
        }));
        assertEquals(1, n.get(), "the source is not called again");
        assertTrue(refused.getMessage().contains("HTTP 429") && refused.getMessage().contains("5 minutes at most"),
            refused.getMessage());
    }

    @ParameterizedTest
    @CsvSource({"301, wait 301 seconds", "86400, wait 24 hours", "99999999999999999999, wait more than a year"})
    void theRefusalSaysTheWaitAsked(String retryAfter, String said) {
        TransientFailureException refused = assertThrows(TransientFailureException.class, () -> new RetryExecutor(P)
            .execute(() -> RestResponse.of(429, Map.of("Retry-After", List.of(retryAfter)), "{}")));
        assertTrue(refused.getMessage().contains(said), refused.getMessage());
    }

    /** #2741: a cancel interrupts the wait; taken for a network failure, it was one more attempt. */
    @Test
    void anInterruptIsNeverRetried() {
        AtomicInteger n = new AtomicInteger();
        assertThrows(InterruptedException.class, () -> new RetryExecutor(P).execute(() -> {
            n.incrementAndGet();
            throw new InterruptedException();
        }));
        assertEquals(1, n.get());
    }
}
