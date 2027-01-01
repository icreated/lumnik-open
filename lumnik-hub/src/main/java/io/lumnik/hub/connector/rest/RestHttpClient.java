package io.lumnik.hub.connector.rest;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.lumnik.common.error.Throwables;
import io.lumnik.hub.connector.exceptions.ConfigValidationException;
import io.lumnik.hub.connector.exceptions.ConnectorException;
import io.lumnik.hub.connector.rest.auth.AuthConfigException;
import io.lumnik.hub.connector.rest.auth.SecretRedactor;
import io.lumnik.hub.connector.rest.reliability.NoopResponseValidator;
import io.lumnik.hub.connector.rest.reliability.ResponseValidator;
import io.lumnik.hub.outbound.OutboundAddress;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.net.http.*;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

@ApplicationScoped
public class RestHttpClient {


    /** How long an answer may send nothing once it began (#2741): as long as it may take to begin. */
    private static final Duration BODY_IDLE = Duration.ofSeconds(60);
    /** How long one answer may take in all: past it, the source sends, but so little that the read would not end. */
    private static final Duration ANSWER_AT_MOST = Duration.ofMinutes(15);
    /**
     * One virtual thread per exchange, its {@code send} watched from the caller's: {@code sendAsync} hands its answer
     * through the common pool, one worker on a small host (#2610), where a wait would be taken for the source's.
     */
    private static final ExecutorService EXCHANGES = Executors.newVirtualThreadPerTaskExecutor();

    private final HttpClient client;
    /** The protocol every request asks for (#1859); {@code null} leaves it to the JDK, which negotiates HTTP/2 by ALPN. */
    private final HttpClient.Version version;
    /** Where a request may go (#2002), judged before each one. */
    private final OutboundAddress addresses;
    private final long maxResponseBytes;
    private final Duration bodyIdle;
    private final Duration answerAtMost;
    /**
     * The clients trusting an internal CA (#1609), one per PEM: a run must not build a pool per chunk. Bounded and
     * expiring, so a rotated CA's client is dropped — and its selector thread with it — instead of kept for life.
     */
    private final Cache<String, RestHttpClient> trusted =
        Caffeine.newBuilder().maximumSize(64).expireAfterAccess(Duration.ofHours(1)).build();

    /** As the hub's own: the cap at its default, 64 MiB. */
    public RestHttpClient(OutboundAddress addresses) { this(addresses, 64); }

    /**
     * {@code maxResponseMb}: the most body a response may carry (#2002, {@code lumnik.outbound.max-response-mb}); past
     * it the exchange fails rather than hold the rest in memory. Never more than the heap can carry
     * ({@link AnswerMemory#most}).
     */
    @Inject
    public RestHttpClient(OutboundAddress addresses,
                          @ConfigProperty(name = "lumnik.outbound.max-response-mb", defaultValue = "64") int maxResponseMb) {
        this(builder().build(), null, addresses, Math.min(maxResponseMb * 1024L * 1024L, AnswerMemory.HUB.most()), BODY_IDLE,
            ANSWER_AT_MOST);
    }

    /** With a cap in bytes, for a test. */
    static RestHttpClient cappedAt(OutboundAddress addresses, long maxResponseBytes) {
        return new RestHttpClient(builder().build(), null, addresses, maxResponseBytes, BODY_IDLE, ANSWER_AT_MOST);
    }

    /** With an answer's two limits, for a test. */
    static RestHttpClient waiting(OutboundAddress addresses, Duration bodyIdle, Duration answerAtMost) {
        return new RestHttpClient(builder().build(), null, addresses, 64L * 1024 * 1024, bodyIdle, answerAtMost);
    }

    private RestHttpClient(HttpClient client, HttpClient.Version version, OutboundAddress addresses, long maxResponseBytes,
                           Duration bodyIdle, Duration answerAtMost) {
        this.bodyIdle = bodyIdle;
        this.answerAtMost = answerAtMost;
        this.client = client;
        this.version = version;
        this.addresses = addresses;
        this.maxResponseBytes = maxResponseBytes;
    }

