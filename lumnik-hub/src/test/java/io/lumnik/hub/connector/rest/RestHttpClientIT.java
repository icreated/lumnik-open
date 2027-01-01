package io.lumnik.hub.connector.rest;

import com.github.tomakehurst.wiremock.WireMockServer;
import io.lumnik.hub.connector.exceptions.ConfigValidationException;
import io.lumnik.hub.connector.exceptions.ConnectorException;
import io.lumnik.hub.connector.rest.reliability.GraphQlResponseValidator;
import io.lumnik.hub.connector.rest.reliability.ResponseValidator;
import io.lumnik.hub.connector.rest.soap.SoapFaultValidator;
import io.lumnik.hub.outbound.OutboundAddress;
import io.lumnik.hub.testsupport.TestOutbound;
import io.lumnik.hub.testsupport.TestServers;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Plain JUnit 5 IT — no @QuarkusTest needed because RestHttpClient has
 * zero CDI dependencies beyond the Java 21 HttpClient it builds internally.
 */
class RestHttpClientIT {
    static WireMockServer wm;
    final RestHttpClient client = new RestHttpClient(TestOutbound.ADDRESSES);

    @BeforeAll static void start() { wm = new WireMockServer(TestServers.onLoopback()); wm.start(); }
    @AfterAll  static void stop()  { wm.stop(); }

    @Test
    void executes_get_with_headers_and_query() throws Exception {
        wm.stubFor(get(urlPathEqualTo("/v1/x"))
            .withQueryParam("limit", equalTo("10"))
            .withHeader("Authorization", equalTo("Bearer t"))
            .willReturn(aResponse().withStatus(200).withBody("{\"ok\":true}")));

        RestRequest req = RestRequest.get("http://localhost:" + wm.port() + "/v1/x")
            .withQuery("limit", "10").withHeader("Authorization", "Bearer t");
        RestResponse resp = client.execute(req);
        assertEquals(200, resp.status());
        assertTrue(resp.body().contains("\"ok\":true"));
    }

    private static final String TOKEN = "the-token-value";

