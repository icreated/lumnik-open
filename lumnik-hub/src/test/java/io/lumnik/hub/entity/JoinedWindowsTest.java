package io.lumnik.hub.entity;

import io.lumnik.hub.metric.MetricManifest;
import io.lumnik.hub.metric.MetricManifestParser;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/** #2304: which windows an Entity's columns read, and the rule that a formula reads one window at most. */
class JoinedWindowsTest {

    private static final MetricManifest GROWTH = MetricManifestParser.INSTANCE.parse("""
        apiVersion: apps.lumnik.io/v1
        kind: Metric
        metadata:
          name: croissance
        spec:
          scope: ventes
          title: Croissance par famille
          source: { entity: ligne }
          materialize: true
          by: [famille]
          measures:
            ca: { sum: "greatest(montant_ht, 0)", unit: EUR }
          periods:
            trimestre:
              on: date_piece
              period: quarter
              compare: to_date
              measures: [ca]
            mois:
              on: date_piece
              period: month
              compare: to_date
              measures: [ca]
        """);

    private static final Map<String, MetricManifest> METRICS = Map.of("croissance", GROWTH);

    private static EntityManifest entity(String formulas) {
        return new EntityManifestParser().parse("""
            kind: Entity
            name: Famille
            match: [famille]
            scopes: [ventes]
            sources:
              - table: t_familles
                map: { famille: famille, remise: remise }
            joins:
              - metric: croissance
                on: { famille: famille }
                map:
                  trimestre_ca_current: t_now
                  trimestre_ca_previous: t_before
                  mois_ca_current: m_now
                  ca: ca_plain
            formulas:
            """ + formulas);
    }

    private static Optional<String> mixed(EntityManifest m, String formula) {
        return JoinedWindows.mixed(m, formula, METRICS);
    }

    @Test
    void theWindowsAColumnListReadsComeInFirstReadOrderEachOnce() {
        EntityManifest m = entity("  x: { formula: \"t_now - t_before\", unit: EUR }\n");
        assertThat(JoinedWindows.read(m, List.of("remise", "m_now", "t_before", "t_now", "ca_plain"), METRICS))
            .containsExactly(new JoinedWindows.WindowRead("croissance", "mois", "m_now"),
                new JoinedWindows.WindowRead("croissance", "trimestre", "t_before"));
    }

    @Test
    void aFormulaIsReadThroughItsOperands() {
        EntityManifest m = entity("  x: { formula: \"t_now - t_before\", unit: EUR }\n");
        assertThat(JoinedWindows.read(m, List.of("x"), METRICS))
            .containsExactly(new JoinedWindows.WindowRead("croissance", "trimestre", "t_now"));
    }

    @Test
    void twoEntriesInOneFormulaAreRefusedNamingBoth() {
        EntityManifest m = entity("  x: { formula: \"t_now - m_now\", unit: EUR }\n");
        assertThat(mixed(m, "x")).hasValueSatisfying(why -> assertThat(why).contains("formulas.x.formula")
            .contains("trimestre of croissance").contains("mois of croissance"));
    }

    @Test
    void aWindowBesideAPlainMetricFigureIsRefusedNamingBoth() {
        EntityManifest m = entity("  x: { formula: \"t_now - ca_plain\", unit: EUR }\n");
        assertThat(mixed(m, "x")).hasValueSatisfying(why -> assertThat(why).contains("trimestre of croissance")
            .contains("ca_plain"));
    }

    @Test
    void aWindowBesideAMappedColumnOfTheRowIsAccepted() {
        EntityManifest m = entity("  x: { formula: \"t_now * remise\", unit: EUR }\n");
        assertThat(mixed(m, "x")).isEmpty();
    }

    @Test
    void aWindowAndItsOwnEntryAreAccepted() {
        EntityManifest m = entity("  x: { formula: \"t_now - t_before\", unit: EUR }\n");
        assertThat(mixed(m, "x")).isEmpty();
    }

    @Test
    void aFormulaOverAFormulaOverAWindowCountsThatWindow() {
        EntityManifest m = entity("""
              a: { formula: "t_now - t_before", unit: EUR }
              b: { formula: "a - m_now", unit: EUR }
              c: { formula: "a * 2", unit: EUR }
            """);
        assertThat(mixed(m, "b")).hasValueSatisfying(why -> assertThat(why).contains("trimestre of croissance")
            .contains("mois of croissance"));
        assertThat(mixed(m, "c")).isEmpty();
    }

    /** A batch reads a windows text once, and never one row's window for another's: rows of two generations. */
    @Test
    void aBatchReadsEachRowsOwnWindow() {
        JoinedWindows.Memo memo = new JoinedWindows.Memo();
        Map<String, Object> july = windowsFrom("2026-07-01");
        Map<String, Object> october = windowsFrom("2026-10-01");
        Map<String, Object> none = new HashMap<>();
        none.put("_croissance_windows", null);

        for (Map<String, Object> row : List.of(july, october, july, none, october))
            assertThat(memo.cited(row, "croissance", "trimestre").map(c -> c.window().currentStart().toString()))
                .isEqualTo(row == none ? Optional.empty() : Optional.of(row == july ? "2026-07-01" : "2026-10-01"));
        assertThat(memo.cited(july, "croissance", "mois")).as("an entry the windows do not hold").isEmpty();
    }

    /** A cell whose text is null reads as no windows, as a null cell does. */
    @Test
    void aCellWhoseTextIsNullReadsAsNoWindows() {
        Object nullText = new Object() {
            @Override public String toString() { return null; }
        };
        Map<String, Object> row = new HashMap<>();
        row.put("_croissance_windows", nullText);
        assertThat(new JoinedWindows.Memo().cited(row, "croissance", "trimestre")).isEmpty();
    }

    /** A row whose windows of {@code croissance} hold the quarter that starts on {@code start}. */
    private static Map<String, Object> windowsFrom(String start) {
        return Map.of("_croissance_windows", ("{\"trimestre\": {\"current_start\": \"%s\", \"current_end\": "
            + "\"2026-12-01\", \"previous_start\": \"2026-04-01\", \"previous_end\": \"2026-06-01\", \"days\": 61, "
            + "\"coverage_as_of\": \"2026-12-01T10:00:00Z\"}}").formatted(start));
    }
}
