package io.lumnik.hub.entity;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** #2300: an Entity declares formulas over the columns its row holds — what the manifest alone can say. */
class EntityManifestFormulaTest {

    private static String yaml(String formulas) {
        return """
            kind: Entity
            name: Client
            match: [client]
            scopes: [credit]
            sources:
              - table: t_clients
                map: { client: client, remise: remise }
            joins:
              - metric: ca_par_client
                on: { client: client }
                map: { ca: ca, avoirs: avoirs }
              - metric: paye_par_client
                on: { client: client }
                map: { encaisse: encaisse }
            formulas:
            """ + formulas;
    }

    private static EntityManifest parse(String formulas) {
        return new EntityManifestParser().parse(yaml(formulas));
    }

    private static EntityManifest parseTaux(String name, String formula) {
        return parse("  " + name + ": { formula: \"" + formula + "\", unit: \"%\" }\n");
    }

    @Test
    void aFormulaIsReadInDeclaredOrder() {
        EntityManifest m = parse("""
              b: { formula: "ca - avoirs", unit: EUR }
              a: { formula: "ca + avoirs", unit: EUR }
            """);
        assertThat(m.formulaColumns()).containsExactly("b", "a");
        assertThat(m.viewColumns()).containsExactly("client", "remise", "ca", "avoirs", "encaisse", "b", "a");
        assertThat(m.canonicalColumns()).doesNotContain("a", "b");
        assertThat(m.formulaOf("b")).contains(new EntityManifest.Formula("ca - avoirs", "EUR"));
        assertThat(m.formulaOf("ca")).isEmpty();
    }

    @Test
    void aFormulaReadsRowColumnsOtherFormulasAndJoinedMeasures() {
        EntityManifest m = parse("""
              taux: { formula: "round(encaisse / (ca - avoirs) * 100, 1)", unit: "%" }
              net: { formula: "ca - avoirs", unit: EUR }
              pct: { formula: "net / ca", unit: "%" }
            """);
        assertThat(m.formulas()).containsOnlyKeys("taux", "net", "pct");
        assertThat(m.withFormulaOperands(List.of("pct", "client")))
            .containsExactly("pct", "client", "net", "ca", "avoirs");
    }

    @Test
    void anUnknownOperandIsRefused() {
        assertThatThrownBy(() -> parseTaux("taux", "x / ca")).isInstanceOf(IllegalArgumentException.class)
            .hasMessage("formulas.taux.formula: 'x' is not a column of the entity");
    }

    @Test
    void aCycleIsRefusedNamingIt() {
        assertThatThrownBy(() -> parse("""
              a: { formula: "b + 1", unit: EUR }
              b: { formula: "a + 1", unit: EUR }
            """)).hasMessage("formulas.a.formula: the formulas form a cycle: a -> b -> a");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "NULL", textBlock = """
        NULL  | formulas.taux.formula is required
        ''    | formulas.taux.formula must not be blank
        '   ' | formulas.taux.formula must not be blank
        ' x ' | formulas.taux.formula must not start or end with spaces
        """)
    void aBadFormulaTextIsRefusedByItsOwnRule(String bad, String message) {
        String q = bad == null ? "null" : "\"" + bad + "\"";
        assertThatThrownBy(() -> parse("  taux: { formula: " + q + ", unit: \"%\" }\n")).hasMessage(message);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "NULL", textBlock = """
        NULL  | formulas.taux.unit is required for this measure, e.g. EUR, kg or %
        ''    | formulas.taux.unit must not be blank
        '   ' | formulas.taux.unit must not be blank
        ' x ' | formulas.taux.unit must not start or end with spaces
        """)
    void aBadUnitIsRefused(String bad, String message) {
        String q = bad == null ? "null" : "\"" + bad + "\"";
        assertThatThrownBy(() -> parse("  taux: { formula: ca, unit: " + q + " }\n")).hasMessage(message);
    }

