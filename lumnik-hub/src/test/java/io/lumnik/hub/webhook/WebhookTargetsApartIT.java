package io.lumnik.hub.webhook;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.tenant.TenantContext;
import io.lumnik.hub.event.EventOutboxRow;
import io.lumnik.hub.event.consumer.OutboxSweeper;
import io.lumnik.hub.event.consumer.SchedulerPausedProfile;
import io.lumnik.hub.testsupport.TestThreads;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.arc.ClientProxy;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.Transactional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.IntStream;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * #2742: a receiver that hangs delays its own deliveries, never another's, whose tenant it may not even be. It rests
 * after three timeouts in a row, and says so; then one delivery is tried, the oldest.
 */
@QuarkusTest
@TestProfile(SchedulerPausedProfile.class)
@Timeout(20)
class WebhookTargetsApartIT {

    private static final String CONSUMER = "apart";

    @InjectMock WebhookDeliveryService service;
    @Inject WebhookDeliveryRepository repository;
    @Inject OutboxSweeper sweeper;
    @Inject WebhookConsumer consumer;
    @Inject WebhookDispatcher dispatcher;
    @Inject EntityManager em;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    /** What was sent, "integration:event", in the order the receivers saw it. */
    private final List<String> sent = new CopyOnWriteArrayList<>();
    /** What a receiver of the test waits on: let go at its end, however it ends. */
    private final List<CountDownLatch> latches = new CopyOnWriteArrayList<>();
    private volatile Function<String, WebhookDeliveryService.DeliveryResult> answer = name -> ok();

    @BeforeEach
    void receivers() {
        clean();
        integration(1, "apart-good");
        integration(2, "apart-hang");
        when(service.deliver(any(), any(), any(), any())).thenAnswer(call -> {
            WebhookEndpoint ep = call.getArgument(0);
            String type = call.getArgument(1);
            sent.add(ep.getName().substring(6) + ":" + type.substring(type.lastIndexOf('.') + 1));
            return answer.apply(ep.getName().substring(6));
        });
    }

    @AfterEach
    void clean() {
        answer = name -> ok();
        latches.forEach(CountDownLatch::countDown);
        consumer.awaitDeliveries();
        execSql(adminDs, "DELETE FROM core.webhook_delivery WHERE event_type LIKE 'apart.%' OR (succeeded = FALSE AND attempts < 3)");
        execSql(adminDs, "DELETE FROM core.webhook_endpoint WHERE name LIKE 'apart-%'");
        execSql(adminDs, "DELETE FROM core.event_outbox");
        execSql(adminDs, "DELETE FROM core.event_consumer WHERE consumer_name = '" + CONSUMER + "'");
        sent.clear();
    }

    private void integration(long tenant, String name) {
        execSql(adminDs, "INSERT INTO core.webhook_endpoint (tenant_id, name, target_url, platform, auth_mode, event_types, enabled) "
            + "VALUES (" + tenant + ", '" + name + "', 'http://localhost:1/" + name + "', 'generic', 'NONE', '{" + name.replace('-', '.') + ".*}', TRUE)");
    }

    @Transactional
    void events(long tenant, String target, int from, int to) {
        em.createNativeQuery("SET LOCAL app.current_tenant = '0'").executeUpdate();
        for (int i = from; i <= to; i++) em.persist(EventOutboxRow.of(tenant, "apart." + target + "." + i, Map.of("n", i)));
    }

    private void drain() {
        TenantContext.runAsSystem(() -> sweeper.drain(CONSUMER, 100, consumer::batchProcessor));
    }

    private static WebhookDeliveryService.DeliveryResult ok() {
        return WebhookDeliveryService.DeliveryResult.success(200, "ok", 1);
    }

    private static WebhookDeliveryService.DeliveryResult silence() {
        return WebhookDeliveryService.DeliveryResult.timeout("no answer in time", 10_000);
    }

    private String one(String sql) {
        return Jdbc.query(adminDs, "WebhookTargetsApartIT", sql, ps -> {}, rs -> rs.getString(1)).getFirst();
    }

    private String attempts(String target) {
        return one("SELECT string_agg(attempts::text, ',' ORDER BY id) FROM core.webhook_delivery WHERE event_type LIKE 'apart." + target + ".%'");
    }

