package io.lumnik.hub.connector.delivery;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;

/**
 * #2274: one observation per endpoint, through apply, enable, disable and delete — and the durable epochs that let a
 * sweep catch a lifecycle event whose door's prompt reconcile was lost.
 */
@QuarkusTest
class DeliveryObservationsIT {

    private static final long TENANT = 1;
    private static final Instant NOW = Instant.parse("2026-12-03T06:30:00Z");

    @Inject DeliveryObservations observations;
    @Inject @DataSource("admin") AgroalDataSource admin;

    private String name;
    private UUID connector;
    private UUID endpoint;
    /**
     * Every connector a test applied: dropped after it, so that no expectation it declared — a missed one included —
     * is judged later by another IT's sweep.
     */
    private final Set<UUID> applied = new HashSet<>();

    @BeforeEach
    void apply() {
        name = "expects-%d".formatted(System.nanoTime());
        connector = UUID.fromString(applyCsv("  expects: { every: day, by: '07:00' }\n"));
        endpoint = Jdbc.queryOne(admin, "it", "SELECT id FROM connector.connector_endpoint WHERE connector_id = ?",
            ps -> ps.setObject(1, connector), rs -> rs.getObject(1, UUID.class)).orElseThrow();
    }

    @AfterEach
    void drop() {
        applied.forEach(id -> exec("DELETE FROM connector.connector WHERE id = '" + id + "'"));
        applied.clear();
    }

    private String applyCsv(String specBlock) {
        String yaml = """
            apiVersion: connectors.lumnik.io/v1
            kind: Connector
            metadata:
              name: %s
              connector_type: csv-file
              tenant: 1
              scopes: [crm]
            spec:
              transport:
                kind: local
                path: export/open-items.csv
            %s  after_process: none
            """.formatted(name, specBlock);
        String id = given().config(YamlBody.CONFIG)
            .headers(TestIdentity.tenantAndUser(1))
            .contentType("application/yaml")
            .body(yaml)
        .when().post("/api/platform/connectors/apply")
        .then().statusCode(200)
            .extract().path("connectorId");
        applied.add(UUID.fromString(id));
        return id;
    }

    private Map<String, Object> row() {
        return Jdbc.queryOne(admin, "it", "SELECT state, reason, baseline_at, last_judged, replayed_id, consumed_at, "
                + "streak_since, decision_key, fingerprint FROM connector.delivery_observation WHERE endpoint_id = ?",
            ps -> ps.setObject(1, endpoint), rs -> {
                Map<String, Object> m = new HashMap<>();
                m.put("state", rs.getString(1));
                m.put("reason", rs.getString(2));
                m.put("baseline_at", Jdbc.instant(rs, 3));
                m.put("last_judged", Jdbc.instant(rs, 4));
                m.put("replayed_id", rs.getObject(5, UUID.class));
                m.put("consumed_at", Jdbc.instant(rs, 6));
                m.put("streak_since", Jdbc.instant(rs, 7));
                m.put("decision_key", rs.getString(8));
                m.put("fingerprint", rs.getString(9));
                return m;
            }).orElse(null);
    }

    private void exec(String sql) {
        Jdbc.update(admin, "it", sql, ps -> { });
    }

    /** A streak open since Tuesday, a file credited on Monday. */
    private void missed() {
        Jdbc.update(admin, "it", "UPDATE connector.delivery_observation SET state = 'MISSED', "
            + "streak_since = '2026-12-01T07:00Z', streak_floor = '2026-11-30T07:00Z', decision_key = 'k', "
            + "consumed_at = '2026-11-30T06:58Z' WHERE endpoint_id = ?", ps -> ps.setObject(1, endpoint));
    }