    /** Another client of the same rule and cap, over {@code client} and asking for {@code version}. */
    private RestHttpClient with(HttpClient client, HttpClient.Version version) {
        return new RestHttpClient(client, version, addresses, maxResponseBytes, bodyIdle, answerAtMost);
    }

    private static HttpClient.Builder builder() {
        return HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            // NEVER, not NORMAL: an auto-followed redirect is a second, unvalidated path to an arbitrary host
            // (PaginationUrlGuard only vets URLs the pagination strategies read out of the response BODY/
            // headers, not a 3xx Location the JDK client would otherwise chase on its own). No test or shipped
            // connector manifest relies on redirect-following (grepped for 30x stubs / Location headers /
            // "redirect" across lumnik-hub/src and the rest-generic connector manifest — none found).
            // The 3xx that now reaches the caller is refused by ResponseStatusGuard, not chased here.
            .followRedirects(HttpClient.Redirect.NEVER);
    }

    /**
     * This client, trusting the CA certificates of {@code caPem} and only them, in place of the JDK's public trust
     * (#1609, {@link CaTrust}). Same timeouts, same refusal to follow redirects. An unreadable PEM is an
     * {@link IllegalArgumentException}.
     */
    public RestHttpClient trusting(String caPem) {
        RestHttpClient trusting = trusted.get(caPem, pem ->
            with(builder().sslContext(CaTrust.sslContext(pem)).build(), null));
        return version == null ? trusting : with(trusting.client, version);
    }

    /**
     * This client, asking for HTTP {@code httpVersion} ({@code "1.1"} or {@code "2"}) on every request (#1859). A
     * service that resets its HTTP/2 stream after a complete answer loses that answer to the JDK client: over
     * HTTP/1.1 the same answer — a SOAP Fault naming a refused credential — arrives. Shares this client's
     * connections and trust. Anything else is an {@link AuthConfigException}, a connection the hub refuses (#2683).
     */
    public RestHttpClient speaking(String httpVersion) {
        HttpClient.Version asked = switch (httpVersion) {
            case "1.1" -> HttpClient.Version.HTTP_1_1;
            case "2" -> HttpClient.Version.HTTP_2;
            default -> throw new AuthConfigException("http_version must be 1.1 or 2");
        };
        return with(client, asked);
    }

    /**
     * Sends a request a credential signed, and hands back its response without that credential: a source that
     * echoes it in a body would otherwise carry it into a pre-flight's sample or a table (#1393); a refusal or a run's
     * failure quotes no body (#2683). The data plane — a run's pages, the pre-flight, the probe, all signed through
     * {@code AuthProvider.send} — goes through here; {@link #execute} is the wire, which the oauth2 token request
     * uses directly: its body is the token answer, and its refusals never quote it.
     */
    public RestResponse exchange(RestRequest signed) throws Exception {
        return exchange(signed, new NoopResponseValidator());
    }

    /**
     * As {@link #exchange(RestRequest)}, where {@code validator} says whether a 2xx is data: a body it refuses (a
     * GraphQL {@code errors}, a SOAP Fault) is never ingested, so it loses the bare credential too.
     */
    public RestResponse exchange(RestRequest signed, ResponseValidator validator) throws Exception {
        RestResponse resp = execute(signed);
        return SecretRedactor.withoutEchoedCredentials(resp, signed,
            () -> resp.status() / 100 == 2 && accepts(validator, resp));
    }

    private static boolean accepts(ResponseValidator validator, RestResponse resp) {
        try {
            validator.validate(resp);
            return true;
        } catch (RuntimeException refused) {
            return false;
        }
    }

