package io.lumnik.hub.metric;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.metric.MetricFreshness.Verdict;
import io.lumnik.hub.metric.MetricViewCompiler.MetricApplyResult;
import io.lumnik.hub.sql.TenantRlsScope;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.quarkus.agroal.DataSource;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import static io.lumnik.hub.metric.MaterializeOutcome.PUBLISHED;
import static io.lumnik.hub.sql.SqlIdentifiers.quoteIdent;
import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * #2330: a duration is computed per row, under the aggregation, and an oracle computes each one apart, in Java. One
 * table of order lines ({@code commande_le date, promis_le date, recu_le timestamptz, recu_local timestamp}) and its
 * entity in {@code Europe/Paris}; one metric per line, so each line's figures are compared on their own. Every read
 * runs as the Ask reads, the readonly pool under {@link TenantRlsScope}.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class MetricDurationsIT {

    private static final long TENANT = 1L;
    private static final ZoneId PARIS = ZoneId.of("Europe/Paris");
    private static final String TABLE = "t_metric2330";
    private static final String SECOND = "t_metric2330_b";
    private static final List<String> ENTITIES = List.of("acmelines2330", "acmefused2330");
    private static final String MAT = "metric2330_lines";
    private static final String LIVE = "metric2330_live";
    private static final String FUSED = "metric2330_fused";
    /** 2026-04-10 at 00:30 in Paris: its day is the 10th, UTC's the 9th. */
    private static final Instant COVERAGE = Instant.parse("2026-04-09T22:30:00Z");
    /** 09:00 and 18:00 in Paris on 10 April; the next local midnight is 22:00 UTC. */
    private static final Instant MORNING = Instant.parse("2026-04-10T07:00:00Z");
    private static final Instant EVENING = Instant.parse("2026-04-10T16:00:00Z");
    private static final Instant MIDNIGHT = Instant.parse("2026-04-10T22:00:00Z");

    private static final String LINES = """
        kind: Entity
        name: AcmeLines2330
        scopes: [desk]
        match: [line_no]
        zone: Europe/Paris
        sources:
          - table: t_metric2330
            map: { line_no: line_no, fournisseur: fournisseur, commande_le: commande_le, promis_le: promis_le,
                   recu_le: recu_le, recu_local: recu_local }
        """;

    /** {@link #LINES} computing {@code ecart}, a formula (#2300): a column of its view, none of its canonical ones. */
    private static final String LINES_WITH_ECART = LINES.replace("recu_local: recu_local }",
        "recu_local: recu_local, qte: qte }") + """
        formulas:
          ecart: { formula: "qte * 2", unit: u }
        """;

    /** A metric reading a duration named {@code ecart}. */
    private static final String ECART = """
        materialize: false
        by: [fournisseur]
        measures:
          jours: { sum: ecart, unit: days }
        durations:
          ecart: { from: promis_le, to: recu_le, open: empty }""";

    /** One group per line; every duration under {@code open}. */
    private static String spec(boolean materialize, String open) {
        return """
            materialize: %s
            by: [fournisseur, line_no]
            measures:
              jours: { sum: retard, unit: days }
              jours_local: { sum: retard_local, unit: days }
              mesures: { count: retard }
              en_retard: { count: rows, where: [retard>7] }
              delai: { sum: delai_promis, unit: days }
            durations:
              retard: { from: promis_le, to: recu_le, open: %s }
              retard_local: { from: promis_le, to: recu_local, open: %s }
              delai_promis: { from: commande_le, to: promis_le, open: empty }""".formatted(materialize, open, open);
    }

    /** {@link #spec} under {@code open: coverage}: the durations alone owe the build its sources' coverage. */
    private static final String COVERED = spec(true, "coverage");

    /** A line as the source holds it. */
    record Line(String no, String supplier, LocalDate ordered, LocalDate promised, Instant received,
                LocalDateTime receivedLocal) {}

    private static final List<Line> SEEDED = List.of(
        // closed: ten days late
        new Line("L1", "A", LocalDate.parse("2026-03-01"), LocalDate.parse("2026-03-10"),
            Instant.parse("2026-03-20T10:00:00Z"), LocalDateTime.parse("2026-03-20T10:00")),
        // early: negative, under retard>7 dropped, by count: retard counted
        new Line("L2", "A", LocalDate.parse("2026-03-01"), LocalDate.parse("2026-03-20"),
            Instant.parse("2026-03-15T10:00:00Z"), LocalDateTime.parse("2026-03-15T10:00")),
        // open
        new Line("L3", "A", LocalDate.parse("2026-03-01"), LocalDate.parse("2026-03-25"), null, null),
        // no promise: empty under both
        new Line("L4", "B", LocalDate.parse("2026-03-02"), null, Instant.parse("2026-03-20T10:00:00Z"),
            LocalDateTime.parse("2026-03-20T10:00")),
        // received at 22:30 UTC on 31 March: 1 April in Paris, eight days late (seven by UTC's day)
        new Line("L5", "B", LocalDate.parse("2026-03-02"), LocalDate.parse("2026-03-24"),
            Instant.parse("2026-03-31T22:30:00Z"), LocalDateTime.parse("2026-03-31T22:30")),
        // open and no promise: empty under both
        new Line("L6", "B", LocalDate.parse("2026-03-02"), null, null, null));

    @Inject MetricViewCompiler compiler;
    @Inject MetricRefreshStore refreshes;
    @Inject MetricMaterializer materializer;
    @Inject EntityViewCompiler entities;
    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject @DataSource("readonly") AgroalDataSource readonlyDs;

    private final MetricManifestParser parser = new MetricManifestParser();

    @BeforeEach
    void aTableAndAnEntityOverIt() throws Exception {
        clean();
        EntitySourceTableFixture.create(adminDs, TABLE, "v_acmelines2330", "line_no", "fournisseur",
            "commande_le date", "promis_le date", "recu_le timestamptz", "recu_local timestamp", "qte numeric");
        MetricOverTimeITSupport.entity(entities, LINES);
        SEEDED.forEach(this::seed);
    }

    @AfterEach
    void clean() {
        sql("DELETE FROM connector.connector WHERE name LIKE 'c2330_%'");   // cascades to its runs
        for (String metric : List.of(MAT, LIVE, FUSED)) {
            sql("DELETE FROM core.event_outbox WHERE event_type = 'metric.published' AND source = 'metric:" + metric
                + "'");
            sql("DROP VIEW IF EXISTS " + MetricCompiler.viewName(metric));
            sql("DROP VIEW IF EXISTS " + MetricCompiler.computeViewName(metric));
            sql("DELETE FROM core.metric_manifest WHERE name = '" + metric + "'");
            sql("DELETE FROM core.metric_definition WHERE name = '" + metric + "'");
        }
        for (String e : ENTITIES) {
            sql("DROP VIEW IF EXISTS connector." + quoteIdent("v_" + e));
            sql("DELETE FROM connector.entity_manifest WHERE name = '" + e + "'");
        }
        for (String t : List.of(TABLE, SECOND)) {
            sql("DROP TABLE IF EXISTS connector." + t);
            sql("DELETE FROM connector.dynamic_table WHERE table_schema = 'connector' AND table_name = '" + t + "'");
        }
    }

    /** Under {@code open: empty}, an open line is empty; the live twin reads the figures its materialised one built. */
    @Test
    void openEmptyLeavesAnOpenLineEmpty() {
        built(MAT, spec(true, "empty"));
        applied(metric(LIVE, spec(false, "empty")));

        List<List<String>> expected = oracle(null);
        assertThat(lines(MAT)).isEqualTo(expected);
        assertThat(lines(LIVE)).isEqualTo(expected);
    }

    /** Under {@code open: coverage}, an open line is measured to the coverage's day in Paris, never UTC's. */
    @Test
    void openCoverageMeasuresAnOpenLineToTheCoveragesDay() {
        UUID writer = writer();
        run(writer, COVERAGE);
        built(MAT, COVERED);

        assertThat(lines(MAT)).isEqualTo(oracle(COVERAGE.atZone(PARIS).toLocalDate()));
        assertThat(lines(MAT).get(2)).as("L3, open: 10 April less 25 March").containsExactly("A", "L3", "16", "16",
            "1", "1", "24");
    }

    /** A source that attests no coverage: the open lines are empty, the closed ones measured. */
    @Test
    void withoutCoverageAnOpenLineIsEmpty() {
        run(writer(), null);
        built(MAT, COVERED);

        assertThat(lines(MAT)).isEqualTo(oracle(null));
    }

    /** A metric-level {@code where} reading a duration, by value: the lines without a promise are filtered out. */
    @Test
    void aWhereReadsADuration() {
        applied(metric(LIVE, "where: [delai_promis>=1]\n" + spec(false, "empty")));

        assertThat(lines(LIVE)).isEqualTo(oracle(null).stream().filter(r -> r.get(6) != null).toList());
        assertThat(lines(LIVE)).extracting(r -> r.get(1)).containsExactly("L1", "L2", "L3", "L5");
    }

    /**
     * A second run, later the same day and changing no row, owes no generation: the current one only advances its
     * watermark, keeping the cut it was built at and the next local midnight it is owed at (Codex P1).
     */
    @Test
    void sameDayCoverageOwesNoGeneration() {
        UUID writer = writer();
        run(writer, MORNING);
        built(MAT, COVERED);
        String generation = generation();
        List<List<String>> points = lines(MAT);
        String watermark = generationColumn("watermark::text");
        assertThat(generationColumn("coverage_as_of = '" + MORNING + "'")).isEqualTo("t");
        assertThat(generationColumn("coverage_rebuild_at = '" + MIDNIGHT + "'")).isEqualTo("t");

        run(writer, EVENING);

        assertThat(judge()).isEqualTo(Verdict.ADVANCED);
        assertThat(generation()).as("the same generation").isEqualTo(generation);
        assertThat(lines(MAT)).isEqualTo(points);
        assertThat(generationColumn("watermark::text")).as("the watermark advanced").isNotEqualTo(watermark);
        assertThat(generationColumn("coverage_as_of = '" + MORNING + "'")).isEqualTo("t");
        assertThat(generationColumn("coverage_rebuild_at = '" + MIDNIGHT + "'")).isEqualTo("t");
    }

    /** Two days on, with no other data change: each open line grows by two, the rest does not move. */
    @Test
    void crossingDaysGrowsOpenLines() {
        UUID writer = writer();
        run(writer, MORNING);
        built(MAT, COVERED);
        String generation = generation();
        List<List<String>> before = lines(MAT);
        assertThat(before).isEqualTo(oracle(LocalDate.parse("2026-04-10")));

        run(writer, MORNING.plus(2, ChronoUnit.DAYS));

        assertThat(judge()).isEqualTo(Verdict.OWED);
        build();
        assertThat(generation()).as("a new generation").isNotEqualTo(generation);
        List<List<String>> after = lines(MAT);
        assertThat(after).isEqualTo(oracle(LocalDate.parse("2026-04-12")));
        assertThat(after.get(2)).as("L3, open").containsExactly("A", "L3", "18", "18", "1", "1", "24");
        for (int i : List.of(0, 1, 3, 4, 5)) assertThat(after.get(i)).as("line " + i).isEqualTo(before.get(i));
        assertThat(after.get(5)).as("L6, open without a promise").containsExactly("B", "L6", null, null, "0", "0",
            null);
    }

    /** An open line the sources then close is measured to its own {@code to}, not to the coverage. */
    @Test
    void aLineClosedByNewDataIsMeasuredToItsTo() {
        UUID writer = writer();
        run(writer, MORNING);
        built(MAT, COVERED);

        sql("UPDATE connector." + TABLE + " SET recu_le = '2026-04-01T10:00:00Z', recu_local = '2026-04-01T10:00:00' "
            + "WHERE line_no = 'L3'");
        build();

        assertThat(lines(MAT).get(2)).as("L3, closed on 1 April").containsExactly("A", "L3", "7", "7", "1", "0", "24");
        assertThat(lines(MAT).get(5)).as("L6, still open without a promise").containsExactly("B", "L6", null, null,
            "0", "0", null);
    }

    /** {@code open: empty} needs no coverage: no cut, and no daily rebuild. */
    @Test
    void openEmptyOwesNoDailyRebuild() {
        run(writer(), MORNING);
        built(MAT, spec(true, "empty"));

        assertThat(generationColumn("coverage_as_of IS NULL")).isEqualTo("t");
        assertThat(generationColumn("coverage_rebuild_at IS NULL")).isEqualTo("t");
    }

    /**
     * An {@code open: coverage} duration no measure and no {@code where} reads grows nothing: no cut, and no daily
     * rebuild for it.
     */
    @Test
    void anUnreadCoverageDurationOwesNoDailyRebuild() {
        run(writer(), MORNING);
        built(MAT, """
            materialize: true
            by: [fournisseur, line_no]
            measures:
              delai: { sum: delai_promis, unit: days }
            durations:
              retard: { from: promis_le, to: recu_le, open: coverage }
              delai_promis: { from: commande_le, to: promis_le, open: empty }""");

        assertThat(generationColumn("coverage_as_of IS NULL")).isEqualTo("t");
        assertThat(generationColumn("coverage_rebuild_at IS NULL")).isEqualTo("t");
    }

    /**
     * Two sources disagree on one row's {@code promis_le} and on another's {@code recu_le}: the metric reads neither
     * column but through {@code retard}, and each group counts its disputed row.
     */
    @Test
    void disputedFollowsTheOperands() throws Exception {
        EntitySourceTableFixture.create(adminDs, SECOND, "v_acmefused2330", "line_no", "promis_le date",
            "recu_le timestamptz");
        sql("INSERT INTO connector." + SECOND + " (tenant_id, line_no, promis_le, recu_le) VALUES "
            + "(1, 'L1', '2026-03-11', '2026-03-20T10:00:00Z'), (1, 'L5', '2026-03-24', '2026-03-30T10:00:00Z')");
        MetricOverTimeITSupport.entity(entities, """
            kind: Entity
            name: AcmeFused2330
            scopes: [desk]
            match: [line_no]
            zone: Europe/Paris
            sources:
              - table: t_metric2330
                map: { line_no: line_no, fournisseur: fournisseur, promis_le: promis_le, recu_le: recu_le }
              - table: t_metric2330_b
                map: { line_no: line_no, promis_le: promis_le, recu_le: recu_le }
            """);
        applied(metric(FUSED, "AcmeFused2330", """
            by: [fournisseur]
            measures:
              mesures: { count: retard }
            durations:
              retard: { from: promis_le, to: recu_le, open: empty }"""));

        assertThat(read("SELECT fournisseur, \"_disputed\"::text FROM " + MetricCompiler.viewName(FUSED)
            + " ORDER BY fournisseur")).containsExactly(List.of("A", "1"), List.of("B", "1"));
    }

    /**
     * The duration's subselect reads the view with {@code *}: a duration named like a formula of the Entity would make
     * that name ambiguous, so the apply refuses it as a column of the entity, before any view is made.
     */
    @Test
    void aDurationNamedLikeAFormulaOfTheEntityIsRefused() {
        MetricOverTimeITSupport.entity(entities, LINES_WITH_ECART);
        String yaml = metric(LIVE, ECART);

        assertThatThrownBy(() -> compiler.apply(parser.parse(yaml), yaml, null, TENANT))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("spec.durations.ecart: ecart is already a column of AcmeLines2330");
    }

    /**
     * The reverse: the Entity, applied again, adds a formula named like a duration of a metric over it. The entity is
     * never refused for a metric: the metric turns invalid, its reason the same refusal.
     */
    @Test
    void anEntityFormulaNamedLikeADurationTurnsTheMetricInvalid() {
        applied(metric(LIVE, ECART));

        MetricOverTimeITSupport.entity(entities, LINES_WITH_ECART);

        assertThat(MetricOverTimeITSupport.admin(adminDs, "SELECT status, invalid_reason FROM core.metric_manifest "
            + "WHERE name = '" + LIVE + "'")).containsExactly(List.of("invalid",
            "spec.durations.ecart: ecart is already a column of AcmeLines2330"));
    }

    // --- the oracle ---

    /**
     * Each line's figures, computed apart: a timestamp's day in Paris, a local timestamp read as UTC first; an empty
     * {@code to} the coverage's day ({@code coverageDay}, null under {@code open: empty} or without a coverage).
     */
    private static List<List<String>> oracle(LocalDate coverageDay) {
        List<List<String>> rows = new ArrayList<>();
        for (Line l : SEEDED) {
            Integer retard = days(l.promised(), l.received() == null ? coverageDay
                : l.received().atZone(PARIS).toLocalDate());
            Integer local = days(l.promised(), l.receivedLocal() == null ? coverageDay
                : l.receivedLocal().atOffset(ZoneOffset.UTC).atZoneSameInstant(PARIS).toLocalDate());
            Integer delai = days(l.ordered(), l.promised());
            rows.add(Arrays.asList(l.supplier(), l.no(), text(retard), text(local), retard == null ? "0" : "1",
                retard != null && retard > 7 ? "1" : "0", text(delai)));
        }
        return rows;
    }

    private static Integer days(LocalDate from, LocalDate to) {
        return from == null || to == null ? null : (int) ChronoUnit.DAYS.between(from, to);
    }

    private static String text(Integer value) {
        return value == null ? null : value.toString();
    }

    // --- helpers ---

    private List<List<String>> lines(String metric) {
        return read("SELECT fournisseur, line_no, jours::text, jours_local::text, mesures::text, en_retard::text, "
            + "delai::text FROM " + MetricCompiler.viewName(metric) + " ORDER BY line_no");
    }

    private void seed(Line l) {
        sql("INSERT INTO connector." + TABLE + " (tenant_id, line_no, fournisseur, commande_le, promis_le, recu_le, "
            + "recu_local) VALUES (" + TENANT + ", " + String.join(", ", literal(l.no()), literal(l.supplier()),
            literal(l.ordered()), literal(l.promised()), literal(l.received()), literal(l.receivedLocal())) + ")");
    }

    private static String literal(Object value) {
        return value == null ? "NULL" : "'" + value + "'";
    }

    private static String metric(String name, String spec) {
        return metric(name, "AcmeLines2330", spec);
    }

    private static String metric(String name, String entity, String spec) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: %s
            spec:
              scope: desk
              title: Late lines
              source:
                entity: %s
            """.formatted(name, entity) + spec.indent(2);
    }

    private void applied(String yaml) {
        assertThat(compiler.apply(parser.parse(yaml), yaml, null, TENANT))
            .isInstanceOf(MetricApplyResult.Applied.class);
    }

    /** Applied, then built once at the coverage its sources attest. */
    private void built(String name, String spec) {
        applied(metric(name, spec));
        assertThat(materializer.materialize(MetricOverTimeITSupport.due(adminDs, name))).isEqualTo(PUBLISHED);
    }

    /** Whether the tenant owes the metric a build, as the run hook asks. */
    private Verdict judge() {
        MetricFreshness.Live live = Jdbc.transaction(adminDs, "MetricDurationsIT.live",
            (Jdbc.TxFunction<MetricFreshness.Live>) c -> MetricFreshness.live(c, TENANT, "AcmeLines2330")
                .orElseThrow());
        int version = MetricOverTimeITSupport.version(adminDs, MAT);
        return Jdbc.transaction(adminDs, "MetricDurationsIT.judge",
            (Jdbc.TxFunction<Verdict>) c -> MetricFreshness.judge(c, TENANT, MAT, version, live));
    }

    /** An obligation, then the build that answers it. */
    private void build() {
        MetricOverTimeITSupport.build(adminDs, refreshes, materializer, MAT);
    }

    private String generation() {
        return generationColumn("id::text");
    }

    /** One expression over the current generation of {@link #MAT}. */
    private String generationColumn(String expression) {
        return MetricOverTimeITSupport.admin(adminDs, "SELECT " + expression + " FROM core.metric_generation "
            + "WHERE tenant_id = " + TENANT + " AND metric = '" + MAT + "' AND current").getFirst().getFirst();
    }

    /** A live connector registered as the writer of the lines' table; its id. */
    private UUID writer() {
        return MetricOverTimeITSupport.writer(adminDs, "c2330_w", TABLE, "jdbc-generic");
    }

    /**
     * A {@code Completed} run of {@code writer}, started at the coverage, attesting {@code attested} (null: nothing).
     */
    private void run(UUID writer, Instant attested) {
        MetricOverTimeITSupport.run(adminDs, writer, null, "Completed", Objects.requireNonNullElse(attested, COVERAGE),
            attested);
    }

    private List<List<String>> read(String sql) {
        return QuarkusTransaction.requiringNew().call(() -> {
            try (Connection c = readonlyDs.getConnection()) {
                TenantRlsScope.applyTo(c, TENANT);
                return Jdbc.query(c, "MetricDurationsIT.read", sql, ps -> {}, MetricOverTimeITSupport::row);
            }
        });
    }

    private void sql(String s) {
        execSql(adminDs, s);
    }
}
