package io.lumnik.hub.connector.delivery;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.delivery.DeliveryJudgment.Judged;
import io.lumnik.hub.testsupport.LockWaits;
import io.lumnik.hub.testsupport.TestThreads;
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

import java.sql.Connection;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2284: one service brings a connector's deliveries up to date — reconcile, then judge each endpoint — and says where
 * each endpoint stands from the very snapshot that judged it, for the delivery sweep and for a Workflow decision alike.
 */
@QuarkusTest
class DeliveryJudgmentIT {

    private static final Instant NOW = Instant.parse("2026-12-04T00:00:00Z");

    @Inject DeliveryJudgment judgment;
    @Inject ExpectedDeliverySweep sweep;
    @Inject @DataSource("admin") AgroalDataSource admin;

    private String name;
    private UUID connector;
    private UUID endpoint;

    @BeforeEach
    void apply() {
        name = "dj-%d".formatted(System.nanoTime());
        connector = applied(name, "expects: { every: day, by: '07:00' }");
        endpoint = Jdbc.queryOne(admin, "it", "SELECT id FROM connector.connector_endpoint WHERE connector_id = ?",
            ps -> ps.setObject(1, connector), rs -> rs.getObject(1, UUID.class)).orElseThrow();
        // observed since Monday morning: Monday judged, nothing credited
        Jdbc.update(admin, "it", "UPDATE connector.delivery_observation SET baseline_at = '2026-11-30T06:00Z', "
            + "last_judged = '2026-11-30T07:00Z', replayed_started_at = NULL, replayed_id = NULL, consumed_at = NULL "
            + "WHERE endpoint_id = ?", ps -> ps.setObject(1, endpoint));
    }

    @AfterEach
    void dropTrigger() {
        Jdbc.update(admin, "it", "DROP TRIGGER IF EXISTS it_bump ON connector.delivery_observation", ps -> { });
        Jdbc.update(admin, "it", "DROP FUNCTION IF EXISTS connector.it_bump()", ps -> { });
        Jdbc.update(admin, "it", "DROP TRIGGER IF EXISTS it_refuse ON connector.delivery_observation", ps -> { });
        Jdbc.update(admin, "it", "DROP FUNCTION IF EXISTS connector.it_refuse()", ps -> { });
    }

    private UUID applied(String connectorName, String expects) {
        String yaml = """
            apiVersion: connectors.lumnik.io/v1
            kind: Connector
            metadata:
              name: %s
              connector_type: csv-file
              tenant: 1
              scopes: [finance]
            spec:
              transport:
                kind: local
                path: export/open-items.csv
              %s
              after_process: none
            """.formatted(connectorName, expects);
        return UUID.fromString(given().config(YamlBody.CONFIG)
            .headers(TestIdentity.tenantAndUser(1))
            .contentType("application/yaml").body(yaml)
        .when().post("/api/platform/connectors/apply")
        .then().statusCode(200).extract().path("connectorId"));
    }

    private void run(String started, String coverage) {
        run(started, "Completed", coverage);
    }

    private void run(String started, String status, String coverage) {
        Instant s = Instant.parse(started + ":00Z");
        Jdbc.update(admin, "it", "INSERT INTO connector.connector_run (id, tenant_id, connector_id, endpoint_id, status, "
            + "sync_mode, triggered_by, started_at, ended_at, source_coverage_at, files_unchanged) "
            + "VALUES (?, 1, ?, ?, ?, 'Incremental', 'test', ?, ?, ?, ?)", ps -> {
                ps.setObject(1, UUID.randomUUID());
                ps.setObject(2, connector);
                ps.setObject(3, endpoint);
                ps.setString(4, status);
                ps.setTimestamp(5, Timestamp.from(s));
                ps.setTimestamp(6, Timestamp.from(s.plusSeconds(60)));
                ps.setTimestamp(7, coverage == null ? null : Timestamp.from(Instant.parse(coverage + ":00Z")));
                ps.setLong(8, coverage == null ? 1 : 0);
            });
    }

    private long decisions() {
        return Jdbc.queryOne(admin, "it", "SELECT count(*) FROM core.event_outbox WHERE tenant_id = 1 AND event_type = ?",
            ps -> ps.setString(1, "decision.freshness." + name), rs -> rs.getLong(1)).orElseThrow();
    }

