package io.lumnik.hub.process;

import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.view.ViewFilter;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** #2287: what a row Process's baseline was taken under — its table and its condition, normalised by column kind. */
class RowWatchFingerprintTest {

    private static final SchemaCard.Table ORDERS = new SchemaCard.Table("connector.v_commande", "Orders", List.of(
        new SchemaCard.Column("statut", "text", "Status"),
        new SchemaCard.Column("code", "text", "Code"),
        new SchemaCard.Column("total_echu", "numeric", "Overdue")));

    private static String of(String table, String... when) {
        return RowWatchFingerprint.of(table, Stream.of(when).map(ViewFilter::parseProcessCondition).toList(), ORDERS);
    }

    @Test
    void anIdenticalApplyIsTheSameFingerprint() {
        assertThat(of("connector.v_commande", "statut=ACCEPTEE", "total_echu>15000"))
            .isEqualTo(of("connector.v_commande", "statut=ACCEPTEE", "total_echu>15000"));
    }

    @Test
    void fifteenAndFifteenPointZeroOnANumberColumnAreTheSame() {
        assertThat(of("connector.v_commande", "total_echu=15000.0")).isEqualTo(of("connector.v_commande", "total_echu=15000"));
        assertThat(of("connector.v_commande", "total_echu>15000.00")).isEqualTo(of("connector.v_commande", "total_echu>15000"));
    }

    @Test
    void fifteenAndFifteenPointZeroOnATextEqualityDiffer() {
        assertThat(of("connector.v_commande", "code=15.0")).isNotEqualTo(of("connector.v_commande", "code=15"));
    }

    @Test
    void conditionsInAnotherOrderAreTheSame() {
        assertThat(of("connector.v_commande", "total_echu>15000", "statut=ACCEPTEE"))
            .isEqualTo(of("connector.v_commande", "statut=ACCEPTEE", "total_echu>15000"));
    }

    @Test
    void aChangedOperatorOrValueDiffers() {
        String base = of("connector.v_commande", "total_echu>15000");
        assertThat(of("connector.v_commande", "total_echu>=15000")).isNotEqualTo(base);
        assertThat(of("connector.v_commande", "total_echu>20000")).isNotEqualTo(base);
    }

    @Test
    void anotherTableDiffers() {
        assertThat(of("connector.t_commandes", "statut=ACCEPTEE")).isNotEqualTo(of("connector.v_commande", "statut=ACCEPTEE"));
    }

    @Test
    void aWhenProcessKeepsItsText() {
        assertThat(of("connector.v_commande", "total_echu>15000.0", "statut=ACCEPTEE"))
            .isEqualTo("{\"table\":\"connector.v_commande\",\"condition\":[\"statut = ACCEPTEE\",\"total_echu > 15000\"]}");
    }

    // ── #2301: a table of bands ─

    private static final SchemaCard.Table COMMERCIALS = new SchemaCard.Table("connector.v_scenariocommerciala", "Sales",
        Stream.of("ca", "taux_marge", "taux_avoirs", "taux_encaisse")
            .map(c -> new SchemaCard.Column(c, "numeric", c)).toList());

    private static final List<String> PALIER_2 = List.of("ca>=120000", "taux_marge>=25", "taux_avoirs<=3", "taux_encaisse>=90");
    private static final List<String> PALIER_1 = List.of("ca>=80000", "taux_marge>=22", "taux_avoirs<=5", "taux_encaisse>=70");

    private static String table(List<String> names, List<List<String>> bands) {
        return table(names, bands, "hors-palier");
    }

    private static String table(List<String> names, List<List<String>> bands, String otherwise) {
        return RowWatchFingerprint.of("connector.v_scenariocommerciala", names,
            bands.stream().map(lines -> lines.stream().map(ViewFilter::parseProcessCondition).toList()).toList(),
            otherwise, COMMERCIALS);
    }

    @Test
    void aTableNamesItsBandsInOrder() {
        assertThat(table(List.of("palier-2", "palier-1"), List.of(PALIER_2, PALIER_1))).isEqualTo(
            "{\"table\":\"connector.v_scenariocommerciala\",\"bands\":["
                + "{\"name\":\"palier-2\",\"condition\":[\"ca >= 120000\",\"taux_avoirs <= 3\",\"taux_encaisse >= 90\","
                + "\"taux_marge >= 25\"]},"
                + "{\"name\":\"palier-1\",\"condition\":[\"ca >= 80000\",\"taux_avoirs <= 5\",\"taux_encaisse >= 70\","
                + "\"taux_marge >= 22\"]}],\"default\":\"hors-palier\"}");
    }

    /** The default's name is a state's (#2301 PR 2, Ruling 4): renaming it is a new baseline, as a band's is. */
    @Test
    void aTableFingerprintNamesItsDefault() {
        List<String> names = List.of("palier-2", "palier-1");
        List<List<String>> bands = List.of(PALIER_2, PALIER_1);
        assertThat(table(names, bands, "aucun")).isNotEqualTo(table(names, bands, "hors-palier"));
    }

    @Test
    void reorderingTheBandsChangesIt() {
        assertThat(table(List.of("palier-1", "palier-2"), List.of(PALIER_1, PALIER_2)))
            .isNotEqualTo(table(List.of("palier-2", "palier-1"), List.of(PALIER_2, PALIER_1)));
    }

    @Test
    void renamingABandChangesIt_reorderingItsLinesDoesNot() {
        String base = table(List.of("palier-2", "palier-1"), List.of(PALIER_2, PALIER_1));
        assertThat(table(List.of("haut", "palier-1"), List.of(PALIER_2, PALIER_1))).isNotEqualTo(base);
        assertThat(table(List.of("palier-2", "palier-1"), List.of(PALIER_2.reversed(), PALIER_1))).isEqualTo(base);
    }

    /** #2435: adding or removing a hold reads the subjects anew; no hold is the fingerprint it always was. */
    @Test
    void aHoldChangesTheFingerprintItsAbsenceDoesNot() {
        List<ViewFilter> when = List.of(ViewFilter.parseProcessCondition("total_echu>15000"));
        String plain = RowWatchFingerprint.of("connector.v_commande", when, ORDERS);
        assertThat(RowWatchFingerprint.of("connector.v_commande", when, ORDERS, false)).isEqualTo(plain);
        assertThat(RowWatchFingerprint.of("connector.v_commande", when, ORDERS, true)).isNotEqualTo(plain);
    }
}
