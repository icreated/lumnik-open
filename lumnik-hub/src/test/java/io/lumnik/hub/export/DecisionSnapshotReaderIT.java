package io.lumnik.hub.export;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.event.DecisionOutbox;
import io.lumnik.hub.export.DecisionSnapshotReader.DecisionSnapshot;
import io.lumnik.hub.export.run.ExportFailureCode;
import io.lumnik.hub.export.run.ExportRunFailure;
import io.lumnik.hub.testsupport.LogProbe;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * #2294: the open decisions of an Export's scope, from the Processes it lists, read in one statement and rendered as
 * one CSV file. A decision keeps the scope it was born in; the file never asks the Processes as they stand now.
 */
@QuarkusTest
class DecisionSnapshotReaderIT {

    static final long TENANT = 22951L;
    static final long OTHER_TENANT = 22952L;
    static final String HEADER =
        "\"decision_id\",\"occurred_at\",\"process\",\"band\",\"subject\",\"message\",\"evidence\"\r\n";

    @Inject DecisionSnapshotReader reader;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    @AfterEach
    void clean() {
        Jdbc.update(adminDs, "clean", "DELETE FROM core.event_outbox WHERE tenant_id IN (?, ?)", ps -> {
            ps.setLong(1, TENANT);
            ps.setLong(2, OTHER_TENANT);
        });
    }