    /**
     * #2694: what a source writes back of the credential, page by page: a body to ingest keeps the bare value, one its
     * validator refuses or a non-2xx loses it, the whole Authorization value goes everywhere. The validator reads a page
     * here only when it repeats the bare value: on the others, the retry's reading is the only one.
     */
    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
        "graphql, plain     | 200 | {\"data\":{\"id\":1}}                                      | {\"data\":{\"id\":1}}                                   | 0",
        "graphql, whole     | 200 | {\"data\":{\"s\":\"Bearer the-token-value\"}}                | {\"data\":{\"s\":\"Bearer <redacted>\"}}                  | 0",
        "graphql, data      | 200 | {\"data\":{\"s\":\"the-token-value\"}}                       | {\"data\":{\"s\":\"the-token-value\"}}                    | 1",
        "graphql, errors    | 200 | {\"errors\":[{\"message\":\"bad the-token-value\"}]}         | {\"errors\":[{\"message\":\"bad <redacted>\"}]}           | 1",
        "graphql, 401       | 401 | {\"message\":\"bad the-token-value, Bearer the-token-value\"} | {\"message\":\"bad <redacted>, Bearer <redacted>\"}       | 0",
        "soap, plain        | 200 | <E><Body><Id>1</Id></Body></E>                             | <E><Body><Id>1</Id></Body></E>                          | 0",
        "soap, whole        | 200 | <E><Body><S>Bearer the-token-value</S></Body></E>          | <E><Body><S>Bearer &lt;redacted&gt;</S></Body></E>      | 0",
        "soap, data         | 200 | <E><Body><S>the-token-value</S></Body></E>                 | <E><Body><S>the-token-value</S></Body></E>              | 1",
        "soap, fault        | 200 | <E><Body><Fault><faultstring>the-token-value</faultstring></Fault></Body></E> | <E><Body><Fault><faultstring>&lt;redacted&gt;</faultstring></Fault></Body></E> | 1",
        "soap, 500          | 500 | <E><Body><S>the-token-value</S></Body></E>                 | <E><Body><S>&lt;redacted&gt;</S></Body></E>             | 0"})
    void an_echoed_credential_is_redacted_and_the_validator_read_only_for_a_bare_one(String page, int status, String sent,
                                                                                     String received, int readings) throws Exception {
        wm.stubFor(get("/echo").willReturn(aResponse().withStatus(status).withBody(sent)));
        ResponseValidator real = page.startsWith("soap") ? new SoapFaultValidator() : new GraphQlResponseValidator();
        int[] read = {0};
        RestResponse resp = client.exchange(RestRequest.get("http://localhost:" + wm.port() + "/echo")
            .withHeader("Authorization", "Bearer " + TOKEN), r -> {
                read[0]++;
                real.validate(r);
            });
        assertEquals(received, resp.body());
        assertEquals(readings, read[0]);
    }

    /** A loopback source on a hub that refuses loopback (#2002): refused before anything is sent. */
    @Test
    void a_refused_address_is_never_sent_to() {
        wm.stubFor(get("/v1/x").willReturn(ok("{}")));
        wm.resetRequests();
        RestHttpClient production = new RestHttpClient(new OutboundAddress(false, true));
        ConfigValidationException refused = assertThrows(ConfigValidationException.class,
            () -> production.execute(RestRequest.get("http://127.0.0.1:" + wm.port() + "/v1/x")));
        assertTrue(refused.getMessage().contains("loopback"), refused.getMessage());
        assertEquals(0, wm.getAllServeEvents().size());
    }

    /** A body past the cap fails the exchange, not the heap (#2002); a body at the cap is read whole. */
    @Test
    void a_body_past_the_cap_is_refused_and_one_at_it_is_read() throws Exception {
        wm.stubFor(get("/big").willReturn(ok("x".repeat(1025))));
        wm.stubFor(get("/fits").willReturn(ok("x".repeat(1024))));
        RestHttpClient capped = RestHttpClient.cappedAt(TestOutbound.ADDRESSES, 1024);
        ConnectorException tooLarge = assertThrows(ConnectorException.class,
            () -> capped.execute(RestRequest.get("http://localhost:" + wm.port() + "/big")));
        assertTrue(tooLarge.getMessage().contains("larger than"), tooLarge.getMessage());
        assertEquals(1024, capped.execute(RestRequest.get("http://localhost:" + wm.port() + "/fits")).body().length());
    }

    /**
     * #2033: refusing a body cancels its stream, and over HTTP/2 the cancel can end the exchange with its own error
     * ("Stream 1 cancelled") before the refusal reaches it. The hub still answers with its own sentence. A race, so
     * asked many times, each on a new stream of an HTTP/2 connection. A new client every {@code PER_CONNECTION}
     * attempts (#2053): WireMock's Jetty resets a connection that cancels about 128 streams a second (its HTTP/2
     * rapid-reset guard), which ended attempt 127 in "Connection reset" whenever the loop ran fast.
     */
    /** Under the server's rapid-reset threshold (about 128 cancelled streams a second on one connection). */
    private static final int PER_CONNECTION = 64;

    @Test
    void a_body_past_the_cap_is_refused_whatever_the_cancelled_stream_reports() throws Exception {
        wm.stubFor(get("/big").willReturn(ok("x".repeat(64 * 1024))));
        try (HttpClient probe = HttpClient.newHttpClient()) {
            assertEquals(HttpClient.Version.HTTP_2, probe.send(HttpRequest.newBuilder(
                    URI.create("http://localhost:" + wm.port() + "/big")).build(), HttpResponse.BodyHandlers.discarding())
                .version(), "precondition: the source speaks HTTP/2, where the race lives");
        }
        RestHttpClient capped = null;
        for (int i = 0; i < 200; i++) {
            if (i % PER_CONNECTION == 0) capped = RestHttpClient.cappedAt(TestOutbound.ADDRESSES, 1024);
            RestHttpClient client = capped;
            ConnectorException tooLarge = assertThrows(ConnectorException.class,
                () -> client.execute(RestRequest.get("http://localhost:" + wm.port() + "/big")), "attempt " + i);
            assertTrue(tooLarge.getMessage().contains("larger than"), tooLarge.getMessage());
        }
    }

    /**
     * A Content-Length past the cap is refused at the first buffer, not read to the cap. The body
     * here is shorter than it declares: read on, the exchange would end in an I/O failure instead.
     * Over HTTP/1.1: on HTTP/2 a length the body does not have is an error of the stream, which the test's server
     * may reset before the client has read the answer's headers.
     */
    @Test
    void a_declared_length_past_the_cap_is_refused() {
        wm.stubFor(get("/declared").willReturn(ok("x".repeat(10)).withHeader("Content-Length", "2048")));
        RestHttpClient capped = RestHttpClient.cappedAt(TestOutbound.ADDRESSES, 1024).speaking("1.1");
        ConnectorException tooLarge = assertThrows(ConnectorException.class,
            () -> capped.execute(RestRequest.get("http://localhost:" + wm.port() + "/declared")));
        assertTrue(tooLarge.getMessage().contains("larger than"), tooLarge.getMessage());
    }
}