    @Test
    void a_judgment_brings_the_observation_up_to_date_and_says_where_each_endpoint_stands() {
        run("2026-12-01T07:10", null);   // looked after Tuesday's 07:00 UTC: no file

        Judged j = judgment.bringUpToDate(1, connector, NOW);

        assertThat(j.complete()).isTrue();
        assertThat(j.opened()).isEqualTo(1);
        assertThat(j.endpoints()).singleElement().satisfies(e -> {
            assertThat(e.endpoint()).isEqualTo("default");
            assertThat(e.state()).isEqualTo("MISSED");
            assertThat(e.streakSince()).isEqualTo(Instant.parse("2026-12-01T07:00:00Z"));
            assertThat(e.zone()).isEqualTo("UTC");
            assertThat(e.reason()).isNull();
        });
        assertThat(decisions()).isEqualTo(1);
    }

    /**
     * #2374: the file came and was read to its end on a guessed encoding, so its run ended Partial. The Completed run
     * after the deadline finds it unchanged: the file still delivers Tuesday. Judged in two passes, the second reads
     * the Partial run back from the store, behind the cursor.
     */
    @Test
    void a_file_a_partial_run_read_delivers_its_deadline() {
        run("2026-12-01T06:58", "Partial", "2026-12-01T06:55");
        judgment.bringUpToDate(1, connector, Instant.parse("2026-12-01T06:59:30Z"));
        run("2026-12-01T07:10", null);

        Judged j = judgment.bringUpToDate(1, connector, NOW);

        assertThat(j.opened()).isZero();
        assertThat(decisions()).isZero();
        assertThat(Jdbc.queryOne(admin, "it", "SELECT state, last_judged, consumed_at FROM connector.delivery_observation "
                + "WHERE endpoint_id = ?", ps -> ps.setObject(1, endpoint),
            rs -> List.of(rs.getString(1), Jdbc.instant(rs, 2), Jdbc.instant(rs, 3))).orElseThrow())
            .as("Tuesday judged and credited with the file the Partial run read")
            .containsExactly("HEALTHY", Instant.parse("2026-12-01T07:00:00Z"), Instant.parse("2026-12-01T06:55:00Z"));
    }

    /** #2294: a missed delivery is born with the scopes that make it visible, its connector's tags. */
    @Test
    void aMissedDeliveryIsBornUnderItsConnectorsTags() {
        run("2026-12-01T07:10", null);   // looked after Tuesday's 07:00 UTC: no file

        assertThat(judgment.bringUpToDate(1, connector, NOW).opened()).isEqualTo(1);
        assertThat(Jdbc.query(admin, "it", "SELECT visible_scopes::text FROM core.event_outbox "
                + "WHERE tenant_id = 1 AND event_type = ?",
            ps -> ps.setString(1, "decision.freshness." + name), rs -> rs.getString(1)))
            .containsExactly("{finance}");
    }

    @Test
    void whoever_judges_first_the_streak_publishes_one_decision() {
        run("2026-12-01T07:10", null);

        judgment.bringUpToDate(1, connector, NOW);
        sweep.sweep(NOW);
        Judged again = judgment.bringUpToDate(1, connector, NOW);

        assertThat(decisions()).isEqualTo(1);
        assertThat(again.opened()).isZero();
        assertThat(again.endpoints()).singleElement().extracting(SourceDelivery::state).isEqualTo("MISSED");
    }

    /**
     * The state said is the one judged under the definition it names. The endpoint is MISSED under UTC; an apply moves
     * the zone to Europe/Paris while the judgment waits on the connector's row: under the lock the facts no longer match
     * the observation, it is reconciled — a new observation, not judged yet (#2718) — and said as such. Never the old
     * MISSED, never MISSED with Europe/Paris.
     */
    @Test
    void a_zone_changed_mid_judgment_is_never_mixed_with_the_old_state() throws Exception {
        run("2026-12-01T07:10", null);
        assertThat(judgment.bringUpToDate(1, connector, NOW).endpoints())
            .singleElement().extracting(SourceDelivery::state).isEqualTo("MISSED");
        Judged j;
        try (Connection door = admin.getConnection()) {
            door.setAutoCommit(false);
            Jdbc.update(door, "door", "UPDATE connector.connector SET config = jsonb_set(config, '{expects,zone}', "
                + "'\"Europe/Paris\"'), delivery_epoch = delivery_epoch + 1 WHERE id = ?", ps -> ps.setObject(1, connector));

            CompletableFuture<Judged> judged = CompletableFuture.supplyAsync(() -> judgment.bringUpToDate(1, connector, NOW), TestThreads.OWN);
            LockWaits.awaitBlockedBy(admin, door);
            door.commit();
            j = judged.get(30, TimeUnit.SECONDS);
        }
        assertThat(j.complete()).isTrue();
        assertThat(j.endpoints()).singleElement().satisfies(e -> {
            assertThat(e.state()).isEqualTo("UNCHECKED");
            assertThat(e.zone()).isEqualTo("Europe/Paris");
            assertThat(e.streakSince()).isEqualTo(Instant.parse("2026-12-01T07:00:00Z"));   // the file still missing
        });
    }

