package io.lumnik.hub.event;

import io.lumnik.common.tenant.TenantContext;
import io.lumnik.hub.event.EventOutboxRow.Position;
import io.lumnik.hub.event.consumer.SchedulerPausedProfile;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.testsupport.TenantPause;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.Transactional;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
@TestProfile(SchedulerPausedProfile.class)
class EventRetentionPurgerIT {

    @Inject EventRetentionPurger purger;
    @Inject EventHorizonWatch watch;
    @Inject EntityManager em;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @BeforeEach
    @Transactional
    void clean() {
        deleteTestEvents();
        // Scheduler is paused (profile): safe to clear ALL cursors so MIN() is fully ours.
        em.createNativeQuery("DELETE FROM core.event_consumer").executeUpdate();
    }

    /** A 60-day-old event, and its place in the reading order (xact_id, id). */
    @Transactional
    Position seedOldEvent(String type) {
        em.createNativeQuery("SET LOCAL app.current_tenant = '0'").executeUpdate();
        em.createNativeQuery("""
            INSERT INTO core.event_outbox (tenant_id, event_type, payload, occurred_at, created_at)
            VALUES (1, :t, '{}'::jsonb, NOW() - INTERVAL '60 days', NOW() - INTERVAL '60 days')
            """).setParameter("t", type).executeUpdate();
        return position(type);
    }

    /** The same, with an explicit transaction id: fabricates a later id from an earlier transaction. */
    @Transactional
    Position seedOldEvent(String type, long xactId) {
        em.createNativeQuery("SET LOCAL app.current_tenant = '0'").executeUpdate();
        em.createNativeQuery("""
            INSERT INTO core.event_outbox (tenant_id, event_type, payload, occurred_at, created_at, xact_id)
            VALUES (1, :t, '{}'::jsonb, NOW() - INTERVAL '60 days', NOW() - INTERVAL '60 days', :x)
            """).setParameter("t", type).setParameter("x", xactId).executeUpdate();
        return position(type);
    }

    private Position position(String type) {
        Object[] row = (Object[]) em.createNativeQuery(
            "SELECT xact_id, id FROM core.event_outbox WHERE event_type = :t ORDER BY id DESC LIMIT 1")
            .setParameter("t", type).getSingleResult();
        return new Position(((Number) row[0]).longValue(), ((Number) row[1]).longValue());
    }

    /** The fabricated transaction ids stand above any real one: never leave them to the next class. */
    @AfterEach
    @Transactional
    void dropTestEvents() {
        deleteTestEvents();
        em.createNativeQuery("DELETE FROM core.event_dead_letter WHERE consumer_name LIKE 'purge-%'").executeUpdate();
        em.createNativeQuery("DELETE FROM core.notification_delivery WHERE recipient LIKE '%@purge.local'").executeUpdate();
    }

    /** This class's events, decisions and acks; called inside the caller's transaction. */
    private void deleteTestEvents() {
        em.createNativeQuery("SET LOCAL app.current_tenant = '0'").executeUpdate();
        em.createNativeQuery("DELETE FROM core.event_outbox WHERE event_type LIKE 'purge.test.%' OR event_type LIKE 'decision.purge.test.%' "
            + "OR (event_type = 'annotation.decision.acked' AND payload->>'t' = 'purge-test')").executeUpdate();
    }

    @Transactional
    void seedConsumer(String name, Position last) {
        em.createNativeQuery("SET LOCAL app.current_tenant = '0'").executeUpdate();
        em.createNativeQuery(
            "INSERT INTO core.event_consumer (consumer_name, last_xact_id, last_event_id) VALUES (:n, :x, :i)")
          .setParameter("n", name).setParameter("x", last.xact()).setParameter("i", last.id()).executeUpdate();
    }

    @Transactional
    long countTestEvents() {
        em.createNativeQuery("SET LOCAL app.current_tenant = '0'").executeUpdate();
        return ((Number) em.createNativeQuery(
            "SELECT count(*) FROM core.event_outbox WHERE event_type LIKE 'purge.test.%'")
            .getSingleResult()).longValue();
    }

