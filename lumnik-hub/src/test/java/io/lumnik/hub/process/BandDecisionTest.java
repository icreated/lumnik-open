package io.lumnik.hub.process;

import io.lumnik.hub.process.BandTable.Band;
import io.lumnik.hub.process.BandTable.Descent;
import io.lumnik.hub.process.RowEntry.Kept;
import io.lumnik.hub.process.RowEntry.Observed;
import io.lumnik.hub.process.RowEntry.State;
import io.lumnik.hub.view.ViewFilter;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** #2301: what a table's decision says — the {@code band} object of its payload, and the columns its evidence cites. */
class BandDecisionTest {

    private static final BandTable TABLE = new BandTable(List.of(
        new Band("palier-2", List.of("ca>=120000", "marge>=25"), "{commercial} au palier 2, CA {ca}", List.of("secteur")),
        new Band("palier-1", List.of("encaisse>=70"), "{commercial} au palier 1", List.of())),
        new Band("hors-palier", List.of(), "{commercial} sort, note {note}", List.of("motif")), Descent.DECIDE);

    private static final List<List<ViewFilter>> LINES = TABLE.bands().stream()
        .map(b -> b.when().stream().map(ViewFilter::parseProcessCondition).toList()).toList();

    private static Map<String, Object> row(Object ca, Object marge, Object encaisse) {
        Map<String, Object> row = new HashMap<>();
        row.put("commercial", "V-01");
        row.put("ca", ca);
        row.put("marge", marge);
        row.put("encaisse", encaisse);
        return row;
    }

    private static Observed observe(Map<String, Object> row) {
        return ProcessConsumer.Rule.of(new ProcessManifestStore.StoredProcess("p", "s", "t", null, "decision.x", null,
            List.of(), "k", true, null, 1, null, TABLE)).observe(row);
    }

    private static Optional<Kept> in(String band) {
        return Optional.of(new Kept(State.INSIDE, band));
    }

    private static Map<String, Object> line(String line, Object holds, List<Map<String, Object>> values) {
        Map<String, Object> out = new HashMap<>();
        out.put("line", line);
        out.put("holds", holds);
        out.put("values", values);
        return out;
    }