    private UUID run(Instant started) {
        UUID id = UUID.randomUUID();
        Jdbc.update(admin, "it", "INSERT INTO connector.connector_run (id, tenant_id, connector_id, endpoint_id, status, "
            + "sync_mode, triggered_by, started_at, ended_at) VALUES (?, 1, ?, ?, 'Completed', 'Incremental', 'test', ?, ?)",
            ps -> {
                ps.setObject(1, id);
                ps.setObject(2, connector);
                ps.setObject(3, endpoint);
                ps.setTimestamp(4, Timestamp.from(started));
                ps.setTimestamp(5, Timestamp.from(started.plusSeconds(60)));
            });
        return id;
    }

    /** #2336: Lux reads the delivery facts on its own connection — the id, the judgment's time and the zone included. */
    @Test
    void factsReadOnTheCallersConnection() {
        applyCsv("  expects: { every: day, by: '07:00', zone: Europe/Paris }\n");
        missed();
        Jdbc.update(admin, "it", "UPDATE connector.delivery_observation SET last_judged = '2026-12-01T07:00Z' "
            + "WHERE endpoint_id = ?", ps -> ps.setObject(1, endpoint));
        Object stored = Jdbc.queryOne(admin, "it", "SELECT config->'expects' FROM connector.connector WHERE id = ?",
            ps -> ps.setObject(1, connector), rs -> rs.getString(1)).orElseThrow();

        List<DeliveryFact> facts = Jdbc.transaction(admin, "test", c -> {
            return observations.facts(c, TENANT, connector, stored);
        });

        assertThat(facts).hasSize(1);
        DeliveryFact f = facts.get(0);
        assertThat(f.endpointId()).isEqualTo(endpoint);
        assertThat(f.state()).isEqualTo(DeliveryFact.State.MISSED);
        assertThat(f.lastJudged()).isNotNull();
        assertThat(f.zone()).isEqualTo("Europe/Paris");
    }

    /**
     * #2336: the facts of several connectors in one read, each row derived with its own connector's expectation; a
     * connector that expects nothing gives none.
     */
    @Test
    void factsOfSeveralConnectorsInOneRead() {
        String first = name;
        name = first + "-paris";
        UUID paris = UUID.fromString(applyCsv("  expects: { every: day, by: '07:00', zone: Europe/Paris }\n"));
        name = first + "-none";
        UUID none = UUID.fromString(applyCsv(""));
        Jdbc.update(admin, "it", "UPDATE connector.delivery_observation SET state = 'MISSED', "
            + "streak_since = '2026-12-01T06:00Z', streak_floor = '2026-11-30T06:00Z', decision_key = 'k' "
            + "WHERE connector_id = ?", ps -> ps.setObject(1, paris));
        Map<UUID, Object> stored = new HashMap<>();
        for (UUID c : List.of(connector, paris, none)) {
            stored.put(c, Jdbc.queryOne(admin, "it", "SELECT config->'expects' FROM connector.connector WHERE id = ?",
                ps -> ps.setObject(1, c), rs -> rs.getString(1)).orElse(null));
        }

        fileWritten(hoursAgo(1));

        List<DeliveryFact> facts = Jdbc.transaction(admin, "test",
            (Jdbc.TxFunction<List<DeliveryFact>>) c -> observations.facts(c, TENANT, stored));

        // every expectation has a zone: one declared with none is UTC, said as such — never read as the reader's own
        assertThat(facts).extracting(DeliveryFact::state, DeliveryFact::zone).containsExactlyInAnyOrder(
            tuple(DeliveryFact.State.HEALTHY, "UTC"), tuple(DeliveryFact.State.MISSED, "Europe/Paris"));
        assertThat(facts).filteredOn(f -> f.endpointId().equals(endpoint)).hasSize(1);
    }

    /** #2374: the last file {@code lm connector get} says counts a file a Partial run read to its end. */
    @Test
    void a_file_a_partial_run_read_is_the_last_file() {
        missed();
        UUID read = run(Instant.parse("2026-12-01T06:00:00Z"));
        exec("UPDATE connector.connector_run SET status = 'Partial', source_coverage_at = '2026-12-01T05:30Z' "
            + "WHERE id = '" + read + "'");

        given().headers(TestIdentity.tenantAndUser(1))
            .when().get("/api/platform/connectors/" + connector)
            .then().statusCode(200)
            .body("delivery[0].lastFile", startsWith("2026-12-01T05:30"));
    }