    @Transactional
    void seedLetter(String consumer, long eventId, String replayedAgo) {
        em.createNativeQuery("SET LOCAL app.current_tenant = '0'").executeUpdate();
        em.createNativeQuery("INSERT INTO core.event_dead_letter (consumer_name, event_id, tenant_id, error, envelope, replayed_at) "
            + "VALUES (:c, :e, 1, 'X', '{}'::jsonb, " + (replayedAgo == null ? "NULL" : "NOW() - INTERVAL '" + replayedAgo + "'") + ")")
          .setParameter("c", consumer).setParameter("e", eventId).executeUpdate();
    }

    @Transactional
    void seedOldOpenLetter(String consumer, long eventId) {
        em.createNativeQuery("SET LOCAL app.current_tenant = '0'").executeUpdate();
        em.createNativeQuery("INSERT INTO core.event_dead_letter (consumer_name, event_id, tenant_id, error, envelope, failed_at) "
            + "VALUES (:c, :e, 1, 'X', '{}'::jsonb, NOW() - INTERVAL '60 days')")
          .setParameter("c", consumer).setParameter("e", eventId).executeUpdate();
    }

    @Transactional
    long countLetters() {
        em.createNativeQuery("SET LOCAL app.current_tenant = '0'").executeUpdate();
        return ((Number) em.createNativeQuery("SELECT count(*) FROM core.event_dead_letter WHERE consumer_name LIKE 'purge-%'")
            .getSingleResult()).longValue();
    }

    @Transactional
    void seedDelivery(String recipient, boolean succeeded, int attempts, String age, String lease) {
        em.createNativeQuery("SET LOCAL app.current_tenant = '0'").executeUpdate();
        em.createNativeQuery("INSERT INTO core.notification_delivery (tenant_id, rule_id, event_id, event_type, recipient, subject, body, "
            + "succeeded, attempts, created_at, claimed_until) VALUES (1, :r, 1, 'purge.test.mail', :to, 's', 'b', :ok, :n, "
            + "NOW() - INTERVAL '" + age + "', " + (lease == null ? "NULL" : "NOW() + INTERVAL '" + lease + "'") + ")")
          .setParameter("r", recipient.hashCode()).setParameter("to", recipient).setParameter("ok", succeeded).setParameter("n", attempts)
          .executeUpdate();
    }

    @Transactional
    long countDeliveries() {
        em.createNativeQuery("SET LOCAL app.current_tenant = '0'").executeUpdate();
        return ((Number) em.createNativeQuery("SELECT count(*) FROM core.notification_delivery WHERE recipient LIKE '%@purge.local'")
            .getSingleResult()).longValue();
    }

    /** #1848: a resolved mail goes with the retention; one still to send, or leased, stays however old. */
    /** #2845: after a restore the ids jump: one event a consumer has not read is one, not the millions between two ids. */
    @Test
    @Transactional
    void theEventsBehindACursorAreCountedNotSubtracted() {
        Position read = seedOldEvent("purge.test.read", 9_000_000_000_001L);
        em.createNativeQuery("INSERT INTO core.event_outbox (id, tenant_id, event_type, payload, occurred_at, created_at, xact_id) "
            + "VALUES (:id, 1, 'purge.test.jumped', '{}'::jsonb, NOW(), NOW(), 9000000000002)")
            .setParameter("id", read.id() + 31_000_000_000_000L).executeUpdate();

        assertEquals(1, purger.unread(read.xact(), read.id(), 10));
        assertEquals(1, purger.unread(read.xact() - 1, read.id(), 1), "no further than asked");
    }

