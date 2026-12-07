package io.lumnik.hub.connector.delivery;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import io.lumnik.hub.connector.delivery.DeliveryReplay.Opened;
import io.lumnik.hub.connector.delivery.DeliveryReplay.Result;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The spec's rules (docs/superpowers/specs/2026-12-03-expected-delivery-design.md), one test per example. Deadline
 * 07:00 UTC every day unless said; Monday is 2026-11-30.
 */
class DeliveryReplayTest {

    private static final Expects DAILY = expects("{every: day, by: '07:00'}");
    private static final Instant MON_7 = at("2026-11-30T07:00");
    private static final Instant TUE_7 = at("2026-12-01T07:00");
    private static final Instant WED_7 = at("2026-12-02T07:00");
    private static final Instant THU_7 = at("2026-12-03T07:00");

    private static Expects expects(String yaml) {
        try {
            return Expects.of(new ObjectMapper(new YAMLFactory()).readTree(yaml));
        } catch (IOException e) {
            throw new IllegalArgumentException(e);
        }
    }

    private static Instant at(String utc) {
        return Instant.parse(utc + ":00Z");
    }

    private static long ids;

    /** A Completed run that started at {@code started} and ended a minute later, attesting {@code coverage}. */
    private static RunFact run(String started, String coverage) {
        return fact(started, "Completed", coverage, true);
    }

    private static RunFact fact(String started, String status, String coverage, boolean ended) {
        Instant s = at(started);
        return new RunFact(new RunRef(s, new UUID(0, ++ids)), ended ? s.plusSeconds(60) : null, status,
            coverage == null ? null : at(coverage), coverage == null ? 1 : 0);
    }

    /** Observed since a baseline on Monday morning: Monday's deadline judged, nothing credited. */
    private static Observation healthy() {
        return new Observation(DeliveryState.HEALTHY, null, DAILY.fingerprint(), at("2026-11-30T06:00"), MON_7, null,
            null, null, null, null);
    }

    private static Result replay(Observation o, RunFact... runs) {
        return DeliveryReplay.replay(DAILY, o, List.of(), List.of(runs));
    }

    private static List<Instant> occurrences(Result r) {
        return r.opened().stream().map(Opened::occurrence).toList();
    }

    @Test
    void an_on_time_file_read_by_the_proof_run_is_delivered() {
        Result r = replay(healthy(), run("2026-12-01T07:10", "2026-12-01T06:55"));

        assertThat(r.after().state()).isEqualTo(DeliveryState.HEALTHY);
        assertThat(r.after().consumedAt()).isEqualTo(at("2026-12-01T06:55"));
        assertThat(r.after().lastJudged()).isEqualTo(TUE_7);
        assertThat(r.opened()).isEmpty();
    }

    @Test
    void a_late_file_ends_the_streak_and_is_never_reused() {
        RunFact tue = run("2026-12-01T07:10", null);
        RunFact late = run("2026-12-01T08:10", "2026-12-01T08:00");
        RunFact wed = run("2026-12-02T07:10", null);

        Result r = replay(healthy(), tue, late, wed);

        assertThat(occurrences(r)).containsExactly(TUE_7, WED_7);
        assertThat(r.opened().get(0).proof()).isEqualTo(tue);
        assertThat(r.opened().get(1).proof()).isEqualTo(wed);
        assertThat(r.opened().get(1).floor()).isEqualTo(at("2026-12-01T08:00"));
        assertThat(r.after().state()).isEqualTo(DeliveryState.MISSED);
        assertThat(r.after().streakSince()).isEqualTo(WED_7);
        assertThat(r.after().streakFloor()).isEqualTo(at("2026-12-01T08:00"));
        assertThat(r.after().consumedAt()).isEqualTo(at("2026-12-01T08:00"));
        assertThat(r.after().replayedTo()).isEqualTo(wed.ref());
    }

    @Test
    void a_hub_down_two_days_is_one_streak() {
        RunFact restart = run("2026-12-03T06:30", "2026-12-03T06:00");
        RunFact thu = run("2026-12-03T07:10", null);

        Result r = replay(healthy(), restart, thu);

        assertThat(occurrences(r)).containsExactly(TUE_7, THU_7);
        assertThat(r.opened().get(0).proof()).isEqualTo(restart);
        assertThat(r.after().state()).isEqualTo(DeliveryState.MISSED);
        assertThat(r.after().streakSince()).isEqualTo(THU_7);
        assertThat(r.after().streakFloor()).isEqualTo(at("2026-12-03T06:00"));
        assertThat(r.after().consumedAt()).isEqualTo(at("2026-12-03T06:00"));
        assertThat(r.after().lastJudged()).isEqualTo(THU_7);
    }

    @Test
    void a_first_run_after_the_restart_past_the_deadline_delivers_thursday() {
        Result r = replay(healthy(), run("2026-12-03T07:10", "2026-12-03T06:00"));

        assertThat(occurrences(r)).containsExactly(TUE_7);
        assertThat(r.after().state()).isEqualTo(DeliveryState.HEALTHY);
        assertThat(r.after().consumedAt()).isEqualTo(at("2026-12-03T06:00"));
        assertThat(r.after().streakSince()).isNull();
        assertThat(r.after().streakFloor()).isNull();
    }

    @Test
    void an_on_time_file_seen_after_judging_re_arms() {
        Result r = replay(healthy(),
            run("2026-12-01T07:01", null),                  // the listing did not show it yet
            run("2026-12-01T07:10", "2026-12-01T06:55"),    // the file written on time
            run("2026-12-02T07:10", null));

        assertThat(occurrences(r)).containsExactly(TUE_7, WED_7);
        assertThat(r.opened().get(1).floor()).isEqualTo(TUE_7);
        assertThat(r.after().consumedAt()).isEqualTo(at("2026-12-01T06:55"));
    }

