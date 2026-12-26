package io.lumnik.hub.ask;

import static io.lumnik.hub.testsupport.EntityFormulaFixture.PAYMENTS;
import static io.lumnik.hub.testsupport.EntityFormulaFixture.SALES;
import static io.lumnik.hub.testsupport.EntityFormulaFixture.TAUX;
import static io.lumnik.hub.testsupport.EntityFormulaFixture.commercial;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.metric.EntityColumns;
import io.lumnik.hub.metric.MetricManifestParser;
import io.lumnik.hub.metric.MetricValidator;
import io.lumnik.hub.metric.StoredCitation;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * #2288: when an Entity's rows are a joined metric's groups, said for the guards — whatever the Entity matches on. #2300:
 * its formulas, as the card writes them.
 */
class EntitySchemaBuilderJoinedTest {

    private static final EntityManifest.MetricJoin BY_CUSTOMER = new EntityManifest.MetricJoin("open",
        Map.of("code", "code"), Map.of("total", "open_amount"));

    /** #2300: the commercial's two metrics, as their compilation cites them. */
    private static final Map<String, StoredCitation> CITATIONS = Map.of(
        SALES, new StoredCitation("Ventes", null, null, true, List.of(
            new StoredCitation.Measure("ca", "EUR", "sum(greatest(montant_ht, 0))",
                "sum(greatest(montant_ht, 0)), by commercial", List.of(), List.of(), null),
            new StoredCitation.Measure("avoirs", "EUR", "sum(-least(montant_ht, 0))",
                "sum(-least(montant_ht, 0)), by commercial", List.of(), List.of(), null)), List.of(), List.of(),
            List.of(), List.of(), List.of()),
        PAYMENTS, new StoredCitation("Encaissé", null, null, true, List.of(
            new StoredCitation.Measure("encaisse", "EUR", "sum(montant)", "sum(montant), by commercial", List.of(),
                List.of(), null)), List.of(), List.of(), List.of(), List.of(), List.of()));

    private static EntityManifest entity(List<String> match) {
        return new EntityManifest("Entity", "Customer", null, match,
            List.of(new EntityManifest.Source("t_customers", Map.of("code", "code"))), List.of("desk"), null, Map.of(),
            null, List.of(), null, List.of(), List.of(BY_CUSTOMER));
    }

    @Test
    void rowsMatchedOnTheJoinsKeyAreItsGroups() {
        assertThat(EntitySchemaBuilder.rowPerGroup(entity(List.of("code")), BY_CUSTOMER)).isTrue();
        assertThat(EntitySchemaBuilder.rowPerGroup(entity(List.of("code", "site")), BY_CUSTOMER)).isFalse();
    }

    /** A resolution: Entity matches on nothing declared: its rows are never said to be the groups, and nothing throws. */
    @Test
    void anEntityWithoutAMatchIsNotOneRowPerGroup() {
        assertThat(EntitySchemaBuilder.rowPerGroup(entity(null), BY_CUSTOMER)).isFalse();
    }

    /**
     * #2300: a formula is on the card as the figure its Entity declares: as written, its unit right after it, then each
     * column it reads unfolded down to the metrics — computed on each row, never added nor averaged over rows — and
     * where it comes from: every metric it is composed from, transitively. Computed on each row, not the row's own: an
     * operand joined from a metric may be its group's figure, the same on each of its rows.
     */
    @Test
    void aFormulaIsADeclaredFigureOnTheCard() {
        List<SchemaCard.Column> cols = new ArrayList<>();
        List<SchemaCard.Composed> composed = EntitySchemaBuilder.formulaColumns(
            new EntityManifestParser().parse(commercial(TAUX)), CITATIONS, Map.of(), cols);

        String words = "formula(round((encaisse / (ca - avoirs)) * 100, 1)) (%); "
            + "encaisse ← ef_encaisse: sum(montant), by commercial; "
            + "ca ← ef_ventes: sum(greatest(montant_ht, 0)), by commercial; "
            + "avoirs ← ef_ventes: sum(-least(montant_ht, 0)), by commercial";
        assertThat(cols).singleElement().satisfies(taux -> {
            assertThat(taux.name()).isEqualTo("taux_encaisse");
            assertThat(taux.pgType()).isEqualTo("numeric");
            assertThat(taux.description()).isEqualTo("a figure declared on EfCommercial: " + words
                + " — computed on each row from the columns it names; never added or averaged over rows");
        });
        assertThat(composed).containsExactly(new SchemaCard.Composed("taux_encaisse", words, List.of(PAYMENTS, SALES),
            "round(encaisse / (ca - avoirs) * 100, 1)"));
    }

    /**
     * #2300: a metric this tenant reads no definition of leaves its joined columns off the card: a formula over one of
     * them is off it too, and one over the others stays.
     */
    @Test
    void aFormulaOverAMetricOffTheCardIsOffItToo() {
        EntityManifest m = new EntityManifestParser().parse(
            commercial(TAUX + "  net: { formula: \"ca - avoirs\", unit: EUR }\n"));
        List<SchemaCard.Column> cols = new ArrayList<>();
        List<SchemaCard.Composed> composed = EntitySchemaBuilder.formulaColumns(m, Map.of(SALES, CITATIONS.get(SALES)),
            Map.of("net", "numeric(18,4)"), cols);

        assertThat(composed).extracting(SchemaCard.Composed::column).containsExactly("net");
        assertThat(cols).extracting(SchemaCard.Column::name, SchemaCard.Column::pgType)
            .containsExactly(tuple("net", "numeric(18,4)"));
    }

    /**
     * #2304: a joined side of a window is its measure over the window, a total of the same rows: its card words are its
     * measure's, as a metric's own side is read ({@link TotalForRowsGuard}); every other column of the window is read as
     * any joined column is.
     */
    @Test
    void aJoinedSideIsReadByItsMeasuresWords() {
        StoredCitation growth = StoredCitation.of(MetricValidator.validate(MetricManifestParser.INSTANCE.parse("""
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
                trimestre: { on: date_piece, period: quarter, compare: to_date, measures: [ca] }
            """), new EntityColumns("ligne", Set.of("ventes"),
            Map.of("famille", "text", "montant_ht", "numeric", "date_piece", "date"), Map.of(), Set.of(), "Europe/Paris")));
        EntityManifest m = new EntityManifestParser().parse("""
            kind: Entity
            name: Famille
            match: [famille]
            scopes: [ventes]
            sources:
              - table: t_familles
                map: { famille: famille }
            joins:
              - metric: croissance
                on: { famille: famille }
                map: { trimestre_ca_current: t_now, trimestre_days: t_days }
            """);
        List<SchemaCard.Joined> joined = EntitySchemaBuilder.joinedColumns(m, Map.of("croissance", growth), Map.of(),
            new ArrayList<>());
        assertThat(joined).extracting(SchemaCard.Joined::column, SchemaCard.Joined::words).containsExactly(
            tuple("t_now", "sum(greatest(montant_ht, 0)) (EUR)"),
            tuple("t_days", "over date_piece, the quarter to date against the previous quarter to the same day "
                + "(Europe/Paris): the complete days in the current window (days)"));
        assertThat(joined.get(1).words()).doesNotStartWith("sum(").contains("complete days");
    }
}