    /**
     * The wire. The host's addresses are judged first ({@link OutboundAddress}): a refused one is an
     * {@code OutboundRefusedException}, and nothing is sent. A body past the cap is a
     * {@link ResponseTooLargeException}, never retried: the same source answers the same size again.
     */
    public RestResponse execute(RestRequest req) throws Exception {
        URI target = uri(buildUrl(req.url(), req.queryParams()));
        addresses.require(target);
        HttpRequest.Builder b = HttpRequest.newBuilder().uri(target)
            .timeout(Duration.ofSeconds(60));
        AnswerMemory.Held held = AnswerMemory.HELD.isBound() ? AnswerMemory.HELD.get() : null;
        // read twice, a GET says the same: it is given up while it waits, for a source that would not wait. Any other
        // is asked once, for a source that hands its rows out once: its reading pauses instead.
        boolean repeatable = "GET".equals(req.method());
        if (version != null) b.version(version);
        // paused, HTTP/1.1 stops the source; HTTP/2 goes on filling a window of 16 MiB, and the connection's others with it
        else if (held != null && !repeatable) b.version(HttpClient.Version.HTTP_1_1);
        req.headers().forEach(b::header);
        HttpRequest.BodyPublisher body = req.body() != null
            ? HttpRequest.BodyPublishers.ofString(req.body())
            : HttpRequest.BodyPublishers.noBody();
        switch (req.method()) {
            case "GET"    -> b.GET();
            case "POST"   -> b.POST(body);
            case "PUT"    -> b.PUT(body);
            case "DELETE" -> b.DELETE();
            default       -> b.method(req.method(), body);
        }
        long reserved = 0;
        while (true) {
            try {
                return sent(b.build(), held, reserved, repeatable);
            } catch (OutOfTurn large) {
                // larger than the answer its turn was for: the next is given the most one may weigh, and is the last
                reserved = reserved == 0 ? large.size : maxResponseBytes;
                held.take(reserved);
            }
        }
    }

    /** {@code reserved}: what {@code held} counts already for this answer. */
    private RestResponse sent(HttpRequest request, AnswerMemory.Held held, long reserved, boolean repeatable)
        throws IOException, InterruptedException {
        HttpResponse<AnswerText> r = null;
        AtomicReference<Capped> reading = new AtomicReference<>();
        try {
            r = await(EXCHANGES.submit(() -> client.send(request, info -> {
                Capped capped = new Capped(HttpResponse.BodySubscribers.mapping(HttpResponse.BodySubscribers.ofByteArray(),
                    bytes -> AnswerText.of(info.headers().map(), bytes)), maxResponseBytes,
                    declaredLength(info.headers()), held, reserved, repeatable);
                reading.set(capped);
                return capped;
            })), reading);
        } catch (IOException e) {
            // Asked of the reader too, not only of the error (#2033): over HTTP/2 the stream's own "cancelled" can end
            // the exchange before the refusal reaches it.
            Capped capped = reading.get();
            if (capped != null && repeatable && capped.waits > 0) throw new OutOfTurn(capped.waits);
            boolean refused = capped != null && capped.over
                || Throwables.causeChain(e).stream().anyMatch(TooLarge.class::isInstance);
            if (refused) throw new ResponseTooLargeException(tooLarge());
            throw e;
        } finally {
            Capped capped = reading.get();
            // the answer counts for what it weighed, or for nothing when none came
            if (capped != null) capped.end(r);
            else if (held != null) held.settle(reserved, 0, false);
        }
        return RestResponse.of(r.statusCode(), r.headers().map(), r.body());
    }

    /** A large answer met while other runs hold the memory one takes: {@code size} is what it is to be counted for. */
    private static final class OutOfTurn extends IOException {
        final long size;

        OutOfTurn(long size) {
            super("a large answer waits for its turn");
            this.size = size;
        }
    }

