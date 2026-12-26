package io.lumnik.hub.webhook;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.WireMock;
import io.lumnik.hub.connector.rest.OutboundFailure;
import io.lumnik.hub.outbound.OutboundAddress;
import io.lumnik.hub.testsupport.TestServers;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import javax.net.ssl.SSLHandshakeException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.UnknownHostException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.channels.UnresolvedAddressException;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.params.provider.Arguments.arguments;

/** The stored error of a delivery that threw: see {@link OutboundFailure#describe}. */
class WebhookDeliveryErrorTest {

    private static final String TARGET = "https://user:pw@hooks.example/p/SECRET?k=v";

    /** Each message quotes the target in some form — whole, without userinfo, path alone, encoded, in a cause. */
    static Stream<Arguments> quotingExceptions() {
        return Stream.of(
            arguments(new ConnectException("Connection refused: " + TARGET),
                      "connection failed"),
            arguments(new HttpConnectTimeoutException("HTTP connect timed out https://hooks.example/p/%53ECRET?k%3Dv"),
                      "connect timeout"),
            arguments(new HttpTimeoutException("request timed out: /p/SECRET?k=v"),
                      "timeout"),
            arguments(new IOException("hooks.example/p/SECRET?k=v", new UnknownHostException("user:pw@hooks.example")),
                      "host not resolved"),
            arguments(new ConnectException("hooks.example/p/SECRET").initCause(new UnresolvedAddressException()),
                      "host not resolved"),
            arguments(new IOException("/p/SECRET", new SSLHandshakeException("PKIX path building failed for /p/SECRET")),
                      "TLS failure"),
            arguments(new IllegalArgumentException("Illegal character in path at index 9: " + TARGET),
                      "invalid URL"),
            arguments(new IOException("closed: /p/SECRET?k=v"),
                      "I/O error"),
            // the kind is read anywhere in the cause chain, not only at its top
            arguments(new IOException("/p/SECRET", new ConnectException("Connection refused: " + TARGET)),
                      "connection failed"),
            arguments(new IOException("/p/SECRET", new HttpConnectTimeoutException("timed out: " + TARGET)),
                      "connect timeout"),
            arguments(new IllegalStateException("user pw SECRET k=v"),
                      "unexpected failure"));
    }

    @ParameterizedTest
    @MethodSource("quotingExceptions")
    void the_error_names_the_kind_never_the_message(Exception e, String expected) {
        assertThat(OutboundFailure.describe(e)).isEqualTo(expected);
    }

    // ---- a real JDK failure, through deliver(): thrown before any I/O (no network in tests) ----

    private static final WebhookDeliveryService SERVICE = new WebhookDeliveryService();
    static {
        SERVICE.cipher = new SecretCipher();   // no secret → decrypt(null) is null, no database
        SERVICE.addresses = new OutboundAddress(false, true);   // as in production: loopback refused
    }

    private static String deliverTo(String url) {
        WebhookEndpoint ep = new WebhookEndpoint();
        ep.setTargetUrl(url);
        ep.setAuthMode(AuthMode.NONE);
        var r = SERVICE.deliver(ep, "order.created", 1L, "{}");
        assertThat(r.ok()).isFalse();
        return r.error();
    }

    @Test
    void an_invalid_url_stores_the_kind_not_the_url() {
        assertThat(deliverTo("https://user:pw@hooks.example/p/SECRET?k=v w"))   // a space: URI.create throws
            .isEqualTo("invalid URL");
    }

    /** The cloud metadata address is never a webhook (#2002): refused before any connection. */
    @Test
    void a_link_local_target_is_refused_before_any_connection() {
        assertThat(deliverTo("http://169.254.169.254/latest/meta-data/")).contains("never connects to");
    }

    @Test
    void a_loopback_target_is_refused_on_a_hub_that_refuses_loopback() {
        assertThat(deliverTo("http://127.0.0.1:1/hook")).contains("loopback");
    }