    /** One decision row as an emitter writes it, at {@code occurredAt}; its id. */
    long decision(long tenant, String process, String subject, String scopes, String payload, String occurredAt) {
        return Jdbc.queryOne(adminDs, "seed", "INSERT INTO core.event_outbox "
                + "(tenant_id, event_type, source, entity, entity_key, payload, visible_scopes, occurred_at, created_at) "
                + "VALUES (?, 'decision.it', ?, 'it', ?, ?::jsonb, ?::text[], ?::timestamptz, NOW()) RETURNING id",
            ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, "process:" + process);
                ps.setString(3, subject);
                ps.setString(4, payload);
                ps.setString(5, scopes);
                ps.setString(6, occurredAt);
            }, rs -> rs.getLong(1)).orElseThrow();
    }

    long decision(String process, String subject, String occurredAt) {
        return decision(TENANT, process, subject, "{purchasing}", "{\"message\": \"" + subject + " is low\"}",
            occurredAt);
    }

    void ack(long id) {
        DecisionOutbox.ack(adminDs, TENANT, id, "7", "it", "x");
    }

    DecisionSnapshot read(String scope, List<String> processes, List<String> columns) {
        return reader.read(TENANT, scope, processes, columns, ExportManifest.Format.DEFAULT, 60);
    }

    DecisionSnapshot read(List<String> processes) {
        return read("purchasing", processes, DecisionColumns.ALL);
    }

    static String csv(DecisionSnapshot s) {
        return new String(s.bytes(), StandardCharsets.UTF_8);
    }

    /** The file's records after its header, each as its fields. */
    static List<List<String>> rows(DecisionSnapshot s) throws IOException {
        List<List<String>> out = new ArrayList<>();
        try (CSVParser p = CSVFormat.DEFAULT.builder().setHeader().setSkipHeaderRecord(true).build()
            .parse(new StringReader(csv(s)))) {
            for (CSVRecord r : p) out.add(r.toList());
        }
        return out;
    }

    static List<String> column(DecisionSnapshot s, int i) throws IOException {
        return rows(s).stream().map(r -> r.get(i)).toList();
    }

    @Test
    void theFileHoldsTheOpenDecisionsOfTheListedProcessesInTheScope() throws Exception {
        long open = decision("reorder", "A-1", "2026-12-01T08:00:00Z");
        long acked = decision("reorder", "A-2", "2026-12-01T09:00:00Z");
        decision("unlisted", "A-3", "2026-12-01T10:00:00Z");
        long other = decision("dormant", "A-4", "2026-12-01T11:00:00Z");
        decision(OTHER_TENANT, "reorder", "A-5", "{purchasing}", "{\"message\": \"x\"}", "2026-12-01T12:00:00Z");
        ack(acked);

        DecisionSnapshot s = read(List.of("reorder", "dormant"));

        assertThat(rows(s)).containsExactly(
            List.of(String.valueOf(open), "2026-12-01T08:00:00Z", "reorder", "", "A-1", "A-1 is low", ""),
            List.of(String.valueOf(other), "2026-12-01T11:00:00Z", "dormant", "", "A-4", "A-4 is low", ""));
        assertThat(s.stats().rowCount()).isEqualTo(2);
        assertThat(s.stats().byteCount()).isEqualTo(s.bytes().length);
        assertThat(s.stats().sha256Hex())
            .isEqualTo(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.bytes())));
    }

    /** Review Focus 2: the file reads the decisions, never the Process; none is stored here at all. */
    @Test
    void aDeletedProcessesOpenDecisionStays() throws Exception {
        long id = decision("gone", "A-1", "2026-12-01T08:00:00Z");
        assertThat(Jdbc.exists(adminDs, "manifest", "SELECT 1 FROM core.process_manifest WHERE tenant_id = ?",
            ps -> ps.setLong(1, TENANT))).isFalse();

        assertThat(column(read(List.of("gone")), 0)).containsExactly(String.valueOf(id));
    }

    /** Review Focus 3: T3 still open when T4 enters, both lines, in occurred_at order. */
    @Test
    void twoRearmDecisionsOfOneSubjectAreBothThere() throws Exception {
        long t4 = decision("reorder", "A-1", "2026-12-04T08:00:00Z");
        long t3 = decision("reorder", "A-1", "2026-12-03T08:00:00Z");

        assertThat(column(read(List.of("reorder")), 0)).containsExactly(String.valueOf(t3), String.valueOf(t4));
    }

    /** Review Focus 4: a listed Process re-scoped back and forth; its decision born elsewhere stays elsewhere. */
    @Test
    void aDecisionBornInAnotherScopeIsNotThere() throws Exception {
        long here = decision("reorder", "A-1", "2026-12-01T08:00:00Z");
        decision(TENANT, "reorder", "A-2", "{sales}", "{\"message\": \"x\"}", "2026-12-02T08:00:00Z");
        long both = decision(TENANT, "reorder", "A-3", "{sales,purchasing}", "{\"message\": \"x\"}",
            "2026-12-03T08:00:00Z");
        decision(TENANT, "reorder", "A-4", "{}", "{\"message\": \"x\"}", "2026-12-04T08:00:00Z");

        assertThat(column(read(List.of("reorder")), 0)).containsExactly(String.valueOf(here), String.valueOf(both));
    }

    /** Review Focus 5: jsonb orders keys by length then bytes; the file orders them by name, at every depth. */
    @Test
    void theEvidenceIsCanonical() throws Exception {
        String one = "{\"message\": \"m\", \"evidence\": {\"value\": 590.00, \"b\": [3, 1, {\"bb\": 1, \"a\": 2}], "
            + "\"as_of\": \"2026-12-01T08:00:00Z\", \"tiny\": 0.0000001, \"n\": null}}";
        String two = "{\"evidence\": {\"tiny\": 0.0000001, \"n\": null, \"as_of\": \"2026-12-01T08:00:00Z\", "
            + "\"b\": [3, 1, {\"a\": 2, \"bb\": 1}], \"value\": 590.00}, \"message\": \"m\"}";
        decision(TENANT, "reorder", "A-1", "{purchasing}", one, "2026-12-01T08:00:00Z");
        decision(TENANT, "reorder", "A-1", "{purchasing}", two, "2026-12-02T08:00:00Z");

        DecisionSnapshot s = read("purchasing", List.of("reorder"), List.of("evidence"));

        String canonical = "{\"as_of\":\"2026-12-01T08:00:00Z\",\"b\":[3,1,{\"a\":2,\"bb\":1}],\"n\":null,"
            + "\"tiny\":0.0000001,\"value\":590.00}";
        assertThat(column(s, 0)).containsExactly(canonical, canonical);
    }

    /** A number past the JSON reader's default length is read whole: jsonb holds it, so the file does. */
    @Test
    void aLongNumberIsCanonicalToo() throws Exception {
        String digits = "9".repeat(2000);
        decision(TENANT, "reorder", "A-1", "{purchasing}",
            "{\"message\": \"m\", \"evidence\": {\"n\": " + digits + ", \"a\": 1}}", "2026-12-01T08:00:00Z");

        DecisionSnapshot s = read("purchasing", List.of("reorder"), List.of("evidence"));

        assertThat(column(s, 0)).containsExactly("{\"a\":1,\"n\":" + digits + "}");
    }

    /** What the hub still cannot read is written as jsonb stores it: the same value, the same bytes, no failure. */
    @Test
    void evidenceTheHubCannotReadIsWrittenAsStored() throws Exception {
        String deep = "[".repeat(1100) + "{\"b\": 1, \"a\": 2}" + "]".repeat(1100);
        long id = decision(TENANT, "reorder", "A-1", "{purchasing}", "{\"message\": \"m\", \"evidence\": " + deep + "}",
            "2026-12-01T08:00:00Z");
        String stored = Jdbc.queryOne(adminDs, "stored", "SELECT (payload->'evidence')::text FROM core.event_outbox "
            + "WHERE id = ?", ps -> ps.setLong(1, id), rs -> rs.getString(1)).orElseThrow();

        DecisionSnapshot first = read("purchasing", List.of("reorder"), List.of("evidence"));
        DecisionSnapshot second = read("purchasing", List.of("reorder"), List.of("evidence"));

        assertThat(column(first, 0)).containsExactly(stored);
        assertThat(second.bytes()).isEqualTo(first.bytes());
    }

    /** The budget holds the read as a whole, not each fetch: once it is spent, the read stops in our words. */
    @Test
    void theReadStopsOnceItsBudgetIsSpent() {
        decision("reorder", "A-1", "2026-12-01T08:00:00Z");

        assertStopsInOurWords(Duration.ofNanos(1));
    }

    /** PostgreSQL may cut a fetch before the hub looks at the clock: the words are the same. */
    @Test
    void aFetchPostgresCutsStopsInTheSameWords() throws Exception {
        try (Connection holder = adminDs.getConnection()) {
            holder.setAutoCommit(false);
            try (Statement st = holder.createStatement()) {
                st.execute("LOCK TABLE core.event_outbox IN ACCESS EXCLUSIVE MODE");   // the read waits for it
                assertStopsInOurWords(Duration.ofMillis(300));
            } finally {
                holder.rollback();
            }
        }
    }

    void assertStopsInOurWords(Duration budget) {
        assertThatThrownBy(() -> reader.read(TENANT, "purchasing", List.of("reorder"), DecisionColumns.ALL,
                ExportManifest.Format.DEFAULT, budget))
            .isInstanceOfSatisfying(ExportRunFailure.class,
                f -> assertThat(f.code()).isEqualTo(ExportFailureCode.GENERATION))
            .hasMessage("reading the open decisions of scope purchasing took longer than "
                + "lumnik.export.snapshot.timeout-seconds allows: no file was written");
    }

    /**
     * Evidence is read only when the file writes it. Evidence deeper than the hub parses leaves a warning each time it
     * is read: the file with the column hears it, so the probe listens; the file without it never does.
     */
    @Test
    void evidenceNotPickedIsNeverRead() throws Exception {
        String deep = "[".repeat(1100) + "1" + "]".repeat(1100);
        long id = decision(TENANT, "reorder", "A-1", "{purchasing}",
            "{\"message\": \"A-1 is low\", \"evidence\": " + deep + "}", "2026-12-01T08:00:00Z");
        String warning = "the evidence of decision " + id + " is beyond what the hub reads as JSON: it is written as stored";

        List<String> picked = LogProbe.warnings(DecisionSnapshotReader.class,
            () -> read("purchasing", List.of("reorder"), List.of("decision_id", "evidence")));
        DecisionSnapshot[] without = new DecisionSnapshot[1];
        List<String> notPicked = LogProbe.warnings(DecisionSnapshotReader.class,
            () -> without[0] = read("purchasing", List.of("reorder"), List.of("decision_id", "message")));

        assertThat(picked).containsExactly(warning);
        assertThat(notPicked).isEmpty();
        assertThat(rows(without[0])).containsExactly(List.of(String.valueOf(id), "A-1 is low"));
    }

    @Test
    void theColumnsAreNarrowedInTheirDeclaredOrder() {
        long id = decision("reorder", "A-1", "2026-12-01T08:00:00Z");

        DecisionSnapshot s = read("purchasing", List.of("reorder"), List.of("subject", "decision_id", "message"));

        assertThat(csv(s)).isEqualTo("\"subject\",\"decision_id\",\"message\"\r\n\"A-1\",\"" + id + "\",\"A-1 is low\"\r\n");
    }

    @Test
    void theBandIsEmptyForAWhenProcess() {
        decision("reorder", "A-1", "2026-12-01T08:00:00Z");
        decision(TENANT, "tiers", "A-2", "{purchasing}",
            "{\"message\": \"m\", \"band\": {\"name\": \"high\", \"index\": 2}}", "2026-12-02T08:00:00Z");

        // an empty field is written unquoted: alone on its line, it is an empty line
        assertThat(csv(read("purchasing", List.of("reorder", "tiers"), List.of("band"))))
            .isEqualTo("\"band\"\r\n\r\n\"high\"\r\n");
    }

    @Test
    void noOpenDecisionWritesTheHeaderOnly() {
        ack(decision("reorder", "A-1", "2026-12-01T08:00:00Z"));

        DecisionSnapshot s = read(List.of("reorder"));

        assertThat(csv(s)).isEqualTo(HEADER);
        assertThat(s.stats().rowCount()).isZero();
        assertThat(s.stats().byteCount()).isEqualTo(HEADER.length());
    }

    @Test
    void theOrderIsOccurredAtThenId() throws Exception {
        long late = decision("reorder", "A-1", "2026-12-02T08:00:00.5Z");
        long tieFirst = decision("reorder", "A-2", "2026-12-01T08:00:00Z");
        long tieSecond = decision("reorder", "A-3", "2026-12-01T08:00:00Z");

        DecisionSnapshot s = read(List.of("reorder"));

        assertThat(column(s, 0)).containsExactly(String.valueOf(tieFirst), String.valueOf(tieSecond),
            String.valueOf(late));
        assertThat(column(s, 1)).containsExactly("2026-12-01T08:00:00Z", "2026-12-01T08:00:00Z",
            "2026-12-02T08:00:00.500Z");
    }

    /** A scope and a Process name match exactly: blank or padded names match nothing. */
    @Test
    void aBlankOrPaddedNameMatchesNothing() {
        decision("reorder", "A-1", "2026-12-01T08:00:00Z");

        for (String scope : List.of("", "   ", " purchasing "))
            assertThat(csv(read(scope, List.of("reorder"), DecisionColumns.ALL))).isEqualTo(HEADER);
        for (String process : List.of("", "   ", " reorder "))
            assertThat(csv(read(List.of(process)))).isEqualTo(HEADER);
    }

    /**
     * The read finds a small scope's decisions by an index of the decisions, never by walking the whole outbox. Planned
     * as the planner chooses, over a seeded history rolled back with it; the plan is printed for the record.
     */
    @Test
    void theReadWalksAnIndexOfTheDecisions() throws Exception {
        try (Connection c = adminDs.getConnection()) {
            c.setAutoCommit(false);
            try (Statement st = c.createStatement();
                 PreparedStatement ps = c.prepareStatement("EXPLAIN " + DecisionSnapshotReader.SQL)) {
                st.execute("INSERT INTO core.event_outbox (tenant_id, event_type, source, payload, visible_scopes, "
                    + "occurred_at, created_at) "
                    + "SELECT " + TENANT + ", CASE WHEN g % 2 = 0 THEN 'decision.history' ELSE 'data.row.changed' END, "
                    + "'process:reorder', '{}'::jsonb, "
                    + "CASE WHEN g % 2 = 1 THEN NULL WHEN g <= 10 THEN '{purchasing}'::text[] ELSE '{sales}'::text[] END, "
                    + "NOW(), NOW() FROM generate_series(1, 4010) g");
                st.execute("ANALYZE core.event_outbox");   // samples this transaction's own rows
                ps.setBoolean(1, true);
                ps.setLong(2, TENANT);
                ps.setString(3, "purchasing");
                Jdbc.textArray(ps, 4, List.of("process:reorder"));
                StringBuilder plan = new StringBuilder();
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) plan.append(rs.getString(1)).append('\n');
                }
                System.out.println("DecisionSnapshotReader plan:\n" + plan);
                assertThat(plan.toString()).as("the plan").containsAnyOf(
                    "idx_event_outbox_decision_scopes", "idx_event_outbox_decisions");
                assertThat(plan.toString()).as("the plan").doesNotContain("Seq Scan on event_outbox d");
            } finally {
                c.rollback();
            }
        }
    }
}