    /** #2284 review: a judgment replays every run there is, a page at a time — never a verdict frozen on the first
     *  page, which the next one would contradict. */
    @Test
    void more_runs_than_a_page_are_all_replayed_before_the_endpoint_is_said() {
        // a thousand runs on Tuesday morning before 07:00, each reading Tuesday's early file: they judge nothing
        Jdbc.update(admin, "it", "INSERT INTO connector.connector_run (id, tenant_id, connector_id, endpoint_id, status, "
            + "sync_mode, triggered_by, started_at, ended_at, source_coverage_at, files_unchanged) "
            + "SELECT gen_random_uuid(), 1, ?, ?, 'Completed', 'Incremental', 'test', "
            + "'2026-12-01T06:00:00Z'::timestamptz + make_interval(secs => g), "
            + "'2026-12-01T06:00:00Z'::timestamptz + make_interval(secs => g + 1), '2026-12-01T05:00:00Z', 0 "
            + "FROM generate_series(1, 1000) g", ps -> {
                ps.setObject(1, connector);
                ps.setObject(2, endpoint);
            });
        run("2026-12-02T07:10", null);   // the 1001st: Tuesday delivered, Wednesday's file never came

        Judged j = judgment.bringUpToDate(1, connector, NOW);

        assertThat(j.endpoints()).singleElement().satisfies(e -> {
            assertThat(e.state()).isEqualTo("MISSED");
            assertThat(e.streakSince()).isEqualTo(Instant.parse("2026-12-02T07:00:00Z"));
        });
    }

    /** #2284 review: a run still open stops the replay where it is — the next page would be the same page. The
     *  judgment ends there, never passing it, and never spinning on it. */
    @Test
    void a_run_still_open_in_a_full_page_ends_the_judgment_where_it_stands() throws Exception {
        Jdbc.update(admin, "it", "INSERT INTO connector.connector_run (id, tenant_id, connector_id, endpoint_id, status, "
            + "sync_mode, triggered_by, started_at, ended_at, source_coverage_at, files_unchanged) "
            + "VALUES (gen_random_uuid(), 1, ?, ?, 'Running', 'Incremental', 'test', '2026-12-01T06:00:00Z', NULL, NULL, 0)",
            ps -> {
                ps.setObject(1, connector);
                ps.setObject(2, endpoint);
            });
        // behind it, a full page of runs that ended — Wednesday's would open a streak, were the open run passed
        Jdbc.update(admin, "it", "INSERT INTO connector.connector_run (id, tenant_id, connector_id, endpoint_id, status, "
            + "sync_mode, triggered_by, started_at, ended_at, source_coverage_at, files_unchanged) "
            + "SELECT gen_random_uuid(), 1, ?, ?, 'Completed', 'Incremental', 'test', "
            + "'2026-12-02T07:10:00Z'::timestamptz + make_interval(secs => g), "
            + "'2026-12-02T07:10:00Z'::timestamptz + make_interval(secs => g + 1), NULL, 1 "
            + "FROM generate_series(1, 1000) g", ps -> {
                ps.setObject(1, connector);
                ps.setObject(2, endpoint);
            });

        Judged j = CompletableFuture.supplyAsync(() -> judgment.bringUpToDate(1, connector, NOW), TestThreads.OWN).get(60, TimeUnit.SECONDS);

        assertThat(j.complete()).isTrue();
        assertThat(j.opened()).as("nothing past the open run is judged").isZero();
        assertThat(decisions()).isZero();
    }

    @Test
    void a_connector_that_expects_nothing_has_no_endpoint_to_say() {
        UUID plain = applied("dj-plain-%d".formatted(System.nanoTime()), "");

        Judged j = judgment.bringUpToDate(1, plain, NOW);

        assertThat(j.complete()).isTrue();
        assertThat(j.endpoints()).isEmpty();
    }

