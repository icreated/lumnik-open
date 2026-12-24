package io.lumnik.hub.entity;

import io.lumnik.common.unit.Vocabulary;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;

import static io.lumnik.hub.testsupport.TestUnits.DEPOT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * #2480: a source says the unit of what it maps, and the view converts it into the column's unit before fusion. What
 * the manifest alone can judge is refused by the parse; whether a unit converts into its column's is judged at apply in
 * the owner's units (#2540, {@code judged} below); whether the source column is a number is the apply's too.
 */
class EntitySourceUnitsParserTest {

    /** One source of an Item, its {@code units:} as given. */
    private static String item(String units) {
        return """
            kind: Entity
            name: Item
            match: [sku]
            columns:
              weight: { unit: kg }
              temperature: { unit: °C }
              price: { unit: EUR }
              stock: { unit: lots }
              chlorine: { unit: "{chlorine_unit}" }
            sources:
              - table: t_us
                map: { sku: sku, weight_lb: weight, temp_f: temperature, u: temp_unit, amount: price, n: stock,
                       label: label, chl: chlorine, chl_u: chlorine_unit }
                units: %s
            """.formatted(units);
    }

    private static EntityManifest parse(String units) {
        return new EntityManifestParser().parse(item(units));
    }

    /** As an apply judges it: parsed, then its units judged in {@code vocabulary}. */
    private static EntityManifest judged(String units, Vocabulary vocabulary) {
        EntityManifest m = parse(units);
        SourceUnits.requireConvertible(m, vocabulary);
        return m;
    }