    @Test
    void aMissingUnitSaysSo() {
        assertThatThrownBy(() -> parse("  taux: { formula: ca }\n"))
            .hasMessage("formulas.taux.unit is required for this measure, e.g. EUR, kg or %");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        ''    | formulas: a formula's name must not be blank
        '   ' | formulas: a formula's name must not be blank
        _x    | formulas._x: a name starting with _ is the hub's
        _ord  | formulas._ord: a name starting with _ is the hub's
        ' x ' | formulas. x : a name is a letter, then letters, digits or _ (at most 63)
        x y   | formulas.x y: a name is a letter, then letters, digits or _ (at most 63)
        1x    | formulas.1x: a name is a letter, then letters, digits or _ (at most 63)
        """)
    void aBadNameIsRefusedByItsOwnRule(String bad, String message) {
        assertThatThrownBy(() -> parse("  \"" + bad + "\": { formula: ca, unit: EUR }\n")).hasMessage(message);
    }

    @Test
    void aNameTakenInAnyCaseIsRefused() {
        assertThatThrownBy(() -> parseTaux("Remise", "ca")).hasMessageStartingWith("formulas.Remise");
        assertThatThrownBy(() -> parseTaux("CA", "avoirs")).hasMessageStartingWith("formulas.CA");
        assertThatThrownBy(() -> parseTaux("Encaisse", "ca")).hasMessageStartingWith("formulas.Encaisse");
        assertThatThrownBy(() -> parseTaux("CLIENT", "ca")).hasMessageContaining("match column");
        assertThatThrownBy(() -> parse("""
              x: { formula: ca, unit: EUR }
              X: { formula: ca, unit: EUR }
            """)).hasMessageStartingWith("formulas.X");
        assertThatThrownBy(() -> parseTaux("_ca_par_client_generation", "ca"))
            .hasMessageStartingWith("formulas._ca_par_client_generation");
        assertThatThrownBy(() -> parseTaux("_conflicts", "ca")).hasMessageStartingWith("formulas._conflicts");
    }

    @Test
    void anUnknownKeyInAFormulaIsRefused() {
        String text = yaml("  taux: { formula: ca, unti: \"%\" }\n");
        assertThat(new EntityManifestParser().unknownKeys(text)).containsExactly("formulas.taux.unti");
        assertThatThrownBy(() -> new EntityManifestParser().parse(text)).hasMessageContaining("formulas.taux.unti");
    }

    /**
     * A malformed {@code formulas} is refused by its shape, at its path: never the reader's own failure, which names the
     * hub's classes and quotes the value it could not read.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', textBlock = """
        formulas: [ { formula: 'ca + avoirs', unit: EUR } ]       | formulas must map each name to { formula, unit } | ca + avoirs
        formulas: 'round(ca + avoirs, 1)'                         | formulas must map each name to { formula, unit } | round(ca + avoirs, 1)
        formulas: { taux: 'round(ca + avoirs, 1)' }               | formulas.taux must be { formula, unit }          | round(ca + avoirs, 1)
        formulas: { taux: [ 'ca + avoirs', EUR ] }                | formulas.taux must be { formula, unit }          | ca + avoirs
        formulas: { taux: { formula: [ 'ca + avoirs' ], unit: EUR } }   | formulas.taux.formula must be a text     | ca + avoirs
        formulas: { taux: { formula: { x: 'ca + avoirs' }, unit: EUR } } | formulas.taux.formula must be a text    | ca + avoirs
        formulas: { taux: { formula: ca, unit: [ KEUR ] } }       | formulas.taux.unit must be a single text         | KEUR
        formulas: { taux: { formula: ca, unit: { a: KEUR } } }    | formulas.taux.unit must be a single text         | KEUR
        """)
    void aMalformedFormulasIsRefusedByItsShape(String formulas, String message, String value) {
        String text = yaml("").replace("formulas:\n", formulas + "\n");
        assertThatThrownBy(() -> new EntityManifestParser().parse(text)).isInstanceOf(IllegalArgumentException.class)
            .hasMessage(message)
            .message().doesNotContain(value).doesNotContain("io.lumnik").doesNotContain("EntityManifest");
    }

    @Test
    void aFormulaIsNotAnAggregate() {
        assertThatThrownBy(() -> parseTaux("taux", "sum(ca)")).isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("formulas.taux.formula: ");
    }

    /** As a metric's measures: a bound on what one manifest asks the hub to expand and the view to carry. */
    @Test
    void atMostSixteenFormulas() {
        StringBuilder sixteen = new StringBuilder();
        for (int i = 1; i <= 16; i++)
            sixteen.append("  f").append(i).append(": { formula: \"ca + ").append(i).append("\", unit: EUR }\n");
        assertThat(parse(sixteen.toString()).formulas()).hasSize(16);
        assertThatThrownBy(() -> parse(sixteen + "  f17: { formula: \"ca + 17\", unit: EUR }\n"))
            .isInstanceOf(IllegalArgumentException.class).hasMessage("formulas: at most 16 formulas, found 17");
    }
}
