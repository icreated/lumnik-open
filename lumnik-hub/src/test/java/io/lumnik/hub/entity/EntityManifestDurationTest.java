package io.lumnik.hub.entity;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * #2399: an Entity declares closed durations between two dates its row holds, in a metric's words — what the manifest
 * alone can say. Whether both columns are dates is the apply's to answer, against the real columns.
 */
class EntityManifestDurationTest {

    private static String yaml(String durations) {
        return """
            kind: Entity
            name: Ligne
            match: [ligne]
            scopes: [achats]
            sources:
              - table: t_lignes
                map: { ligne: ligne, commande_le: commande_le, recu_le: recu_le, qte: qte }
            joins:
              - table: t_receptions
                from: ligne
                to: ligne
                map: { controle_le: controle_le }
              - metric: delais
                on: { ligne: ligne }
                map: { moyen: moyen }
            formulas:
              double: { formula: "qte * 2", unit: u }
            durations:
            """ + durations;
    }

    private static EntityManifest parse(String durations) {
        return new EntityManifestParser().parse(yaml(durations));
    }

    private static void refused(String durations, String message) {
        assertThatThrownBy(() -> parse(durations)).isInstanceOf(IllegalArgumentException.class).hasMessage(message);
    }

    @Test
    void aDurationIsAColumnOfTheViewAfterTheFormulas() {
        EntityManifest m = parse("""
              delai: { from: commande_le, to: recu_le }
              controle: { from: recu_le, to: controle_le }
            """);
        assertThat(m.durationColumns()).containsExactly("delai", "controle");
        assertThat(m.durations().get("delai")).isEqualTo(new EntityManifest.Duration("commande_le", "recu_le"));
        assertThat(m.viewColumns()).containsExactly("ligne", "commande_le", "recu_le", "qte", "controle_le", "moyen",
            "double", "delai", "controle");
        assertThat(m.computedColumns()).containsExactly("moyen", "double", "delai", "controle");
        assertThat(m.canonicalColumns()).doesNotContain("delai", "controle");
        assertThat(m.formulaOf("delai")).as("a duration is not a formula").isEmpty();
    }

    @Test
    void anEntityWithoutDurationsHasNone() {
        EntityManifest m = new EntityManifestParser().parse(yaml("").replace("durations:\n", ""));
        assertThat(m.durations()).isEmpty();
        assertThat(m.durationColumns()).isEmpty();
    }

    @Test
    void aDurationMayBeLabelledAndDescribedAsAnyColumnOfTheView() {
        EntityManifest m = new EntityManifestParser().parse(yaml("  delai: { from: commande_le, to: recu_le }\n")
            + "columns:\n  delai: { label: Délai de livraison, description: jours entre la commande et la réception }\n");
        assertThat(m.columns().get("delai").label()).isEqualTo("Délai de livraison");
    }

    @Test
    void anUnknownColumnIsRefusedNamingTheDurationAndTheField() {
        refused("  delai: { from: commande, to: recu_le }\n", "durations.delai.from: 'commande' is not a column of the entity");
        refused("  delai: { from: commande_le, to: recu }\n", "durations.delai.to: 'recu' is not a column of the entity");
    }

    /** A duration reads two dates the row holds: never a figure the view computes, which is no date. */
    @Test
    void aComputedColumnIsRefused() {
        refused("  delai: { from: commande_le, to: double }\n",
            "durations.delai.to: 'double' is computed by the entity; a duration reads two dates the row holds");
        refused("  delai: { from: moyen, to: recu_le }\n",
            "durations.delai.from: 'moyen' is computed by the entity; a duration reads two dates the row holds");
        refused("""
              a: { from: commande_le, to: recu_le }
              b: { from: commande_le, to: a }
            """, "durations.b.to: 'a' is computed by the entity; a duration reads two dates the row holds");
    }

    @Test
    void fromEqualToToIsRefused() {
        refused("  delai: { from: recu_le, to: recu_le }\n", "durations.delai: from and to are the same column");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "NULL", textBlock = """
        NULL  | durations.delai.from is required
        ''    | durations.delai.from must not be blank
        '   ' | durations.delai.from must not be blank
        ' x ' | durations.delai.from must not start or end with spaces
        a-b   | durations.delai.from is not a column name (letters, digits and _)
        """)
    void aBadFromIsRefusedByItsOwnRule(String bad, String message) {
        String q = bad == null ? "null" : "\"" + bad + "\"";
        refused("  delai: { from: " + q + ", to: recu_le }\n", message);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "NULL", textBlock = """
        NULL  | durations.delai.to is required
        ''    | durations.delai.to must not be blank
        '   ' | durations.delai.to must not be blank
        ' x ' | durations.delai.to must not start or end with spaces
        """)
    void aBadToIsRefusedByItsOwnRule(String bad, String message) {
        String q = bad == null ? "null" : "\"" + bad + "\"";
        refused("  delai: { from: commande_le, to: " + q + " }\n", message);
    }

    @Test
    void aMissingFieldSaysSo() {
        refused("  delai: { from: commande_le }\n", "durations.delai.to is required");
        refused("  delai: { to: recu_le }\n", "durations.delai.from is required");
        refused("  delai:\n", "durations.delai is required to carry from and to");
    }