    private static EntityManifest judged(String units) {
        return judged(units, Vocabulary.CATALOGUE);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
        "{ weight: lb }",
        "{ weight: kg }",
        "{ weight: lbs }",
        "{ temperature: °F }",
        "{ temperature: \"{temp_unit}\" }",
        "{ stock: lots }",
        "{ price: € }",
        "{ weight: t, temperature: K }",
    })
    void aSourceDeclaresTheUnitOfWhatItMaps(String units) {
        assertThat(judged(units).sources().getFirst().units()).isNotEmpty();
    }

    @Test
    void noUnitsIsTheUnitOfTheColumn() {
        assertThat(new EntityManifestParser().parse(item("{ weight: kg }").replace("    units: { weight: kg }\n", ""))
            .sources().getFirst().units()).isEqualTo(Map.of());
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
        '{ weight: L }'                     | source 't_us', units.weight: L is a volume and kg a mass: one cannot become the other
        '{ price: USD }'                    | source 't_us', units.price: USD and EUR are two currencies, and the hub never converts one: read the amount your source already converted, or keep each currency apart
        '{ weight: gal }'                   | source 't_us', units.weight: gal reads several ways (US gal or UK gal): write one of them
        '{ weight: Lb }'                    | source 't_us', units.weight: Lb is not a unit the hub knows; did you mean lb?
        '{ stock: u }'                      | source 't_us', units.stock: the hub does not convert u into lots
        '{ weight: lots }'                  | source 't_us', units.weight: the hub does not convert lots into kg
        '{ label: kg }'                     | source 't_us', units.label: columns.label declares no unit to convert into
        '{ chlorine: mg/L }'                | source 't_us', units.chlorine: columns.chlorine reads its unit from each row; a column converts into one unit
        '{ stock: "{temp_unit}" }'          | source 't_us', units.stock: lots is not a unit the hub knows; a unit read per row converts only into one it knows
        '{ nothing: kg }'                   | source 't_us', units.nothing: a column this source does not map
        '{ sku: kg }'                       | source 't_us', units.sku: a key is compared as written, never converted
        '{ weight: 12 }'                    | source 't_us', units.weight: the hub does not convert 12 into kg
        '{ temperature: "{nope}" }'         | source 't_us', units.temperature: reads its unit from 'nope', a column this source does not map
        '{ temperature: "{temperature}" }'  | source 't_us', units.temperature: reads its unit from itself
        '{ weight: "  " }'                  | source 't_us', units.weight is blank
        '{ weight: " lb" }'                 | source 't_us', units.weight has leading or trailing spaces
        """)
    void whatCannotConvertIsRefused(String units, String message) {
        assertThatThrownBy(() -> judged(units)).isInstanceOf(IllegalArgumentException.class).hasMessage(message);
    }

    /** #2540: the parse judges no meaning — a stored definition read again never needs its owner's units. */
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"{ weight: L }", "{ price: USD }", "{ weight: tonneau }", "{ stock: \"{temp_unit}\" }"})
    void theParseJudgesNoMeaning(String units) {
        assertThat(parse(units).sources().getFirst().units()).isNotEmpty();
    }

    /**
     * #2540: a unit a rebuild no longer reads — its owner's units unreadable by this hub — converts into none: NULL, never
     * the value as it was written. In its vocabulary it converts.
     */
    @Test
    void aUnitNoLongerReadConvertsIntoNone() {
        EntityManifest m = parse("{ weight: sac }");
        EntityManifest.Source s = m.sources().getFirst();
        assertThat(SourceUnits.converted(Vocabulary.CATALOGUE, m, s, "weight", "x", "")).isEqualTo("NULL::numeric");
        assertThat(SourceUnits.converted(DEPOT, m, s, "weight", "x", "")).isEqualTo("trim_scale((x)::numeric * 25)");
        EntityManifest same = parse("{ weight: kg }");   // the column's own unit: nothing to convert
        assertThat(SourceUnits.converted(Vocabulary.CATALOGUE, same, same.sources().getFirst(), "weight", "x", ""))
            .isEqualTo("x");
    }

    /** #2540: an owner's unit converts as the catalogue's do, in its own vocabulary — outside it, the hub knows it not. */
    @Test
    void anOwnersUnitConvertsInItsVocabulary() {
        assertThat(judged("{ weight: sacs }", DEPOT).sources().getFirst().units()).containsEntry("weight", "sacs");
        assertThatThrownBy(() -> judged("{ weight: sac }")).isInstanceOf(SourceUnitRefusedException.class)
            .hasMessage("source 't_us', units.weight: the hub does not convert sac into kg");
        assertThatThrownBy(() -> judged("{ temperature: sac }", DEPOT)).isInstanceOf(SourceUnitRefusedException.class)
            .hasMessage("source 't_us', units.temperature: sac is a mass and °C a temperature: one cannot become the other");
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
        'lb'               | sources[0].units must map each column to its unit
        '[lb]'             | sources[0].units must map each column to its unit
        '{ weight: [lb] }' | sources[0].units.weight must be a text
        '{ weight: true }' | sources[0].units.weight must be a text
        '{ weight: 1.5 }'  | sources[0].units.weight must be a text
        """)
    void unitsOfAnotherShapeAreRefused(String units, String message) {
        assertThatThrownBy(() -> parse(units)).isInstanceOf(IllegalArgumentException.class).hasMessage(message);
    }

    /** #2490: a unit that differs from a known one by its spaces only is refused saying so. */
    @Test
    void aUnitDifferingBySpacesOnlyIsRefusedSayingSo() {
        assertThatThrownBy(() -> judged("{ stock: \"US\u00a0gal\" }")).isInstanceOf(IllegalArgumentException.class)
            .hasMessage("source 't_us', units.stock: US\u00a0gal is not a unit the hub knows; did you mean US gal "
                + "(mind the spaces)?");
    }

    /** #2488: a unit YAML reads as a number is read as its text, as {@code columns.<c>.unit} is — 1, a ratio's own. */
    @Test
    void aUnitWrittenAsANumberIsReadAsItsText() {
        String yaml = item("{ share: 1 }").replace("  stock: { unit: lots }\n", "  stock: { unit: lots }\n  share: { unit: 1 }\n")
            .replace("n: stock,", "n: stock, pct: share,");
        assertThat(new EntityManifestParser().parse(yaml).sources().getFirst().units()).containsEntry("share", "1");
    }

    /** #2488: a span's row column is a key, compared bare with its readings' column: never converted. */
    @Test
    void aSpansRowColumnIsAKey() {
        assertThatThrownBy(() -> new EntityManifestParser().parse("""
            kind: Entity
            name: ColdLot
            match: [lot]
            columns:
              asset: { unit: kg }
            sources:
              - table: t_lots
                map: { lot: lot, asset: asset, loaded_at: loaded_at, unloaded_at: unloaded_at, max_c: max_c }
                units: { asset: lb }
            spans:
              exposed:
                readings: t_room_temp
                on: { asset: asset }
                at: measured_at
                at_most: 15m
                from: loaded_at
                to: unloaded_at
                when: "temperature_c>{max_c}"
            """)).isInstanceOf(IllegalArgumentException.class)
            .hasMessage("source 't_lots', units.asset: a key is compared as written, never converted");
    }
}