    @Test
    void purgesTheResolvedMailDeliveriesBeyondTheRetentionOnly() {
        seedConsumer("purge-any", seedOldEvent("purge.test.mail"));
        seedDelivery("sent-old@purge.local", true, 1, "60 days", null);
        seedDelivery("given-up-old@purge.local", false, 3, "60 days", null);
        seedDelivery("sent-lately@purge.local", true, 1, "1 day", null);
        seedDelivery("pending-old@purge.local", false, 1, "60 days", null);
        seedDelivery("leased-old@purge.local", false, 0, "60 days", "1 minute");

        TenantContext.runAsSystem(purger::purge);

        assertEquals(3, countDeliveries(), "the recent one, and the two still to send");
    }

    /** #1837: a letter past the retention goes, replayed or not; a recent one stays. */
    @Test
    void purgesTheLettersBeyondTheRetentionOnly() {
        seedConsumer("purge-any", seedOldEvent("purge.test.letter"));
        seedLetter("purge-old", 1, "60 days");
        seedLetter("purge-lately", 2, "1 day");
        seedLetter("purge-open", 3, null);
        seedOldOpenLetter("purge-open-old", 4);

        TenantContext.runAsSystem(purger::purge);

        assertEquals(2, countLetters(), "only the recent ones remain: open, or replayed lately");
    }

    @Test
    void purgesOnlyBelowSlowestConsumer() {
        Position first = seedOldEvent("purge.test.old1");
        Position second = seedOldEvent("purge.test.old2");
        // fast consumer has passed both; slow consumer only the first
        seedConsumer("purge-fast", second);
        seedConsumer("purge-slow", first);

        TenantContext.runAsSystem(purger::purge);

        // only the first event (id <= min cursor) is purged, despite both being 60 days old
        assertEquals(1, countTestEvents());
    }

    /**
     * #1570: consumers read in (xact_id, id) order. A row with a LOWER id but a LATER transaction comes
     * after a higher id of an earlier one: a consumer standing past that higher id has not read it yet,
     * and MIN(last_event_id) alone would purge it from under it.
     */
    @Test
    void aLowerIdFromALaterTransactionIsKeptUntilItIsRead() {
        Position later = seedOldEvent("purge.test.lower-id-later-xact", 2_000_000_000L);
        Position earlier = seedOldEvent("purge.test.higher-id-earlier-xact", 1_000_000_000L);
        assertTrue(earlier.id() > later.id() && earlier.xact() < later.xact(), "the fabricated order");
        seedConsumer("purge-reader", earlier);   // has read `earlier`, not yet `later`

        TenantContext.runAsSystem(purger::purge);

        assertEquals(1, countTestEvents(), "only the row the consumer has read is purged");
    }

    /**
     * The scheduled entry points, called as the scheduler calls them: {@code tick()} reaches the
     * {@code @Transactional} method through {@code this::}. ArC intercepts a self-invocation (its
     * subclass proxy is {@code this}), so the {@code SET LOCAL} inside runs in a transaction — the
     * purge does its work, the watch answers instead of throwing.
     */
    @Test
    void theScheduledTicksRunTheirWorkInATransaction() {
        Position old = seedOldEvent("purge.test.via-tick");
        seedConsumer("purge-tick", old);

        purger.tick();
        assertEquals(0, countTestEvents(), "the tick's purge ran, in a transaction");

        watch.tick();                 // SET LOCAL outside a transaction would throw here
    }

    @Test
    void noConsumersMeansNoPurge() {
        seedOldEvent("purge.test.lonely");
        TenantContext.runAsSystem(purger::purge);
        assertEquals(1, countTestEvents());
    }

    /** A decision row of the given family, with the scopes that make it visible (the CHECK of V132). */
    @Transactional
    Position seedDecision(String family, String age) {
        em.createNativeQuery("SET LOCAL app.current_tenant = '0'").executeUpdate();
        em.createNativeQuery("""
            INSERT INTO core.event_outbox (tenant_id, event_type, payload, occurred_at, created_at, visible_scopes)
            VALUES (1, :t, '{}'::jsonb, NOW() - CAST(:a AS interval), NOW() - CAST(:a AS interval), ARRAY['s'])
            """).setParameter("t", family).setParameter("a", age).executeUpdate();
        return position(family);
    }