    private void theRestIsOver() {
        execSql(adminDs, "UPDATE core.webhook_endpoint SET resting_until = now() - INTERVAL '1 second' WHERE name = 'apart-hang'");
    }

    private String rest() {
        return one("SELECT rest_seconds::text FROM core.webhook_endpoint WHERE name = 'apart-hang'");
    }

    /** The audit's case: twenty events for a receiver that never answers, then one for another. It was 203 s late. */
    @Test
    void aTargetThatHangsDelaysNoOther() throws Exception {
        CountDownLatch hanging = latch();
        CountDownLatch both = new CountDownLatch(2);
        answer = name -> {
            both.countDown();
            if (name.equals("good")) return ok();
            await(hanging);
            return silence();
        };
        events(2, "hang", 1, 20);
        events(1, "good", 1, 1);

        drain();   // returns: the next batch is recorded whatever a receiver does
        both.await();

        assertThat(sent).as("one in flight for the target that hangs").containsExactlyInAnyOrder("hang:1", "good:1");
        hanging.countDown();
    }

    @Test
    void theOrderInsideATargetIsKept() {
        events(1, "good", 1, 30);
        drain();
        consumer.awaitDeliveries();
        assertThat(sent).containsExactlyElementsOf(IntStream.rangeClosed(1, 30).mapToObj(i -> "good:" + i).toList());
    }

    @Test
    void eightTargetsAtOnceAtMost() throws Exception {
        for (int i = 0; i < 12; i++) {
            integration(1, "apart-t" + i);
            events(1, "t" + i, 1, 2);
        }
        AtomicInteger now = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        Semaphore started = new Semaphore(0);
        CountDownLatch go = latch();
        answer = name -> {
            most.accumulateAndGet(now.incrementAndGet(), Math::max);
            started.release();
            await(go);
            now.decrementAndGet();
            return ok();
        };
        drain();
        started.acquire(8);
        go.countDown();
        consumer.awaitDeliveries();
        assertThat(most).hasValue(8);
        assertThat(sent).hasSize(24).doesNotHaveDuplicates();
    }

    /** Three timeouts, then silence towards it: what waits is not counted against it, and the integration says it. */
    @Test
    void aTargetRestsAfterThreeTimeoutsInARowAndSaysSo() {
        answer = name -> silence();
        events(2, "hang", 1, 6);
        drain();
        consumer.awaitDeliveries();
        assertThat(sent).containsExactly("hang:1", "hang:2", "hang:3");
        assertThat(rest()).isEqualTo("60");

        TenantContext.runAsSystem(consumer::retryBatch);
        assertThat(sent).as("the retry sweep waits too").hasSize(3);
        assertThat(attempts("hang")).isEqualTo("1,1,1,0,0,0");
        long id = Long.parseLong(one("SELECT id::text FROM core.webhook_endpoint WHERE name = 'apart-hang'"));
        given().headers(TestIdentity.tenantAndUser(2, 2)).get("/api/tenants/2/integrations/" + id).then().statusCode(200)
            .body("restingUntil", notNullValue());
    }

    /** The oldest is tried when the rest ends: no answer rests it twice as long, ten minutes at most. */
    @Test
    void aProbeThatTimesOutDoublesTheRestUpToTenMinutes() {
        answer = name -> silence();
        events(2, "hang", 1, 8);
        drain();
        consumer.awaitDeliveries();
        List<String> rests = new ArrayList<>(List.of(rest()));
        for (int i = 0; i < 5; i++) {
            sent.clear();
            theRestIsOver();
            TenantContext.runAsSystem(consumer::retryBatch);
            assertThat(sent).as("one try alone").hasSize(1);
            rests.add(rest());
        }
        assertThat(rests).containsExactly("60", "120", "240", "480", "600", "600");
        assertThat(attempts("hang")).as("two more tries of the first, two of the second, one of the third").isEqualTo("3,3,2,0,0,0,0,0");
    }

