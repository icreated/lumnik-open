package io.lumnik.hub.process;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.scalar;
import static io.restassured.RestAssured.given;
import static java.util.stream.Collectors.joining;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.ask.SchemaCardStore;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.period.PeriodSourceFixture;
import io.lumnik.hub.process.RowBaseline.Step;
import io.lumnik.hub.process.RowEntry.Kept;
import io.lumnik.hub.process.RowEntry.State;
import io.lumnik.hub.testsupport.MetricBuilds;
import io.lumnik.hub.testsupport.TestThreads;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.arc.ClientProxy;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.time.LocalDate;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * #2304: a row Process reading a window its Entity joins rolls with it. The clients C-1 and C-2 sold (150 and 50 on 5
 * July, 100 and 80 on 5 October), C-9 sold nothing — a row with no group; the clients' Entity joins the sales' quarter
 * to date. The sales are first covered to 20 September; each step is a build at a later coverage, its publication
 * watched by hand, then the baselines and the fan-out it started. The Processes are applied at the door, which takes
 * their baseline and records the anchors they start from.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class RowProcessRollIT {

    private static final long T = 1L;
    private static final String METRIC = PeriodSourceFixture.PERIODS_METRIC;
    private static final String CLIENTS = "connector.v_pcclient";
    private static final String VIP = "connector.v_pcvip";
    private static final String PROCESS = "pc-roll";

    private static final String SEPTEMBER_20 = "2026-09-20T10:00:00Z";
    private static final String SEPTEMBER_25 = "2026-09-25T10:00:00Z";
    private static final String OCTOBER_1 = "2026-10-01T10:00:00Z";
    private static final String OCTOBER_2 = "2026-10-02T10:00:00Z";
    private static final String OCTOBER_3 = "2026-10-03T10:00:00Z";
    private static final String OCTOBER_4 = "2026-10-04T10:00:00Z";
    private static final String OCTOBER_5 = "2026-10-05T10:00:00Z";
    private static final String OCTOBER_20 = "2026-10-20T10:00:00Z";
    private static final String OCTOBER_21 = "2026-10-21T10:00:00Z";
    private static final String OCTOBER_22 = "2026-10-22T10:00:00Z";
    private static final String OCTOBER_25 = "2026-10-25T10:00:00Z";
    private static final String OCTOBER_26 = "2026-10-26T10:00:00Z";
    private static final String NOVEMBER_10 = "2026-11-10T10:00:00Z";
    private static final String DECEMBER_2 = "2026-12-02T10:00:00Z";

    private static final String APPLIED = "the process was applied";
    private static final String NEW_QUARTER = "a new period: trimestre of pc_croissance from 2026-10-01";

    /** An ingestion's event, never written: its evaluation is run by hand, at the point the test needs it. */
    private static final long INGESTION = 9_000_000_001L;

    @Inject PeriodSourceFixture fixture;
    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject MetricJoinWatch joins;
    @Inject RowBaseline baseline;
    @Inject LookupFanOut fanOut;
    @Inject MatchIndexes matchIndexes;
    @Inject SchemaCardStore cards;
    @Inject ObjectMapper json;

    /** The baseline's worker itself: a test steps it, and sets its page size and its hook. */
    private RowBaseline worker;
    private int pageSize;

    @BeforeEach
    void clientsCoveredToTheThirdQuarter() throws Exception {
        worker = (RowBaseline) ClientProxy.unwrap(baseline);
        pageSize = worker.pageSize;
        clean();
        fixture.clients(SEPTEMBER_20);
        indexed(CLIENTS);
        SchemaCard.Column client = new SchemaCard.Column("client", "text", "Client");
        cards.save(T, "registry", new SchemaCard("credit", List.of(
            new SchemaCard.Table(CLIENTS, "PcClient", List.of(client)),
            new SchemaCard.Table(VIP, "PcVip", List.of(client)))));
    }

    @AfterEach
    void restore() {
        worker.pageSize = pageSize;
        worker.decided = () -> { };
    }

    @AfterEach
    void clean() {
        execSql(adminDs, "DELETE FROM core.process_manifest WHERE name LIKE 'pc-%'");
        execSql(adminDs, "DROP VIEW IF EXISTS " + VIP);
        execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name = 'pcvip'");
        for (String metric : List.of("pc_douze_ca", "pc_douze_nb")) {
            execSql(adminDs, "DELETE FROM core.metric_join_memory WHERE metric = '" + metric + "'");
            execSql(adminDs, "DELETE FROM core.event_outbox WHERE event_type = 'metric.published' AND entity_key = '"
                + metric + "'");
            MetricBuilds.drop(adminDs, metric);
        }
        cards.delete(T, "credit");
        fixture.clean();
    }

    /** continue: the quarter rolls and the state crosses it — no run starts, nothing decides, the anchor moves. */
    @Test
    void continueCrossesTheQuarter() {
        applied(PROCESS, CLIENTS, "continue", "{client}", "ca_trim>=50");
        assertThat(watch(PROCESS).anchors()).as("the window the door's baseline starts from")
            .containsExactly(quarter("2026-07-01"));

        published(OCTOBER_25);   // C-1 100, C-2 80: still inside

        assertThat(decisions(PROCESS)).isZero();
        Watched w = watch(PROCESS);
        assertThat(w.phase()).isEqualTo("OBSERVING");
        assertThat(w.cause()).isEqualTo(APPLIED);
        assertThat(w.runEvent()).isNull();
        assertThat(w.anchors()).containsExactly(quarter("2026-10-01"));
    }

    /**
     * A period moving back (a new feed attesting less) is a silent baseline, named. C-2 is outside in the fourth quarter
     * (80) and inside again in the third (50): the move back decides nothing, whatever the new quarter's run decided.
     */
    @Test
    void aPeriodMovingBackIsASilentBaseline() {
        applied(PROCESS, CLIENTS, "rearm", "{client}", "ca_trim<60");
        published(OCTOBER_25);
        fixture.secondFeed(SEPTEMBER_20);   // the oldest feed holds the coverage: back in the third quarter
        long before = decisions(PROCESS);

        published(SEPTEMBER_25);

        assertThat(decisions(PROCESS) - before).as("the move back decides nothing").isZero();
        Watched w = watch(PROCESS);
        assertThat(w.cause()).isEqualTo("the period of trimestre of pc_croissance moved back");
        assertThat(w.runEvent()).as("a silent baseline").isNull();
        assertThat(w.replayEvent()).isNull();
        assertThat(w.anchors()).containsExactly(quarter("2026-07-01"));
    }

    /**
     * The VIP case: a client joins two metrics' twelve months, under continue. One metric publishes the next month
     * alone: its anchor moves, the other's stays, nothing decides, no run starts.
     */
    @Test
    void oneSideRollingAloneDecidesNothing() {
        twoTwelveMonths();
        applied("pc-vip", VIP, "continue", "{client}", "ca_douze>=100", "nb_douze>=1");
        assertThat(watch("pc-vip").anchors()).containsExactly(twelve("pc_douze_ca", "2025-11-01"),
            twelve("pc_douze_nb", "2025-11-01"));

        long event = fixture.coveredTo("pc_douze_ca", DECEMBER_2);
        joins.onPublished(T, "pc_douze_ca", event);
        RowWatchSettling.settle(baseline, fanOut);

        assertThat(decisions("pc-vip")).isZero();
        Watched w = watch("pc-vip");
        assertThat(w.phase()).isEqualTo("OBSERVING");
        assertThat(w.cause()).isEqualTo(APPLIED);
        assertThat(w.anchors()).as("one side moved, in the Process's order")
            .containsExactly(twelve("pc_douze_ca", "2025-12-01"), twelve("pc_douze_nb", "2025-11-01"));
    }

    /** A build with no coverage has no window: the anchor is kept, and the next quarter rolls against it. */
    @Test
    void noResultKeepsTheAnchors() {
        applied(PROCESS, CLIENTS, "rearm", "{client}", "ca_trim>=50");
        UUID feed = fixture.secondFeed(null);   // a new feed that attests nothing yet: no coverage

        published(SEPTEMBER_25);
        assertThat(watch(PROCESS).anchors()).containsExactly(quarter("2026-07-01"));

        fixture.attests(feed, OCTOBER_25);
        long fourth = watched(OCTOBER_25);
        Watched w = watch(PROCESS);
        assertThat(w.phase()).isEqualTo("BASELINING");
        assertThat(w.cause()).isEqualTo("a new period: trimestre of pc_croissance from 2026-10-01");
        assertThat(w.runEvent()).as("rolled against the anchor kept").isEqualTo(fourth);
        assertThat(w.anchors()).containsExactly(quarter("2026-10-01"));
    }

    /**
     * The condition reads the sides, the message the days. On 2 October a row with no group reads 0 instead of nothing:
     * a replay. On 3 October only the days moved: no run starts.
     */
    @Test
    void aChangeTheConditionDoesNotReadReplaysNothing() {
        applied(PROCESS, CLIENTS, "rearm", "{client}: {jours_trim} days", "ca_trim<1000");
        published(OCTOBER_1);
        published(OCTOBER_2);
        String cause = watch(PROCESS).cause();
        assertThat(cause).isEqualTo("the window of trimestre of pc_croissance changed");

        watched(OCTOBER_3);

        Watched w = watch(PROCESS);
        assertThat(w.phase()).as("no run starts").isEqualTo("OBSERVING");
        assertThat(w.cause()).isEqualTo(cause);
    }

    /**
     * What a publication writes on the watch, before any run: a new period under rearm starts a run keyed on its event,
     * the subjects forgotten, no fan-out; the next day a row with no group reads 0 and starts a run with nothing
     * forgotten. What the first run keeps depends on whether it decides; C-1, kept inside after it and inside on 2
     * October (0), is a subject the replay must keep either way.
     */
    @Test
    void aRollAndAReplayStartARunKeyedOnTheirEvent() {
        applied(PROCESS, CLIENTS, "rearm", "{client}", "ca_trim<1000");
        assertThat(subjects(PROCESS)).as("C-1, C-2 and C-9 inside").isEqualTo(3);

        long october1 = watched(OCTOBER_1);
        Watched rolled = watch(PROCESS);
        assertThat(rolled.phase()).isEqualTo("BASELINING");
        assertThat(rolled.cause()).isEqualTo("a new period: trimestre of pc_croissance from 2026-10-01");
        assertThat(rolled.runEvent()).isEqualTo(october1);
        assertThat(rolled.replayEvent()).isNull();
        assertThat(rolled.anchors()).containsExactly(quarter("2026-10-01"));
        assertThat(subjects(PROCESS)).as("a rearm forgets the subjects").isZero();
        assertThat(work(PROCESS, october1)).as("the run reads every row: no fan-out").isZero();

        RowWatchSettling.settle(baseline, fanOut);
        inside(PROCESS, "C-1");
        Map<String, Kept> kept = kept(PROCESS);
        assertThat(kept).containsEntry(RowSubject.ofMatch(List.of("C-1")).digest(), new Kept(State.INSIDE, null));
        long october2 = watched(OCTOBER_2);
        Watched replayed = watch(PROCESS);
        assertThat(replayed.phase()).isEqualTo("BASELINING");
        assertThat(replayed.cause()).isEqualTo("the window of trimestre of pc_croissance changed");
        assertThat(replayed.runEvent()).isEqualTo(october2);
        assertThat(replayed.replayEvent()).as("a run starts: none owed").isNull();
        assertThat(replayed.anchors()).containsExactly(quarter("2026-10-01"));
        assertThat(kept(PROCESS)).as("a replay forgets nothing").isEqualTo(kept);
        assertThat(work(PROCESS, october2)).isZero();
    }

    /** An apply that keeps its baseline (the same condition) records the window it starts reading, at its anchor now. */
    @Test
    void anApplyKeepingItsBaselineRecordsAWindowItStartsReading() {
        applied(PROCESS, CLIENTS, null, "{client}", "client=C-1");
        assertThat(watch(PROCESS).anchors()).isEmpty();
        published(OCTOBER_25);

        applied(PROCESS, CLIENTS, "continue", "{client}: {jours_trim} days", "client=C-1");

        Watched w = watch(PROCESS);
        assertThat(w.cause()).as("the same condition: the baseline is kept").isEqualTo(APPLIED);
        assertThat(w.anchors()).containsExactly(quarter("2026-10-01"));
    }

    /**
     * An enable takes a baseline from the anchors now: the quarter that rolled while the Process was off is no new
     * period for it.
     */
    @Test
    void anEnableStartsFromTheAnchorsNow() {
        applied(PROCESS, CLIENTS, "rearm", "{client}", "ca_trim>=50");
        enabled(PROCESS, false);
        published(OCTOBER_25);
        assertThat(watch(PROCESS).anchors()).as("not watched while off").containsExactly(quarter("2026-07-01"));

        enabled(PROCESS, true);
        assertThat(watch(PROCESS).anchors()).containsExactly(quarter("2026-10-01"));
        watched(OCTOBER_26);

        Watched w = watch(PROCESS);
        assertThat(w.phase()).as("no new period").isEqualTo("OBSERVING");
        assertThat(w.cause()).isEqualTo("the process was enabled again");
        assertThat(w.runEvent()).isNull();
    }

    // --- a run that decides (#2304, 6b) ---

    /**
     * rearm: C-2 enters in the third quarter (a sale of 40 on 10 September: 90) and decides. The fourth quarter starts
     * every row outside again: C-2, inside there (80), decides again, its third quarter's decision still open — a roll
     * closes and acks nothing; C-1, inside since the baseline (150, then 100), decides too.
     */
    @Test
    void aNewQuarterRearmsAndDecidesAgain() {
        applied(PROCESS, CLIENTS, "rearm", "{client}", "ca_trim>=80");
        sale("L-5", "C-2", "2026-09-10", "40");
        published(SEPTEMBER_25);
        List<Decision> third = decided(PROCESS, "C-2");
        assertThat(third).as("C-2 enters in the third quarter").hasSize(1);

        long fourth = published(OCTOBER_25);

        assertThat(decided(PROCESS, "C-2")).extracting(Decision::dedupKey)
            .containsExactly(third.get(0).dedupKey(), keyedOn(fourth, "C-2"));
        assertThat(acks(third.get(0))).as("the third quarter's decision stays open").isZero();
        assertThat(decided(PROCESS, "C-1")).extracting(Decision::dedupKey).containsExactly(keyedOn(fourth, "C-1"));
        assertThat(decided(PROCESS, "C-9")).as("0: outside").isEmpty();
        Watched w = watch(PROCESS);
        assertThat(w.phase()).isEqualTo("OBSERVING");
        assertThat(w.runEvent()).as("the run ended").isNull();
    }

    /** rearm: C-9, who sold nothing, reads 0 in the fourth quarter as in the third; the rearm reaches it, and it decides. */
    @Test
    void aRearmReachesARowWithNoGroup() {
        applied(PROCESS, CLIENTS, "rearm", "{client}", "ca_trim<60");   // C-2 (50) and C-9 (0) inside from the start

        long fourth = published(OCTOBER_25);

        assertThat(decided(PROCESS, "C-9")).extracting(Decision::dedupKey).containsExactly(keyedOn(fourth, "C-9"));
        assertThat(decisions(PROCESS)).as("C-1 (100) and C-2 (80) outside").isEqualTo(1);
    }

    /**
     * A table reading the quarter, rearm: C-1 (150, then 100) sits in palier-2 and C-2 (50, then 80) in palier-1 from the
     * baseline, C-9 in none. The fourth quarter starts every row outside: each subject in a band decides, from the
     * default, whatever band it held; C-9 decides nothing.
     */
    @Test
    void aRearmOfATableRisesEveryBandedSubjectFromTheDefault() {
        appliedTable(PROCESS, "rearm");
        assertThat(decisions(PROCESS)).as("the baseline is silent").isZero();

        long fourth = published(OCTOBER_25);

        assertThat(decided(PROCESS, "C-1")).extracting(Decision::dedupKey).containsExactly(keyedOn(fourth, "C-1"));
        assertThat(decided(PROCESS, "C-2")).extracting(Decision::dedupKey).containsExactly(keyedOn(fourth, "C-2"));
        assertThat(decided(PROCESS, "C-9")).isEmpty();
        JsonNode c1 = payloads(PROCESS, "C-1").get(0).path("band");
        assertThat(c1.path("name").asText()).isEqualTo("palier-2");
        assertThat(c1.path("from").asText()).isEqualTo("hors-palier");
        assertThat(c1.path("move").asText()).isEqualTo("rise");
        JsonNode c2 = payloads(PROCESS, "C-2").get(0).path("band");
        assertThat(c2.path("name").asText()).isEqualTo("palier-1");
        assertThat(c2.path("from").asText()).isEqualTo("hors-palier");
        assertThat(kept(PROCESS).values()).containsExactlyInAnyOrder(new Kept(State.INSIDE, "palier-2"),
            new Kept(State.INSIDE, "palier-1"));
    }

    /** The same table, continue: the quarter rolls, every band holds, nothing decides. */
    @Test
    void aContinueOfATableKeepsTheBands() {
        appliedTable(PROCESS, "continue");
        Map<String, Kept> before = kept(PROCESS);
        assertThat(before.values()).containsExactlyInAnyOrder(new Kept(State.INSIDE, "palier-2"),
            new Kept(State.INSIDE, "palier-1"));

        published(OCTOBER_25);

        assertThat(decisions(PROCESS)).isZero();
        assertThat(kept(PROCESS)).isEqualTo(before);
        assertThat(watch(PROCESS).anchors()).containsExactly(quarter("2026-10-01"));
    }

    /**
     * Codex's case, under rearm: on 1 October every side is unknown (no complete day), and the rearm decides nothing; on
     * 2 October a row with no group reads 0 — a replay, which decides it once; on 3 October, nothing more. C-1 and C-2,
     * with no sale in either window yet, read 0 too.
     */
    @Test
    void anAbsentGroupBecomesZeroAfterTheFirstDayAndDecides() {
        applied(PROCESS, CLIENTS, "rearm", "{client}", "ca_trim<1000");
        published(OCTOBER_1);
        assertThat(decisions(PROCESS)).as("the first day: every side unknown").isZero();

        long october2 = published(OCTOBER_2);
        assertThat(watch(PROCESS).cause()).isEqualTo("the window of trimestre of pc_croissance changed");
        assertThat(decided(PROCESS, "C-9")).extracting(Decision::dedupKey).containsExactly(keyedOn(october2, "C-9"));

        published(OCTOBER_3);
        assertThat(decided(PROCESS, "C-9")).as("once").hasSize(1);
        assertThat(decisions(PROCESS)).as("C-1, C-2 and C-9, each once").isEqualTo(3);
    }

    /**
     * A daily build replays only when a line of the condition can change its verdict for a row with no group. The days
     * of the quarter move at every build: from 3 to 4, {@code jours_trim>=20} stays false and no run starts; from 19 to
     * 20 it turns true, a replay, and C-9, who sold nothing, decides once.
     */
    @Test
    void aDailyBuildReplaysOnlyWhenTheVerdictCanChange() {
        applied(PROCESS, CLIENTS, "rearm", "{client}", "jours_trim>=20");
        published(OCTOBER_1);   // a new quarter: every row outside again
        published(OCTOBER_4);   // 3 days

        watched(OCTOBER_5);   // 4 days

        Watched w = watch(PROCESS);
        assertThat(w.phase()).as("no run starts").isEqualTo("OBSERVING");
        assertThat(w.cause()).isEqualTo(NEW_QUARTER);
        assertThat(w.runEvent()).isNull();
        assertThat(w.replayEvent()).isNull();

        published(OCTOBER_20);   // 19 days
        assertThat(decisions(PROCESS)).isZero();
        long crossed = published(OCTOBER_21);   // 20 days

        assertThat(watch(PROCESS).cause()).isEqualTo("the window of trimestre of pc_croissance changed");
        assertThat(decided(PROCESS, "C-9")).extracting(Decision::dedupKey).containsExactly(keyedOn(crossed, "C-9"));
        published(OCTOBER_22);
        assertThat(decided(PROCESS, "C-9")).as("once").hasSize(1);
    }

    /** The first day of the quarter: the anchors move, the run ends, and nothing decides — no side is known yet. */
    @Test
    void theFirstDayRollsButDecidesNothing() {
        applied(PROCESS, CLIENTS, "rearm", "{client}", "ca_trim<1000");   // C-1, C-2 and C-9 inside from the start

        published(OCTOBER_1);

        assertThat(decisions(PROCESS)).isZero();
        Watched w = watch(PROCESS);
        assertThat(w.phase()).isEqualTo("OBSERVING");
        assertThat(w.cause()).isEqualTo(NEW_QUARTER);
        assertThat(w.runEvent()).as("the run ended").isNull();
        assertThat(w.anchors()).containsExactly(quarter("2026-10-01"));
        assertThat(subjects(PROCESS)).as("forgotten by the rearm; an unknown row keeps nothing").isZero();
    }

    /**
     * A replay asked for while a run reads waits for its flip. The rearm of 1 October reads C-1 unknown; the build of 2
     * October owes a replay; the run reads C-2 and C-9 at 0 and decides them; its flip reads again, deciding under the
     * replay's event: C-1 decides; C-2 and C-9, inside, do not again.
     */
    @Test
    void aReplayDuringARunWaitsForItsFlip() {
        applied(PROCESS, CLIENTS, "rearm", "{client}", "ca_trim<1000");
        long october1 = watched(OCTOBER_1);
        worker.pageSize = 1;
        RowBaseline.Run run = started(PROCESS);
        assertThat(worker.page(run)).as("C-1, unknown on the first day").isEqualTo(Step.MORE);

        long october2 = watched(OCTOBER_2);
        Watched owed = watch(PROCESS);
        assertThat(owed.phase()).isEqualTo("BASELINING");
        assertThat(owed.runEvent()).isEqualTo(october1);
        assertThat(owed.replayEvent()).as("owed to the run's flip").isEqualTo(october2);

        pagesDone(run);
        drained(run);
        assertThat(worker.flip(run)).as("its claim given back, to read again").isEqualTo(Step.MORE);
        Watched again = watch(PROCESS);
        assertThat(again.phase()).as("the flip reads again").isEqualTo("BASELINING");
        assertThat(again.runEvent()).isEqualTo(october2);
        assertThat(again.replayEvent()).isNull();

        worker.runFor(id(PROCESS));
        assertThat(decided(PROCESS, "C-1")).extracting(Decision::dedupKey).containsExactly(keyedOn(october2, "C-1"));
        assertThat(decided(PROCESS, "C-2")).extracting(Decision::dedupKey).containsExactly(keyedOn(october1, "C-2"));
        assertThat(decided(PROCESS, "C-9")).as("the row with no group, once").extracting(Decision::dedupKey)
            .containsExactly(keyedOn(october1, "C-9"));
        Watched done = watch(PROCESS);
        assertThat(done.phase()).isEqualTo("OBSERVING");
        assertThat(done.runEvent()).isNull();
    }

    /**
     * A new quarter under rearm while a silent baseline reads: the baseline becomes the rearm — the silent run stops, and
     * the run that follows decides C-1, inside under T4 (100) as it was under T3, and C-2 (80).
     */
    @Test
    void aRollDuringABaselineRearms() {
        apply(PROCESS, CLIENTS, "rearm", "{client}", "ca_trim>=80");   // its baseline left to the worker
        worker.pageSize = 1;
        RowBaseline.Run silent = started(PROCESS);
        assertThat(worker.page(silent)).as("C-1 inside, silently").isEqualTo(Step.MORE);

        long fourth = watched(OCTOBER_25);
        Watched w = watch(PROCESS);
        assertThat(w.cause()).isEqualTo(NEW_QUARTER);
        assertThat(w.runEvent()).as("the baseline becomes the rearm").isEqualTo(fourth);
        assertThat(worker.page(silent)).as("the silent run stops").isEqualTo(Step.STALE);

        RowWatchSettling.settle(baseline, fanOut);
        assertThat(decided(PROCESS, "C-1")).extracting(Decision::dedupKey).containsExactly(keyedOn(fourth, "C-1"));
        assertThat(decided(PROCESS, "C-2")).extracting(Decision::dedupKey).containsExactly(keyedOn(fourth, "C-2"));
        assertThat(decided(PROCESS, "C-9")).isEmpty();
    }

    /** How a deciding page comes to be read a second time. */
    enum ReadAgain { AFTER_A_FAILED_WRITE, AFTER_ITS_LEASE_RAN_OUT }

    /**
     * A deciding page read again decides once, keyed on the run's event: after a write that failed once its decisions
     * were written (rolled back with them, the run resumed), or after a lease that ran out (claimed again under a new
     * token, the old run's write refused).
     */
    @ParameterizedTest
    @EnumSource(ReadAgain.class)
    void aDecidingPageReadAgainDecidesOnce(ReadAgain how) {
        applied(PROCESS, CLIENTS, "rearm", "{client}", "ca_trim<60");
        long fourth = watched(OCTOBER_25);   // C-9 (0) decides in the rearm
        UUID process = id(PROCESS);

        switch (how) {
            case AFTER_A_FAILED_WRITE -> {
                worker.decided = () -> {
                    throw new IllegalStateException("the page's write failed after its decisions");
                };
                worker.runFor(process);
                assertThat(decisions(PROCESS)).as("rolled back with the page").isZero();
                assertThat(watch(PROCESS).phase()).isEqualTo("BASELINING");
                worker.decided = () -> { };
                expireLease(process);
                worker.runFor(process);
            }
            case AFTER_ITS_LEASE_RAN_OUT -> {
                RowBaseline.Run zombie = started(PROCESS);
                List<RowBaseline.Row> page = worker.read(zombie);
                expireLease(process);
                RowBaseline.Run resumed = started(PROCESS);
                pagesDone(resumed);
                drained(resumed);
                assertThat(worker.flip(resumed)).isEqualTo(Step.DONE);
                assertThat(worker.write(zombie, page)).as("its token is no longer the watch's").isEqualTo(Step.STALE);
            }
        }

        assertThat(decided(PROCESS, "C-9")).extracting(Decision::dedupKey).containsExactly(keyedOn(fourth, "C-9"));
        assertThat(decisions(PROCESS)).isEqualTo(1);
        assertThat(watch(PROCESS).phase()).isEqualTo("OBSERVING");
    }

    /**
     * A run that decides, claimed again after its lease ran out, keeps its subjects, whatever relation stands under the
     * view's name now: an Entity applied again unchanged makes its view again. The rearm of 1 October decides C-2 and C-9
     * (0); the replay owed by 2 October reads again, decides C-1 on its first page, and its worker dies; the Entity is
     * applied again. Claimed again, the replay reads from the first row, and C-2 and C-9, inside since the rearm decided
     * them, decide nothing under its event.
     */
    @Test
    void aReplayResumedOnAViewMadeAgainDecidesNothingTwice() {
        applied(PROCESS, CLIENTS, "rearm", "{client}", "ca_trim<1000");
        long october1 = watched(OCTOBER_1);
        worker.pageSize = 1;
        RowBaseline.Run rearm = started(PROCESS);
        assertThat(worker.page(rearm)).as("C-1, unknown on the first day").isEqualTo(Step.MORE);
        long october2 = watched(OCTOBER_2);
        pagesDone(rearm);
        drained(rearm);
        assertThat(worker.flip(rearm)).as("the replay owed, read again").isEqualTo(Step.MORE);
        RowBaseline.Run replay = started(PROCESS);
        assertThat(worker.page(replay)).as("C-1 decides").isEqualTo(Step.MORE);

        expireLease(id(PROCESS));
        fixture.clientsAppliedAgain();
        worker.runFor(id(PROCESS));

        assertThat(decided(PROCESS, "C-1")).extracting(Decision::dedupKey).containsExactly(keyedOn(october2, "C-1"));
        assertThat(decided(PROCESS, "C-2")).extracting(Decision::dedupKey).containsExactly(keyedOn(october1, "C-2"));
        assertThat(decided(PROCESS, "C-9")).extracting(Decision::dedupKey).containsExactly(keyedOn(october1, "C-9"));
        assertThat(watch(PROCESS).phase()).isEqualTo("OBSERVING");
    }

    /**
     * A deciding page judges its rows as they are once held, never as its read saw them: C-9 is read inside (0 < 60),
     * then its source row is deleted — outside — and its ingestion parks it; the page's write decides nothing, nor does
     * the drain.
     */
    @Test
    void aRowChangedBetweenAPagesReadAndItsWriteIsJudgedAsItIsNow() {
        applied(PROCESS, CLIENTS, "rearm", "{client}", "ca_trim<60");
        watched(OCTOBER_25);
        RowBaseline.Run run = started(PROCESS);
        List<RowBaseline.Row> page = worker.read(run);
        assertThat(page).filteredOn(r -> "C-9".equals(r.content().get("client"))).singleElement()
            .extracting(r -> ((Number) r.content().get("ca_trim")).intValue()).as("read inside").isEqualTo(0);

        execSql(adminDs, "DELETE FROM connector.t_pc_clients WHERE tenant_id = " + T + " AND client = 'C-9'");
        evaluated(PROCESS, "C-9", INGESTION);
        assertThat(parked(PROCESS)).as("its ingestion parks it while the run reads").isEqualTo(1);

        assertThat(worker.write(run, page)).isEqualTo(Step.DONE);
        assertThat(decisions(PROCESS)).as("the page: C-9 is outside now").isZero();
        drained(run);
        assertThat(worker.flip(run)).isEqualTo(Step.DONE);
        assertThat(decisions(PROCESS)).as("nor the drain").isZero();
        assertThat(parked(PROCESS)).isZero();
    }

    /**
     * …and a row its read saw outside, its step unable to move on that, is left to its parking: C-1 is read outside
     * (its status ok), then blocked — inside — and its ingestion parks it; the page's write leaves it, and the drain
     * decides it once, keyed on that ingestion.
     */
    @Test
    void aRowMadeInsideBetweenAPagesReadAndItsWriteIsDecidedByTheDrainOnce() {
        clientsWithStatus();
        applied(PROCESS, CLIENTS, "rearm", "{client}", "ca_trim<1000", "statut=bloque");
        watched(OCTOBER_25);
        RowBaseline.Run run = started(PROCESS);
        List<RowBaseline.Row> page = worker.read(run);
        assertThat(page).filteredOn(r -> "C-1".equals(r.content().get("client"))).singleElement()
            .extracting(r -> r.content().get("statut")).as("read outside").isEqualTo("ok");

        execSql(adminDs, "UPDATE connector.t_pc_clients SET statut = 'bloque' WHERE tenant_id = " + T
            + " AND client = 'C-1'");
        evaluated(PROCESS, "C-1", INGESTION);
        assertThat(parked(PROCESS)).as("its ingestion parks it while the run reads").isEqualTo(1);

        assertThat(worker.write(run, page)).isEqualTo(Step.DONE);
        assertThat(decisions(PROCESS)).as("the page leaves it: its step could not move on what it read").isZero();
        drained(run);
        assertThat(worker.flip(run)).isEqualTo(Step.DONE);
        assertThat(decided(PROCESS, "C-1")).as("the drain decides it, once").extracting(Decision::dedupKey)
            .containsExactly(keyedOn(INGESTION, "C-1"));
        assertThat(decisions(PROCESS)).isEqualTo(1);
    }

    // --- a row ahead of its watch is skipped ---

    /**
     * T4 is built, and C-2's ingestion is evaluated before the publication is watched: under T4 C-2 is inside (80), but
     * its window is ahead of its watch's. It is neither kept nor decided; the rearm that follows decides it, once.
     */
    @Test
    void anIngestionBeforeTheRollDecidesOnce() {
        applied(PROCESS, CLIENTS, "rearm", "{client}", "ca_trim>=80");   // C-1 inside (150), C-2 outside (50)
        long fourth = fixture.coveredTo(METRIC, OCTOBER_25);

        evaluated(PROCESS, "C-2", INGESTION);
        assertThat(decisions(PROCESS)).as("skipped: not decided").isZero();
        assertThat(kept(PROCESS)).as("nor kept").doesNotContainKey(RowSubject.ofMatch(List.of("C-2")).digest());

        joins.onPublished(T, METRIC, fourth);
        RowWatchSettling.settle(baseline, fanOut);

        assertThat(decided(PROCESS, "C-2")).extracting(Decision::dedupKey).containsExactly(keyedOn(fourth, "C-2"));
    }

    /**
     * A flip meeting a row ahead ends. A deciding run (a replay: the days cross 85, 81 on 20 September and 86 on the
     * 25th) has read every row and drained; C-2's ingestion parks it; T4 is built, not yet watched. The flip's tail reads
     * C-2 ahead and skips it — neither kept nor parked again, so the tail ends — and observes. The rearm that follows
     * decides C-2 once.
     */
    @Test
    void aFlipMeetingARowAheadEnds() {
        applied(PROCESS, CLIENTS, "rearm", "{client}", "ca_trim>=80", "jours_trim<85");
        long replayed = watched(SEPTEMBER_25);
        assertThat(watch(PROCESS).runEvent()).as("a deciding run").isEqualTo(replayed);
        RowBaseline.Run run = started(PROCESS);
        pagesDone(run);
        drained(run);
        evaluated(PROCESS, "C-2", INGESTION);
        assertThat(parked(PROCESS)).isEqualTo(1);
        long fourth = fixture.coveredTo(METRIC, OCTOBER_25);

        assertThat(worker.flip(run)).isEqualTo(Step.DONE);
        assertThat(parked(PROCESS)).as("never parked again").isZero();
        assertThat(watch(PROCESS).phase()).isEqualTo("OBSERVING");
        assertThat(decisions(PROCESS)).as("C-2 skipped at the flip").isZero();

        joins.onPublished(T, METRIC, fourth);
        RowWatchSettling.settle(baseline, fanOut);
        assertThat(decided(PROCESS, "C-2")).extracting(Decision::dedupKey).containsExactly(keyedOn(fourth, "C-2"));
    }

    /**
     * A silent baseline begins from the anchors of the generations it reads, whatever reset it. An Entity's apply (its
     * formula changed) resets the watch and leaves its anchors as they were — gone stale here, a quarter before the one
     * read. The join's memory has taken the current generation: the baseline records its quarter at its start, and the
     * next build in it is no new period.
     */
    @Test
    void aBaselineStartsFromTheCurrentAnchors() {
        applied(PROCESS, CLIENTS, "rearm", "{client}", "ca_trim>=50");
        UUID process = id(PROCESS);
        Jdbc.transaction(adminDs, "RowProcessRollIT.stale", c -> {
            RowWatchStore.resetAllOn(c, T, CLIENTS, "the Entity's formula changed");
            RowWatchStore.anchor(c, T, process, List.of(quarter("2026-04-01")));
        });

        baseline.runAll();
        assertThat(watch(PROCESS).anchors()).as("recorded at its start").containsExactly(quarter("2026-07-01"));

        watched(SEPTEMBER_25);
        Watched w = watch(PROCESS);
        assertThat(w.phase()).as("no new period").isEqualTo("OBSERVING");
        assertThat(w.cause()).isEqualTo("the Entity's formula changed");
        assertThat(w.runEvent()).isNull();
    }

    /**
     * …but a silent baseline never swallows a roll whose step has not run. The watch is reset in the third quarter; T4 is
     * built and published, its step not run yet; the baseline begins: the join's memory has not taken T4, so the
     * anchor stays the third quarter's. The step then finds the new period and rearms, and the run decides C-1 and C-2,
     * inside under T4, once.
     */
    @Test
    void aBaselineDoesNotSwallowAPendingRoll() {
        applied(PROCESS, CLIENTS, "rearm", "{client}", "ca_trim>=80");
        Jdbc.transaction(adminDs, "RowProcessRollIT.reset", c -> {
            RowWatchStore.resetAllOn(c, T, CLIENTS, "the Entity's formula changed");
        });
        long fourth = fixture.coveredTo(METRIC, OCTOBER_25);

        baseline.runAll();
        assertThat(watch(PROCESS).anchors()).as("T4 is its step's").containsExactly(quarter("2026-07-01"));

        joins.onPublished(T, METRIC, fourth);
        Watched w = watch(PROCESS);
        assertThat(w.cause()).isEqualTo(NEW_QUARTER);
        assertThat(w.runEvent()).isEqualTo(fourth);
        RowWatchSettling.settle(baseline, fanOut);
        assertThat(decided(PROCESS, "C-1")).extracting(Decision::dedupKey).containsExactly(keyedOn(fourth, "C-1"));
        assertThat(decided(PROCESS, "C-2")).extracting(Decision::dedupKey).containsExactly(keyedOn(fourth, "C-2"));
    }

    /**
     * …and a deciding run records nothing as it begins: T4 is built while a replay's run waits; its first page leaves the
     * anchors as they were, so the step of T4's publication, still to run, finds the new period and rearms.
     */
    @Test
    void aDecidingRunRecordsNothingAtItsStart() {
        applied(PROCESS, CLIENTS, "rearm", "{client}", "ca_trim>=80", "jours_trim<85");
        watched(SEPTEMBER_25);   // a replay: the days cross 85 (81, then 86)
        long fourth = fixture.coveredTo(METRIC, OCTOBER_25);

        worker.page(started(PROCESS));
        assertThat(watch(PROCESS).anchors()).as("nothing recorded").containsExactly(quarter("2026-07-01"));

        joins.onPublished(T, METRIC, fourth);
        Watched w = watch(PROCESS);
        assertThat(w.cause()).isEqualTo(NEW_QUARTER);
        assertThat(w.runEvent()).isEqualTo(fourth);
    }

    /** How a silent baseline comes to start while another window's new period waits for its step. */
    enum ReadAnew { MOVED_BACK, REDEFINED }

    /**
     * …nor does a silent baseline started by another window's step. pc-vip, under rearm, reads both twelve months.
     * pc_douze_nb's December is published, its step not run yet; then pc_douze_ca's window moves back (a new feed
     * attesting October only), or its definition changes: each a silent baseline, which keeps pc_douze_nb's November.
     * The step of its December, run after, finds the new period and rearms.
     */
    @ParameterizedTest
    @EnumSource(ReadAnew.class)
    void anotherWindowsStepStillRollsAfterASilentBaseline(ReadAnew how) {
        twoTwelveMonths();
        applied("pc-vip", VIP, "rearm", "{client}", "ca_douze>=100", "nb_douze>=1");
        long december = fixture.coveredTo("pc_douze_nb", DECEMBER_2);
        switch (how) {
            case MOVED_BACK -> fixture.secondFeed(OCTOBER_20);   // the oldest feed holds the coverage
            case REDEFINED -> fixture.applyMetric(twelveMonths("pc_douze_ca", "ca: { sum: montant, unit: EUR }", "ca")
                .replace("title: Douze mois", "title: Douze mois glissants"));
        }

        joins.onPublished(T, "pc_douze_ca", fixture.coveredTo("pc_douze_ca", DECEMBER_2));
        assertThat(watch("pc-vip").anchors()).as("pc_douze_nb's December is its step's")
            .contains(twelve("pc_douze_nb", "2025-11-01"));
        RowWatchSettling.settle(baseline, fanOut);
        joins.onPublished(T, "pc_douze_nb", december);

        Watched w = watch("pc-vip");
        assertThat(w.cause()).isEqualTo("a new period: douze of pc_douze_nb from 2025-12-01");
        assertThat(w.runEvent()).isEqualTo(december);
    }

    /**
     * A publication locks only the watches of the Processes reading one of its windows: pc-vip-nb reads pc_douze_nb's
     * alone, and its watch, shared as a live evaluation shares it, holds back nothing of pc_douze_ca's publication, whose
     * step moves pc-vip-ca's anchor.
     */
    @Test
    void aPublicationLocksOnlyTheWatchesThatReadIt() throws Exception {
        twoTwelveMonths();
        applied("pc-vip-ca", VIP, "continue", "{client}", "ca_douze>=100");
        applied("pc-vip-nb", VIP, "continue", "{client}", "nb_douze>=1");
        long december = fixture.coveredTo("pc_douze_ca", DECEMBER_2);

        boolean waited = false;
        boolean done;
        try (Connection held = adminDs.getConnection()) {
            held.setAutoCommit(false);
            RowWatchStore.share(held, T, id("pc-vip-nb"));
            int pid = Jdbc.queryOne(held, "RowProcessRollIT.pid", "SELECT pg_backend_pid()", ps -> { },
                rs -> rs.getInt(1)).orElseThrow();
            CompletableFuture<Void> step = CompletableFuture.runAsync(() -> joins.onPublished(T, "pc_douze_ca", december), TestThreads.OWN);
            for (int i = 0; i < 600 && !step.isDone() && !waited; i++) {
                waited = blockedBy(pid);
                if (!waited) Thread.sleep(50);
            }
            done = step.isDone();
            held.rollback();
            step.get(30, TimeUnit.SECONDS);
        }

        assertThat(waited).as("the step waited for a watch that reads none of its windows").isFalse();
        assertThat(done).isTrue();
        assertThat(watch("pc-vip-ca").anchors()).containsExactly(twelve("pc_douze_ca", "2025-12-01"));
        assertThat(watch("pc-vip-nb").anchors()).containsExactly(twelve("pc_douze_nb", "2025-11-01"));
    }

    /**
     * Ruling 27: a publication's step takes a rolling Process's row, key share, before its watch — the doors' order: a
     * delete removes the row, then its cascade the watch. A delete holding the row while the step waits on it takes the
     * watch unwaited, and neither is aborted. Before, the step held the watch first, then waited on the row for its
     * fan-out's foreign key: a deadlock (40P01).
     */
    @Test
    void aDeleteHoldingARollingProcessWhileItsPublicationStepsDeadlocksNothing() throws Exception {
        applied(PROCESS, CLIENTS, "continue", "{client}", "ca_trim>=80");
        published(OCTOBER_25);
        sale("L-dl", "C-1", "2026-10-25", "5");   // C-1's quarter moves: the next publication fans out to its rows
        long event = fixture.coveredTo(METRIC, OCTOBER_26);
        UUID process = id(PROCESS);
        CompletableFuture<Void> step;
        try (Connection door = adminDs.getConnection()) {
            door.setAutoCommit(false);
            Jdbc.queryOne(door, "RowProcessRollIT.row", "SELECT 1 FROM core.process_manifest WHERE id = ? FOR UPDATE",
                ps -> ps.setObject(1, process), rs -> 1);
            int pid = Jdbc.queryOne(door, "RowProcessRollIT.pid", "SELECT pg_backend_pid()", ps -> { },
                rs -> rs.getInt(1)).orElseThrow();
            step = CompletableFuture.runAsync(() -> joins.onPublished(T, METRIC, event), TestThreads.OWN);
            for (int i = 0; i < 400 && !step.isDone() && !blockedBy(pid); i++) Thread.sleep(50);
            assertThat(step.isDone()).as("the step waits on the Process's row").isFalse();
            Jdbc.update(door, "RowProcessRollIT.delete", "DELETE FROM core.process_manifest WHERE id = ?",
                ps -> ps.setObject(1, process));
            door.commit();
        }
        step.get(60, TimeUnit.SECONDS);
        assertThat(scalar(adminDs, "SELECT count(*) FROM core.process_manifest WHERE id = '" + process + "'")).isZero();
    }

    /** What {@link #deletedWhile} saw: whether the work waited on the held row, and the work. */
    private record Deleted<T>(boolean waited, CompletableFuture<T> work) {}

    /** Holds the Process's row as a delete takes it, runs {@code work} until it waits on it or ends, then deletes. */
    private <T> Deleted<T> deletedWhile(UUID process, Supplier<T> work) throws Exception {
        CompletableFuture<T> running;
        boolean waited = false;
        try (Connection door = adminDs.getConnection()) {
            door.setAutoCommit(false);
            Jdbc.queryOne(door, "RowProcessRollIT.row", "SELECT 1 FROM core.process_manifest WHERE id = ? FOR UPDATE",
                ps -> ps.setObject(1, process), rs -> 1);
            int pid = Jdbc.queryOne(door, "RowProcessRollIT.pid", "SELECT pg_backend_pid()", ps -> { },
                rs -> rs.getInt(1)).orElseThrow();
            running = CompletableFuture.supplyAsync(work, TestThreads.OWN);
            for (int i = 0; i < 400 && !running.isDone() && !waited; i++) {
                waited = blockedBy(pid);
                if (!waited) Thread.sleep(50);
            }
            Jdbc.update(door, "RowProcessRollIT.delete", "DELETE FROM core.process_manifest WHERE id = ?",
                ps -> ps.setObject(1, process));
            door.commit();
        }
        return new Deleted<>(waited, running);
    }

    /**
     * Ruling 28: a first result's reset of the view's watches deadlocked with a delete holding a rolling Process's row
     * (40P01): its second write of the watch took the row after the watch. Ruling 29: the reset key-shares the row
     * first, so it waits on the delete holding no watch, and both end. The join's memory is forgotten, so the next
     * publication is a first result, and the watch's anchors, so its reset records them.
     */
    @Test
    void aDeleteHoldingARollingProcessWhileAFirstResultResetsItsWatchDeadlocksNothing() throws Exception {
        UUID process = aFirstResultToCome();
        long event = fixture.coveredTo(METRIC, OCTOBER_26);
        Deleted<Boolean> deleted = deletedWhile(process, () -> {
            joins.onPublished(T, METRIC, event);
            return true;
        });
        assertThat(deleted.work().get(60, TimeUnit.SECONDS)).isTrue();
        assertThat(deleted.waited()).as("the reset waited on the row, holding no watch").isTrue();
        assertThat(scalar(adminDs, "SELECT count(*) FROM core.process_manifest WHERE id = '" + process + "'")).isZero();
    }

    /**
     * Ruling 29: what the first result's single write of the watch records — its cause, and the anchors its baseline
     * begins from, the quarter of the result read — set by the reset itself, with no second write after it.
     */
    @Test
    void aFirstResultSetsTheAnchorsInTheResetOfTheWatch() {
        aFirstResultToCome();
        watched(OCTOBER_26);
        Watched w = watch(PROCESS);
        assertThat(w.cause()).isEqualTo(MetricJoinWatch.FIRST_RESULT);
        assertThat(w.anchors()).containsExactly(quarter("2026-10-01"));
    }

    /** A rolling Process published on 25 October, the join's memory and its watch's anchors forgotten: its id. */
    private UUID aFirstResultToCome() {
        applied(PROCESS, CLIENTS, "continue", "{client}", "ca_trim>=80");
        published(OCTOBER_25);
        UUID process = id(PROCESS);
        execSql(adminDs, "DELETE FROM core.metric_join_memory WHERE metric = '" + METRIC + "'");
        execSql(adminDs, "UPDATE core.process_row_watch SET anchors = NULL WHERE process_id = '" + process + "'");
        return process;
    }

    /**
     * Ruling 28: a silent first page deadlocked with a delete holding its Process's row (40P01): its second write of
     * the watch took the row after the watch. Ruling 29: the page key-shares the row first, so it waits on the delete
     * holding no watch, and both end — the page stale, its Process gone. The watch's anchors are cleared, so the first
     * page records them.
     */
    @Test
    void aDeleteHoldingAProcessWhileItsFirstPageIsWrittenDeadlocksNothing() throws Exception {
        UUID process = aFirstPageToWrite();
        RowBaseline.Run run = started(PROCESS);
        List<RowBaseline.Row> page = worker.read(run);
        Deleted<Step> deleted = deletedWhile(process, () -> worker.write(run, page));
        assertThat(deleted.work().get(60, TimeUnit.SECONDS)).as("its Process is gone").isEqualTo(Step.STALE);
        assertThat(deleted.waited()).as("the page waited on the row, holding no watch").isTrue();
        assertThat(scalar(adminDs, "SELECT count(*) FROM core.process_manifest WHERE id = '" + process + "'")).isZero();
    }

    /**
     * Ruling 29: what a first page's single write of the watch records — the anchors its baseline begins from, the
     * quarter of the result read — set by its renewal, with no second write after it.
     */
    @Test
    void aFirstPageSetsItsAnchorsInTheRenewalOfItsWatch() {
        aFirstPageToWrite();
        RowBaseline.Run run = started(PROCESS);
        assertThat(worker.write(run, worker.read(run))).isEqualTo(Step.DONE);
        assertThat(watch(PROCESS).anchors()).containsExactly(quarter("2026-07-01"));
    }

    /** A rolling Process applied, its baseline not taken, its watch's anchors cleared: its id. */
    private UUID aFirstPageToWrite() {
        apply(PROCESS, CLIENTS, "rearm", "{client}", "ca_trim>=80");
        UUID process = id(PROCESS);
        execSql(adminDs, "UPDATE core.process_row_watch SET anchors = NULL WHERE process_id = '" + process + "'");
        return process;
    }

    /**
     * Ruling 29: anchors worked out empty — no window the Process reads has a start yet — clear the ones held. The watch
     * holds the anchor of a window it no longer reads (as when its join moved from one metric to another), and the
     * metric it reads now has no joinable result: its first page leaves it no anchor, never the stale one.
     */
    @Test
    void aFirstPageWithNoAnchorClearsTheStaleOnes() {
        apply(PROCESS, CLIENTS, "rearm", "{client}", "ca_trim>=80");
        UUID process = id(PROCESS);
        Jdbc.transaction(adminDs, "RowProcessRollIT.stale", c -> {
            RowWatchStore.anchor(c, T, process, List.of(new RowAnchor("pc_gone", "trimestre", LocalDate.parse("2026-07-01"))));
        });
        execSql(adminDs, "UPDATE core.metric_generation SET joinable = false WHERE metric = '" + METRIC + "' AND current");
        RowBaseline.Run run = started(PROCESS);
        worker.write(run, worker.read(run));
        assertThat(watch(PROCESS).anchors()).as("no window read has a start: no anchor").isEmpty();
    }

    /**
     * Ruling 29: the Process's row before its watch is structural — a reset of the view's watches key-shares the rows in
     * a statement of its own before it locks a watch — so a second write of a watch in the same transaction, whose
     * foreign key reads the row, cannot reopen the deadlock with a delete: the reset waits on the row, holding no watch,
     * and the delete takes the watch unwaited.
     */
    @Test
    void aSecondWriteAfterAResetOfTheViewsWatchesDeadlocksNothing() throws Exception {
        applied(PROCESS, CLIENTS, "rearm", "{client}", "ca_trim>=50");
        UUID process = id(PROCESS);
        Deleted<Boolean> deleted = deletedWhile(process, () -> Jdbc.transaction(adminDs, "RowProcessRollIT.twice", c -> {
            RowWatchStore.resetAllOn(c, T, CLIENTS, "the Entity's formula changed");
            RowWatchStore.anchor(c, T, process, List.of(quarter("2026-04-01")));
            return true;
        }));
        assertThat(deleted.work().get(60, TimeUnit.SECONDS)).isTrue();
        assertThat(deleted.waited()).as("the reset waited on the row, holding no watch").isTrue();
        assertThat(scalar(adminDs, "SELECT count(*) FROM core.process_manifest WHERE id = '" + process + "'")).isZero();
    }

    // --- a window's bookkeeping is the generation's ---

    /**
     * A window's bounds, days and coverage are the generation's, the same for every group: a daily build that moves only
     * them reaches no group's rows. The clients' Entity maps the quarter's days and the end of its current window beside
     * its sides, and the message reads them; from 25 to 26 October nothing else moves. The condition reads the sides
     * alone: no fan-out work is queued, and no run starts.
     */
    @Test
    void aDailyBuildFansOutOnlyChangedSides() {
        fixture.clientsAlsoJoining("trimestre_current_end: fin_trim");
        indexed(CLIENTS);
        applied(PROCESS, CLIENTS, "rearm", "{client}: {jours_trim} days to {fin_trim}", "ca_trim>=80");
        published(OCTOBER_25);   // a new quarter: C-1 (100) and C-2 (80) decide
        long decided = decisions(PROCESS);

        long october26 = watched(OCTOBER_26);

        assertThat(work(PROCESS, october26)).as("no group's sides moved").isZero();
        Watched w = watch(PROCESS);
        assertThat(w.phase()).as("no run starts").isEqualTo("OBSERVING");
        assertThat(w.cause()).isEqualTo(NEW_QUARTER);
        RowWatchSettling.settle(baseline, fanOut);
        assertThat(decisions(PROCESS)).isEqualTo(decided);
    }

    /**
     * The days are the generation's: a row with a group reads them as a row with none does, and the replay that judges
     * them reaches it. Every client here has a group (C-9 is gone); from 19 to 20 days {@code jours_trim>=20} turns
     * true, and C-1 and C-2 decide once, keyed on that build.
     */
    @Test
    void aCrossingOfTheDaysDecidesTheRowsWithAGroupOnce() {
        execSql(adminDs, "DELETE FROM connector.t_pc_clients WHERE tenant_id = " + T + " AND client = 'C-9'");
        applied(PROCESS, CLIENTS, "rearm", "{client}", "jours_trim>=20");
        published(OCTOBER_1);
        published(OCTOBER_20);   // 19 days
        assertThat(decisions(PROCESS)).isZero();

        long crossed = published(OCTOBER_21);   // 20 days

        assertThat(decided(PROCESS, "C-1")).extracting(Decision::dedupKey).containsExactly(keyedOn(crossed, "C-1"));
        assertThat(decided(PROCESS, "C-2")).extracting(Decision::dedupKey).containsExactly(keyedOn(crossed, "C-2"));
        published(OCTOBER_22);
        assertThat(decisions(PROCESS)).as("each once").isEqualTo(2);
    }

    /**
     * A baseline that cannot begin fails alone, said on its watch: the condition stored for pc-roll no longer parses (an
     * older hub's text). Its watch is the oldest to claim; the pass records why, and takes pc-other's baseline to its
     * end.
     */
    @Test
    void aBaselineThatCannotBeginFailsAloneInItsPass() {
        apply(PROCESS, CLIENTS, "rearm", "{client}", "ca_trim>=50");
        apply("pc-other", CLIENTS, "rearm", "{client}", "ca_trim>=80");   // claimed after pc-roll: its watch is newer
        execSql(adminDs, "UPDATE core.process_manifest SET yaml_text = replace(yaml_text, '\"ca_trim>=50\"', "
            + "'\"ca_trim\"') WHERE tenant_id = " + T + " AND name = '" + PROCESS + "'");

        assertThat(catchThrowable(() -> worker.runAll())).as("the pass goes on").isNull();

        assertThat(watch("pc-other").phase()).isEqualTo("OBSERVING");
        assertThat(watch(PROCESS).phase()).isEqualTo("BASELINING");
        assertThat(reason(PROCESS)).as("said on its watch").isNotNull();
    }

    // --- helpers ---

    /**
     * Every index the door would build on {@code view}'s Entity, built now: the publications' fan-out reads them, and no
     * build in the background outlives the test's teardown.
     */
    private void indexed(String view) {
        matchIndexes.ensureAll(matchIndexes.storedEntityHubwide(view).orElseThrow());
    }

    /** The clients with a status their Entity maps, on the scope's card as well: a condition may read it. */
    private void clientsWithStatus() {
        fixture.clientsWithStatus();
        indexed(CLIENTS);
        cards.save(T, "registry", new SchemaCard("credit", List.of(new SchemaCard.Table(CLIENTS, "PcClient", List.of(
            new SchemaCard.Column("client", "text", "Client"), new SchemaCard.Column("statut", "text", "Statut"))))));
    }

    private static RowAnchor quarter(String start) {
        return new RowAnchor(METRIC, "trimestre", LocalDate.parse(start));
    }

    private static RowAnchor twelve(String metric, String start) {
        return new RowAnchor(metric, "douze", LocalDate.parse(start));
    }

    /**
     * The VIP case's two metrics over the twelve complete months before 10 November — from 1 November 2025 — each
     * published, and the clients' Entity joining both: the sales of {@code pc_douze_ca} as ca_douze, the count of
     * {@code pc_douze_nb} as nb_douze.
     */
    private void twoTwelveMonths() {
        fixture.applyMetric(twelveMonths("pc_douze_ca", "ca: { sum: montant, unit: EUR }", "ca"));
        fixture.applyMetric(twelveMonths("pc_douze_nb", "nb: { count: rows }", "nb"));
        fixture.coveredTo("pc_douze_ca", NOVEMBER_10);
        fixture.coveredTo("pc_douze_nb", NOVEMBER_10);
        fixture.applyEntity("""
            kind: Entity
            name: PcVip
            scopes: [credit]
            match: [client]
            sources:
              - table: t_pc_clients
                map: { client: client }
            joins:
              - metric: pc_douze_ca
                on: { client: client }
                map: { douze_ca_current: ca_douze }
              - metric: pc_douze_nb
                on: { client: client }
                map: { douze_nb_current: nb_douze }
            """);
        indexed(VIP);
    }

    /** A metric of the sales by client over the twelve complete months before the coverage. */
    private static String twelveMonths(String name, String measure, String side) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: %s
            spec:
              scope: credit
              title: Douze mois
              source:
                entity: PcVente
              materialize: true
              by: [client]
              measures:
                %s
              periods:
                douze: { on: date_piece, period: month, compare: complete, span: 12, measures: [%s] }
            """.formatted(name, measure, side);
    }

    /** The client's decisions as the outbox holds them, their payloads. */
    private List<JsonNode> payloads(String process, String client) {
        return Jdbc.query(adminDs, "RowProcessRollIT.payloads", "SELECT payload::text FROM core.event_outbox WHERE "
            + "tenant_id = ? AND event_type = ? AND entity_key = ? ORDER BY id", ps -> {
                ps.setLong(1, T);
                ps.setString(2, "decision." + process);
                ps.setString(3, client);
            }, rs -> {
                try {
                    return json.readTree(rs.getString(1));
                } catch (Exception e) { throw new RuntimeException(e); }
            });
    }

    /** A table of two bands on the clients' quarter, applied at the door, then its baseline. */
    private void appliedTable(String name, String roll) {
        String yaml = """
            apiVersion: apps.lumnik.io/v1
            kind: Process
            metadata: { name: %s }
            spec:
              scope: credit
              on: { event: data.row.changed, table: %s }
              roll: %s
              bands:
                - { name: palier-2, when: [ "ca_trim>=100" ], message: "{client} palier 2" }
                - { name: palier-1, when: [ "ca_trim>=40" ], message: "{client} palier 1" }
              default: { name: hors-palier }
              emit: { type: decision.%s, key: client }
            """.formatted(name, CLIENTS, roll, name);
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(1)).contentType("application/yaml")
            .body(yaml).when().post("/api/processes/apply").then().statusCode(200);
        baseline.runAll();
    }

    /**
     * A row Process applied at the door on {@code table}, then its baseline, which the door leaves to the worker here
     * ({@code pages-at-apply=0}); {@code roll} null: none declared.
     */
    private void applied(String name, String table, String roll, String message, String... when) {
        apply(name, table, roll, message, when);
        baseline.runAll();
    }

    /** {@link #applied}, its baseline not taken yet. */
    private void apply(String name, String table, String roll, String message, String... when) {
        String yaml = """
            apiVersion: apps.lumnik.io/v1
            kind: Process
            metadata: { name: %s }
            spec:
              scope: credit
              on: { event: data.row.changed, table: %s }
            %s  when: [ %s ]
              emit: { type: decision.%s, message: "%s", key: client }
            """.formatted(name, table, roll == null ? "" : "  roll: " + roll + "\n",
                Stream.of(when).map(w -> "\"" + w + "\"").collect(joining(", ")), name, message);
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(1)).contentType("application/yaml")
            .body(yaml).when().post("/api/processes/apply").then().statusCode(200);
    }

    /** The Process turned off or on at its door; on, its new baseline taken by the worker. */
    private void enabled(String name, boolean enabled) {
        given().headers(TestIdentity.tenantAndUser(1)).contentType("application/json")
            .body("{\"enabled\": " + enabled + "}").when().put("/api/processes/" + name + "/enabled")
            .then().statusCode(200);
        baseline.runAll();
    }

    /** A build at {@code coverage}, its publication watched, nothing run after it: the publication's event. */
    private long watched(String coverage) {
        long event = fixture.coveredTo(METRIC, coverage);
        joins.onPublished(T, METRIC, event);
        return event;
    }

    /** {@link #watched}, then the baselines and runs it started and the fan-out it queued. */
    private long published(String coverage) {
        long event = watched(coverage);
        RowWatchSettling.settle(baseline, fanOut);
        return event;
    }

    /** A row watch as stored. */
    private record Watched(String phase, String cause, Long runEvent, Long replayEvent, List<RowAnchor> anchors) {}

    private Watched watch(String process) {
        return Jdbc.queryOne(adminDs, "RowProcessRollIT.watch", "SELECT w.phase, w.baseline_cause, w.run_event, "
            + "w.replay_event, w.anchors::text FROM core.process_row_watch w JOIN core.process_manifest m "
            + "ON m.id = w.process_id WHERE m.tenant_id = ? AND m.name = ?", ps -> {
                ps.setLong(1, T);
                ps.setString(2, process);
            }, rs -> new Watched(rs.getString(1), rs.getString(2), rs.getObject(3, Long.class),
                rs.getObject(4, Long.class), RowAnchor.parse(rs.getString(5)))).orElseThrow();
    }

    /** Why the Process's baseline last failed; null when it has not. */
    private String reason(String process) {
        return Jdbc.queryOne(adminDs, "RowProcessRollIT.reason", "SELECT w.reason FROM core.process_row_watch w JOIN "
            + "core.process_manifest m ON m.id = w.process_id WHERE m.tenant_id = ? AND m.name = ?", ps -> {
                ps.setLong(1, T);
                ps.setString(2, process);
            }, rs -> Optional.ofNullable(rs.getString(1))).orElseThrow().orElse(null);
    }

    private long decisions(String process) {
        return scalar(adminDs, "SELECT count(*) FROM core.event_outbox WHERE event_type = 'decision." + process + "'");
    }

    private long subjects(String process) {
        return scalar(adminDs, "SELECT count(*) FROM core.process_row_subject s JOIN core.process_manifest m "
            + "ON m.id = s.process_id WHERE m.name = '" + process + "'");
    }

    /** The subjects the Process's watch keeps, by digest. */
    private Map<String, Kept> kept(String process) {
        return Jdbc.transaction(adminDs, "RowProcessRollIT.kept", c -> {
            return RowWatchStore.subjects(c, T, RowWatchStore.rowProcessId(c, T, process).orElseThrow());
        });
    }

    /** The client's row kept inside by the Process's watch, as an entry it saw leaves it. */
    private void inside(String process, String client) {
        Jdbc.transaction(adminDs, "RowProcessRollIT.inside", c -> {
            RowWatchStore.keep(c, T, RowWatchStore.rowProcessId(c, T, process).orElseThrow(),
                RowSubject.ofMatch(List.of(client)), Optional.of(new Kept(State.INSIDE, null)));
        });
    }

    /** The fan-out a publication queued for the Process. */
    private long work(String process, long event) {
        return scalar(adminDs, "SELECT count(*) FROM core.process_fanout f JOIN core.process_manifest m "
            + "ON m.id = f.process_id WHERE m.name = '" + process + "' AND f.source_event_id = " + event);
    }

    private UUID id(String process) {
        return Jdbc.queryOne(adminDs, "RowProcessRollIT.id", "SELECT id FROM core.process_manifest WHERE tenant_id = ? "
            + "AND name = ?", ps -> {
                ps.setLong(1, T);
                ps.setString(2, process);
            }, rs -> rs.getObject(1, UUID.class)).orElseThrow();
    }

    /** A sale written by a run of the sales' writer: what the next build reads. */
    private void sale(String ligne, String client, String day, String amount) {
        execSql(adminDs, "INSERT INTO connector.t_pc_ventes (tenant_id, ligne, client, date_piece, montant) VALUES (" + T
            + ", '" + ligne + "', '" + client + "', '" + day + "', " + amount + ")");
    }

    /** The Process's run, claimed and started: the order the test steps it in is the point. */
    private RowBaseline.Run started(String process) {
        return worker.start(worker.claim(id(process)).orElseThrow());
    }

    private void pagesDone(RowBaseline.Run run) {
        Step s;
        do { s = worker.page(run); } while (s == Step.MORE);
        assertThat(s).isEqualTo(Step.DONE);
    }

    /** The parked subjects replayed to the last, before the flip. */
    private void drained(RowBaseline.Run run) {
        Step s;
        do { s = worker.drain(run); } while (s == Step.MORE);
        assertThat(s).isEqualTo(Step.DONE);
    }

    /** The claim's lease run out, as a worker that died would leave it. */
    private void expireLease(UUID process) {
        execSql(adminDs, "UPDATE core.process_row_watch SET leased_until = now() - interval '1 second' WHERE process_id = '"
            + process + "'");
    }

    /** The live evaluation of the client's row, as an ingestion's event runs it, in a transaction of its own. */
    private void evaluated(String process, String client, long event) {
        RowBaseline.Reading reading = worker.reading(T, id(process));
        Jdbc.transaction(adminDs, "RowProcessRollIT.evaluated", c -> {
            RowEntryWriter.evaluate(c, json, Instant::now, T, List.of(RowEntryWriter.Evaluation.onFused(reading.rule(),
                new FusedRowReader.FusedKey(List.of(client)), event, reading.table())), worker.rows(reading));
        });
    }

    /** Whether a session waits on a lock the session {@code pid} holds. */
    private boolean blockedBy(int pid) {
        return Jdbc.exists(adminDs, "RowProcessRollIT.blocked", "SELECT 1 FROM pg_stat_activity "
            + "WHERE ? = ANY (pg_blocking_pids(pid))", ps -> ps.setInt(1, pid));
    }

    private long parked(String process) {
        return scalar(adminDs, "SELECT count(*) FROM core.process_row_parked p JOIN core.process_manifest m "
            + "ON m.id = p.process_id WHERE m.name = '" + process + "'");
    }

    /** A decision as the outbox holds it: its id and the key that makes it once. */
    private record Decision(long id, String dedupKey) {}

    /** The Process's decisions about the client, in their order. */
    private List<Decision> decided(String process, String client) {
        return Jdbc.query(adminDs, "RowProcessRollIT.decided", "SELECT id, dedup_key FROM core.event_outbox WHERE "
            + "tenant_id = ? AND event_type = ? AND entity_key = ? ORDER BY id", ps -> {
                ps.setLong(1, T);
                ps.setString(2, "decision." + process);
                ps.setString(3, client);
            }, rs -> new Decision(rs.getLong(1), rs.getString(2)));
    }

    /** The key of the decision about the client's row that an evaluation keyed on {@code event} emits. */
    private static String keyedOn(long event, String client) {
        return ProcessConsumer.entityDedupKey(PROCESS, event, new FusedRowReader.FusedKey(List.of(client)).canonical());
    }

    /** The acks of a decision: none while it is open. */
    private long acks(Decision d) {
        return scalar(adminDs, "SELECT count(*) FROM core.event_outbox WHERE event_type = 'annotation.decision.acked' "
            + "AND dedup_key = 'ack:" + d.id() + "'");
    }
}