    /** The ack of a decision: as InboxResource writes it, deduplicated by 'ack:' + the decision id. */
    @Transactional
    Position seedAck(Position decision, String age) {
        em.createNativeQuery("SET LOCAL app.current_tenant = '0'").executeUpdate();
        em.createNativeQuery("""
            INSERT INTO core.event_outbox (tenant_id, event_type, payload, occurred_at, created_at, dedup_key)
            VALUES (1, 'annotation.decision.acked', '{"t":"purge-test"}'::jsonb,
                    NOW() - CAST(:a AS interval), NOW() - CAST(:a AS interval), 'ack:' || :d)
            """).setParameter("a", age).setParameter("d", decision.id()).executeUpdate();
        Object[] row = (Object[]) em.createNativeQuery(
            "SELECT xact_id, id FROM core.event_outbox WHERE dedup_key = 'ack:' || :d")
            .setParameter("d", decision.id()).getSingleResult();
        return new Position(((Number) row[0]).longValue(), ((Number) row[1]).longValue());
    }

    @Transactional
    long countRows(long... ids) {
        em.createNativeQuery("SET LOCAL app.current_tenant = '0'").executeUpdate();
        long n = 0;
        for (long id : ids) {
            n += ((Number) em.createNativeQuery("SELECT count(*) FROM core.event_outbox WHERE id = :i")
                .setParameter("i", id).getSingleResult()).longValue();
        }
        return n;
    }

    private static final String[] FAMILIES = {"decision.purge.test.process", "decision.dormant.purge.test",
        "decision.overdue.purge.test", "decision.freshness.purge.test"};

    /** #2294: an open decision is an obligation, whatever its family and age. */
    @Test
    void anOpenDecisionIsNeverPurged() {
        long[] ids = new long[FAMILIES.length];
        Position last = null;
        for (int i = 0; i < FAMILIES.length; i++) {
            last = seedDecision(FAMILIES[i], "400 days");
            ids[i] = last.id();
        }
        seedConsumer("purge-any", last);

        TenantContext.runAsSystem(purger::purge);

        assertEquals(FAMILIES.length, countRows(ids), "no decision family is purged while it is open");
    }

    /** The ack's age decides, not the decision's: both stay while the ack is recent, both go once it is old. */
    @Test
    void aRecentAckKeepsItsOldDecision() {
        Position oldDecision = seedDecision("decision.purge.test.process", "400 days");
        Position recentAck = seedAck(oldDecision, "1 day");
        seedConsumer("purge-any", recentAck);

        TenantContext.runAsSystem(purger::purge);
        assertEquals(2, countRows(oldDecision.id(), recentAck.id()), "a recent ack keeps the pair");
    }

    @Test
    void anAckedPairWhoseAckIsOldGoesTogether() {
        Position decision = seedDecision("decision.purge.test.process", "400 days");
        Position ack = seedAck(decision, "60 days");
        seedConsumer("purge-any", ack);

        TenantContext.runAsSystem(purger::purge);

        assertEquals(0, countRows(decision.id(), ack.id()), "an old ack takes its decision with it");
    }

