package io.lumnik.hub.metric;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.api.ScopeGuardedUpsert;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.metric.MetricViewCompiler.MetricApplyResult;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.TenantReads;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

import static io.lumnik.hub.sql.SqlIdentifiers.quoteIdent;
import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static java.util.stream.Collectors.joining;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2304: what the compute view of a metric with {@code periods} computes, read with the coverage a build would pass
 * ({@link OverTimeSql#SETTING}, transaction-local), as {@link MetricOverTimeSeriesIT} reads its series. One sales line
 * entity ({@code famille, date_piece date, montant numeric, emis_le timestamptz}) in Europe/Paris; a metric by famille,
 * {@code ca} (a sum, EUR) and {@code lignes} (a count), and one entry {@code trimestre} over both with the growth. Each
 * test inserts its lines and works out every expected value itself: a window holds the days before the cut, the
 * coverage's day in Paris, never that day itself.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class MetricPeriodsSeriesIT {

    static final long TENANT = 1L;
    static final String TABLE = "t_metric2304";
    /** A second source of the lines' dates, for a date two sources dispute. */
    static final String SECOND = "t_metric2304_b";
    static final String ENTITY = "AcmeLigne2304";
    static final String METRIC = "metric2304_periods";
    static final String COMPUTE = MetricCompiler.computeViewName(METRIC);

    static final String LIGNE = """
        kind: Entity
        name: AcmeLigne2304
        scopes: [desk]
        match: [line_no]
        zone: Europe/Paris
        sources:
          - table: t_metric2304
            map: { line_no: line_no, famille: famille, date_piece: date_piece, montant: montant, emis_le: emis_le }
        """;

    /** The current and previous turnover and lines. */
    static final String SIDES = "trimestre_ca_current::text, trimestre_ca_previous::text, "
        + "trimestre_lignes_current::text, trimestre_lignes_previous::text";
    /** The windows: the four bounds, the ends exclusive, and the current window's days. */
    static final String WINDOWS = "trimestre_current_start::text, trimestre_current_end::text, "
        + "trimestre_previous_start::text, trimestre_previous_end::text, trimestre_days::text";

    @Inject MetricViewCompiler compiler;
    @Inject EntityViewCompiler entities;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    final MetricManifestParser parser = new MetricManifestParser();

    @BeforeEach
    void aTableAndAnEntityOverIt() throws Exception {
        clean();
        EntitySourceTableFixture.create(adminDs, TABLE, "v_acmeligne2304", "line_no", "famille", "date_piece date",
            "montant numeric", "emis_le timestamptz");
        assertThat(entities.apply(new EntityManifestParser().parse(LIGNE), LIGNE, null,
            DeploymentTenancy.HUBADMIN_TENANT)).isInstanceOf(ScopeGuardedUpsert.Applied.class);
    }

    @AfterEach
    void clean() {
        sql("DELETE FROM core.event_outbox WHERE event_type = 'metric.published' AND source = 'metric:" + METRIC + "'");
        sql("DROP VIEW IF EXISTS " + MetricCompiler.viewName(METRIC));
        sql("DROP VIEW IF EXISTS " + COMPUTE);
        sql("DELETE FROM core.metric_manifest WHERE name = '" + METRIC + "'");
        sql("DELETE FROM core.metric_definition WHERE name = '" + METRIC + "'");
        sql("DROP VIEW IF EXISTS connector." + quoteIdent("v_acmeligne2304"));
        sql("DELETE FROM connector.entity_manifest WHERE name = 'acmeligne2304'");
        for (String t : List.of(TABLE, SECOND)) {
            sql("DROP TABLE IF EXISTS connector." + t);
            sql("DELETE FROM connector.dynamic_table WHERE table_schema = 'connector' AND table_name = '" + t + "'");
        }
    }

    /**
     * By famille, {@code ca} and {@code lignes}, and the entry {@code trimestre} over both, cut as declared: the growth,
     * and {@code ca_ou_zero}, a formula that would turn an empty side into 0 were it not null without a day to read.
     */
    static String spec(String on, String period, String compare) {
        return """
            materialize: true
            by: [famille]
            measures:
              ca: { sum: montant, unit: EUR }
              lignes: { count: rows }
            periods:
              trimestre:
                on: %s
                period: %s
                compare: %s
                measures: [ca, lignes]
                formulas:
                  croissance: { formula: "round((ca_current - ca_previous) / ca_previous * 100, 1)", unit: "%%" }
                  ca_ou_zero: { formula: "coalesce(ca_current, 0)", unit: EUR }"""
            .formatted(on, period, compare);
    }

    static final String QUARTER_TO_DATE = spec("date_piece", "quarter", "to_date");

    void applied(String spec) {
        String yaml = """
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: %s
            spec:
              scope: desk
              title: Sales by family
              source:
                entity: %s
            """.formatted(METRIC, ENTITY) + spec.indent(2);
        assertThat(compiler.apply(parser.parse(yaml), yaml, null, TENANT))
            .isInstanceOf(MetricApplyResult.Applied.class);
    }

    /** Lines of the tenant, each {@code line_no, famille, date_piece, montant} as SQL literals. */
    void lines(String... values) {
        sql("INSERT INTO connector." + TABLE + " (tenant_id, line_no, famille, date_piece, montant) VALUES "
            + Stream.of(values).map(v -> "(" + TENANT + ", " + v + ")").collect(joining(", ")));
    }

    /** {@code query}'s rows, the coverage set as a build sets it (null: not set). */
    List<List<String>> read(String coverage, String query) {
        return Jdbc.transaction(adminDs, "MetricPeriodsSeriesIT.read", (Jdbc.TxFunction<List<List<String>>>) c -> {
            TenantReads.name(c, TENANT);
            if (coverage != null)
                Jdbc.queryOne(c, "set", "SELECT set_config(?, ?, true)", ps -> {
                    ps.setString(1, OverTimeSql.SETTING);
                    ps.setString(2, coverage);
                }, rs -> rs.getString(1));
            return Jdbc.query(c, "read", query, ps -> {}, MetricPeriodsSeriesIT::row);
        });
    }

    /** {@code columns} of the compute view by famille (a null first), the coverage set as a build sets it (null: not). */
    List<List<String>> computed(String coverage, String columns, String where) {
        return read(coverage, "SELECT " + columns + " FROM " + COMPUTE + (where == null ? "" : " WHERE " + where)
            + " ORDER BY famille NULLS FIRST");
    }

    /** {@code columns} of one famille's row. */
    List<String> one(String coverage, String columns, String famille) {
        List<List<String>> rows = computed(coverage, columns, "famille = '" + famille + "'");
        assertThat(rows).hasSize(1);
        return rows.getFirst();
    }

    static List<String> values(String... values) {
        return Arrays.asList(values);
    }

    @Test
    void toDateCutsAtTheCoverageDay() {
        // 10 Aug 18:00 in Paris: the cut is 10 Aug, n = 31 days of July + 9 of August = 40
        lines("'L1', 'A', '2026-07-01', 1", "'L2', 'A', '2026-08-09', 2",
            "'L3', 'A', '2026-08-10', 4",       // the cut's own day, in progress: in no window
            "'L4', 'A', '2026-04-01', 8", "'L5', 'A', '2026-05-10', 16",
            "'L6', 'A', '2026-05-11', 32");     // 1 April + 40 days: the previous window's exclusive end
        applied(QUARTER_TO_DATE);
        String coverage = "2026-08-10T16:00:00Z";
        assertThat(one(coverage, SIDES, "A")).containsExactly("3", "24", "2", "2");
        assertThat(one(coverage, WINDOWS, "A"))
            .containsExactly("2026-07-01", "2026-08-10", "2026-04-01", "2026-05-11", "40");
        assertThat(one(coverage, "(trimestre_coverage_as_of AT TIME ZONE 'UTC')::text", "A"))
            .containsExactly("2026-08-10 16:00:00");
    }

    /**
     * #2318: two sources dispute L1's date, 30 June or 1 July: the line may sit in the previous quarter or the current
     * one, so A counts it disputed though no measured column is; B's line is not.
     */
    @Test
    void aDisputedDateMarksItsGroup() throws Exception {
        EntitySourceTableFixture.create(adminDs, SECOND, "v_metric2304_b", "line_no", "date_piece date");
        lines("'L1', 'A', '2026-07-01', 1", "'L2', 'B', '2026-07-02', 2");
        sql("INSERT INTO connector." + SECOND + " (tenant_id, line_no, date_piece) VALUES (" + TENANT
            + ", 'L1', '2026-06-30')");
        String dated = LIGNE + """
              - table: t_metric2304_b
                map: { line_no: line_no, date_piece: date_piece }
            """;
        assertThat(entities.apply(new EntityManifestParser().parse(dated), dated, null,
            DeploymentTenancy.HUBADMIN_TENANT)).isInstanceOf(ScopeGuardedUpsert.Applied.class);
        applied(QUARTER_TO_DATE);
        assertThat(computed("2026-08-10T16:00:00Z", "famille, \"_disputed\"::text", null))
            .containsExactly(values("A", "1"), values("B", "0"));
    }

    @Test
    void toDateIsCappedAtThePreviousLength() {
        // 31 March: n = 30, February has 28 days, so both windows hold 28
        lines("'L1', 'A', '2026-03-01', 1", "'L2', 'A', '2026-03-28', 2",
            "'L3', 'A', '2026-03-29', 4",       // past the capped end
            "'L4', 'A', '2026-02-01', 8", "'L5', 'A', '2026-02-28', 16");
        applied(spec("date_piece", "month", "to_date"));
        String coverage = "2026-03-31T12:00:00Z";
        assertThat(one(coverage, SIDES, "A")).containsExactly("3", "24", "2", "2");
        assertThat(one(coverage, WINDOWS, "A"))
            .containsExactly("2026-03-01", "2026-03-29", "2026-02-01", "2026-03-01", "28");
    }

    @Test
    void theFirstDayOfAPeriodComparesNothing() {
        // 1 October 07:00 in Paris: n = 0, the bounds are written, nothing is compared yet
        lines("'L1', 'A', '2026-07-05', 10", "'L2', 'A', '2026-09-30', 20");
        applied(QUARTER_TO_DATE);
        String coverage = "2026-10-01T05:00:00Z";
        assertThat(one(coverage, SIDES + ", trimestre_croissance::text, trimestre_ca_ou_zero::text", "A"))
            .containsExactly(null, null, null, null, null, null);
        assertThat(one(coverage, WINDOWS, "A"))
            .containsExactly("2026-10-01", "2026-10-01", "2026-07-01", "2026-07-01", "0");
    }

    @Test
    void completeIsTheLastPeriodBeforeTheCut() {
        lines("'L1', 'A', '2026-01-15', 1", "'L2', 'A', '2026-04-01', 2", "'L3', 'A', '2026-06-30', 4",
            "'L4', 'A', '2026-07-01', 8", "'L5', 'A', '2026-09-30', 16", "'L6', 'A', '2026-10-01', 32");
        applied(spec("date_piece", "quarter", "complete"));
        // cut 10 August: the last complete quarter is Q2 (2 + 4, 91 days), the one before Q1 (1)
        String august = "2026-08-10T16:00:00Z";
        assertThat(one(august, SIDES, "A")).containsExactly("6", "1", "2", "1");
        assertThat(one(august, WINDOWS, "A"))
            .containsExactly("2026-04-01", "2026-07-01", "2026-01-01", "2026-04-01", "91");
        // 00:30 on 1 October in Paris, still 30 September in UTC: the cut is 1 October, Q3 complete (8 + 16, 92 days)
        String october = "2026-10-01T00:30:00+02:00";
        assertThat(one(october, SIDES, "A")).containsExactly("24", "6", "2", "2");
        assertThat(one(october, WINDOWS, "A"))
            .containsExactly("2026-07-01", "2026-10-01", "2026-04-01", "2026-07-01", "92");
    }

    @Test
    void aSpanOfTwelveMonths() {
        lines("'L1', 'A', '2025-08-01', 1", "'L2', 'A', '2026-07-31', 2", "'L3', 'A', '2026-08-01', 4",
            "'L4', 'A', '2024-08-01', 8", "'L5', 'A', '2025-07-31', 16", "'L6', 'A', '2024-07-31', 32");
        applied(spec("date_piece", "month", "complete").replace("compare: complete",
            "compare: complete\n    span: 12"));
        // cut 10 August: the 12 complete months before August 2026, against the 12 before them; 365 days, no 29 Feb
        String coverage = "2026-08-10T16:00:00Z";
        assertThat(one(coverage, SIDES, "A")).containsExactly("3", "24", "2", "2");
        assertThat(one(coverage, WINDOWS, "A"))
            .containsExactly("2025-08-01", "2026-08-01", "2024-08-01", "2025-08-01", "365");
    }

    @Test
    void aWeekStartsOnMondayAcrossTheClockChange() {
        // Paris leaves summer time on Sunday 25 October; Wednesday 28th: Monday 26th + 2 days, against Monday 19th + 2
        lines("'L1', 'A', '2026-10-26', 1", "'L2', 'A', '2026-10-27', 2", "'L3', 'A', '2026-10-28', 4",
            "'L4', 'A', '2026-10-19', 8", "'L5', 'A', '2026-10-20', 16", "'L6', 'A', '2026-10-21', 32",
            "'L7', 'A', '2026-10-25', 64");
        applied(spec("date_piece", "week", "to_date"));
        String coverage = "2026-10-28T10:00:00Z";
        assertThat(one(coverage, SIDES, "A")).containsExactly("3", "24", "2", "2");
        assertThat(one(coverage, WINDOWS, "A"))
            .containsExactly("2026-10-26", "2026-10-28", "2026-10-19", "2026-10-21", "2");
    }

    /** Review Focus 1: an instant near midnight belongs to its day in the entity's zone, never in UTC. */
    @Test
    void aTimestampIsCutInTheEntityZone() {
        sql("INSERT INTO connector." + TABLE + " (tenant_id, line_no, famille, emis_le, montant) VALUES "
            + "(1, 'T1', 'A', '2026-09-30T22:30:00Z', 1), "      // 1 October 00:30 in Paris: Q4 (in UTC, Q3)
            + "(1, 'T2', 'A', '2026-09-30T21:30:00Z', 2), "      // 30 September 23:30 in Paris: Q3
            + "(1, 'T3', 'A', '2026-12-31T23:30:00Z', 4), "      // 1 January 2027 00:30 in Paris: after Q4 (in UTC, Q4)
            + "(1, 'T4', 'A', '2026-06-30T22:30:00Z', 8)");      // 1 July 00:30 in Paris, summer time: Q3 (in UTC, Q2)
        applied(spec("emis_le", "quarter", "complete"));
        String coverage = "2027-01-05T12:00:00Z";
        assertThat(one(coverage, SIDES, "A")).containsExactly("1", "10", "1", "2");
        assertThat(one(coverage, WINDOWS, "A"))
            .containsExactly("2026-10-01", "2027-01-01", "2026-07-01", "2026-10-01", "92");
    }

    @Test
    void withoutTheSettingEveryEntryColumnIsNull() {
        lines("'L1', 'A', '2026-07-05', 10", "'L2', 'A', '2026-04-05', 20", "'L3', NULL, '2026-07-06', 5");
        applied(QUARTER_TO_DATE);
        assertThat(computed(null, SIDES + ", trimestre_croissance::text, trimestre_ca_ou_zero::text, " + WINDOWS
            + ", trimestre_coverage_as_of::text", null)).hasSize(2).allSatisfy(row -> assertThat(row).containsOnlyNulls());
        assertThat(computed(null, "famille, ca::text", null)).containsExactly(values(null, "5"), values("A", "30"));
    }

    @Test
    void aGroupWithNoRowInTheWindowReadsZero() {
        lines("'L1', 'OLD', '2025-01-10', 100",                                   // in neither window
            "'L2', 'NEW', '2026-07-05', 10",                                      // in the current window only
            "'L3', 'GONE', '2026-04-05', 10");                                    // in the previous window only
        applied(QUARTER_TO_DATE);
        String coverage = "2026-08-10T16:00:00Z";
        String columns = SIDES + ", trimestre_croissance::text";
        assertThat(one(coverage, columns, "OLD")).containsExactly("0", "0", "0", "0", null);   // 0 / 0: no growth
        assertThat(one(coverage, columns, "NEW")).containsExactly("10", "0", "1", "0", null);  // 10 / 0: no growth
        assertThat(one(coverage, columns, "GONE")).containsExactly("0", "10", "0", "1", "-100.0");
    }

    @Test
    void aSumOverNullValuesStaysNull() {
        lines("'L1', 'A', '2026-07-05', NULL", "'L2', 'A', '2026-07-06', NULL",   // lines with no amount: counted
            "'L3', 'A', '2026-04-05', 5");
        applied(QUARTER_TO_DATE);
        // compared, the empty current turnover is a value the formula reads: coalesce makes it 0
        assertThat(one("2026-08-10T16:00:00Z", SIDES + ", trimestre_croissance::text, trimestre_ca_ou_zero::text", "A"))
            .containsExactly(null, "5", "2", "1", null, "0");
    }

    @Test
    void aFilteredMeasureKeepsItsFilterInEachWindow() {
        lines("'L1', 'A', '2026-07-02', 50", "'L2', 'A', '2026-07-03', 150",
            "'L3', 'A', '2026-04-02', 200", "'L4', 'A', '2026-04-03', 20",
            "'L5', 'A', '2025-01-01', 500",                                        // passes the filter, in no window
            "'L6', 'B', '2026-07-02', 30");                                        // in a window, never past 100
        applied("""
            materialize: true
            by: [famille]
            measures:
              gros: { sum: montant, unit: EUR, where: [montant>100] }
              petites: { count: rows, where: [montant<=100] }
            periods:
              trimestre: { on: date_piece, period: quarter, compare: to_date, measures: [gros, petites] }""");
        String coverage = "2026-08-10T16:00:00Z";
        String columns = "trimestre_gros_current::text, trimestre_gros_previous::text, "
            + "trimestre_petites_current::text, trimestre_petites_previous::text";
        assertThat(one(coverage, columns, "A")).containsExactly("150", "200", "1", "1");
        assertThat(one(coverage, columns, "B")).containsExactly("0", "0", "1", "0");
    }

    @Test
    void theWhereFiltersTheWindowsToo() {
        lines("'L1', 'A', '2026-07-02', 10", "'L2', 'A', '2026-07-03', -50",
            "'L3', 'A', '2026-04-02', 20", "'L4', 'A', '2026-04-03', -5");
        applied(QUARTER_TO_DATE.replace("by: [famille]", "where: [montant>0]\nby: [famille]"));
        // without the where: -40 and 15, two lines each
        assertThat(one("2026-08-10T16:00:00Z", SIDES, "A")).containsExactly("10", "20", "1", "1");
    }

    @Test
    void aNullGroupKeyKeepsItsWindows() {
        lines("'L1', NULL, '2026-07-02', 7", "'L2', NULL, '2026-04-02', 3", "'L3', 'A', '2026-07-02', 100");
        applied(QUARTER_TO_DATE);
        assertThat(computed("2026-08-10T16:00:00Z", SIDES, "famille IS NULL"))
            .containsExactly(values("7", "3", "1", "1"));
    }

    /** An ungrouped metric is one row: its windows over every line, a window with none reading 0. */
    @Test
    void anUngroupedMetricReadsItsWindows() {
        lines("'L1', 'A', '2026-07-01', 1", "'L2', 'B', '2026-08-09', 2", "'L3', NULL, '2026-04-01', 8");
        applied(QUARTER_TO_DATE.replace("by: [famille]\n", ""));
        String sides = "SELECT " + SIDES + " FROM " + COMPUTE;
        assertThat(read("2026-08-10T16:00:00Z", sides)).containsExactly(values("3", "8", "2", "1"));
        // the following year: Q3 2027 to date against Q2 2027, no line in either
        assertThat(read("2027-08-10T16:00:00Z", sides)).containsExactly(values("0", "0", "0", "0"));
    }

    @Test
    void theEntryFormulaReadsBothSides() {
        lines("'L1', 'A', '2026-07-02', 130.50", "'L2', 'A', '2026-04-02', 87.25",
            "'L3', 'B', '2026-07-02', 10", "'L4', 'B', '2026-04-02', 10", "'L5', 'B', '2026-04-03', -10");
        applied(QUARTER_TO_DATE);
        BigDecimal current = new BigDecimal("130.50");
        BigDecimal previous = new BigDecimal("87.25");
        String growth = current.subtract(previous).divide(previous, MathContext.DECIMAL128)
            .multiply(BigDecimal.valueOf(100)).setScale(1, RoundingMode.HALF_UP).toPlainString();
        String coverage = "2026-08-10T16:00:00Z";
        assertThat(one(coverage, "trimestre_croissance::text", "A")).containsExactly(growth);
        // B's previous turnover is 10 - 10 = 0: a zero denominator, no growth
        assertThat(one(coverage, "trimestre_ca_previous::text, trimestre_croissance::text", "B"))
            .containsExactly("0", null);
    }

    /** Review Focus 3: the base chain is g, go, gp; across reads the measures, beside the series and the windows. */
    @Test
    void periodsLiveBesideOverTimeAndAcross() {
        lines("'L1', 'A', '2026-05-05', 10",       // May; the previous window [1 April, 11 May)
            "'L2', 'A', '2026-06-15', 20",          // June; in neither window
            "'L3', 'A', '2026-07-15', 30",          // July; the current window [1 July, 10 August)
            "'L4', 'B', '2026-07-20', 40");         // July: B's series starts there
        applied(QUARTER_TO_DATE.replace("periods:", """
            over_time:
              mensuel: { of: ca, period: { month: date_piece }, horizon: 3 }
            across:
              poids: { share: ca }
            periods:"""));
        // the months before August: May, June, July. A: 10, 20, 30, mean 20; B: July alone, 40. Shares of 100: 60, 40
        String columns = "round(poids, 2)::text, round(mensuel_mean, 2)::text, " + SIDES
            + ", trimestre_croissance::text";
        String coverage = "2026-08-10T16:00:00Z";
        assertThat(one(coverage, columns, "A")).containsExactly("60.00", "20.00", "30", "10", "1", "1", "200.0");
        assertThat(one(coverage, columns, "B")).containsExactly("40.00", "40.00", "40", "0", "1", "0", null);
    }

    /** The view's columns in their order, each with the type the validator declares for it. */
    @Test
    void eachEntryColumnHasItsDeclaredType() {
        applied(QUARTER_TO_DATE);
        assertThat(Jdbc.query(adminDs, "MetricPeriodsSeriesIT.types", "SELECT attname::text, "
                + "format_type(atttypid, atttypmod) FROM pg_attribute WHERE attrelid = ?::regclass AND attnum > 0 "
                + "AND NOT attisdropped ORDER BY attnum", ps -> ps.setString(1, COMPUTE), MetricPeriodsSeriesIT::row))
            .containsExactly(values("famille", "text"), values("ca", "numeric"), values("lignes", "bigint"),
                values("trimestre_ca_current", "numeric"), values("trimestre_ca_previous", "numeric"),
                values("trimestre_lignes_current", "bigint"), values("trimestre_lignes_previous", "bigint"),
                values("trimestre_croissance", "numeric"), values("trimestre_ca_ou_zero", "numeric"),
                values("trimestre_current_start", "date"),
                values("trimestre_current_end", "date"), values("trimestre_previous_start", "date"),
                values("trimestre_previous_end", "date"), values("trimestre_days", "integer"),
                values("trimestre_coverage_as_of", "timestamp with time zone"), values("_disputed", "bigint"));
    }

    static List<String> row(ResultSet rs) throws Exception {
        List<String> row = new ArrayList<>();
        for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) row.add(rs.getString(i));
        return row;
    }

    void sql(String s) {
        execSql(adminDs, s);
    }
}