    @Test
    void the_connector_says_where_each_expected_delivery_stands() {
        missed();
        // #2281: the newest file a run read, whatever was credited (consumed_at says 2026-11-30 06:58)
        UUID read = run(Instant.parse("2026-12-01T06:00:00Z"));
        exec("UPDATE connector.connector_run SET source_coverage_at = '2026-12-01T05:30Z' WHERE id = '" + read + "'");
        Jdbc.update(admin, "it", "UPDATE connector.delivery_observation SET last_judged = '2026-12-01T07:00Z' "
            + "WHERE endpoint_id = ?", ps -> ps.setObject(1, endpoint));

        given().headers(TestIdentity.tenantAndUser(1))
            .when().get("/api/platform/connectors/" + connector)
            .then().statusCode(200)
            .body("delivery", hasSize(1))
            .body("delivery[0].endpoint", equalTo("default"))
            .body("delivery[0].state", equalTo("MISSED"))
            .body("delivery[0].streakSince", startsWith("2026-12-01T07:00"))
            .body("delivery[0].lastFile", startsWith("2026-12-01T05:30"))
            .body("delivery[0].nextDeadline", startsWith("2026-12-02T07:00"));

        applyCsv("");
        given().headers(TestIdentity.tenantAndUser(1))
            .when().get("/api/platform/connectors/" + connector)
            .then().statusCode(200)
            .body("$", not(hasKey("delivery")));
    }

    /**
     * #2359: a deadline passed that no Completed run has judged yet reads UNCHECKED since that deadline — never HEALTHY
     * with a next deadline in the past. Just applied, its file read, the last deadline passed is the baseline's: HEALTHY.
     */
    @Test
    void a_passed_deadline_no_run_has_judged_reads_unchecked() {
        fileWritten(hoursAgo(1));
        given().headers(TestIdentity.tenantAndUser(1))
            .when().get("/api/platform/connectors/" + connector)
            .then().statusCode(200)
            .body("delivery[0].state", equalTo("HEALTHY"))
            .body("delivery[0].streakSince", nullValue());

        // observed since Monday morning: Monday judged; Tuesday's 07:00 has passed, and no run has looked since
        Jdbc.update(admin, "it", "UPDATE connector.delivery_observation SET baseline_at = '2026-11-30T06:00Z', "
            + "last_judged = '2026-11-30T07:00Z' WHERE endpoint_id = ?", ps -> ps.setObject(1, endpoint));

        given().headers(TestIdentity.tenantAndUser(1))
            .when().get("/api/platform/connectors/" + connector)
            .then().statusCode(200)
            .body("delivery[0].state", equalTo("UNCHECKED"))
            .body("delivery[0].streakSince", startsWith("2026-12-01T07:00"))
            .body("delivery[0].nextDeadline", nullValue());
    }

    /** A run still running at the baseline is not passed by the cursor: it is replayed once it ends (#2274 review). */
    @Test
    void a_baseline_never_passes_a_run_still_running() {
        UUID done = run(Instant.parse("2026-12-03T05:00:00Z"));
        UUID running = run(Instant.parse("2026-12-03T06:00:00Z"));
        exec("UPDATE connector.connector_run SET status = 'Running', ended_at = NULL WHERE id = '" + running + "'");
        run(Instant.parse("2026-12-03T06:20:00Z"));
        exec("DELETE FROM connector.delivery_observation WHERE connector_id = '" + connector + "'");

        observations.reconcile(TENANT, connector, NOW);

        assertThat(row().get("replayed_id")).isEqualTo(done);
    }

    /** Reconciled under another tenant, a connector is not found there — and its owner's observation stays. */
    @Test
    void a_reconcile_under_another_tenant_touches_nothing() {
        missed();

        observations.reconcile(TENANT + 1, connector, NOW);

        assertThat(row().get("state")).isEqualTo("MISSED");
    }