    @Test
    void a_paused_connector_says_why() {
        given().headers(TestIdentity.tenantAndUser(1))
            .when().post("/api/platform/connectors/" + connector + "/pause").then().statusCode(200);
        run("2026-12-01T07:10", null);

        Judged j = judgment.bringUpToDate(1, connector, NOW);

        assertThat(j.complete()).isTrue();
        assertThat(j.endpoints()).singleElement().satisfies(e -> {
            assertThat(e.state()).isEqualTo("SUSPENDED");
            assertThat(e.reason()).isEqualTo("the connector is disabled");
            assertThat(e.streakSince()).isNull();
            assertThat(e.zone()).isNull();
        });
        assertThat(decisions()).isZero();
    }

    /** Pauses or resumes the connector as its door writes it: the flag and the delivery epoch together. */
    private void enabled(boolean on) {
        Jdbc.update(admin, "it", "UPDATE connector.connector SET enabled = ?, delivery_epoch = delivery_epoch + 1 "
            + "WHERE id = ?", ps -> {
                ps.setBoolean(1, on);
                ps.setObject(2, connector);
            });
    }

    private Judged at(String now) {
        return judgment.bringUpToDate(1, connector, Instant.parse(now + ":00Z"));
    }

    /**
     * #2574: a miss judged before a pause is still a miss after the resume — the same streak, its one decision — and
     * the late file ends it as usual. Never a resume that turns « late » into « delivered ».
     */
    @Test
    void a_miss_judged_before_a_pause_survives_the_resume() {
        run("2026-12-01T07:10", null);   // looked after Tuesday's 07:00 UTC: no file
        assertThat(at("2026-12-01T07:20").opened()).isEqualTo(1);
        enabled(false);
        assertThat(at("2026-12-01T08:00").endpoints()).singleElement()
            .extracting(SourceDelivery::state).isEqualTo("SUSPENDED");
        enabled(true);

        Judged resumed = at("2026-12-01T09:00");

        assertThat(resumed.endpoints()).singleElement().satisfies(e -> {
            assertThat(e.state()).isEqualTo("MISSED");
            assertThat(e.streakSince()).isEqualTo(Instant.parse("2026-12-01T07:00:00Z"));
        });
        assertThat(decisions()).isEqualTo(1);

        run("2026-12-01T10:10", "2026-12-01T10:00");   // the late file
        Judged late = at("2026-12-01T10:30");

        assertThat(late.opened()).isZero();
        assertThat(late.endpoints()).singleElement().extracting(SourceDelivery::state).isEqualTo("HEALTHY");
        assertThat(decisions()).isEqualTo(1);
    }

    /** #2574: a late file a run read before the pause, judged only after the resume, still ends the streak. */
    @Test
    void a_late_file_read_before_the_pause_ends_the_streak_after_the_resume() {
        run("2026-12-01T07:10", null);
        at("2026-12-01T07:20");
        run("2026-12-01T07:50", "2026-12-01T07:45");   // the late file, read before anyone judged it
        enabled(false);
        at("2026-12-01T08:00");
        enabled(true);

        Judged j = at("2026-12-01T09:00");

        assertThat(j.endpoints()).singleElement().extracting(SourceDelivery::state).isEqualTo("HEALTHY");
        assertThat(decisions()).isEqualTo(1);
    }

    /** Changes the deadline as the apply door writes it: the expectation and the delivery epoch together. */
    private void by(String time) {
        Jdbc.update(admin, "it", "UPDATE connector.connector SET config = jsonb_set(config, '{expects,by}', to_jsonb(?::text)), "
            + "delivery_epoch = delivery_epoch + 1 WHERE id = ?", ps -> {
                ps.setString(1, time);
                ps.setObject(2, connector);
            });
    }

