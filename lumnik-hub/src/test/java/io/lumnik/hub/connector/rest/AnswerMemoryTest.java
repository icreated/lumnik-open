package io.lumnik.hub.connector.rest;

import com.sun.net.httpserver.HttpServer;
import io.lumnik.hub.connector.api.types.RunScope;
import io.lumnik.hub.connector.runtime.OwnedRunScope;
import io.lumnik.hub.testsupport.TestOutbound;
import io.lumnik.hub.testsupport.TestThreads;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * #2740: the runs that hold a large answer take turns, so what they hold together stays within the heap. Here a heap of
 * 256 MiB: 8 MiB of answers at once, 16 MiB for one.
 */
@Timeout(60)
class AnswerMemoryTest {

    private static final int MIB = 1024 * 1024;

    private final AnswerMemory memory = new AnswerMemory(256L * MIB);
    private final RestHttpClient http = new RestHttpClient(TestOutbound.ADDRESSES);
    private final OwnedRunScope first = new OwnedRunScope("first");
    private final OwnedRunScope second = new OwnedRunScope("second");
    private final AtomicInteger asked = new AtomicInteger();
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
    private final Map<String, Integer> asks = new ConcurrentHashMap<>();
    private HttpServer server;

    /** {@code /<MiB>} answers that many, {@code /chunked/<MiB>} without saying its length, {@code /cut/<MiB>} stops after two, {@code /expired/<MiB>} refuses the second request, {@code /grows/<MiB>} answers two the first time. */
    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(threads);
        server.createContext("/", x -> {
            asked.incrementAndGet();
            String path = x.getRequestURI().getPath();
            if (path.startsWith("/expired") && asks.merge(path, 1, Integer::sum) == 2) {
                x.sendResponseHeaders(401, -1);
                x.close();
                return;
            }
            int size = path.startsWith("/grows") && asks.merge(path, 1, Integer::sum) == 1 ? 2 * MIB : Integer.parseInt(path.substring(path.lastIndexOf('/') + 1)) * MIB;
            x.sendResponseHeaders(200, path.contains("chunked") && size > 2 * MIB ? 0 : size);
            byte[] line = "x".repeat(MIB).getBytes();
            try (OutputStream out = x.getResponseBody()) {
                for (int sent = 0; sent < size; sent += MIB) {
                    if (path.startsWith("/cut") && sent == 2 * MIB) {
                        x.close();   // the connection with it
                        return;
                    }
                    out.write(line);
                }
            } catch (IOException stoppedReading) {
                // the hub read no further: its turn had not come
            }
        });
        server.start();
    }

    @AfterEach
    void stop() {
        first.close();
        second.close();
        server.stop(0);
        threads.shutdownNow();
        assertThat(memory.idle()).as("a run that ended holds nothing").isTrue();
    }

    private int read(OwnedRunScope run, String... paths) {
        return memory.reading(run, () -> {
            int read = 0;
            for (String path : paths) read += fetch(path);
            return read;
        });
    }

    private int fetch(String path) {
        try {
            return http.execute(RestRequest.get(url(path))).body().length();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private int post(String path) {
        try {
            return http.execute(new RestRequest("POST", url(path), Map.of(), Map.of(), "{}")).body().length();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private String url(String path) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + path;
    }

    @Test
    void aSecondLargeAnswerWaitsUntilTheFirstRunHasWrittenItsRows() throws Exception {
        assertThat(read(first, "/6")).isEqualTo(6 * MIB);
        CompletableFuture<Integer> waiting = CompletableFuture.supplyAsync(() -> read(second, "/6"), TestThreads.OWN);
        while (asked.get() < 2) Thread.sleep(5);
        Thread.sleep(200);
        assertThat(waiting).as("the first run still holds its rows").isNotDone();

        assertThat(read(first)).as("the first run's next read gives them back").isZero();

        assertThat(waiting.get()).isEqualTo(6 * MIB);
        assertThat(asked).as("asked again once its turn came, nothing held meanwhile").hasValue(3);
    }

    @Test
    void theEndOfARunGivesItsTurn() throws Exception {
        read(first, "/8");
        CompletableFuture<Integer> waiting = CompletableFuture.supplyAsync(() -> read(second, "/chunked/5"), TestThreads.OWN);
        while (asked.get() < 2) Thread.sleep(5);
        first.close();
        assertThat(waiting.get()).isEqualTo(5 * MIB);
    }

    @Test
    void smallAnswersWaitForNobody() {
        read(first, "/8");
        assertThat(read(second, "/1")).isEqualTo(MIB);
    }

    /** One without a length counts as the largest while it arrives, then for what it weighed. */
    @Test
    void anAnswerOfNoDeclaredLengthGivesBackWhatItDidNotWeigh() {
        read(first, "/chunked/2");
        assertThat(read(second, "/6")).isEqualTo(6 * MIB);
    }

    /** Larger than the share itself: it goes alone, never waits for ever. The pages of one chunk add up. */
    @Test
    void oneRunAloneReadsWhateverTheHeapCarries() {
        assertThat(read(first, "/12")).isEqualTo(12 * MIB);
        assertThat(read(first, "/5", "/5", "/5")).isEqualTo(15 * MIB);
    }

    /** Two runs whose reads cannot be cut: once large, each goes alone, and neither waits for the other's end holding any. */
    @Test
    void readsThatCannotBeCutGoOneAfterTheOther() throws Exception {
        List<CompletableFuture<Integer>> both = Stream.of(first, second).map(run -> CompletableFuture.supplyAsync(() -> {
            int read = memory.reading(run, () -> {
                AnswerMemory.readWhole();
                return fetch("/2") + fetch("/2") + fetch("/2");
            });
            run.close();
            return read;
        }, TestThreads.OWN)).toList();
        for (CompletableFuture<Integer> one : both) assertThat(one.get()).isEqualTo(6 * MIB);
    }

    /** Small pages of a read that cannot be cut add up to a large one, and wait like it. */
    @Test
    void smallPagesAddUpToATurn() throws Exception {
        read(first, "/8");
        CompletableFuture<Integer> waiting = CompletableFuture.supplyAsync(() -> memory.reading(second, () -> {
            AnswerMemory.readWhole();
            return fetch("/1") + fetch("/1") + fetch("/1");
        }), TestThreads.OWN);
        while (asked.get() < 3) Thread.sleep(5);
        Thread.sleep(300);
        assertThat(waiting).isNotDone();
        first.close();
        assertThat(waiting.get()).isEqualTo(3 * MIB);
    }

    /** A source that hands its rows out once is asked once: the reading pauses, and goes on when the turn comes. */
    @Test
    void aRequestThatIsNoGetIsNeverSentTwice() throws Exception {
        read(first, "/8");
        CompletableFuture<Integer> waiting = CompletableFuture.supplyAsync(() -> memory.reading(second, () -> post("/6")), TestThreads.OWN);
        while (asked.get() < 2) Thread.sleep(5);
        Thread.sleep(1200);
        assertThat(waiting).isNotDone();
        first.close();
        assertThat(waiting.get()).isEqualTo(6 * MIB);
        assertThat(asked).hasValue(2);
    }

    /** The source hangs up while the reading is paused: its failure is told, as the retried one it is. */
    @Test
    void aSourceThatHangsUpDuringThePauseIsAnInputFailure() throws Exception {
        read(first, "/8");
        CompletableFuture<Integer> waiting = CompletableFuture.supplyAsync(() -> memory.reading(second, () -> post("/cut/6")), TestThreads.OWN);
        while (asked.get() < 2) Thread.sleep(5);
        Thread.sleep(1200);
        first.close();
        assertThatThrownBy(waiting::get).hasRootCauseInstanceOf(IOException.class);
    }

    /** The credential expired during the wait: the renewed request goes at once, before the runs that came later. */
    @Test
    void aRefusedCredentialKeepsItsTurn() throws Exception {
        read(first, "/8");
        CompletableFuture<Integer> renewed = CompletableFuture.supplyAsync(() -> memory.reading(second, () -> {
            assertThat(fetch("/expired/6")).isZero();
            return fetch("/6");
        }), TestThreads.OWN);
        while (asked.get() < 2) Thread.sleep(5);
        Thread.sleep(300);
        try (OwnedRunScope third = new OwnedRunScope("third")) {
            CompletableFuture<Integer> later = CompletableFuture.supplyAsync(() -> memory.reading(third, () -> post("/8")), TestThreads.OWN);
            Thread.sleep(1500);
            first.close();
            assertThat(renewed.get()).isEqualTo(6 * MIB);
            assertThat(later).as("it came later").isNotDone();
            second.close();
            assertThat(later.get()).isEqualTo(8 * MIB);
        }
    }

    /** A small refusal's turn is not enough for the large answer after it: the rest is asked for, holding none. */
    @Test
    void aTurnKeptIsCompletedForALargerAnswer() throws Exception {
        read(first, "/5");
        CompletableFuture<Integer> grows = CompletableFuture.supplyAsync(() -> memory.reading(second, () -> fetch("/2") + fetch("/6")), TestThreads.OWN);
        while (asked.get() < 3) Thread.sleep(5);
        Thread.sleep(300);
        assertThat(grows).as("three are free, two of them its own").isNotDone();
        try (OwnedRunScope third = new OwnedRunScope("third")) {
            first.close();
            assertThat(grows.get()).isEqualTo(8 * MIB);
            CompletableFuture<Integer> later = CompletableFuture.supplyAsync(() -> read(third, "/3"), TestThreads.OWN);
            Thread.sleep(300);
            assertThat(later).as("the second run holds all eight").isNotDone();
            second.close();
            assertThat(later.get()).isEqualTo(3 * MIB);
        }
    }

    /** Asked again after its wait, the source answers more than what the turn was for: the rest is waited for too. */
    @ParameterizedTest
    @ValueSource(strings = {"/grows/6", "/grows-chunked/6"})
    void anAnswerLargerThanTheOneItsTurnWasForWaitsAgain(String path) throws Exception {
        read(first, "/8");
        CompletableFuture<Integer> waiting = CompletableFuture.supplyAsync(() -> read(second, path), TestThreads.OWN);
        while (asked.get() < 2) Thread.sleep(5);
        Thread.sleep(300);
        try (OwnedRunScope third = new OwnedRunScope("third")) {
            CompletableFuture<Integer> others = CompletableFuture.supplyAsync(() -> read(third, "/6"), TestThreads.OWN);
            while (asked.get() < 3) Thread.sleep(5);
            Thread.sleep(300);
            first.close();   // two of the eight for the second run, six for the third
            assertThat(others.get()).isEqualTo(6 * MIB);
            Thread.sleep(500);
            assertThat(waiting).as("twelve would be held together, of eight").isNotDone();
            third.close();
            assertThat(waiting.get()).isEqualTo(6 * MIB);
            assertThat(asks.get(path)).as("asked three times at most").isLessThanOrEqualTo(3);
        }
    }

    /** First come, first served: a run that asks later, for less, does not pass before the one that waits. */
    @Test
    void whoWaitsIsNotPassedBy() throws Exception {
        read(first, "/3");
        CompletableFuture<Integer> waiting = CompletableFuture.supplyAsync(() -> read(second, "/8"), TestThreads.OWN);
        while (asked.get() < 2) Thread.sleep(5);
        Thread.sleep(300);
        try (OwnedRunScope third = new OwnedRunScope("third")) {
            CompletableFuture<Integer> later = CompletableFuture.supplyAsync(() -> read(third, "/3"), TestThreads.OWN);
            Thread.sleep(300);
            assertThat(later).as("five are free, and one waits for eight").isNotDone();
            first.close();
            assertThat(waiting.get()).isEqualTo(8 * MIB);
            second.close();
            assertThat(later.get()).isEqualTo(3 * MIB);
        }
    }

    /** A run that waits its turn says so, one that reads its source does not. */
    @Test
    void aRunThatWaitsItsTurnSaysSo() throws Exception {
        List<Boolean> said = new CopyOnWriteArrayList<>();
        RunScope telling = new RunScope() {
            @Override public <T extends AutoCloseable> T resource(Object key, Supplier<T> factory) { return second.resource(key, factory); }
            @Override public void invalidate(Object key) { second.invalidate(key); }
            @Override public void waitsItsTurn(boolean waits) { said.add(waits); }
        };
        memory.reading(telling, () -> fetch("/6"));
        assertThat(said).as("its turn was free").isEmpty();
        memory.reading(telling, () -> 0);
        read(first, "/8");
        CompletableFuture<Integer> waiting = CompletableFuture.supplyAsync(() -> memory.reading(telling, () -> fetch("/6")), TestThreads.OWN);
        while (said.isEmpty()) Thread.sleep(5);
        assertThat(said).containsExactly(true);
        first.close();
        assertThat(waiting.get()).isEqualTo(6 * MIB);
        assertThat(said).containsExactly(true, false);
    }

    /** A cancel reaches a run that waits, and leaves nothing taken. */
    @Test
    void aRunThatWaitsIsCancelled() throws Exception {
        read(first, "/8");
        AtomicReference<Throwable> ended = new AtomicReference<>();
        Thread run = Thread.ofVirtual().start(() -> {
            try {
                read(second, "/6");
            } catch (Throwable t) {
                ended.set(t);
            }
        });
        while (asked.get() < 2) Thread.sleep(5);
        Thread.sleep(200);
        run.interrupt();
        run.join();
        assertThat(ended.get()).hasCauseInstanceOf(InterruptedException.class);
    }

    @Test
    void aFailedAnswerCountsForNothing() {
        RestHttpClient capped = RestHttpClient.cappedAt(TestOutbound.ADDRESSES, 3L * MIB);
        String at = "http://127.0.0.1:" + server.getAddress().getPort();
        memory.reading(first, () -> {
            assertThatThrownBy(() -> capped.execute(RestRequest.get(at + "/chunked/7"))).isInstanceOf(ResponseTooLargeException.class);
            assertThatThrownBy(() -> capped.execute(RestRequest.get("http://127.0.0.1:1/7"))).isInstanceOf(IOException.class);
            return null;
        });
        assertThat(memory.idle()).isTrue();
    }

    /** The chunk ends with the page that made it large, small pages adding up; a read that cannot be cut is refused. */
    @Test
    void theChunkEndsByItsWeight() {
        memory.reading(first, () -> {
            assertThat(AnswerMemory.chunkFull()).isFalse();
            fetch("/1");
            assertThat(AnswerMemory.chunkFull()).isFalse();
            fetch("/1");
            assertThat(AnswerMemory.chunkFull()).isTrue();
            fetch("/8");
            AnswerMemory.requireWithinHeap();
            fetch("/7");
            assertThatThrownBy(AnswerMemory::requireWithinHeap).hasMessageContaining("weigh together more than 16 MiB");
            return null;
        });
        assertThat(AnswerMemory.chunkFull()).as("outside a run").isFalse();
    }

    /** What a person asks waits a moment, then is told the hub is busy, not that the source failed. */
    @Test
    void aPersonIsToldTheHubIsBusy() throws Exception {
        assertThat(memory.once(() -> fetch("/6"))).isEqualTo(6 * MIB);
        assertThat(memory.idle()).isTrue();
        read(first, "/8");
        assertThatThrownBy(() -> memory.once(() -> http.execute(RestRequest.get(url("/6")))))
            .isInstanceOf(AnswerMemory.HubBusyException.class).hasMessageContaining("try again in a moment");
    }

    /** #2002's cap follows the heap: 1/16 of it, whatever the operator allows. */
    @Test
    void theLargestAnswerFollowsTheHeap() {
        assertThat(memory.most()).isEqualTo(16L * MIB);
        assertThat(new AnswerMemory(10).most()).isEqualTo(MIB);
    }
}