    @Test
    void a_first_apply_takes_a_silent_baseline() {
        UUID before = run(Instant.parse("2026-12-03T05:00:00Z"));
        run(Instant.parse("2026-12-03T06:45:00Z"));   // after now: not part of the baseline
        exec("DELETE FROM connector.delivery_observation WHERE connector_id = '" + connector + "'");

        observations.reconcile(TENANT, connector, NOW);

        Map<String, Object> r = row();
        assertThat(r.get("state")).isEqualTo("HEALTHY");
        assertThat(r.get("baseline_at")).isEqualTo(NOW);
        assertThat(r.get("last_judged")).isEqualTo(Instant.parse("2026-12-02T07:00:00Z"));
        assertThat(r.get("replayed_id")).isEqualTo(before);
        assertThat(r.get("streak_since")).isNull();
    }

    @Test
    void the_apply_door_reconciles_after_its_commit() {
        assertThat(row()).isNotNull();
        assertThat(row().get("state")).isEqualTo("HEALTHY");
    }

    @Test
    void an_identical_re_apply_keeps_the_streak() {
        missed();

        applyCsv("  expects: { every: day, by: '07:00', zone: UTC }\n");   // the same expectation, written longer
        observations.reconcile(TENANT, connector, NOW);

        assertThat(row().get("state")).isEqualTo("MISSED");
        assertThat(row().get("decision_key")).isEqualTo("k");
    }

    @Test
    void a_changed_expectation_is_a_new_baseline_keeping_consumed() {
        String before = (String) row().get("fingerprint");
        missed();

        applyCsv("  expects: { every: day, by: '08:00' }\n");

        Map<String, Object> r = row();
        assertThat(r.get("state")).isEqualTo("HEALTHY");
        assertThat(r.get("fingerprint")).isNotEqualTo(before);
        assertThat(r.get("streak_since")).as("the miss it carries, no streak (#2718)")
            .isEqualTo(Instant.parse("2026-12-01T07:00:00Z"));
        assertThat(r.get("decision_key")).isNull();
        assertThat(r.get("consumed_at")).isEqualTo(Instant.parse("2026-11-30T06:58:00Z"));
    }

    @Test
    void dropping_expects_stops_the_observation() {
        applyCsv("");

        assertThat(row()).isNull();
    }

    /**
     * #2574: a pause suspends the expectation, and keeps the streak it found open; the resume starts a new epoch and
     * gives that streak back with its decision — a miss judged before the pause is still a miss.
     */
    @Test
    void a_pause_keeps_the_open_streak_and_the_resume_gives_it_back() {
        missed();

        door("pause");
        assertThat(row().get("state")).isEqualTo("SUSPENDED");
        assertThat(row().get("reason")).isEqualTo("the connector is disabled");
        given().headers(TestIdentity.tenantAndUser(1))
            .when().get("/api/platform/connectors/" + connector)
            .then().statusCode(200)
            .body("delivery[0].state", equalTo("SUSPENDED"))
            .body("delivery[0].streakSince", nullValue())   // the kept streak is not the suspension's
            .body("delivery[0].nextDeadline", nullValue());
        Object expects = Jdbc.queryOne(admin, "it", "SELECT config->'expects' FROM connector.connector WHERE id = ?",
            ps -> ps.setObject(1, connector), rs -> rs.getString(1)).orElseThrow();
        List<DeliveryFact> paused = Jdbc.transaction(admin, "test", c -> {
            return observations.facts(c, TENANT, connector, expects);
        });
        assertThat(paused).singleElement().satisfies(f -> {
            assertThat(f.state()).isEqualTo(DeliveryFact.State.SUSPENDED);
            assertThat(f.streakSince()).isNull();
            assertThat(f.lastJudged()).as("nothing is judged while paused").isNull();
        });

        door("resume");
        Map<String, Object> r = row();
        assertThat(r.get("state")).isEqualTo("MISSED");
        assertThat(r.get("reason")).isNull();
        assertThat(r.get("streak_since")).isEqualTo(Instant.parse("2026-12-01T07:00:00Z"));
        assertThat(r.get("decision_key")).isEqualTo("k");
        assertThat(r.get("consumed_at")).isEqualTo(Instant.parse("2026-11-30T06:58:00Z"));
    }