    /** #2869: a decision or its ack a consumer still has to read keeps the pair: without its ack, the decision would open again. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anAckedPairStaysWhileAConsumerHoldsOneOfTheTwo(boolean theDecision) {
        Position decision = seedDecision("decision.purge.test.process", "400 days");
        Position ack = seedAck(decision, "60 days");
        Position other = seedDecision("decision.purge.test.process", "400 days");
        Position otherAck = seedAck(other, "60 days");
        seedConsumer("purge-any", otherAck);
        long waiting = theDecision ? decision.id() : ack.id();
        execSql(adminDs, "INSERT INTO core.event_held (consumer_name, tenant_id, event_id) VALUES ('purge-any', 1, " + waiting + ")");
        try {
            TenantContext.runAsSystem(purger::purge);
            assertEquals(2, countRows(decision.id(), ack.id()), "one of the two still waits");
            assertEquals(0, countRows(other.id(), otherAck.id()), "nothing waits of this pair");
        } finally {
            execSql(adminDs, "DELETE FROM core.event_held WHERE consumer_name = 'purge-any'");
        }

        TenantContext.runAsSystem(purger::purge);
        assertEquals(0, countRows(decision.id(), ack.id()), "read, the pair goes");
    }

    /**
     * An outbox id is a positive bigint: from 10^18 on it has 19 digits, and its ack still takes it. The decision is
     * written first, so its transaction stands below the ack's, and the floor (at the ack) above both.
     */
    @ParameterizedTest
    @ValueSource(longs = {1_000_000_000_000_000_000L, Long.MAX_VALUE})
    void anAckedPairWhoseDecisionIdHas19DigitsGoesTogether(long id) {
        Position decision = seedDecision("decision.purge.test.process", "400 days", id);
        Position ack = seedAck(decision, "60 days");
        seedConsumer("purge-any", ack);

        TenantContext.runAsSystem(purger::purge);

        assertEquals(0, countRows(decision.id(), ack.id()), "a 19-digit decision id is read from its ack's key");
    }

    /** A key past the bigint range reads as no id: its ack goes alone, the purge does not fail, the rest is as ever. */
    @ParameterizedTest
    @ValueSource(strings = {"ack:99999999999999999999", "ack:9223372036854775808"})
    void anAckKeyPastTheBigintRangeGoesAloneAndFailsNothing(String key) {
        Position open = seedDecision("decision.purge.test.open", "400 days");
        Position acked = seedDecision("decision.purge.test.process", "400 days");
        Position ack = seedAck(acked, "60 days");
        Position plain = seedOldEvent("purge.test.plain");
        Position outOfRange = seedAckKeyed(key, "60 days");
        seedConsumer("purge-any", outOfRange);

        TenantContext.runAsSystem(purger::purge);

        assertEquals(0, countRows(outOfRange.id()), "the out-of-range ack goes alone");
        assertEquals(0, countRows(acked.id(), ack.id()), "the acked pair still goes together");
        assertEquals(1, countRows(open.id()), "the open decision stays");
        assertEquals(0, countRows(plain.id()), "the aged event goes");
    }

    /**
     * The inbox reads an ack only under its exact key, {@code ack:<id>}: a zero-padded key leaves the decision open for
     * the inbox, so the purge must not read it as that decision's ack either.
     */
    @Test
    void aZeroPaddedAckKeyGoesAloneAndLeavesTheDecisionOpen() {
        Position decision = seedDecision("decision.purge.test.process", "400 days");
        Position padded = seedAckKeyed("ack:000" + decision.id(), "60 days");
        seedConsumer("purge-any", padded);

        TenantContext.runAsSystem(purger::purge);

        assertEquals(0, countRows(padded.id()), "the padded ack ages out alone");
        assertEquals(1, countRows(decision.id()), "the decision it does not ack stays open");
    }

    /** {@link #seedDecision(String, String)} with an explicit id. */
    @Transactional
    Position seedDecision(String family, String age, long id) {
        em.createNativeQuery("SET LOCAL app.current_tenant = '0'").executeUpdate();
        em.createNativeQuery("""
            INSERT INTO core.event_outbox (id, tenant_id, event_type, payload, occurred_at, created_at, visible_scopes)
            VALUES (:i, 1, :t, '{}'::jsonb, NOW() - CAST(:a AS interval), NOW() - CAST(:a AS interval), ARRAY['s'])
            """).setParameter("i", id).setParameter("t", family).setParameter("a", age).executeUpdate();
        return position(family);
    }