    /**
     * The answer, whole. The request's own timeout ends when the headers arrive, so a body that stops half-way is
     * watched here (#2741): one that sends nothing for {@link #bodyIdle} is a timeout, retried like one before the
     * headers; one still arriving after {@link #answerAtMost} is refused, and never retried: it would take as long
     * again. An interrupt, a run's cancel, ends the exchange too.
     */
    private HttpResponse<AnswerText> await(Future<HttpResponse<AnswerText>> sent, AtomicReference<Capped> reading)
        throws IOException, InterruptedException {
        long started = System.nanoTime();
        long look = Math.max(10, Math.min(1000, bodyIdle.toMillis() / 4));
        try {
            while (true) {
                try {
                    return sent.get(look, TimeUnit.MILLISECONDS);
                } catch (TimeoutException _) {
                    long now = System.nanoTime();
                    Capped body = reading.get();
                    if (body != null && body.paused()) {
                        body.resume();   // waits for its turn here, where a cancel reaches
                        started += System.nanoTime() - now;
                        continue;
                    }
                    if (body != null && now - body.lastBytes > bodyIdle.toNanos()) {
                        throw new HttpTimeoutException("the answer stopped half-way");
                    }
                    if (now - started > answerAtMost.toNanos()) {
                        throw new ConnectorException("the source was still sending one answer after "
                            + answerAtMost.toMinutes() + " minutes, the most the hub waits — ask it for smaller pages");
                    }
                }
            }
        } catch (ExecutionException failed) {
            switch (failed.getCause()) {
                case IOException io -> throw io;
                case RuntimeException ours -> throw ours;
                case Error fatal -> throw fatal;
                default -> throw new IOException(failed.getCause());
            }
        } finally {
            sent.cancel(true);   // an exchange still going is ended with it: the connection does not read for nobody
        }
    }

    private String tooLarge() {
        return "the response is larger than " + maxResponseBytes / (1024 * 1024)
            + " MiB, the most the hub reads; page the endpoint, or "
            + (maxResponseBytes == AnswerMemory.HUB.most() ? "give the hub more memory" : "raise lumnik.outbound.max-response-mb");
    }

    /** The Content-Length a response declares, or 0: a malformed one is left to the byte count. */
    private static long declaredLength(HttpHeaders headers) {
        try {
            return headers.firstValueAsLong("Content-Length").orElse(0);
        } catch (NumberFormatException malformed) {
            return 0;
        }
    }

    private static final class TooLarge extends IOException {
        TooLarge() { super("response body over the cap"); }
    }

    /**
     * A body subscriber that fails once more than {@code max} bytes arrived or were declared, and stops reading. It asks
     * for one piece at a time, so that an answer whose turn has not come ({@link AnswerMemory}) is read no further: given
     * up, or paused until {@link #resume}.
     */
    private static final class Capped implements HttpResponse.BodySubscriber<AnswerText> {
        private final HttpResponse.BodySubscriber<AnswerText> body;
        private final long max;
        private final long declared;
        /** The memory the run holds, null outside one, and what of it is counted for this answer. */
        private final AnswerMemory.Held held;
        private long reserved;
        private final boolean givesUp;
        private long seen;
        /** Whether the body was refused: written on the client's thread, read by the caller once the exchange ends. */
        private volatile boolean over;
        private Flow.Subscription upstream;
        /** When the last bytes came, or the headers before any: written on the client's thread, read by the waiting one. */
        private volatile long lastBytes = System.nanoTime();
        /** What this answer is to wait for, when its turn was not free. */
        private volatile long waits;
        /** The piece that met it, kept while the reading is paused; and whether it was the last one. */
        private List<ByteBuffer> kept;
        private boolean completed;
        private boolean ended;

        Capped(HttpResponse.BodySubscriber<AnswerText> body, long max, long declared, AnswerMemory.Held held, long reserved,
               boolean givesUp) {
            this.body = body;
            this.max = max;
            this.declared = declared;
            this.held = held;
            this.reserved = reserved;
            this.givesUp = givesUp;
        }

