package io.lumnik.hub.unit;

import io.lumnik.common.unit.Dimension;
import io.lumnik.common.unit.Lookup;
import io.lumnik.common.unit.UnitCatalogue;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

/** kind: Units (#2522): the shapes read, and those refused, each by its path and never by the value refused. */
class UnitsManifestParserTest {

    private static String units(String display) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Units
            metadata:
              name: us-office
            spec:
              display:
            """ + display;
    }

    @Test
    void aDisplayReadsItsLocaleSystemAndUnitPerDimension() {
        UnitsManifest m = UnitsManifestParser.INSTANCE.parse(units("""
                locale: en-US
                system: us
                length: mi
                mass: lb
                temperature: °F
            """));
        assertThat(m.name()).isEqualTo("us-office");
        assertThat(m.display().locale()).isEqualTo("en-US");
        assertThat(m.display().system()).isEqualTo(UnitSystem.US);
        assertThat(m.display().units()).containsOnlyKeys(Dimension.LENGTH, Dimension.MASS, Dimension.TEMPERATURE);
        assertThat(m.display().units().get(Dimension.MASS).symbol()).isEqualTo("lb");
    }

    /**
     * Each part is optional, and reads as today's when left out: fr-FR, and no system — every figure in the unit it is
     * stored in. No system is not metric: metric is a choice, which converts (#2527 review).
     */
    @Test
    void whatIsLeftOutIsTodays() {
        UnitsManifest m = UnitsManifestParser.INSTANCE.parse(units("    locale: en-US\n"));
        assertThat(m.display().system()).isNull();
        assertThat(m.display().units()).isEmpty();
        UnitsManifest l = UnitsManifestParser.INSTANCE.parse(units("    length: km\n"));
        assertThat(l.display().locale()).isEqualTo("fr-FR");
        assertThat(l.display().system()).isNull();
        assertThat(l.display().units()).containsOnlyKeys(Dimension.LENGTH);
        assertThat(UnitsManifestParser.INSTANCE.parse(units("    system: metric\n")).display().system())
            .isEqualTo(UnitSystem.METRIC);
    }

    /** A tag the JDK reads as a locale it writes numbers for is kept as it writes it: case, a legacy code. */
    @ParameterizedTest
    @CsvSource({"en-us, en-US", "FR-fr, fr-FR", "iw-IL, he-IL", "zh-Hans-CN, zh-Hans-CN"})
    void aLocaleIsKeptAsTheJdkWritesIt(String written, String kept) {
        assertThat(UnitsManifestParser.INSTANCE.parse(units("    locale: " + written + "\n")).display().locale())
            .isEqualTo(kept);
    }

    /** An alias the catalogue knows is written as the catalogue writes it. */
    @Test
    void anAliasIsTheCataloguesUnit() {
        UnitsManifest m = UnitsManifestParser.INSTANCE.parse(units("    temperature: degF\n    volume: m3\n"));
        assertThat(m.display().units().get(Dimension.TEMPERATURE).symbol()).isEqualTo("°F");
        assertThat(m.display().units().get(Dimension.VOLUME).symbol()).isEqualTo("m³");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', textBlock = """
        "    locale: fr_FR\\n"         | spec.display.locale must be a language tag the hub writes numbers for, such as fr-FR or en-US
        "    locale: zz-ZZ\\n"         | spec.display.locale must be a language tag the hub writes numbers for, such as fr-FR or en-US
        "    locale: '  '\\n"          | spec.display.locale must be a language tag the hub writes numbers for, such as fr-FR or en-US
        "    system: imperial\\n"      | spec.display.system must be metric, us or uk
        "    length: kg\\n"            | spec.display.length: a unit of a mass, not of a length
        "    length: Mi\\n"            | spec.display.length: not a unit as the hub writes it — did you mean mi?
        "    length: furlongs\\n"      | spec.display.length: not a unit the hub knows
        "    volume: gal\\n"           | spec.display.volume: a unit that reads several ways (US gal or UK gal): write one of them
        "    length: [km]\\n"          | spec.display.length
        """)
    void whatItCannotHonourIsRefusedByItsPath(String display, String words) {
        assertThatThrownBy(() -> UnitsManifestParser.INSTANCE.parse(units(display.replace("\\n", "\n"))))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining(words);
    }

    @Test
    void theEnvelopeIsChecked() {
        assertThatThrownBy(() -> UnitsManifestParser.INSTANCE.parse(units("    length: km\n").replace("kind: Units",
            "kind: Unit"))).hasMessage("kind must be 'Units'");
        assertThatThrownBy(() -> UnitsManifestParser.INSTANCE.parse(units("    length: km\n").replace("apps.lumnik.io/v1",
            "apps.lumnik.io/v2"))).hasMessage("apiVersion must be 'apps.lumnik.io/v1'");
        assertThatThrownBy(() -> UnitsManifestParser.INSTANCE.parse(units("    length: km\n").replace("us-office",
            "US Office"))).hasMessageContaining("metadata.name must be lower-case letters, digits and -");
        assertThatThrownBy(() -> UnitsManifestParser.INSTANCE.parse(units("").replace("spec:\n  display:\n",
            "spec: {}\n"))).hasMessage("spec.display or spec.units is required");
        assertThatThrownBy(() -> UnitsManifestParser.INSTANCE.parse(units("").replace("  display:\n",
            "  display: fr-FR\n"))).hasMessage("spec.display must be a mapping");
    }

    /** Only the dimensions a figure is shown in: a currency is never converted, a count and a ratio have no unit to pick. */
    @Test
    void theHonouredSurfaceNamesEveryDisplayedDimensionAndNoOther() {
        assertThat(UnitsManifestParser.honoredSurface()).isEqualTo("root {apiVersion, kind, metadata, spec}, metadata "
            + "{name}, spec {display, units}, spec.display {area, concentration, data, duration, energy, flow, length, locale, "
            + "mass, power, pressure, speed, system, temperature, volume}");
    }

    /**
     * #2542: a display may show a dimension in a unit the manifest defines, of that dimension — read in its own units.
     */
    @Test
    void aDisplayShowsADimensionInAUnitItDefines() {
        String cellar = "  units:\n    tonneau: { is: 900 L, aliases: [tonneaux] }\n";
        UnitsManifest m = UnitsManifestParser.INSTANCE.parse(units("    volume: tonneaux\n") + cellar);
        assertThat(m.display().units().get(Dimension.VOLUME)).isEqualTo(m.units().getFirst().unit());
        assertThatThrownBy(() -> UnitsManifestParser.INSTANCE.parse(units("    volume: Tonneau\n") + cellar))
            .hasMessage("spec.display.volume: not a unit as the hub writes it — did you mean tonneau?");
        assertThatThrownBy(() -> UnitsManifestParser.INSTANCE.parse(units("    mass: tonneau\n") + cellar))
            .hasMessageStartingWith("spec.display.mass: a unit of ");
        assertThatThrownBy(() -> UnitsManifestParser.INSTANCE.parse(units("    volume: tonneau\n")))
            .hasMessage("spec.display.volume: not a unit the hub knows");
    }

    private static String defining(String units) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Units
            metadata:
              name: cellar
            spec:
              units:
            """ + units;
    }

    /**
     * #2539: a tenant's units, each a factor of a catalogue unit, its aliases beside its name. Without a display, the
     * display is today's.
     */
    @Test
    void aTenantDefinesItsUnitsOnTheCatalogues() {
        UnitsManifest m = UnitsManifestParser.INSTANCE.parse(defining("""
                tonneau: { is: 900 L, aliases: [tonneaux] }
                barrique: { is: 225 L }
            """));
        assertThat(m.display()).isEqualTo(UnitsManifest.DEFAULT);
        assertThat(m.units()).extracting(d -> d.unit().symbol(), UnitsManifest.Defined::is)
            .containsExactly(tuple("tonneau", "900 L"), tuple("barrique", "225 L"));
        assertThat(m.vocabulary().lookup("tonneaux")).isEqualTo(new Lookup.Known(m.units().get(0).unit()));
        assertThat(UnitCatalogue.conversion(m.units().get(0).unit(), m.units().get(1).unit()).apply(BigDecimal.ONE))
            .isEqualByComparingTo("4");
        UnitsManifest both = UnitsManifestParser.INSTANCE.parse(units("    locale: en-US\n")
            + "  units:\n    tonneau: { is: 900 L }\n");
        assertThat(both.display().locale()).isEqualTo("en-US");
        assertThat(both.units()).hasSize(1);
        assertThat(UnitsManifestParser.INSTANCE.parse(units("    locale: en-US\n")).units()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', textBlock = """
        "    '12': { is: 12 pcs }\\n"                          | spec.units.12: a name is a letter, then letters, digits and . _ / -, at most 32
        "    tonneau: 900 L\\n"                                | spec.units.tonneau must be { is, aliases }
        "    tonneau: { is: 900 L, size: big }\\n"             | spec.units.tonneau.size is not a key of a unit (aliases, is)
        "    tonneau: { aliases: [t2] }\\n"                    | spec.units.tonneau.is is required: a factor and a unit of the catalogue, such as 900 L
        "    tonneau: { is: 900 }\\n"                          | spec.units.tonneau.is must be a string
        "    tonneau: { is: 900L }\\n"                         | spec.units.tonneau.is must be a factor and a unit of the catalogue, such as 900 L
        "    tonneau: { is: '0 L' }\\n"                        | spec.units.tonneau.is: a unit is a factor above zero of its base
        "    tonneau: { is: 900 furlongs }\\n"                   | spec.units.tonneau.is: not a unit the hub knows
        "    tonneau: { is: 900 Kg }\\n"                       | spec.units.tonneau.is: not a unit as the hub writes it — did you mean kg?
        "    tonneau: { is: 2 gal }\\n"                        | spec.units.tonneau.is: a unit that reads several ways (US gal or UK gal): write one of them
        "    tonneau: { is: 2 °C }\\n"                         | spec.units.tonneau.is: °C has a shifted zero
        "    tonneau: { is: 2 EUR }\\n"                        | spec.units.tonneau.is: EUR is a currency: the hub never converts one
        "    tonneau: { is: 900 L }\\n    demi: { is: 0.5 tonneau }\\n" | spec.units.demi.is: a unit this manifest defines: define each on a unit of the catalogue
        "    tonneau: { is: 900 L, aliases: tonneaux }\\n"     | spec.units.tonneau.aliases must be a list of names
        "    tonneau: { is: 900 L, aliases: [demi] }\\n    demi: { is: 450 L }\\n" | spec.units.demi: a name this manifest already gives
        "    tonneau: { is: 900 L, aliases: [tonneau] }\\n"    | spec.units.tonneau.aliases[0]: a name this manifest already gives
        "    {}\\n"                                             | spec.display or spec.units is required
        """)
    void aUnitItCannotHonourIsRefusedByItsPath(String units, String words) {
        assertThatThrownBy(() -> UnitsManifestParser.INSTANCE.parse(defining(units.replace("\\n", "\n"))))
            .isInstanceOf(IllegalArgumentException.class).hasMessageStartingWith(words);
    }
}