    /** An ack row under any key, as a hand-written or a damaged one would stand. */
    @Transactional
    Position seedAckKeyed(String key, String age) {
        em.createNativeQuery("SET LOCAL app.current_tenant = '0'").executeUpdate();
        em.createNativeQuery("""
            INSERT INTO core.event_outbox (tenant_id, event_type, payload, occurred_at, created_at, dedup_key)
            VALUES (1, 'annotation.decision.acked', '{"t":"purge-test"}'::jsonb,
                    NOW() - CAST(:a AS interval), NOW() - CAST(:a AS interval), :k)
            """).setParameter("a", age).setParameter("k", key).executeUpdate();
        Object[] row = (Object[]) em.createNativeQuery(
            "SELECT xact_id, id FROM core.event_outbox WHERE tenant_id = 1 AND dedup_key = :k")
            .setParameter("k", key).getSingleResult();
        return new Position(((Number) row[0]).longValue(), ((Number) row[1]).longValue());
    }

    @Test
    void aPairWhoseAckIsAboveTheFloorIsKept() {
        Position decision = seedDecision("decision.purge.test.process", "400 days");
        Position ack = seedAck(decision, "60 days");
        seedConsumer("purge-any", decision);   // read the decision, not yet its ack

        TenantContext.runAsSystem(purger::purge);

        assertEquals(2, countRows(decision.id(), ack.id()), "the ack is above the floor: the decision stays with it");
    }

    @Test
    void anAckWithoutItsDecisionAgesOutAsAnyRow() {
        Position decision = seedDecision("decision.purge.test.process", "400 days");
        Position ack = seedAck(decision, "60 days");
        deleteRow(decision.id());
        seedConsumer("purge-any", ack);

        TenantContext.runAsSystem(purger::purge);

        assertEquals(0, countRows(ack.id()));
    }

    @Transactional
    void deleteRow(long id) {
        em.createNativeQuery("SET LOCAL app.current_tenant = '0'").executeUpdate();
        em.createNativeQuery("DELETE FROM core.event_outbox WHERE id = :i").setParameter("i", id).executeUpdate();
    }

    /**
     * The night costs the acks that age out, never the open decisions (#2294): the acked pairs' statement finds the acks
     * by idx_event_outbox_acks and each decision they close by its id. Explains the production statement over
     * rows and statistics rolled back with it. At test volume a scan or a hash join may cost less, so they are turned
     * off: this proves the paths exist, as the inbox's plan test does.
     */
    @Test
    void theAckedPairsAreFoundByTheAcksIndexAndThePrimaryKey() throws Exception {
        List<JsonNode> plan = plan();
        Assertions.assertThat(plan).as("the acks are read from their own index: %s", plan.get(0))
            .anyMatch(n -> "idx_event_outbox_acks".equals(n.path("Index Name").asText()));
        // by its id: the primary key, or idx_event_outbox_decisions (tenant_id, id), which the planner may prefer
        Assertions.assertThat(plan).as("each decision is one lookup by its id: %s", plan.get(0))
            .anyMatch(n -> n.path("Index Cond").asText().contains("id = acks.decision_id"));
    }