    @Test
    void aTargetThatAnswersAgainTakesItsQueueInOrder() {
        answer = name -> silence();
        events(2, "hang", 1, 5);
        drain();
        consumer.awaitDeliveries();
        sent.clear();
        answer = name -> ok();
        theRestIsOver();
        TenantContext.runAsSystem(() -> dispatcher.wakeAll(false));   // the 5 s tick, which finds the rest over first
        consumer.awaitDeliveries();
        assertThat(sent).containsExactly("hang:1", "hang:2", "hang:3", "hang:4", "hang:5");
        assertThat(rest()).isEqualTo("0");
    }

    /** A 500 is an answer: retried as before, no rest; and it ends a row of timeouts. */
    @Test
    void aRefusalIsNoSilence() {
        AtomicInteger n = new AtomicInteger();
        answer = name -> n.incrementAndGet() % 3 == 0 ? WebhookDeliveryService.DeliveryResult.httpFailure(500, "", 1) : silence();
        events(2, "hang", 1, 9);
        drain();
        consumer.awaitDeliveries();
        assertThat(sent).hasSize(9);
        assertThat(rest()).isEqualTo("0");
    }

    /** A connection refused is no answer: it neither starts a rest nor ends one, and a queue is not burnt against it. */
    @Test
    void aTargetThatCannotBeReachedRestsOnAndIsNotCountedAsAnswering() {
        answer = name -> silence();
        events(2, "hang", 1, 6);
        drain();
        consumer.awaitDeliveries();
        sent.clear();
        answer = name -> WebhookDeliveryService.DeliveryResult.failure("connection refused", 0, 1);
        theRestIsOver();
        TenantContext.runAsSystem(consumer::retryBatch);
        assertThat(sent).containsExactly("hang:1");
        assertThat(rest()).isEqualTo("120");
        assertThat(attempts("hang")).isEqualTo("2,1,1,0,0,0");
    }

    /** Events keep a target's pass going: a retry sweep asked for meanwhile takes its turn in it. */
    @Test
    void aFailedDeliveryIsRetriedOnATargetThatNeverStopsReceiving() throws Exception {
        CountDownLatch fifth = new CountDownLatch(5);
        CountDownLatch swept = latch();
        AtomicInteger n = new AtomicInteger();
        answer = name -> {
            int sending = n.incrementAndGet();
            fifth.countDown();
            if (sending == 5) await(swept);
            return sending == 1 ? WebhookDeliveryService.DeliveryResult.httpFailure(503, "", 1) : ok();
        };
        events(1, "good", 1, 10);
        drain();
        fifth.await();
        TenantContext.runAsSystem(() -> dispatcher.wakeAll(true));
        swept.countDown();
        consumer.awaitDeliveries();
        assertThat(sent).startsWith("good:1", "good:2", "good:3", "good:4", "good:5", "good:1", "good:6").hasSize(11);
    }

    /** Switched off, it keeps what waits; switched on, it takes it. */
    @Test
    void anIntegrationSwitchedOffKeepsItsQueue() {
        answer = name -> silence();
        events(2, "hang", 1, 4);
        drain();
        consumer.awaitDeliveries();
        long id = Long.parseLong(one("SELECT id::text FROM core.webhook_endpoint WHERE name = 'apart-hang'"));
        given().headers(TestIdentity.tenantAndUser(2, 2)).contentType("application/json").body("{\"enabled\":false}")
            .put("/api/tenants/2/integrations/" + id).then().statusCode(200).body("restingUntil", notNullValue());
        answer = name -> ok();
        sent.clear();
        theRestIsOver();
        TenantContext.runAsSystem(consumer::retryBatch);
        assertThat(sent).isEmpty();
        assertThat(attempts("hang")).isEqualTo("1,1,1,0");
        given().headers(TestIdentity.tenantAndUser(2, 2)).contentType("application/json").body("{\"enabled\":true}")
            .put("/api/tenants/2/integrations/" + id).then().statusCode(200);
        TenantContext.runAsSystem(consumer::retryBatch);
        assertThat(sent).containsExactly("hang:1", "hang:2", "hang:3", "hang:4");
    }

