package io.lumnik.hub.connector.rest;

import com.sun.net.httpserver.HttpServer;
import io.lumnik.hub.connector.exceptions.ConnectorException;
import io.lumnik.hub.testsupport.TestOutbound;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** #2741: an answer that begins and never ends. The request's own timeout is over once the headers came. */
@Timeout(30)
class SilentAnswerTest {

    private final CountDownLatch done = new CountDownLatch(1);
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
    private HttpServer server;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(threads);
        server.createContext("/silent", x -> {
            x.sendResponseHeaders(200, 1000);
            x.getResponseBody().write("[{".getBytes());
            x.getResponseBody().flush();
            waitForTheEnd();
        });
        server.createContext("/drip", x -> {
            x.sendResponseHeaders(200, 0);
            try (OutputStream out = x.getResponseBody()) {
                while (done.getCount() > 0) drop(out);
            }
        });
        server.createContext("/slow", x -> {
            x.sendResponseHeaders(200, 0);
            try (OutputStream out = x.getResponseBody()) {
                for (int i = 0; i < 12; i++) drop(out);
            }
        });
        server.start();
    }

    @AfterEach
    void stop() {
        done.countDown();
        server.stop(0);
        threads.shutdownNow();
    }

    private void waitForTheEnd() {
        try {
            done.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void drop(OutputStream out) throws IOException {
        out.write('x');
        out.flush();
        try {
            Thread.sleep(100);
        } catch (InterruptedException e) {
            throw new IOException(e);
        }
    }

    private RestRequest get(String path) {
        return RestRequest.get("http://127.0.0.1:" + server.getAddress().getPort() + path);
    }

    @Test
    void a_body_that_stops_half_way_is_a_timeout() {
        RestHttpClient client = RestHttpClient.waiting(TestOutbound.ADDRESSES, Duration.ofSeconds(1), Duration.ofMinutes(1));

        assertThatThrownBy(() -> client.execute(get("/silent"))).isInstanceOf(HttpTimeoutException.class);
    }

    /** A byte now and then is never silent, and would never end either. */
    @Test
    void a_body_that_drips_for_ever_is_refused_and_not_worth_another_try() {
        RestHttpClient client = RestHttpClient.waiting(TestOutbound.ADDRESSES, Duration.ofSeconds(5), Duration.ofSeconds(2));

        assertThatThrownBy(() -> client.execute(get("/drip"))).isInstanceOf(ConnectorException.class)
            .hasMessageContaining("still sending one answer after").hasMessageContaining("smaller pages");
    }

    /** Longer in all than it may stay silent, and never silent that long: read whole. */
    @Test
    void a_slow_body_that_keeps_coming_is_read_whole() throws Exception {
        RestHttpClient client = RestHttpClient.waiting(TestOutbound.ADDRESSES, Duration.ofMillis(900), Duration.ofMinutes(1));

        assertThat(client.execute(get("/slow")).body()).hasSize(12);
    }
}