    /** #2718: the late file read after a change answers the miss it came for: it never meets the next deadline too. */
    @Test
    void a_late_file_after_a_changed_expectation_counts_once() {
        run("2026-12-01T07:10", null);
        assertThat(at("2026-12-01T07:20").opened()).isEqualTo(1);
        by("07:30");
        assertThat(at("2026-12-01T09:00").endpoints()).singleElement()
            .extracting(SourceDelivery::state).isEqualTo("UNCHECKED");

        run("2026-12-01T10:10", "2026-12-01T10:00");
        assertThat(at("2026-12-01T10:20").endpoints()).singleElement()
            .extracting(SourceDelivery::state).isEqualTo("HEALTHY");

        run("2026-12-02T07:40", null);   // Wednesday's own file does not come
        Judged wednesday = at("2026-12-02T07:50");

        assertThat(wednesday.opened()).isEqualTo(1);
        assertThat(wednesday.endpoints()).singleElement().extracting(SourceDelivery::state).isEqualTo("MISSED");
    }

    /** #2718: moved later the same day, the deadline is still ahead: the file written before it meets it. */
    @Test
    void a_file_written_before_a_deadline_moved_later_the_same_day_meets_it() {
        run("2026-12-01T07:10", null);
        at("2026-12-01T07:20");
        by("10:00");
        assertThat(at("2026-12-01T07:30").endpoints()).singleElement().satisfies(e -> {
            assertThat(e.state()).isEqualTo("UNCHECKED");   // since the deadline whose file is missing, never Monday's
            assertThat(e.streakSince()).isEqualTo(Instant.parse("2026-12-01T07:00:00Z"));
        });
        enabled(false);
        at("2026-12-01T07:40");
        enabled(true);
        assertThat(at("2026-12-01T07:45").endpoints()).singleElement().satisfies(e -> {
            assertThat(e.state()).as("a pause changes nothing to it").isEqualTo("UNCHECKED");
            assertThat(e.streakSince()).isEqualTo(Instant.parse("2026-12-01T07:00:00Z"));
        });

        run("2026-12-01T09:40", "2026-12-01T09:30");
        assertThat(at("2026-12-01T09:50").endpoints()).singleElement()
            .extracting(SourceDelivery::state).isEqualTo("HEALTHY");

        run("2026-12-01T10:10", null);
        Judged after = at("2026-12-01T10:20");

        assertThat(after.opened()).isZero();
        assertThat(after.endpoints()).singleElement().extracting(SourceDelivery::state).isEqualTo("HEALTHY");
    }

    /** #2718: the late file ended the streak; a deadline moved after it the same day is met by that very file. */
    @Test
    void a_late_file_meets_a_deadline_moved_after_it_the_same_day() {
        run("2026-12-01T07:10", null);
        at("2026-12-01T07:20");
        run("2026-12-01T10:10", "2026-12-01T10:00");
        at("2026-12-01T10:20");
        by("11:00");

        assertThat(at("2026-12-01T12:00").endpoints()).singleElement()
            .extracting(SourceDelivery::state).isEqualTo("HEALTHY");
    }

    /** #2718: an old file recovered after the change is not the one missing: the late file is still counted, once. */
    @Test
    void an_old_file_read_after_a_changed_expectation_does_not_answer_the_miss() {
        run("2026-12-04T07:10", null);   // Tuesday's file, then none
        at("2026-12-04T07:20");
        by("07:30");
        at("2026-12-04T09:00");

        run("2026-12-04T09:10", "2026-12-02T10:00");   // a file of Wednesday, recovered
        assertThat(at("2026-12-04T09:20").endpoints()).singleElement()
            .extracting(SourceDelivery::state).isEqualTo("UNCHECKED");
        run("2026-12-04T10:10", "2026-12-04T10:00");   // Friday's, late
        assertThat(at("2026-12-04T10:20").endpoints()).singleElement()
            .extracting(SourceDelivery::state).isEqualTo("HEALTHY");

        run("2026-12-05T07:40", null);
        assertThat(at("2026-12-05T07:50").endpoints()).singleElement()
            .extracting(SourceDelivery::state).isEqualTo("MISSED");
    }

    /** Expects a delivery one day a week only, as the apply door writes it. */
    private void weeklyOn(String day) {
        Jdbc.update(admin, "it", "UPDATE connector.connector SET config = jsonb_set(config, '{expects,on}', "
            + "jsonb_build_array(?::text)), delivery_epoch = delivery_epoch + 1 WHERE id = ?", ps -> {
                ps.setString(1, day);
                ps.setObject(2, connector);
            });
    }