    /** Switched on after months, it sends what is still within the retention only: said before, and held to between two purges. */
    @Test
    void aQueuePastItsAgeIsNotSentAndTheIntegrationSaysWhatWaits() {
        long id = Long.parseLong(one("SELECT id::text FROM core.webhook_endpoint WHERE name = 'apart-hang'"));
        execSql(adminDs, "UPDATE core.webhook_endpoint SET enabled = FALSE WHERE id = " + id);
        for (int days : new int[] {91, 89, 1}) execSql(adminDs, "INSERT INTO core.webhook_delivery (tenant_id, endpoint_id, event_type, payload, attempts, succeeded, attempted_at) "
            + "VALUES (2, " + id + ", 'apart.hang." + days + "', '{}', 0, FALSE, now() - INTERVAL '" + days + " days')");

        var said = given().headers(TestIdentity.tenantAndUser(2, 2)).get("/api/tenants/2/integrations/" + id).then().statusCode(200)
            .body("enabled", equalTo(false)).body("waiting", equalTo(2)).extract();
        OffsetDateTime since = OffsetDateTime.parse(said.path("waitingSince"));
        assertThat(since).isBefore(OffsetDateTime.now().minusDays(88));
        assertThat(OffsetDateTime.parse(said.path("waitingDroppedAt"))).isEqualTo(since.plusDays(90));
        given().headers(TestIdentity.tenantAndUser(2, 2)).get("/api/tenants/2/integrations").then().statusCode(200)
            .body("find { it.id == " + id + " }.waiting", equalTo(2));

        given().headers(TestIdentity.tenantAndUser(2, 2)).contentType("application/json").body("{\"enabled\":true}")
            .put("/api/tenants/2/integrations/" + id).then().statusCode(200).body("waiting", equalTo(2));
        TenantContext.runAsSystem(consumer::retryBatch);
        assertThat(sent).containsExactly("hang:89", "hang:1");
        given().headers(TestIdentity.tenantAndUser(2, 2)).get("/api/tenants/2/integrations/" + id).then().statusCode(200)
            .body("waiting", equalTo(0)).body("$", not(hasKey("waitingSince")));
    }

    /** A number of days no date can hold means for ever: it stops neither the sending nor the list. */
    @Test
    void aRetentionPastAnyDateIsForEver() {
        WebhookDeliveryRepository deliveries = ClientProxy.unwrap(repository);
        int configured = deliveries.keptDays;
        try {
            deliveries.keptDays = 9_999_999;
            events(1, "good", 1, 1);
            drain();
            consumer.awaitDeliveries();
            assertThat(sent).containsExactly("good:1");
            given().headers(TestIdentity.tenantAndUser(1, 1)).get("/api/tenants/1/integrations").then().statusCode(200);
        } finally {
            deliveries.keptDays = configured;
        }
    }

    /** What happens while it is off is not kept for it: only what waited before is. */
    @Test
    void anEventRaisedWhileTheIntegrationIsOffIsNotKeptForIt() {
        execSql(adminDs, "UPDATE core.webhook_endpoint SET enabled = FALSE WHERE name = 'apart-hang'");
        events(2, "hang", 1, 1);
        drain();
        assertThat(one("SELECT count(*)::text FROM core.webhook_delivery WHERE event_type LIKE 'apart.hang.%'")).isEqualTo("0");
    }

    /** An Error in a lane ends that lane, not the integration's deliveries. */
    @Test
    void anErrorDoesNotStopATargetForGood() {
        AtomicInteger n = new AtomicInteger();
        answer = name -> {
            if (n.incrementAndGet() == 1) throw new LinkageError("a class gone");
            return ok();
        };
        events(1, "good", 1, 2);
        drain();
        consumer.awaitDeliveries();
        execSql(adminDs, "UPDATE core.webhook_delivery SET claimed_until = now() - INTERVAL '1 second' WHERE event_type LIKE 'apart.good.%'");
        TenantContext.runAsSystem(consumer::retryBatch);
        assertThat(sent).containsExactly("good:1", "good:1", "good:2");
    }

    /** Another address, or the integration put back: tried at once. */
    @Test
    void anEditEndsTheRest() {
        answer = name -> silence();
        events(2, "hang", 1, 4);
        drain();
        consumer.awaitDeliveries();
        long id = Long.parseLong(one("SELECT id::text FROM core.webhook_endpoint WHERE name = 'apart-hang'"));
        answer = name -> ok();
        sent.clear();
        given().headers(TestIdentity.tenantAndUser(2, 2)).contentType("application/json").body("{\"targetUrl\":\"http://localhost:1/new\"}")
            .put("/api/tenants/2/integrations/" + id).then().statusCode(200).body("$", not(hasKey("restingUntil")));
        consumer.awaitDeliveries();   // no tick: the edit wakes it
        assertThat(sent).containsExactly("hang:1", "hang:2", "hang:3", "hang:4");
    }

