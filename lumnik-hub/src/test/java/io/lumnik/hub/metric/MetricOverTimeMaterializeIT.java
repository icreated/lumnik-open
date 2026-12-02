package io.lumnik.hub.metric;

import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.metric.MetricFreshness.Verdict;
import io.lumnik.hub.metric.MetricRefreshStore.Due;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static io.lumnik.hub.metric.MaterializeOutcome.PUBLISHED;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2248: an {@code over_time} metric built with its sources' coverage, and owed a build when a new period completes
 * (spec 2026-12-01 §6). A weekly entry, {@code horizon: 4}; one writer of the sales table, its {@code Completed} runs
 * driving the coverage. Built on Wednesday 2026-11-25, the last complete week is 11-16.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class MetricOverTimeMaterializeIT extends MetricOverTimeITSupport {

    static final Instant WEDNESDAY = Instant.parse("2026-11-25T10:00:00Z");
    static final Instant FRIDAY = Instant.parse("2026-11-27T10:00:00Z");
    static final Instant NEXT_WEDNESDAY = Instant.parse("2026-12-02T10:00:00Z");
    static final String SECOND = "t_metric2248_b";
    static final String OUTPUTS = "round(demande_mean, 2)::text, round(demande_stddev, 2)::text, "
        + "demande_period_end::text, demande_period_count::text";

    @Inject MetricMaterializer materializer;
    @Inject MetricRefreshStore refreshes;

    UUID writer;

    @BeforeEach
    void steadySalesAndAWriter() {
        rows("'S1', 'STEADY', '2026-10-27', 10", "'S2', 'STEADY', '2026-11-03', 10", "'S3', 'STEADY', '2026-11-10', 10",
            "'S4', 'STEADY', '2026-11-17', 10");
        writer = writer("c2248_m", TABLE);
        run(writer, null, "Completed", WEDNESDAY);
    }

    @AfterEach
    void cleanSecond() {
        clean();   // the entity's view reads the second table: it goes first
        sql("DROP TABLE IF EXISTS connector." + SECOND);
        sql("DELETE FROM connector.dynamic_table WHERE table_schema = 'connector' AND table_name = '" + SECOND + "'");
    }

    @Test
    void theGenerationStoresItsCoverageAndFingerprint() {
        built(WEEKLY);
        assertThat(admin("SELECT coverage_as_of = '" + WEDNESDAY + "', coverage_rebuild_at = '2026-11-29T23:00:00Z', "
            + "coverage_fingerprint FROM core.metric_generation WHERE metric = '" + METRIC + "' AND current"))
            .containsExactly(List.of("t", "t", walked().fingerprint()));
        assertThat(admin("SELECT demande_coverage_as_of = '" + WEDNESDAY + "' FROM " + MetricCompiler.viewName(METRIC)))
            .containsExactly(List.of("t"));
    }

    @Test
    void aCompletedExtractionWithNoRowInAWeekRebuildsAndCountsZero() {
        built(WEEKLY);
        assertThat(published()).containsExactly("10.00", "0.00", "2026-11-16", "4");
        run(writer, null, "Completed", NEXT_WEDNESDAY);
        assertThat(judge()).isEqualTo(Verdict.OWED);
        rebuilt();
        // the weeks of 11-02 to 11-23: 10, 10, 10, 0 — mean 7.5, stddev_pop sqrt((3 * 2.5² + 7.5²) / 4) = 4.33
        assertThat(published()).containsExactly("7.50", "4.33", "2026-11-23", "4");
    }

    @Test
    void aFailingOrPartialExtractionMovesNothing() {
        built(WEEKLY);
        run(writer, null, "Partial", NEXT_WEDNESDAY);
        run(writer, null, "Failed", NEXT_WEDNESDAY);
        assertThat(judge()).isNotEqualTo(Verdict.OWED);
        assertThat(published()).containsExactly("10.00", "0.00", "2026-11-16", "4");
    }

    @Test
    void aRunInsideTheSameWeekDoesNotRebuild() {
        built(WEEKLY);
        run(writer, null, "Completed", FRIDAY);
        assertThat(judge()).isEqualTo(Verdict.ADVANCED);
    }

    @Test
    void theSameParticipantsWithHistoryUnavailableKeepTheCoverage() {
        built(WEEKLY);
        sql("DELETE FROM connector.connector_run WHERE connector_id = '" + writer + "'");
        rows("'S5', 'STEADY', '2026-11-18', 5");
        rebuilt();
        assertThat(coverageUsed()).isEqualTo(WEDNESDAY.toString());
        // the week of 11-16 now 15: 10, 10, 10, 15 — mean 11.25, stddev_pop sqrt((3 * 1.25² + 3.75²) / 4) = 2.17
        assertThat(published()).containsExactly("11.25", "2.17", "2026-11-16", "4");
    }

    @Test
    void aWriterRecreatedInheritsNothing() {
        built(WEEKLY);
        sql("DELETE FROM connector.connector WHERE id = '" + writer + "'");
        UUID again = writer("c2248_m", TABLE);
        assertThat(judge()).as("another participant").isEqualTo(Verdict.OWED);
        rebuilt();
        assertThat(coverageUsed()).isNull();
        assertThat(published()).containsOnlyNulls();
        run(again, null, "Completed", WEDNESDAY);
        assertThat(judge()).as("a coverage where there was none").isEqualTo(Verdict.OWED);
        rebuilt();
        assertThat(published()).containsExactly("10.00", "0.00", "2026-11-16", "4");
    }

    @ParameterizedTest
    @ValueSource(strings = {"equal", "earlier", "absent"})
    void aNewSourceRebuildsWithNoInheritedCoverage(String second) throws Exception {
        built(WEEKLY);
        EntitySourceTableFixture.create(adminDs, SECOND, "v_acmesales2248_b_unused", "line_no", "article",
            "ordered_on date", "quantite numeric");
        UUID other = writer("c2248_b", SECOND);
        switch (second) {
            case "equal" -> run(other, null, "Completed", WEDNESDAY);
            case "earlier" -> run(other, null, "Completed", Instant.parse("2026-11-20T10:00:00Z"));
            default -> { }
        }
        entity(SALES + """
              - table: t_metric2248_b
                map: { line_no: line_no, article: article, ordered_on: ordered_on, quantite: quantite }
            """);
        if (!pending()) assertThat(judge()).isEqualTo(Verdict.OWED);
        rebuilt();
        switch (second) {
            case "equal" -> assertThat(coverageUsed()).isEqualTo(WEDNESDAY.toString());
            // Friday 11-20: the week of 11-16 holds it, 11-09 is the last complete one — never the old 11-16
            case "earlier" -> {
                assertThat(coverageUsed()).isEqualTo("2026-11-20T10:00:00Z");
                assertThat(published().get(2)).isEqualTo("2026-11-09");
            }
            default -> {
                assertThat(coverageUsed()).isNull();
                assertThat(published()).containsOnlyNulls();
            }
        }
    }

    @Test
    void thePublishedViewNeverReadsTheSetting() {
        built(WEEKLY);
        List<String> forged = Jdbc.transaction(adminDs, "MetricOverTimeMaterializeIT.forged",
            (Jdbc.TxFunction<List<String>>) c -> {
                Jdbc.queryOne(c, "set", "SELECT set_config(?, '2030-01-01T00:00:00Z', true)",
                    ps -> ps.setString(1, OverTimeSql.SETTING), rs -> true);
                return Jdbc.query(c, "read", "SELECT " + OUTPUTS + " FROM " + MetricCompiler.viewName(METRIC)
                    + " WHERE article = 'STEADY'", ps -> {}, MetricOverTimeITSupport::row).getFirst();
            });
        assertThat(forged).containsExactly("10.00", "0.00", "2026-11-16", "4");
    }

    @Test
    void aMonthEntryRebuildsOnlyWhenTheMonthIsComplete() {
        built(WEEKLY.replace("{ week: ordered_on }, horizon: 4", "{ month: ordered_on }, horizon: 3"));
        run(writer, null, "Completed", Instant.parse("2026-11-30T08:00:00Z"));
        assertThat(judge()).as("a new week, the same month").isEqualTo(Verdict.ADVANCED);
        run(writer, null, "Completed", Instant.parse("2026-12-01T08:00:00Z"));
        assertThat(judge()).as("November complete").isEqualTo(Verdict.OWED);
    }

    // --- helpers ---

    /** Applies the metric over {@code spec} and builds it; the obligation its apply wrote is the one answered. */
    void built(String spec) {
        applied(metric(spec));
        assertThat(materializer.materialize(due())).isEqualTo(PUBLISHED);
    }

    /** An obligation (unless one is pending), then the build that answers it. */
    void rebuilt() {
        if (!pending()) {
            try (Connection c = adminDs.getConnection()) {
                refreshes.request(c, TENANT, METRIC, version(), "run", null);
            } catch (SQLException e) {
                throw new IllegalStateException(e);
            }
        }
        assertThat(materializer.materialize(due())).isEqualTo(PUBLISHED);
    }

    Verdict judge() {
        MetricFreshness.Live live = Jdbc.transaction(adminDs, "MetricOverTimeMaterializeIT.live",
            (Jdbc.TxFunction<MetricFreshness.Live>) c -> MetricFreshness.live(c, TENANT, ENTITY).orElseThrow());
        int version = version();
        return Jdbc.transaction(adminDs, "MetricOverTimeMaterializeIT.judge",
            (Jdbc.TxFunction<Verdict>) c -> MetricFreshness.judge(c, TENANT, METRIC, version, live));
    }

    MetricCoverage.Coverage walked() {
        return Jdbc.transaction(adminDs, "MetricOverTimeMaterializeIT.walk",
            (Jdbc.TxFunction<MetricCoverage.Coverage>) c -> MetricCoverage.walk(c, TENANT, ENTITY));
    }

    /** STEADY's over_time outputs, as the published view reads them. */
    List<String> published() {
        return admin("SELECT " + OUTPUTS + " FROM " + MetricCompiler.viewName(METRIC) + " WHERE article = 'STEADY'")
            .getFirst();
    }

    /** The current generation's coverage, as an instant's text, or null. */
    String coverageUsed() {
        List<String> row = admin("SELECT to_char(coverage_as_of AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS\"Z\"') "
            + "FROM core.metric_generation WHERE metric = '" + METRIC + "' AND current").getFirst();
        return row.getFirst();
    }

    boolean pending() {
        return !admin("SELECT 1 FROM core.metric_refresh WHERE tenant_id = " + TENANT + " AND metric = '" + METRIC
            + "'").isEmpty();
    }

    int version() {
        return Integer.parseInt(admin("SELECT definition_version FROM core.metric_manifest WHERE name = '" + METRIC
            + "'").getFirst().getFirst());
    }

    Due due() {
        return Jdbc.queryOne(adminDs, "MetricOverTimeMaterializeIT.due", "SELECT tenant_id, metric, request_seq, "
            + "definition_version, attempts FROM core.metric_refresh WHERE tenant_id = ? AND metric = ?", ps -> {
                ps.setLong(1, TENANT);
                ps.setString(2, METRIC);
            }, rs -> new Due(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getInt(4), rs.getInt(5))).orElseThrow();
    }

    /**
     * A week entry and a month entry in one metric (Review Focus 4): each its own window, and a build owed when either
     * completes a period. Built on Wednesday 11-25: the last complete week is 11-16, the last complete month October.
     */
    @Test
    void aWeekAndAMonthEntryEachOweABuild() {
        built(WEEKLY + "\n  mensuel: { of: quantite, period: { month: ordered_on }, horizon: 3 }");
        assertThat(admin("SELECT demande_period_end::text, mensuel_period_end::text FROM "
            + MetricCompiler.viewName(METRIC) + " WHERE article = 'STEADY'")).containsExactly(List.of("2026-11-16",
            "2026-10-01"));
        run(writer, null, "Completed", Instant.parse("2026-11-30T08:00:00Z"));
        assertThat(judge()).as("a new week, the same month").isEqualTo(Verdict.OWED);
        rebuilt();
        run(writer, null, "Completed", Instant.parse("2026-12-01T08:00:00Z"));
        assertThat(judge()).as("the same week, a new month").isEqualTo(Verdict.OWED);
        rebuilt();
        assertThat(admin("SELECT demande_period_end::text, mensuel_period_end::text FROM "
            + MetricCompiler.viewName(METRIC) + " WHERE article = 'STEADY'")).containsExactly(List.of("2026-11-23",
            "2026-11-01"));
    }
}