    /** #2574: an expectation changed while paused is a new baseline, as it is while running: the streak goes. */
    @Test
    void an_expectation_changed_while_paused_drops_the_streak() {
        missed();
        door("pause");

        applyCsv("  expects: { every: day, by: '08:00' }\n");
        door("resume");

        Map<String, Object> r = row();
        assertThat(r.get("state")).isEqualTo("HEALTHY");   // no streak, no decision; the miss it carries (#2718)
        assertThat(r.get("streak_since")).isEqualTo(Instant.parse("2026-12-01T07:00:00Z"));
        assertThat(r.get("decision_key")).isNull();
        assertThat(r.get("consumed_at")).isEqualTo(Instant.parse("2026-11-30T06:58:00Z"));
    }

    /** An endpoint deleted through its door (a soft delete) is observed no more (#2274 simplify). */
    @Test
    void a_deleted_endpoint_is_observed_no_more() {
        given().headers(TestIdentity.tenantAndUser(1))
            .when().delete("/api/platform/connectors/" + connector + "/endpoints/" + endpoint)
            .then().statusCode(lessThan(300));
        observations.reconcile(TENANT, connector, NOW);

        assertThat(row()).isNull();
    }

    @Test
    void a_disabled_endpoint_suspends_its_own_observation() {
        exec("UPDATE connector.connector_endpoint SET enabled = false, delivery_epoch = delivery_epoch + 1 "
            + "WHERE id = '" + endpoint + "'");

        observations.reconcile(TENANT, connector, NOW);

        assertThat(row().get("state")).isEqualTo("SUSPENDED");
        assertThat(row().get("reason")).isEqualTo("the endpoint is disabled");
    }

    /** A disable and an enable whose prompt reconciles were lost: a new epoch all the same, the streak kept (#2574). */
    @Test
    void a_disable_and_enable_whose_reconcile_was_lost_still_take_a_baseline() {
        missed();
        // two door transactions moved the epoch (disable, enable); neither prompt reconcile ran
        exec("UPDATE connector.connector SET delivery_epoch = delivery_epoch + 2 WHERE id = '" + connector + "'");

        observations.reconcile(TENANT, connector, NOW);

        Map<String, Object> r = row();
        assertThat(r.get("state")).isEqualTo("MISSED");
        assertThat(r.get("baseline_at")).isEqualTo(NOW);
        assertThat(r.get("last_judged")).isEqualTo(Instant.parse("2026-12-02T07:00:00Z"));
        assertThat(r.get("streak_since")).isEqualTo(Instant.parse("2026-12-01T07:00:00Z"));
        assertThat(r.get("decision_key")).isEqualTo("k");
        assertThat(r.get("consumed_at")).isEqualTo(Instant.parse("2026-11-30T06:58:00Z"));
    }

    @Test
    void a_deleted_connector_takes_its_rows_and_leaves_its_decisions() {
        String key = "freshness:" + name + ":default:1";
        Jdbc.update(admin, "it", "INSERT INTO core.event_outbox (tenant_id, event_type, source, entity, entity_key, "
            + "payload, dedup_key, visible_scopes, occurred_at, created_at) VALUES (1, ?, ?, 'default', 'default', "
            + "'{\"message\":\"m\"}'::jsonb, ?, '{}', now(), now())", ps -> {
                ps.setString(1, "decision.freshness." + name);
                ps.setString(2, "connector:" + name);
                ps.setString(3, key);
            });

        given().headers(TestIdentity.tenantAndUser(1))
            .when().delete("/api/platform/connectors/" + connector).then().statusCode(204);

        assertThat(row()).isNull();
        Optional<String> kept = Jdbc.queryOne(admin, "it",
            "SELECT event_type FROM core.event_outbox WHERE tenant_id = 1 AND dedup_key = ?",
            ps -> ps.setString(1, key), rs -> rs.getString(1));
        assertThat(kept).contains("decision.freshness." + name);
        given().headers(TestIdentity.tenantAndUser(1))
            .when().get("/api/inbox?all=true&limit=500")
            .then().statusCode(200)
            .body("type", hasItem("decision.freshness." + name));
    }

