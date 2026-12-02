package io.lumnik.hub.metric;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lumnik.hub.metric.MetricManifest.Across;
import io.lumnik.hub.metric.MetricManifest.Grain;
import io.lumnik.hub.metric.MetricValidator.Validated;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/** #2248: what a compilation says of its {@code over_time} entries, as it is stored, then read back. */
class StoredCitationTest {

    static final ObjectMapper JSON = new ObjectMapper();

    static Validated weekly() {
        LinkedHashMap<String, Measure> measures = new LinkedHashMap<>();
        measures.put("total", new Measure.Aggregate("sum", MetricExprParser.parse("amount", false), "EUR"));
        LinkedHashMap<String, OverTime.Entry> entries = new LinkedHashMap<>();
        entries.put("demande", new OverTime.Entry("demande", "total", new Grain("week", "due"), 12));
        return MetricValidator.validate(new MetricManifest("open_orders", "desk", "T", null, "AcmeOrder", List.of(),
            List.of("segment"), null, measures, true, Across.NONE, new OverTime(entries)),
            new EntityColumns("AcmeOrder", Set.of("desk"), Map.of("amount", "numeric", "segment", "text", "due", "date"),
                Map.of(), Set.of(), "Europe/Paris"));
    }

    static StoredCitation stored(Validated v) throws Exception {
        return StoredCitation.parse("open_orders", JSON.writeValueAsString(MetricCompiler.citation(v)));
    }

    @Test
    void theCitationCarriesEachOverTimeEntryWithItsRoles() throws Exception {
        JsonNode e = JSON.valueToTree(MetricCompiler.citation(weekly())).path("overTime").get(0);
        assertThat(e.path("entry").asText()).isEqualTo("demande");
        assertThat(e.path("of").asText()).isEqualTo("total");
        assertThat(e.path("period").toString())
            .isEqualTo("{\"unit\":\"week\",\"column\":\"due\",\"zone\":\"Europe/Paris\"}");
        assertThat(e.path("horizon").asInt()).isEqualTo(12);
        assertThat(e.path("columns")).extracting(c -> c.path("column").asText(), c -> c.path("role").asText(),
            c -> c.path("unit").textValue()).containsExactly(
            tuple("demande_mean", "statistic", "EUR"), tuple("demande_stddev", "statistic", "EUR"),
            tuple("demande_period_start", "proof", null), tuple("demande_period_end", "proof", null),
            tuple("demande_period_count", "proof", null), tuple("demande_coverage_as_of", "proof", null));

        StoredCitation citation = stored(weekly());
        assertThat(citation.overTime()).singleElement().satisfies(read -> {
            assertThat(read.definition()).isEqualTo("series of total by week of due (Europe/Paris): the 12 complete "
                + "weeks before the sources' coverage, from the group's first week, a week with no row counting 0");
            assertThat(read.columns()).extracting(c -> c.column(), c -> c.unit()).startsWith(
                tuple("demande_mean", "EUR"), tuple("demande_stddev", "EUR"), tuple("demande_period_start", null));
        });
        assertThat(citation.overTimeColumns()).containsExactly("demande_mean", "demande_stddev", "demande_period_start",
            "demande_period_end", "demande_period_count", "demande_coverage_as_of");
    }

    @Test
    void aStatisticIsCitedWithItsEntrysRule() throws Exception {
        StoredCitation.OverTimeEntry e = stored(weekly()).overTime().getFirst();
        assertThat(e.columns().getFirst().cited(e).definition())
            .startsWith("series of total by week of due (Europe/Paris)")
            .endsWith(": the mean per period over the series of total");
    }

    @Test
    void oneCompletePeriodIsSaidInTheSingular() {
        assertThat(MetricCompiler.overTimeDefinition(new OverTime.Entry("d", "total", new Grain("month", "due"), 1),
            "UTC")).contains("the complete month before the sources' coverage");
    }

    @Test
    void aCitationWithoutOverTimeHasNone() {
        StoredCitation citation = StoredCitation.parse("m", "{\"title\":\"T\",\"measures\":[]}");
        assertThat(citation.overTime()).isEmpty();
        assertThat(citation.overTimeColumns()).isEmpty();
    }

    /** #2249: a preset's labels and each column's role come back from the stored citation. */
    @Test
    void theStoredEntryKeepsItsLabelsAndRoles() throws Exception {
        LinkedHashMap<String, Measure> measures = new LinkedHashMap<>();
        measures.put("total", new Measure.Aggregate("sum", MetricExprParser.parse("amount", false), "EUR"));
        LinkedHashMap<String, OverTime.Entry> entries = new LinkedHashMap<>();
        entries.put("xyz", new OverTime.Entry("xyz", "total", new Grain("week", "due"), 12,
            new SeriesPreset.Xyz(SeriesPreset.Xyz.BOUNDS)));
        Validated v = MetricValidator.validate(new MetricManifest("open_orders", "desk", "T", null, "AcmeOrder",
            List.of(), List.of("segment"), null, measures, true, Across.NONE, new OverTime(entries)),
            new EntityColumns("AcmeOrder", Set.of("desk"), Map.of("amount", "numeric", "segment", "text", "due", "date"),
                Map.of(), Set.of(), "Europe/Paris"));
        StoredCitation.OverTimeEntry e = stored(v).overTime().getFirst();
        assertThat(e.labels()).containsExactly("X", "Y", "Z");
        assertThat(e.columns()).extracting(StoredCitation.SeriesColumn::column, StoredCitation.SeriesColumn::role)
            .startsWith(tuple("xyz", OverTimeColumns.Role.CLASS), tuple("xyz_cv", OverTimeColumns.Role.STATISTIC),
                tuple("xyz_mean", OverTimeColumns.Role.STATISTIC));
        assertThat(stored(weekly()).overTime().getFirst().labels()).as("no preset, no labels").isEmpty();
    }
}