    /** Every node of EXPLAIN (FORMAT JSON) of the acked pairs' delete, over rows and statistics rolled back with it. */
    private List<JsonNode> plan() throws Exception {
        try (Connection c = adminDs.getConnection()) {
            c.setAutoCommit(false);
            try (Statement st = c.createStatement()) {
                // On a tiny table every plan costs the same: give the planner a table worth an index.
                st.execute("INSERT INTO core.event_outbox (tenant_id, event_type, payload, occurred_at, created_at) "
                    + "SELECT 5200, 'purge.test.filler', '{}'::jsonb, NOW() - INTERVAL '60 days', "
                    + "NOW() - INTERVAL '60 days' FROM generate_series(1, 20000) g");
                st.execute("INSERT INTO core.event_outbox (tenant_id, event_type, payload, occurred_at, created_at, "
                    + "visible_scopes) SELECT 5200, 'decision.purge.test.plan', '{}'::jsonb, NOW() - INTERVAL '400 days', "
                    + "NOW() - INTERVAL '400 days', '{s}' FROM generate_series(1, 200) g");
                st.execute("INSERT INTO core.event_outbox (tenant_id, event_type, payload, occurred_at, created_at, dedup_key) "
                    + "SELECT 5200, 'annotation.decision.acked', '{\"t\":\"purge-test\"}'::jsonb, NOW() - INTERVAL '60 days', "
                    + "NOW() - INTERVAL '60 days', 'ack:' || id FROM core.event_outbox "
                    + "WHERE tenant_id = 5200 AND event_type = 'decision.purge.test.plan'");
                st.execute("ANALYZE core.event_outbox");   // samples this transaction's own rows
                st.execute("SET LOCAL enable_seqscan = off");
                st.execute("SET LOCAL enable_hashjoin = off");
                st.execute("SET LOCAL enable_mergejoin = off");
                long floorId;
                try (ResultSet rs = st.executeQuery("SELECT max(id) FROM core.event_outbox")) {
                    rs.next();
                    floorId = rs.getLong(1);
                }
                // A consumer far ahead, as in production: the floor stands above almost every row.
                String sql = EventRetentionPurger.DELETE_ACKED
                    .replace(":floorXact", "9223372036854775807").replace(":floor", Long.toString(floorId))
                    .replace(":days", "30");
                try (ResultSet rs = st.executeQuery("EXPLAIN (FORMAT JSON) " + sql)) {
                    rs.next();
                    List<JsonNode> nodes = new ArrayList<>();
                    collect(MAPPER.readTree(rs.getString(1)).get(0).path("Plan"), nodes);
                    return nodes;
                }
            } finally {
                c.rollback();
            }
        }
    }

    private static void collect(JsonNode node, List<JsonNode> out) {
        out.add(node);
        for (JsonNode child : node.path("Plans")) collect(child, out);
    }

    /** The inbox counts as an ack only an {@code annotation.decision.acked} row: no other writer's key may ack. */
    @Test
    void aRowOfAnotherTypeKeyedLikeAnAckDoesNotCloseTheDecision() {
        Position decision = seedDecision("decision.purge.test.process", "400 days");
        Position impostor = seedKeyed("purge.test.impostor", "ack:" + decision.id(), "60 days");
        seedConsumer("purge-any", impostor);

        TenantContext.runAsSystem(purger::purge);

        assertEquals(1, countRows(decision.id()), "a foreign row keyed ack:<id> leaves the decision open");
    }

    @Transactional
    Position seedKeyed(String type, String dedupKey, String age) {
        em.createNativeQuery("SET LOCAL app.current_tenant = '0'").executeUpdate();
        em.createNativeQuery("""
            INSERT INTO core.event_outbox (tenant_id, event_type, payload, occurred_at, created_at, dedup_key)
            VALUES (1, :t, '{}'::jsonb, NOW() - CAST(:a AS interval), NOW() - CAST(:a AS interval), :k)
            """).setParameter("t", type).setParameter("a", age).setParameter("k", dedupKey).executeUpdate();
        return position(type);
    }

    /** #2869: a paused tenant's events outlive the retention, and so for a while once it is back, time for them to be read. */
    @Test
    void aPausedTenantsEventsAreKept() {
        Position old = seedOldEvent("purge.test.paused");
        seedConsumer("purge-paused", new Position(old.xact(), old.id()));
        seedDelivery("given-up@purge.local", false, 3, "60 days", null);
        TenantPause.pause(adminDs, 1L);
        try {
            TenantContext.runAsSystem(purger::purge);
            assertEquals(1, countTestEvents());
            assertEquals(1, countDeliveries());
            TenantPause.resume(adminDs, 1L);
            TenantContext.runAsSystem(purger::purge);
            assertEquals(1, countTestEvents());
            assertEquals(1, countDeliveries());
        } finally {
            TenantPause.forget(adminDs, 1L);
        }
        TenantContext.runAsSystem(purger::purge);
        assertEquals(0, countTestEvents());
        assertEquals(0, countDeliveries());
    }
}
