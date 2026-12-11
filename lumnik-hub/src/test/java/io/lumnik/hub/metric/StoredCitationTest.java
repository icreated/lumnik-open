package io.lumnik.hub.metric;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.lumnik.hub.metric.MetricManifest.Across;
import io.lumnik.hub.metric.MetricManifest.Grain;
import io.lumnik.hub.metric.MetricValidator.Validated;
import io.lumnik.hub.metric.StoredCitation.Unfolded;
import io.lumnik.hub.view.ViewFilter;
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

    /** {@link #weekly()} with a season of March to August (#2333). */
    static Validated seasonal() {
        LinkedHashMap<String, Measure> measures = new LinkedHashMap<>();
        measures.put("total", new Measure.Aggregate("sum", MetricExprParser.parse("amount", false), "EUR"));
        LinkedHashMap<String, OverTime.Entry> entries = new LinkedHashMap<>();
        entries.put("demande", new OverTime.Entry("demande", "total", new Grain("week", "due"), 26, null,
            new OverTime.Season(3, 8)));
        return MetricValidator.validate(new MetricManifest("open_orders", "desk", "T", null, "AcmeOrder", List.of(),
            List.of("segment"), null, measures, true, Across.NONE, new OverTime(entries)),
            new EntityColumns("AcmeOrder", Set.of("desk"), Map.of("amount", "numeric", "segment", "text", "due", "date"),
                Map.of(), Set.of(), "Europe/Paris"));
    }

    @Test
    void theCitationCarriesTheSeasonBesideTheHorizonOnlyWhenThereIsOne() {
        JsonNode e = JSON.valueToTree(MetricCompiler.citation(seasonal())).path("overTime").get(0);
        assertThat(e.path("season").toString()).isEqualTo("{\"from\":3,\"to\":8}");
        assertThat(JSON.valueToTree(MetricCompiler.citation(weekly())).path("overTime").get(0).has("season")).isFalse();
        // the bounds of a seasonal series are periods in season: its proofs say so, never "the last the coverage attests"
        assertThat(e.path("columns")).filteredOn(c -> c.path("column").asText().equals("demande_period_end"))
            .singleElement().satisfies(c -> assertThat(c.path("meaning").asText()).isEqualTo("the first day of the "
                + "last complete period in season (March to August) the sources' coverage attests"));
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

    /** #2303: a rate over a rate over two counts, one of them filtered, by client. */
    static Validated disputes() {
        LinkedHashMap<String, Measure> measures = new LinkedHashMap<>();
        measures.put("commandes", new Measure.CountRows());
        measures.put("en_litige", new Measure.Filtered(new Measure.CountRows(), List.of(
            ViewFilter.parse("status~litige"))));
        measures.put("taux", new Measure.Formula(MetricExprParser.parse("en_litige / commandes * 100", true), "%"));
        measures.put("taux_arrondi", new Measure.Formula(MetricExprParser.parse("round(taux, 1) + taux * 0", true), "%"));
        return MetricValidator.validate(new MetricManifest("disputes", "desk", "T", null, "AcmeOrder", List.of(),
            List.of("client"), null, measures),
            new EntityColumns("AcmeOrder", Set.of("desk"), Map.of("status", "text", "client", "text"), Map.of(),
                Set.of(), null));
    }

    /** The structure stays internal: a formula's citation names the measures it reads, in its order, each once. */
    @Test
    void aFormulasCitationNamesTheMeasuresItReads() throws Exception {
        JsonNode measures = JSON.valueToTree(MetricCompiler.citation(disputes())).path("measures");
        assertThat(measures.get(2).path("reads").toString()).isEqualTo("[\"en_litige\",\"commandes\"]");
        assertThat(measures.get(3).path("reads").toString()).as("taux once").isEqualTo("[\"taux\"]");
        assertThat(measures.get(0).has("reads")).as("a count reads no measure").isFalse();
        assertThat(stored(disputes()).measures().get(3).reads()).containsExactly("taux");
        assertThat(stored(disputes()).measures().get(0).reads()).isEmpty();
    }

    /**
     * A decision cites a formula with every measure it reads, breadth first, each once, by its expression (a filter is
     * part of it); then, set apart as {@code over:}, the rows they are all taken over. Any other measure is cited as the
     * Ask cites it.
     */
    @Test
    void aFormulaUnfoldsIntoOneDefinition() throws Exception {
        StoredCitation c = stored(disputes());
        assertThat(c.unfolded("taux_arrondi")).isEqualTo("formula(round(taux, 1) + (taux * 0)); "
            + "taux = formula((en_litige / commandes) * 100); en_litige = count(rows) filter (status~litige); "
            + "commandes = count(rows); over: by client");
        assertThat(c.unfolded("taux")).isEqualTo("formula((en_litige / commandes) * 100); "
            + "en_litige = count(rows) filter (status~litige); commandes = count(rows); over: by client");
        assertThat(c.unfolded("en_litige")).isEqualTo("count(rows) filter (status~litige), by client");
        assertThat(c.unfolded("nope")).isNull();
    }

    /**
     * #2362: an unfolded definition hands the parts it joins, in its order — its own expression, each measure it reads
     * as {@code name = expression}, the rows as {@code over:} — so a reader tells them apart without cutting the text.
     * A definition that is not unfolded has none.
     */
    @Test
    void anUnfoldedDefinitionHandsItsParts() throws Exception {
        StoredCitation c = stored(disputes());
        assertThat(c.unfolding("taux_arrondi").parts()).containsExactly("formula(round(taux, 1) + (taux * 0))",
            "taux = formula((en_litige / commandes) * 100)", "en_litige = count(rows) filter (status~litige)",
            "commandes = count(rows)", "over: by client");
        assertThat(c.unfolding("en_litige")).as("a count reads none: cited whole")
            .isEqualTo(new Unfolded("count(rows) filter (status~litige), by client", List.of()));
        assertThat(c.unfolding("nope")).isNull();
    }

    /** A literal holding {@code ; } stays inside its measure's part: the parts are the hub's, never the text's cuts. */
    @Test
    void aLiteralHoldingASemicolonStaysInItsPart() throws Exception {
        LinkedHashMap<String, Measure> measures = new LinkedHashMap<>();
        measures.put("n", new Measure.CountRows());
        measures.put("late", new Measure.Filtered(new Measure.CountRows(), List.of(
            ViewFilter.parse("status=late; open"))));
        measures.put("rate", new Measure.Formula(MetricExprParser.parse("late / n", true), "%"));
        StoredCitation c = stored(MetricValidator.validate(new MetricManifest("rates", "desk", "T", null, "AcmeOrder",
            List.of(ViewFilter.parse("segment=a; b")), List.of("client"), null, measures),
            new EntityColumns("AcmeOrder", Set.of("desk"), Map.of("status", "text", "client", "text", "segment", "text"),
                Map.of(), Set.of(), null)));
        assertThat(c.unfolding("rate").parts()).containsExactly("formula(late / n)",
            "late = count(rows) filter (status='late; open')", "n = count(rows)", "over: where segment='a; b', by client");
    }

    /** A metric over every row, in one group, has no tail: nothing is set apart. */
    @Test
    void withoutWhereOrByThereIsNoOver() {
        StoredCitation c = StoredCitation.parse("rate", """
            {"title": "T", "grouped": false, "measures": [
              {"column": "n", "unit": null, "expression": "count(rows)", "definition": "count(rows)"},
              {"column": "r", "unit": "%", "expression": "formula(n * 100)", "definition": "formula(n * 100)",
               "reads": ["n"]}]}""");
        assertThat(c.unfolded("r")).isEqualTo("formula(n * 100); n = count(rows)");
    }

    /** A citation written before #2303 names no reads: its formula is cited as written, never guessed from its text. */
    @Test
    void aCitationWithoutReadsCitesItsFormulaAsWritten() throws Exception {
        JsonNode citation = JSON.valueToTree(MetricCompiler.citation(disputes()));
        citation.path("measures").forEach(m -> ((ObjectNode) m).remove("reads"));
        StoredCitation old = StoredCitation.parse("disputes", citation.toString());
        assertThat(old.unfolded("taux")).isEqualTo("formula((en_litige / commandes) * 100), by client");
    }

    // ── spec.periods (#2304) ─────────────────────────────────────────────────────────────────────

    private static final String TO_DATE = "over date_piece, the quarter to date against the previous quarter to the "
        + "same day (Europe/Paris)";

    /** Each entry as written, its rule, its formulas with what they read, and its columns in view order with roles. */
    @Test
    void theCitationCarriesEachPeriodsEntryWithItsRoles() throws Exception {
        JsonNode e = JSON.valueToTree(MetricCompiler.citation(MetricColumnsTest.growth(MetricColumnsTest.GROWTH)))
            .path("periods").get(0);
        assertThat(e.path("entry").asText()).isEqualTo("trimestre");
        assertThat(e.path("on").asText()).isEqualTo("date_piece");
        assertThat(e.path("period").asText()).isEqualTo("quarter");
        assertThat(e.path("compare").asText()).isEqualTo("to_date");
        assertThat(e.path("span").asInt()).isEqualTo(1);
        assertThat(e.path("zone").asText()).isEqualTo("Europe/Paris");
        assertThat(e.path("definition").asText()).isEqualTo(TO_DATE);
        assertThat(e.path("formulas")).extracting(f -> f.path("column").asText(), f -> f.path("unit").asText(),
            f -> f.path("reads").toString()).containsExactly(
            tuple("trimestre_croissance_ca", "%", "[\"trimestre_ca_current\",\"trimestre_ca_previous\"]"),
            tuple("trimestre_ecart", "EUR", "[\"trimestre_ca_current\",\"trimestre_ca_previous\"]"),
            tuple("trimestre_ecart_x2", "EUR", "[\"trimestre_ecart\"]"));
        assertThat(e.path("formulas").get(2).path("definition").asText())
            .isEqualTo("formula(trimestre_ecart * 2), by famille; " + TO_DATE);
        assertThat(e.path("columns")).extracting(c -> c.path("column").asText(), c -> c.path("role").asText(),
            c -> c.path("unit").textValue()).containsExactly(
            tuple("trimestre_ca_current", "current", "EUR"), tuple("trimestre_ca_previous", "previous", "EUR"),
            tuple("trimestre_lignes_current", "current", null), tuple("trimestre_lignes_previous", "previous", null),
            tuple("trimestre_croissance_ca", "formula", "%"), tuple("trimestre_ecart", "formula", "EUR"),
            tuple("trimestre_ecart_x2", "formula", "EUR"),
            tuple("trimestre_current_start", "bound", null), tuple("trimestre_current_end", "bound", null),
            tuple("trimestre_previous_start", "bound", null), tuple("trimestre_previous_end", "bound", null),
            tuple("trimestre_days", "days", "days"), tuple("trimestre_coverage_as_of", "coverage", null));
        assertThat(e.path("columns").get(0).path("meaning").asText()).isEqualTo("ca over the current window");
        assertThat(e.toString()).as("a rule, never a date").doesNotContainPattern("\\d{4}-\\d{2}-\\d{2}");

        StoredCitation citation = stored(MetricColumnsTest.growth(MetricColumnsTest.GROWTH));
        assertThat(citation.periods()).singleElement().satisfies(read -> {
            assertThat(read.entry()).isEqualTo("trimestre");
            assertThat(read.definition()).isEqualTo(TO_DATE);
            assertThat(read.columns()).extracting(StoredCitation.PeriodsColumn::role).startsWith(
                PeriodColumns.Role.CURRENT, PeriodColumns.Role.PREVIOUS);
        });
        assertThat(citation.periodsColumns()).hasSize(13).startsWith("trimestre_ca_current")
            .endsWith("trimestre_coverage_as_of");
    }

    /**
     * A decision cites an entry formula unfolded as a metric's is: its expression over the entry's columns, then each
     * column it reads, breadth first, each once, down to the measures; then the rows, and the entry's rule last, which a
     * decision's window follows.
     */
    @Test
    void anEntryFormulaUnfoldsDownToTheMeasures() throws Exception {
        StoredCitation c = stored(MetricColumnsTest.growth(MetricColumnsTest.GROWTH));
        assertThat(c.unfolded("trimestre_ecart_x2")).isEqualTo("formula(trimestre_ecart * 2); "
            + "trimestre_ecart = formula(trimestre_ca_current - trimestre_ca_previous); "
            + "trimestre_ca_current = ca over the current window; trimestre_ca_previous = ca over the previous window; "
            + "ca = sum(greatest(montant_ht, 0)); over: by famille; " + TO_DATE);
        assertThat(c.unfolded("trimestre_croissance_ca")).startsWith(
            "formula(round(((trimestre_ca_current - trimestre_ca_previous) / trimestre_ca_previous) * 100, 1)); "
                + "trimestre_ca_current = ca over the current window;").endsWith("; over: by famille; " + TO_DATE);
        // one text per column wherever it is cited: a metric decision's own (#2304), the side's rule, not the entry's
        assertThat(c.unfolded("trimestre_ca_current")).isEqualTo("sum(greatest(montant_ht, 0)), by famille; "
            + "over date_piece, the quarter to date (Europe/Paris): ca over the current window");
        assertThat(c.unfolded("trimestre_ca_previous")).isEqualTo("sum(greatest(montant_ht, 0)), by famille; "
            + "over date_piece, the previous quarter to the same day (Europe/Paris): ca over the previous window");
        assertThat(c.unfolded("trimestre_days")).startsWith(TO_DATE + ": ");
        assertThat(c.unfolded("nowhere")).isNull();

        // #2362: its parts, the entry's rule last; a side's rule is cited whole
        assertThat(c.unfolding("trimestre_ecart_x2").parts()).containsExactly("formula(trimestre_ecart * 2)",
            "trimestre_ecart = formula(trimestre_ca_current - trimestre_ca_previous)",
            "trimestre_ca_current = ca over the current window", "trimestre_ca_previous = ca over the previous window",
            "ca = sum(greatest(montant_ht, 0))", "over: by famille", TO_DATE);
        assertThat(c.unfolding("trimestre_ca_current").parts()).isEmpty();
    }

    /** The cited columns: a side with its entry's rule, a formula by its own definition. */
    @Test
    void aPeriodsColumnIsCitedWithItsRule() throws Exception {
        StoredCitation c = stored(MetricColumnsTest.growth(MetricColumnsTest.GROWTH));
        assertThat(c.cited(List.of("trimestre_ca_current", "trimestre_ecart"))).extracting(
            m -> m.column(), m -> m.unit(), m -> m.definition()).containsExactly(
            tuple("trimestre_ca_current", "EUR", TO_DATE + ": ca over the current window"),
            tuple("trimestre_ecart", "EUR", "formula(trimestre_ca_current - trimestre_ca_previous), by famille; "
                + TO_DATE));
    }

    @Test
    void aCitationWithoutPeriodsHasNone() {
        StoredCitation citation = StoredCitation.parse("m", "{\"title\":\"T\",\"measures\":[]}");
        assertThat(citation.periods()).isEmpty();
        assertThat(citation.periodsColumns()).isEmpty();
        assertThat(citation.unfolded("trimestre_ecart")).isNull();
    }
}