    /**
     * #2718 (review): Tuesday's file came on time and met Tuesday's deadline. Expected on Wednesdays only from now on,
     * it is newer than last Wednesday, and still not Wednesday's: a file credited never meets another day's deadline.
     */
    @Test
    void a_file_credited_on_time_does_not_meet_another_days_deadline() {
        run("2026-12-01T07:10", "2026-12-01T06:50");
        assertThat(at("2026-12-01T07:20").endpoints()).singleElement()
            .extracting(SourceDelivery::state).isEqualTo("HEALTHY");
        weeklyOn("wed");

        Judged changed = at("2026-12-02T12:00");

        assertThat(changed.opened()).isZero();
        assertThat(changed.endpoints()).singleElement().satisfies(e -> {
            assertThat(e.state()).isEqualTo("UNCHECKED");
            assertThat(e.streakSince()).isEqualTo(Instant.parse("2026-12-02T07:00:00Z"));
        });

        run("2026-12-02T15:10", "2026-12-02T15:00");   // Wednesday's, late
        assertThat(at("2026-12-02T15:20").endpoints()).singleElement()
            .extracting(SourceDelivery::state).isEqualTo("HEALTHY");

        run("2026-12-09T07:10", null);   // it does not meet the next Wednesday either
        Judged next = at("2026-12-09T07:20");

        assertThat(next.opened()).isEqualTo(1);
        assertThat(next.endpoints()).singleElement().extracting(SourceDelivery::state).isEqualTo("MISSED");
    }

    /**
     * #2718 (review): Wednesday's late file is read before the expectation changes, or before the resume, and not
     * judged yet: the new baseline counts it itself, and it does not meet the next deadline too.
     */
    @ParameterizedTest
    @ValueSource(strings = {"changed", "changed after a miss judged", "resumed"})
    void a_late_file_read_before_the_new_baseline_counts_once(String how) {
        run("2026-12-01T07:10", "2026-12-01T06:50");
        at("2026-12-01T07:20");
        if (how.equals("changed after a miss judged")) {
            run("2026-12-02T07:10", null);
            assertThat(at("2026-12-02T07:20").opened()).isEqualTo(1);
        }
        if (how.equals("resumed")) {
            enabled(false);
            at("2026-12-02T06:00");
            enabled(true);
        } else {
            weeklyOn("wed");
        }
        run("2026-12-02T15:10", "2026-12-02T15:00");

        assertThat(at("2026-12-02T15:20").endpoints()).singleElement()
            .extracting(SourceDelivery::state).isEqualTo("HEALTHY");

        String next = how.equals("resumed") ? "2026-12-03" : "2026-12-09";
        run(next + "T07:10", null);
        Judged judged = at(next + "T07:20");

        assertThat(judged.opened()).isEqualTo(1);
        assertThat(judged.endpoints()).singleElement().extracting(SourceDelivery::state).isEqualTo("MISSED");
    }

    /** Read before the change too, a file of the day whose deadline moves later still meets that deadline. */
    @Test
    void a_file_read_before_its_deadline_moves_later_the_same_day_meets_it() {
        run("2026-12-01T07:10", null);
        at("2026-12-01T07:20");
        run("2026-12-01T09:40", "2026-12-01T09:30");
        by("10:00");
        assertThat(at("2026-12-01T09:50").endpoints()).singleElement()
            .extracting(SourceDelivery::state).isEqualTo("HEALTHY");

        run("2026-12-01T10:10", null);
        Judged after = at("2026-12-01T10:20");

        assertThat(after.opened()).isZero();
        assertThat(after.endpoints()).singleElement().extracting(SourceDelivery::state).isEqualTo("HEALTHY");
    }

    /** The same when Monday's file was never credited, read before anything was judged: it is still Monday's. */
    @Test
    void a_file_written_before_the_last_judged_deadline_does_not_meet_another_days() {
        run("2026-11-30T06:55", "2026-11-30T06:50");
        weeklyOn("tue");

        assertThat(at("2026-12-01T12:00").endpoints()).singleElement()
            .extracting(SourceDelivery::state).isEqualTo("UNCHECKED");
    }

    /** Tuesday's file came, then the deadline moved: nothing is missing, so the evening's file is Wednesday's. */
    @Test
    void a_file_read_after_a_change_that_owes_nothing_meets_the_next_deadline() {
        run("2026-11-30T07:10", "2026-11-30T06:50");
        at("2026-11-30T07:20");
        run("2026-12-01T06:55", "2026-12-01T06:50");
        by("07:30");
        assertThat(at("2026-12-01T09:00").endpoints()).singleElement()
            .extracting(SourceDelivery::state).isEqualTo("HEALTHY");

        run("2026-12-01T22:10", "2026-12-01T22:00");
        at("2026-12-01T22:20");
        run("2026-12-02T07:40", null);
        Judged wednesday = at("2026-12-02T07:50");

        assertThat(wednesday.opened()).isZero();
        assertThat(wednesday.endpoints()).singleElement().extracting(SourceDelivery::state).isEqualTo("HEALTHY");
    }