    /** The receiver's body is stored, never put in the error a door hands back (#2002). */
    @Test
    void an_http_failure_names_the_status_not_the_body() {
        assertThat(WebhookDeliveryService.DeliveryResult.httpFailure(500, "internal SECRET", 3).error())
            .isEqualTo("HTTP 500");
    }

    /**
     * #2002: a receiver that answers its status, then trickles its body, holds a delivery no longer
     * than the body's deadline. The status is what the delivery reports. #2610: whatever else runs, the deadline
     * included: every worker of the common pool busy, as its one worker on a 2-vCPU host on JDK 25.
     */
    @ParameterizedTest(name = "every worker of the common pool busy: {0}")
    @ValueSource(booleans = {false, true})
    void a_body_that_trickles_is_given_up_at_its_deadline(boolean commonPoolBusy) throws InterruptedException {
        WireMockServer wm = new WireMockServer(TestServers.onLoopback());
        wm.start();
        CountDownLatch release = new CountDownLatch(1);
        try {
            if (commonPoolBusy) occupyTheCommonPool(release);
            wm.stubFor(WireMock.post("/slow").willReturn(
                WireMock.ok("x".repeat(100)).withChunkedDribbleDelay(10, 20_000)));

            long start = System.nanoTime();
            var r = service(Duration.ofSeconds(1)).deliver(endpoint(wm, "/slow"), "order.created", 1L, "{}");

            assertThat(System.nanoTime() - start).isLessThan(10_000_000_000L);
            assertThat(r.ok()).isTrue();
            assertThat(r.httpStatus()).isEqualTo(200);
        } finally {
            release.countDown();
            wm.stop();
        }
    }

    /**
     * #2610: a body read whole cancels its deadline, which then leaves nothing scheduled: no task holding the body for
     * the deadline's length, no thread started at its end to find it cancelled.
     */
    @Test
    void a_body_read_whole_leaves_no_deadline_scheduled() {
        WireMockServer wm = new WireMockServer(TestServers.onLoopback());
        wm.start();
        try {
            wm.stubFor(WireMock.post("/fast").willReturn(WireMock.ok("done")));
            WebhookDeliveryService service = service(Duration.ofMinutes(1));
            WebhookEndpoint ep = endpoint(wm, "/fast");

            long before = ForkJoinPool.commonPool().getDelayedTaskCount();
            var r = service.deliver(ep, "order.created", 1L, "{}");

            assertThat(r.httpStatus()).isEqualTo(200);
            // The scheduler drops a cancelled deadline on its own thread, a moment later; a scheduled one stays a minute.
            await().atMost(Duration.ofSeconds(2))
                .untilAsserted(() -> assertThat(ForkJoinPool.commonPool().getDelayedTaskCount())
                    .as("deadlines still scheduled").isLessThanOrEqualTo(before));
        } finally {
            wm.stop();
        }
    }

    private static WebhookDeliveryService service(Duration bodyDeadline) {
        WebhookDeliveryService service = new WebhookDeliveryService();
        service.cipher = new SecretCipher();
        service.addresses = new OutboundAddress(true, true);
        service.bodyDeadline = bodyDeadline;
        return service;
    }

    private static WebhookEndpoint endpoint(WireMockServer wm, String path) {
        WebhookEndpoint ep = new WebhookEndpoint();
        ep.setTargetUrl("http://localhost:" + wm.port() + path);
        ep.setAuthMode(AuthMode.NONE);
        return ep;
    }

    /** Every worker of the common pool blocked until {@code release}: a task queued there waits for it. */
    private static void occupyTheCommonPool(CountDownLatch release) throws InterruptedException {
        int workers = ForkJoinPool.getCommonPoolParallelism();
        CountDownLatch busy = new CountDownLatch(workers);
        for (int w = 0; w < workers; w++) {
            ForkJoinPool.commonPool().execute(() -> {
                busy.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
        }
        assertThat(busy.await(5, TimeUnit.SECONDS)).as("every worker of the common pool taken").isTrue();
    }
}