        @Override public CompletionStage<AnswerText> getBody() { return body.getBody(); }

        @Override public void onSubscribe(Flow.Subscription subscription) {
            upstream = subscription;
            body.onSubscribe(new Flow.Subscription() {   // what it asks for is asked here, piece by piece
                @Override public void request(long n) { }
                @Override public void cancel() { subscription.cancel(); }
            });
            upstream.request(1);
        }

        @Override public synchronized void onNext(List<ByteBuffer> items) {
            if (over || ended) return;
            lastBytes = System.nanoTime();
            for (ByteBuffer item : items) seen += item.remaining();
            // A Content-Length past the cap is refused at its first buffer: a cancel from onSubscribe loses to the
            // stream's own "cancelled" error, and the caller would read an I/O failure instead of the cap.
            if (seen > max || declared > max) {
                refuse();
                return;
            }
            if (held != null && seen > reserved && held.needsATurnFor(seen - reserved)) {
                long size = declared > 0 ? Math.max(declared, seen) : max;   // no length declared: as large as it may be
                if (!held.tryTake(size - reserved)) {
                    waits = size;
                    if (givesUp) refuse();
                    else kept = items;
                    return;
                }
                reserved = size;
            }
            body.onNext(items);
            upstream.request(1);
        }

        synchronized boolean paused() {
            return kept != null;
        }

        /** Waits for the turn, on the caller's thread, then reads on. */
        void resume() throws InterruptedException {
            held.take(waits - reserved);
            synchronized (this) {
                reserved = waits;
                lastBytes = System.nanoTime();
                List<ByteBuffer> items = kept;
                if (items == null) return;   // the exchange failed meanwhile: its own failure is told
                kept = null;
                body.onNext(items);
                if (completed) body.onComplete();
                else upstream.request(1);
            }
        }

        /**
         * The exchange is over: the answer counts for what it weighed, or for nothing when {@code r} is null. No later
         * piece counts. A 401 keeps its turn: the credential renewed is sent at once, not after another wait.
         */
        synchronized void end(HttpResponse<AnswerText> r) {
            ended = true;
            if (held == null) return;
            boolean refused = r != null && r.statusCode() == 401;   // its body is kept by nobody
            if (reserved > 0 || r != null) held.settle(reserved, r != null && !refused ? seen : 0, refused);
        }

        private void refuse() {
            over = true;
            body.onError(new TooLarge());   // first: a cancel completes the exchange with an error of its own
            upstream.cancel();
        }

        @Override public synchronized void onError(Throwable failure) {
            kept = null;
            if (!over) body.onError(failure);
        }

        @Override public synchronized void onComplete() {
            if (kept != null) completed = true;   // the end came with the piece that waits
            else if (!over) body.onComplete();
        }
    }

    /**
     * {@code URI.create}, minus the URL in its refusal: the JDK's message quotes the whole string,
     * userinfo and query included, and it reaches a run's failure text (#1166). A configuration the
     * hub refuses (#2683): the run says it as written, the pre-flight names it; the reason (a fixed
     * JDK phrase) and the index say where, like {@link Urls#whyNotAbsolute}. No cause: its message is
     * the same quote.
     */
    private static URI uri(String url) {
        try {
            return new URI(url);
        } catch (URISyntaxException e) {
            throw new ConfigValidationException("invalid URL: " + e.getReason() + " at index " + e.getIndex());
        }
    }

    static String buildUrl(String base, Map<String,String> q) {
        if (q == null || q.isEmpty()) return base;
        return base + (base.contains("?") ? "&" : "?") + formEncode(q);
    }

    /** {@code k=v&k=v}, each side {@code application/x-www-form-urlencoded} in UTF-8: a query string or a form body. */
    public static String formEncode(Map<String,String> fields) {
        return fields.entrySet().stream()
            .map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8) + "=" +
                      URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
            .collect(Collectors.joining("&"));
    }
}