    /** The exception: the same day's deadline, moved or made weekly, is met by the file that already met it. */
    @Test
    void a_file_credited_on_time_still_meets_the_same_days_deadline() {
        run("2026-12-01T07:10", "2026-12-01T06:50");
        at("2026-12-01T07:20");
        weeklyOn("tue");
        assertThat(at("2026-12-01T12:00").endpoints()).singleElement()
            .extracting(SourceDelivery::state).isEqualTo("HEALTHY");

        by("08:00");
        assertThat(at("2026-12-01T12:10").endpoints()).singleElement()
            .extracting(SourceDelivery::state).isEqualTo("HEALTHY");
    }

    /** A deadline that passes while paused is not judged: the resume starts again from there (csv.md). */
    @Test
    void a_deadline_that_passes_while_paused_is_not_judged() {
        at("2026-12-01T06:00");
        enabled(false);
        at("2026-12-01T06:30");
        enabled(true);
        at("2026-12-01T08:00");
        run("2026-12-01T08:10", null);   // Tuesday's file never came, but its deadline passed while paused

        Judged j = at("2026-12-01T08:20");

        assertThat(j.opened()).isZero();
        assertThat(j.endpoints()).singleElement().satisfies(e -> {   // nor delivered (#2718)
            assertThat(e.state()).isEqualTo("UNCHECKED");
            assertThat(e.streakSince()).isEqualTo(Instant.parse("2026-12-01T07:00:00Z"));
        });
        assertThat(decisions()).isZero();

        run("2026-12-02T07:10", null);   // Wednesday's is judged: the first since the resume
        Judged wednesday = at("2026-12-02T07:20");

        assertThat(wednesday.opened()).isEqualTo(1);
        assertThat(wednesday.endpoints()).singleElement().satisfies(e -> {
            assertThat(e.state()).isEqualTo("MISSED");
            assertThat(e.streakSince()).isEqualTo(Instant.parse("2026-12-02T07:00:00Z"));
        });
    }

    /** Facts that move again after every reconcile: one retry, then the judgment says it is incomplete. */
    @Test
    void a_judgment_that_stays_stale_is_incomplete() {
        run("2026-12-01T07:10", null);
        Jdbc.update(admin, "it", "CREATE FUNCTION connector.it_bump() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN "
            + "UPDATE connector.connector SET delivery_epoch = delivery_epoch + 1 WHERE id = NEW.connector_id; "
            + "RETURN NEW; END $$", ps -> { });
        Jdbc.update(admin, "it", "CREATE TRIGGER it_bump AFTER INSERT OR UPDATE ON connector.delivery_observation "
            + "FOR EACH ROW EXECUTE FUNCTION connector.it_bump()", ps -> { });
        Jdbc.update(admin, "it", "UPDATE connector.connector SET delivery_epoch = delivery_epoch + 1 WHERE id = ?",
            ps -> ps.setObject(1, connector));

        Judged j = judgment.bringUpToDate(1, connector, NOW);

        assertThat(j.complete()).isFalse();
        assertThat(j.endpoints()).isEmpty();
        assertThat(decisions()).isZero();
    }

    /** A judgment that throws: logged, the others still judged, the whole incomplete. */
    @Test
    void a_judgment_that_fails_is_incomplete() {
        run("2026-12-01T07:10", null);
        Jdbc.update(admin, "it", "CREATE FUNCTION connector.it_refuse() RETURNS trigger LANGUAGE plpgsql AS "
            + "$$ BEGIN RAISE EXCEPTION 'refused by the test'; END $$", ps -> { });
        Jdbc.update(admin, "it", "CREATE TRIGGER it_refuse BEFORE UPDATE ON connector.delivery_observation "
            + "FOR EACH ROW WHEN (NEW.state = 'MISSED') EXECUTE FUNCTION connector.it_refuse()", ps -> { });

        Judged j = judgment.bringUpToDate(1, connector, NOW);

        assertThat(j.complete()).isFalse();
        assertThat(decisions()).isZero();
    }
}