    @Test
    void a_dead_source_after_a_fresh_baseline_is_one_streak() {
        RunFact monday = run("2026-11-30T06:59", "2026-11-30T06:58");

        Result r = DeliveryReplay.replay(DAILY, healthy(), List.of(monday), List.of(
            run("2026-12-01T07:10", null),
            run("2026-12-02T07:10", null),
            run("2026-12-03T07:10", null),
            run("2026-12-03T10:00", "2026-11-30T06:58")));   // a re-run reads Monday's file again

        assertThat(occurrences(r)).containsExactly(TUE_7);
        assertThat(r.after().state()).isEqualTo(DeliveryState.MISSED);
        assertThat(r.after().streakSince()).isEqualTo(TUE_7);
        assertThat(r.after().streakFloor()).isEqualTo(MON_7);
        assertThat(r.after().consumedAt()).isNull();
        assertThat(r.after().lastJudged()).isEqualTo(THU_7);
    }

    @Test
    void a_coverage_is_credited_once() {
        // Tuesday's file read only on Wednesday after 07:00: it delivers Tuesday, Wednesday is missed
        Result r = replay(healthy(), run("2026-12-02T07:10", "2026-12-01T06:55"));

        assertThat(occurrences(r)).containsExactly(WED_7);
        assertThat(r.after().state()).isEqualTo(DeliveryState.MISSED);
        assertThat(r.after().consumedAt()).isEqualTo(at("2026-12-01T06:55"));
    }

    @Test
    void two_runs_at_the_same_instant_follow_their_ids() {
        RunFact first = run("2026-12-01T07:10", null);
        RunFact second = run("2026-12-01T07:10", "2026-12-01T06:55");

        Result r = replay(healthy(), second, first);   // handed out of order: the replay orders them

        assertThat(r.opened()).singleElement().satisfies(o -> assertThat(o.proof()).isEqualTo(first));
        assertThat(r.after().state()).isEqualTo(DeliveryState.HEALTHY);
        assertThat(r.after().replayedTo()).isEqualTo(second.ref());
    }

    @Test
    void a_running_run_stops_the_replay() {
        RunFact done = run("2026-12-01T07:10", null);
        RunFact running = fact("2026-12-01T08:00", "Running", null, false);
        RunFact later = run("2026-12-01T09:00", "2026-12-01T08:30");

        Result first = replay(healthy(), done, running, later);

        assertThat(first.after().replayedTo()).isEqualTo(done.ref());
        assertThat(first.after().state()).isEqualTo(DeliveryState.MISSED);

        RunFact ended = new RunFact(running.ref(), at("2026-12-01T09:30"), "Completed", null, 1);
        Result second = DeliveryReplay.replay(DAILY, first.after(), List.of(), List.of(ended, later));

        assertThat(second.after().state()).isEqualTo(DeliveryState.HEALTHY);
        assertThat(second.after().consumedAt()).isEqualTo(at("2026-12-01T08:30"));
        assertThat(second.after().replayedTo()).isEqualTo(later.ref());
        assertThat(second.opened()).isEmpty();
    }

    @Test
    void non_completed_runs_neither_judge_nor_attest() {
        RunFact failed = fact("2026-12-01T07:20", "Failed", null, true);

        Result r = replay(healthy(), fact("2026-12-01T07:10", "Partial", "2026-12-01T06:55", true), failed);

        assertThat(r.after().lastJudged()).isEqualTo(MON_7);
        assertThat(r.after().replayedTo()).isEqualTo(failed.ref());
        assertThat(r.after().state()).isEqualTo(DeliveryState.HEALTHY);
        assertThat(r.after().consumedAt()).isNull();
        assertThat(r.opened()).isEmpty();
    }

    @Test
    void a_suspended_observation_is_left_alone() {
        Observation o = new Observation(DeliveryState.SUSPENDED, "the connector is disabled", DAILY.fingerprint(), null,
            MON_7, null, null, null, null, null);
        Result r = replay(o, run("2026-12-02T07:10", null));
        assertThat(r.after()).isEqualTo(o);
        assertThat(r.opened()).isEmpty();
    }

    @Test
    void a_saturday_file_delivers_monday_when_only_weekdays_are_expected() {
        Expects weekdays = expects("{every: day, by: '07:00', on: [mon, tue, wed, thu, fri]}");
        Observation o = new Observation(DeliveryState.HEALTHY, null, weekdays.fingerprint(), at("2026-12-04T06:00"),
            at("2026-12-04T07:00"), null, null, null, null, null);

        Result r = DeliveryReplay.replay(weekdays, o, List.of(),
            List.of(run("2026-12-07T07:10", "2026-12-05T10:00")));

        assertThat(r.after().state()).isEqualTo(DeliveryState.HEALTHY);
        assertThat(r.after().lastJudged()).isEqualTo(at("2026-12-07T07:00"));
        assertThat(r.opened()).isEmpty();
    }

    @Test
    void a_delivery_clears_the_open_streak() {
        Observation missed = new Observation(DeliveryState.MISSED, null, DAILY.fingerprint(), at("2026-11-30T06:00"),
            TUE_7, null, null, TUE_7, MON_7, "freshness:erp:default:1");

        Result r = replay(missed, run("2026-12-01T08:10", "2026-12-01T08:00"));

        assertThat(r.after().state()).isEqualTo(DeliveryState.HEALTHY);
        assertThat(r.after().streakSince()).isNull();
        assertThat(r.after().streakFloor()).isNull();
        assertThat(r.after().decisionKey()).isNull();
        assertThat(r.after().consumedAt()).isEqualTo(at("2026-12-01T08:00"));
    }
}