    /** A metric's name rule, so the same block reads in both. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        ''    | durations: '' is not a duration name (lower-case letters, digits and _, start with a letter, at most 63 characters)
        '   ' | durations: '   ' is not a duration name (lower-case letters, digits and _, start with a letter, at most 63 characters)
        ' x ' | durations: ' x ' is not a duration name (lower-case letters, digits and _, start with a letter, at most 63 characters)
        Delai | durations: 'Delai' is not a duration name (lower-case letters, digits and _, start with a letter, at most 63 characters)
        _x    | durations: '_x' is not a duration name (lower-case letters, digits and _, start with a letter, at most 63 characters)
        1x    | durations: '1x' is not a duration name (lower-case letters, digits and _, start with a letter, at most 63 characters)
        """)
    void aBadNameIsRefusedByTheMetricsRule(String bad, String message) {
        refused("  \"" + bad + "\": { from: commande_le, to: recu_le }\n", message);
    }

    @Test
    void aNameTakenIsRefused() {
        refused("  qte: { from: commande_le, to: recu_le }\n",
            "durations.qte: 'qte' collides (case-insensitively) with another column of the entity");
        refused("  controle_le: { from: commande_le, to: recu_le }\n",
            "durations.controle_le: 'controle_le' collides (case-insensitively) with another column of the entity");
        refused("  moyen: { from: commande_le, to: recu_le }\n",
            "durations.moyen: 'moyen' collides (case-insensitively) with another column of the entity");
        refused("  double: { from: commande_le, to: recu_le }\n",
            "durations.double: 'double' collides (case-insensitively) with another column of the entity");
        refused("  ligne: { from: commande_le, to: recu_le }\n",
            "durations.ligne: 'ligne' is a match column — a duration cannot define identity");
    }

    @Test
    void aFormulaNamedInAnyCaseLikeADurationIsRefused() {
        assertThatThrownBy(() -> new EntityManifestParser().parse(yaml("  delai: { from: commande_le, to: recu_le }\n")
            .replace("double: {", "DELAI: {")))
            .hasMessage("durations.delai: 'delai' collides (case-insensitively) with another column of the entity");
    }

    /** {@code open: empty} is exactly an Entity's duration: a metric's closed duration pastes as is. */
    @Test
    void openEmptyIsAccepted() {
        String text = yaml("  delai: { from: commande_le, to: recu_le, open: empty }\n");
        assertThat(new EntityManifestParser().unknownKeys(text)).isEmpty();
        assertThat(new EntityManifestParser().parse(text).durations().get("delai"))
            .isEqualTo(new EntityManifest.Duration("commande_le", "recu_le"));
    }

    /** Any other {@code open} is a metric's: counting an open line to the sources' coverage needs a materialised result. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "NULL", textBlock = """
        coverage
        NULL
        ''
        '   '
        ' empty '
        EMPTY
        """)
    void anyOtherOpenIsAMetricsKey(String bad) {
        String q = bad == null ? "null" : "\"" + bad + "\"";
        refused("  delai: { from: commande_le, to: recu_le, open: " + q + " }\n",
            "durations.delai.open must be empty: an Entity's duration is empty while its to is empty; open: coverage "
                + "is a metric's, which counts an open line to the sources' coverage");
    }

    /** No coercion: a number or a boolean is no column name, as a metric refuses it. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        from: true, to: recu_le        | durations.delai.from must be a string
        from: 2026, to: recu_le        | durations.delai.from must be a string
        from: commande_le, to: 1.5     | durations.delai.to must be a string
        from: commande_le, to: recu_le, open: true | durations.delai.open must be a string
        """)
    void aScalarThatIsNoTextIsRefused(String fields, String message) {
        refused("  delai: { " + fields + " }\n", message);
    }

    @Test
    void anUnknownKeyIsRefused() {
        String text = yaml("  delai: { from: commande_le, to: recu_le, unit: days }\n");
        assertThat(new EntityManifestParser().unknownKeys(text)).containsExactly("durations.delai.unit");
        assertThatThrownBy(() -> new EntityManifestParser().parse(text))
            .hasMessage("durations.delai.unit is not a key of a duration (from, open, to)");
    }

    /** Never the reader's own failure, which names the hub's classes and quotes the value it could not read. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', textBlock = """
        durations: [ { from: commande_le, to: recu_le } ]        | durations must map each name to { from, to } | commande_le
        durations: 'commande_le'                                  | durations must map each name to { from, to } | commande_le
        durations: { delai: 'commande_le' }                       | durations.delai must be { from, to }         | commande_le
        durations: { delai: [ commande_le, recu_le ] }            | durations.delai must be { from, to }         | commande_le
        durations: { delai: { from: [ commande_le ], to: recu_le } } | durations.delai.from must be a string | commande_le
        durations: { delai: { from: commande_le, to: { a: recu_le } } } | durations.delai.to must be a string | recu_le
        """)
    void aMalformedDurationsIsRefusedByItsShape(String durations, String message, String value) {
        String text = yaml("").replace("durations:\n", durations + "\n");
        assertThatThrownBy(() -> new EntityManifestParser().parse(text)).isInstanceOf(IllegalArgumentException.class)
            .hasMessage(message)
            .message().doesNotContain(value).doesNotContain("io.lumnik").doesNotContain("EntityManifest");
    }

    @Test
    void atMostSixteenDurations() {
        StringBuilder sixteen = new StringBuilder();
        for (int i = 1; i <= 16; i++) sixteen.append("  d").append(i).append(": { from: commande_le, to: recu_le }\n");
        assertThat(parse(sixteen.toString()).durations()).hasSize(16);
        refused(sixteen + "  d17: { from: commande_le, to: recu_le }\n", "durations: at most 16 durations, found 17");
    }

    @Test
    void theHonoredSurfaceNamesADurationsKeys() {
        assertThat(EntityManifestParser.honoredSurface()).contains("durations.<name> {from, open, to}");
    }
}