    /** A person's replay waits for the delivery in flight, goes before the rest of the queue, and the queue keeps its order. */
    @Test
    void aReplayWaitsForTheDeliveryInFlight() throws Exception {
        long id = Long.parseLong(one("SELECT id::text FROM core.webhook_endpoint WHERE name = 'apart-hang'"));
        long delivery = Long.parseLong(one("INSERT INTO core.webhook_delivery (tenant_id, endpoint_id, event_type, payload, attempts, succeeded) "
            + "VALUES (2, " + id + ", 'apart.hang.old', '{}', 1, TRUE) RETURNING id::text"));
        CountDownLatch open = latch();
        CountDownLatch first = new CountDownLatch(1);
        AtomicInteger now = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        answer = name -> {
            most.accumulateAndGet(now.incrementAndGet(), Math::max);
            first.countDown();
            await(open);
            now.decrementAndGet();
            return ok();
        };
        events(2, "hang", 1, 3);
        drain();
        first.await();

        CompletableFuture<Integer> replay = replay(id, delivery);
        Thread.sleep(700);
        assertThat(sent).as("one in flight, whoever asks").containsExactly("hang:1");
        assertThat(replay).isNotDone();
        open.countDown();

        assertThat(replay.get()).isEqualTo(200);
        consumer.awaitDeliveries();
        assertThat(sent).containsExactly("hang:1", "hang:old", "hang:2", "hang:3");
        assertThat(most).hasValue(1);
    }

    /** Two people at once take turns too. */
    @Test
    void twoTestsOfOneTargetTakeTurns() throws Exception {
        long id = Long.parseLong(one("SELECT id::text FROM core.webhook_endpoint WHERE name = 'apart-hang'"));
        CountDownLatch open = latch();
        CountDownLatch first = new CountDownLatch(1);
        answer = name -> {
            first.countDown();
            await(open);
            return ok();
        };
        CompletableFuture<Integer> one = test(id);
        first.await();
        CompletableFuture<Integer> two = test(id);
        Thread.sleep(500);
        assertThat(sent).hasSize(1);
        open.countDown();
        assertThat(List.of(one.get(), two.get())).containsOnly(200);
        assertThat(sent).hasSize(2);
    }

    /** The eight at once count every POST: a ninth target's test waits for a place. */
    @Test
    void aTestIsOneOfTheEight() throws Exception {
        CountDownLatch open = latch();
        CountDownLatch eight = new CountDownLatch(WebhookDispatcher.AT_ONCE);
        answer = name -> {
            eight.countDown();
            await(open);
            return ok();
        };
        for (int i = 0; i < WebhookDispatcher.AT_ONCE; i++) {
            integration(1, "apart-t" + i);
            events(1, "t" + i, 1, 1);
        }
        drain();
        eight.await();
        CompletableFuture<Integer> test = test(Long.parseLong(one("SELECT id::text FROM core.webhook_endpoint WHERE name = 'apart-hang'")));
        Thread.sleep(500);
        assertThat(sent).hasSize(WebhookDispatcher.AT_ONCE);
        open.countDown();
        assertThat(test.get()).isEqualTo(200);
    }

    /** A rest holds the queue, never a person: a test reaches the target at once, and its answer lets the queue go. */
    @Test
    void aTestReachesATargetThatRests() throws Exception {
        answer = name -> silence();
        events(2, "hang", 1, 4);
        drain();
        consumer.awaitDeliveries();
        assertThat(rest()).isEqualTo("60");
        answer = name -> ok();
        sent.clear();
        assertThat(test(Long.parseLong(one("SELECT id::text FROM core.webhook_endpoint WHERE name = 'apart-hang'"))).get()).isEqualTo(200);
        consumer.awaitDeliveries();
        assertThat(sent).containsExactly("hang:created", "hang:1", "hang:2", "hang:3", "hang:4");
    }