    /** A line's values: a list of {@code {column, value}} in the line's order — jsonb would re-sort an object's keys. */
    private static List<Map<String, Object>> values(Object... columnThenValue) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (int i = 0; i < columnThenValue.length; i += 2) {
            Map<String, Object> v = new HashMap<>();
            v.put("column", columnThenValue[i]);
            v.put("value", columnThenValue[i + 1]);
            out.add(v);
        }
        return out;
    }

    @Test
    void aRiseFromNoBand() {
        Map<String, Object> row = row(new BigDecimal("130000.00"), 30, 80);
        Observed now = observe(row);
        Map<String, Object> band = BandDecision.of(TABLE, LINES, Optional.empty(), now, row);

        assertThat(band.keySet()).containsExactly("name", "from", "move", "lines");
        assertThat(band).containsEntry("name", "palier-2").containsEntry("from", "hors-palier")
            .containsEntry("move", "rise");
        assertThat(band.get("lines")).isEqualTo(List.of(
            line("ca>=120000", true, values("ca", new BigDecimal("130000.00"))),
            line("marge>=25", true, values("marge", 30))));
        assertThat(BandDecision.shown(TABLE, now)).isSameAs(TABLE.bands().get(0));
    }

    @Test
    void aDescentIntoABand() {
        Map<String, Object> row = row(100000, 30, 80);
        Observed now = observe(row);
        Map<String, Object> band = BandDecision.of(TABLE, LINES, in("palier-2"), now, row);

        assertThat(band.keySet()).containsExactly("name", "from", "move", "lines", "left");
        assertThat(band).containsEntry("name", "palier-1").containsEntry("from", "palier-2")
            .containsEntry("move", "descent");
        assertThat(band.get("lines")).isEqualTo(List.of(line("encaisse>=70", true, values("encaisse", 80))));
        assertThat(band.get("left")).isEqualTo(List.of(
            line("ca>=120000", false, values("ca", 100000)),
            line("marge>=25", true, values("marge", 30))));
        assertThat(BandDecision.shown(TABLE, now)).isSameAs(TABLE.bands().get(1));
    }

    @Test
    void aDescentIntoNoBand() {
        Map<String, Object> row = row(100000, 30, 10);
        Observed now = observe(row);
        Map<String, Object> band = BandDecision.of(TABLE, LINES, in("palier-1"), now, row);

        assertThat(band.keySet()).containsExactly("name", "from", "move", "lines", "left", "membership");
        assertThat(band).containsEntry("name", "hors-palier").containsEntry("from", "palier-1")
            .containsEntry("move", "descent").containsEntry("lines", List.of());
        assertThat(band.get("left")).isEqualTo(List.of(line("encaisse>=70", false, values("encaisse", 10))));
        assertThat(band.get("membership")).as("a list, in band order: jsonb keeps no key order")
            .isEqualTo(List.of(Map.of("band", "palier-2", "state", "OUTSIDE"),
                Map.of("band", "palier-1", "state", "OUTSIDE")));
        assertThat(BandDecision.shown(TABLE, now)).isSameAs(TABLE.otherwise());
    }

    @Test
    void aLineThatSaysNothingHoldsNull() {
        Map<String, Object> row = row(100000, null, 80);   // palier-2: one line fails, one says nothing — still FALSE
        Map<String, Object> band = BandDecision.of(TABLE, LINES, in("palier-2"), observe(row), row);
        assertThat(band.get("left")).isEqualTo(List.of(
            line("ca>=120000", false, values("ca", 100000)),
            line("marge>=25", null, values("marge", null))));
    }

    @Test
    void aRiseCitesTheLinesReachedThenTheMessageAndTheFields() {
        Map<String, Object> row = row(130000, 30, 80);
        assertThat(BandDecision.cited(TABLE, LINES, in("palier-1"), observe(row)))
            .containsExactly("ca", "marge", "commercial", "secteur");
    }

    @Test
    void aDescentIntoABandCitesTheBandLeftToo() {
        Map<String, Object> row = row(100000, 30, 80);
        assertThat(BandDecision.cited(TABLE, LINES, in("palier-2"), observe(row)))
            .containsExactly("encaisse", "ca", "marge", "commercial");
    }

    @Test
    void aDescentIntoNoBandCitesEveryBandsColumns() {
        Map<String, Object> row = row(100000, 30, 10);
        assertThat(BandDecision.cited(TABLE, LINES, in("palier-1"), observe(row)))
            .containsExactly("ca", "marge", "encaisse", "commercial", "note", "motif");
    }

    @Test
    void aLineWithAColumnOperandCitesBothValues() {
        BandTable t = new BandTable(List.of(new Band("palier-1", List.of("ca>={objectif}"), "{commercial}", List.of())),
            TABLE.otherwise(), Descent.SILENT);
        List<List<ViewFilter>> lines = List.of(List.of(ViewFilter.parseProcessCondition("ca>={objectif}")));
        Map<String, Object> row = Map.of("commercial", "V-01", "ca", 130000, "objectif", 120000);
        Observed now = ProcessConsumer.Rule.of(new ProcessManifestStore.StoredProcess("p", "s", "t", null, "decision.x",
            null, List.of(), "k", true, null, 1, null, t)).observe(row);

        Map<String, Object> band = BandDecision.of(t, lines, Optional.empty(), now, row);
        assertThat(band.get("lines")).isEqualTo(List.of(
            line("ca>={objectif}", true, values("ca", 130000, "objectif", 120000))));
        assertThat(BandDecision.cited(t, lines, Optional.empty(), now)).containsExactly("ca", "objectif", "commercial");
    }
}