    /**
     * The zone where it is noon while this class runs. A file of one day never meets another day's deadline (#2718), so
     * in UTC « three hours ago » was yesterday when the class ran at night, and « one hour ago » today.
     */
    private static final ZoneOffset NOON =
        ZoneOffset.ofHours(12 - Instant.now().atOffset(ZoneOffset.UTC).getHour());

    /** A daily expectation whose last deadline passed {@code hoursAgo} hours ago; a negative one is still ahead today. */
    private static String by(int hoursAgo) {
        return "  expects: { every: day, by: '" + LocalTime.ofInstant(hoursAgo(hoursAgo), NOON)
            .truncatedTo(ChronoUnit.MINUTES) + "', zone: '" + NOON + "' }\n";
    }

    private static Instant hoursAgo(int hours) {
        return Instant.now().minus(Duration.ofHours(hours));
    }

    /** A run started ten minutes after the file it read to its end was written. */
    private void fileWritten(Instant at) {
        UUID read = run(at.plus(Duration.ofMinutes(10)));
        Jdbc.update(admin, "it", "UPDATE connector.connector_run SET source_coverage_at = ? WHERE id = ?", ps -> {
            ps.setTimestamp(1, Timestamp.from(at));
            ps.setObject(2, read);
        });
    }

    /** Where the delivery stands, the connector's door and Lux's read agreeing. */
    private String stands() {
        String said = given().headers(TestIdentity.tenantAndUser(1))
            .when().get("/api/platform/connectors/" + connector)
            .then().statusCode(200).extract().path("delivery[0].state");
        String expects = Jdbc.queryOne(admin, "it", "SELECT config->'expects' FROM connector.connector WHERE id = ?",
            ps -> ps.setObject(1, connector), rs -> rs.getString(1)).orElseThrow();
        List<DeliveryFact> facts = Jdbc.transaction(admin, "test", c -> {
            return observations.facts(c, TENANT, connector, expects);
        });
        assertThat(facts).singleElement().satisfies(f -> assertThat(f.state().name()).isEqualTo(said));
        return said;
    }

    private void door(String verb) {
        given().headers(TestIdentity.tenantAndUser(1))
            .when().post("/api/platform/connectors/" + connector + "/" + verb).then().statusCode(200);
    }

    /** The file of the day before came on time; the one due three hours ago did not, and a run judged it missed. */
    private void missedToday() {
        applyCsv(by(3));
        fileWritten(hoursAgo(28));
        Jdbc.update(admin, "it", "UPDATE connector.delivery_observation SET state = 'MISSED', streak_since = last_judged, "
            + "streak_floor = last_judged - interval '1 day', decision_key = 'k', consumed_at = ? WHERE endpoint_id = ?",
            ps -> {
                ps.setTimestamp(1, Timestamp.from(hoursAgo(28)));
                ps.setObject(2, endpoint);
            });
        assertThat(stands()).isEqualTo("MISSED");
    }

    /** The deadline of the day before is the last one judged, the newest file read credited to it. */
    private void judgedYesterday() {
        Jdbc.update(admin, "it", "UPDATE connector.delivery_observation SET baseline_at = baseline_at - interval '3 day', "
            + "last_judged = last_judged - interval '1 day', consumed_at = (SELECT max(source_coverage_at) "
            + "FROM connector.connector_run WHERE endpoint_id = ?) WHERE endpoint_id = ?", ps -> {
                ps.setObject(1, endpoint);
                ps.setObject(2, endpoint);
            });
    }