    /** Deleted while the replay waited: it receives nothing more, by any door. */
    @Test
    void anIntegrationDeletedDuringTheWaitReceivesNothing() throws Exception {
        long id = Long.parseLong(one("SELECT id::text FROM core.webhook_endpoint WHERE name = 'apart-hang'"));
        CountDownLatch open = latch();
        CountDownLatch first = new CountDownLatch(1);
        answer = name -> {
            first.countDown();
            await(open);
            return ok();
        };
        events(2, "hang", 1, 1);
        drain();
        first.await();
        CompletableFuture<Integer> test = test(id);
        Thread.sleep(300);
        given().headers(TestIdentity.tenantAndUser(2, 2)).delete("/api/tenants/2/integrations/" + id).then().statusCode(204);
        open.countDown();
        assertThat(test.get()).isEqualTo(404);
        assertThat(sent).containsExactly("hang:1");
    }

    /** What people ask takes four places at most: the queues keep the others. */
    @Test
    void whatPeopleAskLeavesPlacesToTheQueues() throws Exception {
        CountDownLatch open = latch();
        CountDownLatch queue = new CountDownLatch(1);
        answer = name -> {
            if (name.equals("good")) queue.countDown();
            else await(open);
            return ok();
        };
        List<CompletableFuture<Integer>> asked = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            integration(2, "apart-t" + i);
            asked.add(test(Long.parseLong(one("SELECT id::text FROM core.webhook_endpoint WHERE name = 'apart-t" + i + "'"))));
        }
        Thread.sleep(700);
        assertThat(sent).hasSize(WebhookDispatcher.ASKED_AT_ONCE);
        events(1, "good", 1, 1);
        drain();
        queue.await();
        open.countDown();
        for (CompletableFuture<Integer> one : asked) assertThat(one.get()).isEqualTo(200);
    }

    /** The hub stops: a test that waits is told so, and starts no POST. */
    @Test
    void aStopStartsNoPostAPersonAsked() throws Exception {
        WebhookDispatcher stops = ClientProxy.unwrap(dispatcher);
        try {
            stops.stopping = true;
            assertThat(test(Long.parseLong(one("SELECT id::text FROM core.webhook_endpoint WHERE name = 'apart-hang'"))).get()).isEqualTo(503);
        } finally {
            stops.stopping = false;
        }
        assertThat(sent).isEmpty();
    }

    /** A turn that does not come is said, and nothing was sent; the target is let go. */
    @Test
    void aReplayWhoseTurnDoesNotComeSendsNothing() throws Exception {
        WebhookDispatcher asked = ClientProxy.unwrap(dispatcher);
        Duration patience = asked.patience;
        CountDownLatch open = latch();
        CountDownLatch first = new CountDownLatch(1);
        answer = name -> {
            first.countDown();
            await(open);
            return ok();
        };
        events(2, "hang", 1, 2);
        drain();
        first.await();
        try {
            asked.patience = Duration.ofMillis(300);
            assertThat(test(Long.parseLong(one("SELECT id::text FROM core.webhook_endpoint WHERE name = 'apart-hang'"))).get()).isEqualTo(503);
        } finally {
            asked.patience = patience;
        }
        assertThat(one("SELECT count(*)::text FROM core.webhook_endpoint WHERE name = 'apart-hang' AND asked_until IS NOT NULL")).isEqualTo("0");
        open.countDown();
        consumer.awaitDeliveries();
        assertThat(sent).containsExactly("hang:1", "hang:2");
    }

    private CompletableFuture<Integer> replay(long id, long delivery) {
        return CompletableFuture.supplyAsync(() -> given().headers(TestIdentity.tenantAndUser(2, 2)).contentType("application/json")
            .post("/api/tenants/2/integrations/" + id + "/deliveries/" + delivery + "/replay").statusCode(), TestThreads.OWN);
    }

    private CompletableFuture<Integer> test(long id) {
        return CompletableFuture.supplyAsync(() -> given().headers(TestIdentity.tenantAndUser(2, 2)).contentType("application/json")
            .body("{\"eventType\":\"org.created\"}").post("/api/tenants/2/integrations/" + id + "/test").statusCode(), TestThreads.OWN);
    }

    private CountDownLatch latch() {
        CountDownLatch latch = new CountDownLatch(1);
        latches.add(latch);
        return latch;
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
