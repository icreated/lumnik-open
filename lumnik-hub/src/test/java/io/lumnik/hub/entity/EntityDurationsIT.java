package io.lumnik.hub.entity;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.ask.EntitySchemaBuilder;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.metric.MetricCompiler;
import io.lumnik.hub.metric.MetricManifestParser;
import io.lumnik.hub.metric.MetricViewCompiler;
import io.lumnik.hub.metric.MetricViewCompiler.MetricApplyResult;
import io.lumnik.hub.sql.TenantRlsScope;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.RowWatchFixture;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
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
import org.hamcrest.Matchers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #2399: an Entity's duration is a column of its view, computed on each row as a metric's closed duration computes it —
 * the same rows fed to both give the same days, which an oracle computes apart in Java. One table of order lines
 * ({@code commande_le date, recu_le timestamptz, recu_local timestamp}) and its Entity in {@code Europe/Paris}; every
 * read runs as the Ask reads, the readonly pool under {@link TenantRlsScope}.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class EntityDurationsIT {

    private static final long TENANT = 1L;
    private static final ZoneId PARIS = ZoneId.of("Europe/Paris");
    private static final String TABLE = "t_entity2399";
    private static final String VIEW = "connector.v_acmelines2399";
    private static final String METRIC = "metric2399_lines";
    private static final String PROCESS = "p2399-delai";
    private static final String WORKFLOW = "w2399-ordre";

    private static final String LINES = """
        kind: Entity
        name: AcmeLines2399
        scopes: [desk]
        match: [line_no]
        zone: Europe/Paris
        sources:
          - table: t_entity2399
            map: { line_no: line_no, fournisseur: fournisseur, commande_le: commande_le, recu_le: recu_le,
                   recu_local: recu_local }
        columns:
          delai: { label: Delai de livraison }
        durations:
          delai: { from: commande_le, to: recu_le }
          delai_local: { from: commande_le, to: recu_local }
        """;

    /** One group per line, each its closed durations over the same two dates: the metric's day rule. */
    private static final String PER_LINE = """
        apiVersion: apps.lumnik.io/v1
        kind: Metric
        metadata:
          name: metric2399_lines
        spec:
          scope: desk
          title: Lines
          source:
            entity: AcmeLines2399
          by: [line_no]
          measures:
            jours: { max: m_delai, unit: days }
            jours_local: { max: m_delai_local, unit: days }
          durations:
            m_delai: { from: commande_le, to: recu_le, open: empty }
            m_delai_local: { from: commande_le, to: recu_local, open: empty }
        """;

    private static final String PROCESS_YAML = """
        apiVersion: apps.lumnik.io/v1
        kind: Process
        metadata: { name: p2399-delai }
        spec:
          scope: desk
          on: { event: data.row.changed, table: connector.v_acmelines2399 }
          when: [ "delai>7" ]
          emit: { type: decision.p2399, message: "{line_no}: {delai}", key: line_no }
        """;

    /** A line as the source holds it. */
    record Line(String no, LocalDate ordered, Instant received, LocalDateTime receivedLocal) {}

    private static final List<Line> SEEDED = List.of(
        // the same day: received in the evening, Paris and UTC agree
        new Line("L1", LocalDate.parse("2026-03-10"), Instant.parse("2026-03-10T18:00:00Z"),
            LocalDateTime.parse("2026-03-10T18:00")),
        // the next day in Paris: 23:30 UTC on the 10th is 00:30 on the 11th — the same day by UTC's
        new Line("L2", LocalDate.parse("2026-03-10"), Instant.parse("2026-03-10T23:30:00Z"),
            LocalDateTime.parse("2026-03-10T23:30")),
        // the next morning
        new Line("L3", LocalDate.parse("2026-03-10"), Instant.parse("2026-03-11T08:00:00Z"),
            LocalDateTime.parse("2026-03-11T08:00")),
        // received before its order, a typing error: negative
        new Line("L4", LocalDate.parse("2026-03-20"), Instant.parse("2026-03-15T10:00:00Z"),
            LocalDateTime.parse("2026-03-15T10:00")),
        // still open: empty
        new Line("L5", LocalDate.parse("2026-03-10"), null, null),
        // no order date: empty
        new Line("L6", null, Instant.parse("2026-03-12T10:00:00Z"), LocalDateTime.parse("2026-03-12T10:00")),
        // the summer offset: 22:30 UTC on 31 March is 00:30 on 1 April in Paris
        new Line("L7", LocalDate.parse("2026-03-24"), Instant.parse("2026-03-31T22:30:00Z"),
            LocalDateTime.parse("2026-03-31T22:30")));

    @Inject EntityViewCompiler entities;
    @Inject EntityRegistry registry;
    @Inject EntitySchemaBuilder cards;
    @Inject MetricViewCompiler metrics;
    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject @DataSource("readonly") AgroalDataSource readonlyDs;

    @BeforeEach
    void aTableAndAnEntityOverIt() throws Exception {
        clean();
        EntitySourceTableFixture.create(adminDs, TABLE, "v_acmelines2399", "line_no", "fournisseur",
            "commande_le date", "recu_le timestamptz", "recu_local timestamp");
        applyByTheDoor(LINES).statusCode(200);
        SEEDED.forEach(this::seed);
    }

    @AfterEach
    void clean() {
        sql("DELETE FROM core.process_manifest WHERE name = '" + PROCESS + "'");
        sql("DELETE FROM core.workflow_manifest WHERE name = '" + WORKFLOW + "'");
        sql("DROP VIEW IF EXISTS " + MetricCompiler.viewName(METRIC));
        sql("DELETE FROM core.metric_manifest WHERE name = '" + METRIC + "'");
        sql("DELETE FROM core.metric_definition WHERE name = '" + METRIC + "'");
        sql("DROP VIEW IF EXISTS " + VIEW);
        sql("DELETE FROM connector.entity_manifest WHERE name = 'acmelines2399'");
        registry.remove("AcmeLines2399");
        sql("DROP TABLE IF EXISTS connector." + TABLE);
        sql("DELETE FROM connector.dynamic_table WHERE table_schema = 'connector' AND table_name = '" + TABLE + "'");
    }

    /** Each line's days, as the oracle counts them: same day 0, next day in Paris 1, negative, empty when one is. */
    @Test
    void aRowCarriesItsDuration() {
        List<List<String>> expected = oracle();
        assertThat(read("SELECT line_no, delai::text, delai_local::text FROM " + VIEW + " ORDER BY line_no"))
            .isEqualTo(expected);
        assertThat(expected).containsExactly(
            List.of("L1", "0", "0"), List.of("L2", "1", "1"), List.of("L3", "1", "1"), List.of("L4", "-5", "-5"),
            Arrays.asList("L5", null, null), Arrays.asList("L6", null, null), List.of("L7", "8", "8"));
        assertThat(read("SELECT format_type(atttypid, atttypmod) FROM pg_attribute WHERE attrelid = '" + VIEW
            + "'::regclass AND attname = 'delai'")).containsExactly(List.of("integer"));
    }

    /** The same rows fed to a metric's closed duration: the same days, line by line — one rule, one SQL. */
    @Test
    void aMetricsClosedDurationCountsTheSameDays() {
        assertThat(metrics.apply(MetricManifestParser.INSTANCE.parse(PER_LINE), PER_LINE, null,
            DeploymentTenancy.HUBADMIN_TENANT)).isInstanceOf(MetricApplyResult.Applied.class);

        List<List<String>> byTheMetric = read("SELECT line_no, jours::text, jours_local::text FROM "
            + MetricCompiler.viewName(METRIC) + " ORDER BY line_no");
        assertThat(byTheMetric).isEqualTo(read("SELECT line_no, delai::text, delai_local::text FROM " + VIEW
            + " ORDER BY line_no"));
        assertThat(byTheMetric).isEqualTo(oracle());
    }

    /** A metric over the Entity does not read it, as it reads no formula: it declares its own durations. */
    @Test
    void aMetricOverTheEntityDoesNotReadADuration() {
        String yaml = PER_LINE.replace("max: m_delai, unit", "max: delai, unit");
        given().config(YamlBody.CONFIG).header("X-Tenant-Id", String.valueOf(DeploymentTenancy.HUBADMIN_TENANT))
            .contentType("application/yaml").body(yaml).post("/api/metrics/apply").then().statusCode(400)
            .body("error", Matchers.equalTo("spec.measures.jours.max: AcmeLines2399 has no column 'delai'"));
    }

    /** The chat filters on it and averages it as on any number of the row. */
    @Test
    void theChatsSqlReadsItAsAColumn() {
        assertThat(read("SELECT round(avg(delai), 2)::text FROM " + VIEW + " WHERE delai >= 0"))
            .containsExactly(List.of("2.50"));   // 0, 1, 1 and 8 over four lines
    }

    @Test
    void theCardListsItAsAColumnOfTheRow() {
        SchemaCard.Table table = cards.resolve(TENANT, "desk").stream()
            .filter(t -> t.name().equals(VIEW)).findFirst().orElseThrow();
        SchemaCard.Column delai = table.columns().stream().filter(c -> c.name().equals("delai")).findFirst()
            .orElseThrow();
        assertThat(delai.pgType()).isEqualTo("integer");
        assertThat(delai.label()).isEqualTo("Delai de livraison");
        assertThat(delai.description()).isEqualTo("a duration declared on AcmeLines2399: days from commande_le to "
            + "recu_le (Europe/Paris), an open line left empty — a whole number of days on each row");
        assertThat(table.composed()).as("not a formula: nothing forbids its sum or its average").isEmpty();
    }

    /** {@code lm entity get} reads the Entity's door: the duration is a column of each row. */
    @Test
    void theEntitysReadShowsIt() {
        given().headers(TestIdentity.tenantAndUser(TENANT)).get("/api/entities/AcmeLines2399?line_no=L7")
            .then().statusCode(200).body("[0].delai", Matchers.hasToString("8"))
            .body("[0].delai_local", Matchers.hasToString("8"));
    }

    @Test
    void aColumnThatIsNoDateIsRefusedAtApply() {
        applyByTheDoor(LINES.replace("delai_local: { from: commande_le, to: recu_local }",
            "delai_local: { from: fournisseur, to: recu_local }")).statusCode(400)
            .body("error", Matchers.equalTo("durations.delai_local.from: fournisseur is a text column; a duration "
                + "needs a date or a timestamp"));
        assertThat(storedYaml()).as("nothing stored").isEqualTo(LINES);
    }

    /** As a formula over a column the re-apply drops: refused, naming the duration and the field; nothing changes. */
    @Test
    void aReapplyDroppingADurationsDateIsRefused() {
        applyByTheDoor(LINES.replace(", recu_le: recu_le", "")).statusCode(400)
            .body("error", Matchers.equalTo("durations.delai.to: 'recu_le' is not a column of the entity"));
        assertThat(storedYaml()).as("nothing stored").isEqualTo(LINES);
        assertThat(read("SELECT delai::text FROM " + VIEW + " WHERE line_no = 'L3'")).containsExactly(List.of("1"));
    }

    @Test
    void openIsRefusedAsAMetricsKey() {
        applyByTheDoor(LINES.replace("to: recu_local }", "to: recu_local, open: coverage }")).statusCode(400)
            .body("error", Matchers.equalTo("durations.delai_local.open must be empty: an Entity's duration is empty "
                + "while its to is empty; open: coverage is a metric's, which counts an open line to the sources' "
                + "coverage"));
        applyByTheDoor(LINES.replace("to: recu_local }", "to: recu_local, open: empty }")).statusCode(200);
    }

    /** As a formula's (#2300): another duration changes what a row reads, so each row Process starts again. */
    @Test
    void aChangedDurationStartsTheRowProcessesAgain() {
        sql("INSERT INTO core.process_manifest (tenant_id, name, yaml_text, scope, on_table, emit_type) VALUES ("
            + TENANT + ", '" + PROCESS + "', '" + PROCESS_YAML.replace("'", "''") + "', 'desk', '" + VIEW
            + "', 'decision.p2399')");
        RowWatchFixture.observeAll(adminDs);

        applyByTheDoor(LINES).statusCode(200);
        assertThat(baselineCause()).as("the same durations: the baseline stays").isEqualTo("test");

        applyByTheDoor(LINES.replace("delai: { from: commande_le, to: recu_le }",
            "delai: { from: commande_le, to: recu_local }")).statusCode(200);
        assertThat(baselineCause()).isEqualTo("the Entity's duration changed");
    }

    /**
     * A duration is no figure computed elsewhere: the row holds both its dates. A re-apply that changes one a Workflow
     * reads is judged at apply (as a formula's change is) and accepted; the Workflow stays enabled.
     */
    @Test
    void aWorkflowOrderedByADurationIsJudgedAndKept() {
        given().config(YamlBody.CONFIG).header("X-Tenant-Id", String.valueOf(DeploymentTenancy.HUBADMIN_TENANT))
            .contentType("application/yaml").body("""
                apiVersion: apps.lumnik.io/v1
                kind: Workflow
                metadata: { name: w2399-ordre }
                spec:
                  scope: desk
                  provenance: declared
                  on: { table: connector.v_acmelines2399, column: fournisseur, key: line_no, order: delai }
                  states:
                    - { code: "A", initial: true }
                    - { code: "B", terminal: true }
                  transitions:
                    - { from: ["A"], to: "B" }
                """).post("/api/workflows/apply").then().statusCode(200);

        applyByTheDoor(LINES.replace("delai: { from: commande_le, to: recu_le }",
            "delai: { from: commande_le, to: recu_local }")).statusCode(200);
        assertThat(workflowEnabled()).as("a changed duration: judged, kept").isTrue();
    }

    /** The card the chat reads carries the duration and its two dates, for the guard that refuses counting them again. */
    @Test
    void theCardCarriesTheDurationsDates() {
        SchemaCard.Table table = cards.resolve(TENANT, "desk").stream()
            .filter(t -> t.name().equals(VIEW)).findFirst().orElseThrow();
        assertThat(table.durations()).containsExactly(new SchemaCard.Duration("delai", "commande_le", "recu_le"),
            new SchemaCard.Duration("delai_local", "commande_le", "recu_local"));
    }

    // --- the oracle ---

    /** Each line's days, computed apart: a timestamp's day in Paris, a local timestamp read as UTC first. */
    private static List<List<String>> oracle() {
        List<List<String>> rows = new ArrayList<>();
        for (Line l : SEEDED) {
            Integer delai = days(l.ordered(), l.received() == null ? null : l.received().atZone(PARIS).toLocalDate());
            Integer local = days(l.ordered(), l.receivedLocal() == null ? null
                : l.receivedLocal().atOffset(ZoneOffset.UTC).atZoneSameInstant(PARIS).toLocalDate());
            rows.add(Arrays.asList(l.no(), text(delai), text(local)));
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

    /** The apply door, as the hub's own tenant: the Entity is shared, every tenant reads it. */
    private ValidatableResponse applyByTheDoor(String yaml) {
        return given().config(YamlBody.CONFIG).header("X-Tenant-Id", String.valueOf(DeploymentTenancy.HUBADMIN_TENANT))
            .contentType("application/yaml").body(yaml).post("/api/entities/apply").then();
    }

    private String storedYaml() {
        return Jdbc.queryOne(adminDs, "EntityDurationsIT.stored", "SELECT yaml_text FROM connector.entity_manifest "
            + "WHERE name = 'acmelines2399'", ps -> {}, rs -> rs.getString(1)).orElseThrow();
    }

    private boolean workflowEnabled() {
        return Jdbc.queryOne(adminDs, "EntityDurationsIT.enabled", "SELECT enabled FROM core.workflow_manifest "
            + "WHERE name = ?", ps -> ps.setString(1, WORKFLOW), rs -> rs.getBoolean(1)).orElseThrow();
    }

    private String baselineCause() {
        return Jdbc.queryOne(adminDs, "EntityDurationsIT.cause", "SELECT baseline_cause FROM core.process_row_watch w "
            + "JOIN core.process_manifest m ON m.id = w.process_id WHERE m.name = ?", ps -> ps.setString(1, PROCESS),
            rs -> rs.getString(1)).orElseThrow();
    }

    private void seed(Line l) {
        sql("INSERT INTO connector." + TABLE + " (tenant_id, line_no, fournisseur, commande_le, recu_le, recu_local) "
            + "VALUES (" + TENANT + ", " + String.join(", ", literal(l.no()), "'A'", literal(l.ordered()),
            literal(l.received()), literal(l.receivedLocal())) + ")");
    }

    private static String literal(Object value) {
        return value == null ? "NULL" : "'" + value + "'";
    }

    private List<List<String>> read(String sql) {
        return QuarkusTransaction.requiringNew().call(() -> {
            try (Connection c = readonlyDs.getConnection()) {
                TenantRlsScope.applyTo(c, TENANT);
                return Jdbc.query(c, "EntityDurationsIT.read", sql, ps -> {}, rs -> {
                    List<String> row = new ArrayList<>();
                    for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) row.add(rs.getString(i));
                    return row;
                });
            }
        });
    }

    private void sql(String s) {
        execSql(adminDs, s);
    }
}