    /**
     * #2718: a changed expectation starts again from now, and delivers nothing: with the file still missing it is not
     * judged yet, never delivered. {@code -2}: moved past now, so the last deadline is yesterday's, which the file of
     * the day before would meet: the miss already judged still asks for a newer one.
     */
    @ParameterizedTest
    @ValueSource(ints = {5, 1, -2})
    void a_changed_expectation_never_turns_a_missing_file_into_a_delivery(int hoursAgo) {
        missedToday();
        Instant missed = (Instant) row().get("streak_since");

        applyCsv(by(hoursAgo));
        assertThat(stands()).isEqualTo("UNCHECKED");
        given().headers(TestIdentity.tenantAndUser(1))
            .when().get("/api/platform/connectors/" + connector)
            .then().statusCode(200)
            .body("delivery[0].streakSince", startsWith(missed.toString().substring(0, 16)))   // the file still missing
            .body("delivery[0].nextDeadline", notNullValue());   // when it will be judged

        fileWritten(hoursAgo(1).plus(Duration.ofMinutes(30)));
        given().headers(TestIdentity.tenantAndUser(1))
            .when().get("/api/platform/connectors/" + connector)
            .then().statusCode(200)
            .body("delivery[0].streakSince", nullValue());
        assertThat(stands()).as("the file came").isEqualTo("HEALTHY");
    }

    /** #2718: changed twice, or changed while paused, the miss is still not a delivery. */
    @Test
    void a_missing_file_stays_unconfirmed_through_several_changes() {
        missedToday();

        applyCsv(by(-2));
        applyCsv(by(-3));
        assertThat(stands()).isEqualTo("UNCHECKED");

        door("pause");
        applyCsv(by(-4));
        door("resume");
        assertThat(stands()).isEqualTo("UNCHECKED");
    }

    @Test
    void an_expectation_removed_then_declared_again_delivers_nothing() {
        missedToday();

        applyCsv("");
        applyCsv(by(3));

        assertThat(stands()).isEqualTo("UNCHECKED");
    }

    /** #2718: a file that did come in time keeps its confirmation when the deadline moves. */
    @ParameterizedTest
    @ValueSource(ints = {5, 1, -2})
    void a_changed_expectation_keeps_a_delivered_file(int hoursAgo) {
        applyCsv(by(3));
        fileWritten(hoursAgo(4));
        assertThat(stands()).isEqualTo("HEALTHY");

        applyCsv(by(hoursAgo));

        assertThat(stands()).isEqualTo("HEALTHY");
    }

    /** #2718: at the first apply, an old file on the disk is not the delivery expected; a new one is. */
    @Test
    void a_first_expectation_is_not_met_by_an_old_file() {
        applyCsv("");
        applyCsv(by(3));
        assertThat(stands()).as("no file read").isEqualTo("UNCHECKED");

        fileWritten(hoursAgo(24 * 5));
        assertThat(stands()).as("a file of last week").isEqualTo("UNCHECKED");

        fileWritten(hoursAgo(1));
        assertThat(stands()).as("today's file").isEqualTo("HEALTHY");
    }

    /** #2718: a deadline that passed while paused is not judged, and not delivered either. */
    @Test
    void a_resume_after_a_deadline_passed_while_paused_is_not_a_delivery() {
        applyCsv(by(3));
        fileWritten(hoursAgo(28));
        judgedYesterday();

        door("pause");
        door("resume");

        assertThat(stands()).isEqualTo("UNCHECKED");
    }

    /** #2718: the same when the last file came late: it ended yesterday's streak, it does not meet today's deadline. */
    @Test
    void a_late_file_already_counted_does_not_meet_the_deadline_passed_while_paused() {
        applyCsv(by(3));
        fileWritten(hoursAgo(26));
        judgedYesterday();

        door("pause");
        door("resume");

        assertThat(stands()).isEqualTo("UNCHECKED");
    }

    /** A pause and a resume the same day, the file delivered: nothing is owed. */
    @Test
    void a_pause_after_the_delivery_keeps_it() {
        applyCsv(by(3));
        fileWritten(hoursAgo(4));

        door("pause");
        door("resume");

        assertThat(stands()).isEqualTo("HEALTHY");
    }
}
