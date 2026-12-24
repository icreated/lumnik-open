package io.lumnik.common.unit;

import io.lumnik.common.unit.Lookup.Ambiguous;
import io.lumnik.common.unit.Lookup.Known;
import io.lumnik.common.unit.Lookup.NearMiss;
import io.lumnik.common.unit.Lookup.Unknown;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Currency;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * #2474: the catalogue is typed by the compiler and validated here, exhaustively — what Java cannot check: every
 * symbol and alias unique, one base per dimension, the scale agreeing with the offset, the reference values right.
 */
class UnitCatalogueTest {

    private static Unit unit(String text) {
        return ((Known) UnitCatalogue.lookup(text)).unit();
    }

    @Test
    void everySymbolAndAliasNamesOneUnit() {
        List<String> names = new ArrayList<>();
        UnitCatalogue.all().forEach(u -> {
            names.add(u.symbol());
            names.addAll(u.aliases());
        });
        assertThat(new HashSet<>(names)).hasSameSizeAs(names);
        names.forEach(n -> assertThat(UnitCatalogue.lookup(n)).isInstanceOf(Known.class));
    }

    @Test
    void everyDimensionButCurrencyHasOneBaseAtIdentity() {
        for (Dimension d : Dimension.values()) {
            if (d == Dimension.CURRENCY) continue;
            Unit base = UnitCatalogue.base(d);
            assertThat(base.dimension()).as(d.name()).isEqualTo(d);
            assertThat(base.toBase()).as(d.name()).isSameAs(Conversion.IDENTITY);
        }
    }

    @Test
    void aUnitIsAffineExactlyWhenItsZeroIsShifted() {
        UnitCatalogue.all().forEach(u -> assertThat(u.scale() == Scale.AFFINE)
            .as(u.symbol()).isEqualTo(u.toBase().offsetNumerator().signum() != 0));
    }

    @ParameterizedTest(name = "{0} {1} = {3} {2}")
    @CsvSource(delimiter = '|', textBlock = """
        1      | lb       | kg  | 0.45359237
        1      | mi       | m   | 1609.344
        1      | in       | m   | 0.0254
        1      | nmi      | km  | 1.852
        0      | °C       | K   | 273.15
        32     | °F       | K   | 273.15
        -40    | °C       | °F  | -40
        100    | °C       | °F  | 212
        212    | °F       | °C  | 100
        1      | US gal   | L   | 3.785411784
        1      | UK gal   | L   | 4.54609
        1      | US fl oz | mL  | 29.5735295625
        1      | bar      | Pa  | 100000
        1      | psi      | Pa  | 6894.757293168361336722673445346891
        1      | kWh      | J   | 3600000
        1      | acre     | m²  | 4046.8564224
        1      | ha       | m²  | 10000
        1      | wk       | d   | 7
        1      | d        | h   | 24
        1      | m³/h     | L/s | 0.2777777777777777777777777777777778
        100    | km/h     | m/s | 27.77777777777777777777777777777778
        1      | oz av    | g   | 28.349523125
        1      | GiB      | MB  | 1073.741824
        50     | %        | 1   | 0.5
        1      | g/L      | mg/L| 1000
        """)
    void aConversionIsExact(String value, String from, String to, String expected) {
        BigDecimal got = UnitCatalogue.conversion(unit(from), unit(to)).apply(new BigDecimal(value));
        assertThat(got).isEqualByComparingTo(expected);
    }

    /** #2488: the one rule of what converts — the SQL renderer asks it as {@link UnitCatalogue#conversion} does. */
    @ParameterizedTest(name = "{0} → {1}: {2}")
    @CsvSource(delimiter = '|', textBlock = """
        lb  | kg  | true
        °F  | K   | true
        kg  | L   | false
        EUR | EUR | true
        EUR | USD | false
        """)
    void whatConvertsIsOneRule(String from, String to, boolean converts) {
        assertThat(UnitCatalogue.converts(unit(from), unit(to))).isEqualTo(converts);
    }

    @ParameterizedTest(name = "{0} ↔ {1}")
    @CsvSource(delimiter = '|', textBlock = """
        lb     | kg
        mi     | km
        US gal | hL
        acre   | ha
        """)
    void aRoundTripFromAnExactFactorIsExact(String a, String b) {
        BigDecimal x = new BigDecimal("123.456");
        BigDecimal there = UnitCatalogue.conversion(unit(a), unit(b)).apply(x);
        assertThat(UnitCatalogue.conversion(unit(b), unit(a)).apply(there)).isEqualByComparingTo(x);
    }

    @ParameterizedTest(name = "{0} ↔ {1}")
    @CsvSource(delimiter = '|', textBlock = """
        °F  | °C
        psi | bar
        """)
    void aRoundTripThroughANonTerminatingFactorHoldsTo34Digits(String a, String b) {
        BigDecimal x = new BigDecimal("98.6");
        BigDecimal there = UnitCatalogue.conversion(unit(a), unit(b)).apply(x);
        BigDecimal back = UnitCatalogue.conversion(unit(b), unit(a)).apply(there);
        assertThat(back.subtract(x).abs()).isLessThan(new BigDecimal("1e-30"));
    }

    @ParameterizedTest(name = "{0} → {1}")
    @CsvSource(delimiter = '|', textBlock = """
        kg  | L    | kg is a mass and L a volume: one cannot become the other
        ppm | mg/L | ppm is a ratio and mg/L a concentration: one cannot become the other
        EUR | USD  | EUR and USD are two currencies, and the hub never converts one: read the amount your source already converted, or keep each currency apart
        """)
    void anotherDimensionIsRefusedInWords(String from, String to, String message) {
        assertThatThrownBy(() -> UnitCatalogue.conversion(unit(from), unit(to)))
            .isInstanceOf(IllegalArgumentException.class).hasMessage(message);
    }

    @ParameterizedTest(name = "{0} is {1}")
    @CsvSource(delimiter = '|', textBlock = """
        kg     | kg
        lbs    | lb
        m3/h   | m³/h
        mg/l   | mg/L
        jours  | d
        j      | d
        semaines | wk
        pièces | pcs
        u      | pcs
        degC   | °C
        ℃      | °C
        €      | EUR
        EUR    | EUR
        JPY    | JPY
        """)
    void aSymbolOrAnAliasIsKnown(String text, String symbol) {
        assertThat(unit(text).symbol()).isEqualTo(symbol);
    }

    /** U+00B5, the micro sign, and U+03BC, the Greek mu, look the same and name one unit. */
    @Test
    void theMicroSignAndTheGreekMuAreOneUnit() {
        assertThat(unit("µm")).isSameAs(unit("μm"));
        assertThat(unit("µg")).isSameAs(unit("μg"));
    }

    @ParameterizedTest(name = "{0} → did you mean {1}")
    @CsvSource(delimiter = '|', textBlock = """
        Kg     | kg
        KG     | kg
        KM     | km
        Kpa    | kPa
        HPA    | hPa
        KWH    | kWh
        HA     | ha
        KN     | kn
        M3/h   | m³/h
        °c     | °C
        US  gal| US gal
        """)
    void aNearMissSuggestsEachUnitOnce(String text, String suggestion) {
        assertThat(UnitCatalogue.lookup(text)).isEqualTo(new NearMiss(List.of(suggestion)));
    }

    /**
     * #2490: case tells milli from mega. A text that is, or by its case could be, an SI prefix on a symbol the catalogue
     * holds in a prefixed form — a family it derives from itself, compounds included — reads several ways: no
     * suggestion, which would convert 10⁶ to 10⁹ off once followed, but a warning naming them.
     */
    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
        mw    | MW or mW
        mW    | MW or mW
        MG    | mg or Mg
        Mg    | mg or Mg
        MG/L  | mg/L or Mg/L
        MPA   | MPa or mPa
        mPa   | MPa or mPa
        MM    | mm or Mm
        ML    | mL or ML or Ml
        mJ    | MJ or mJ
        MBAR  | mbar or Mbar
        MS    | ms or Ms
        MWH   | MWh or mWh
        """)
    void aCaseThatCouldBeAnotherPrefixReadsSeveralWays(String text, String reads) {
        assertThat(UnitCatalogue.lookup(text)).isEqualTo(new Ambiguous(reads));
    }

    /** One letter gets no suggestion: T is a tesla, k a thousand, b a bit. */
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"M", "G", "T", "k", "b"})
    void oneLetterSuggestsNothing(String text) {
        assertThat(UnitCatalogue.lookup(text)).isEqualTo(new Unknown());
    }

    /** #2490: a symbol that reads several ways does in any case — and before a near miss: Kb is no kB. */
    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
        Gal   | US gal or UK gal
        GAL   | US gal or UK gal
        TON   | t (the metric tonne), a short ton or a long ton
        Oz    | oz av (mass) or US fl oz (volume)
        FL OZ | US fl oz or a UK fluid ounce
        Kb    | kB (kilobyte) or a kilobit
        KB    | kB (kilobyte) or a kilobit
        CAL   | a food kilocalorie or a calorie
        mB    | mb: mbar (millibar) or MB (megabyte); Mb: MB (megabyte) or a megabit
        """)
    void anAmbiguousSymbolReadsSeveralWaysInAnyCase(String text, String reads) {
        assertThat(UnitCatalogue.lookup(text)).isEqualTo(new Ambiguous(reads));
    }

    /** #2490 review: the small calorie is a unit — only the capital Cal reads two ways. */
    @Test
    void theCalorieIsAUnit() {
        assertThat(unit("cal").toBase().apply(BigDecimal.ONE)).isEqualByComparingTo("4.184");
        assertThat(unit("kcal").toBase().apply(BigDecimal.ONE)).isEqualByComparingTo("4184");
    }

    /**
     * #2490: a name the catalogue holds but for its spaces — a no-break one, two, one at an edge — is that unit's near
     * miss, before any other reading; a text with such spaces is said to have them, as they do not show.
     */
    @Test
    void aNameButForItsSpacesIsItsNearMiss() {
        assertThat(UnitCatalogue.lookup("kB\u00a0")).isEqualTo(new NearMiss(List.of("kB")));
        assertThat(UnitCatalogue.lookup("kg ")).isEqualTo(new NearMiss(List.of("kg")));
        assertThat(UnitCatalogue.lookup(" EUR")).isEqualTo(new NearMiss(List.of("EUR")));
        assertThat(UnitCatalogue.oddlySpaced("US\u00a0gal")).isTrue();
        assertThat(UnitCatalogue.oddlySpaced("US  gal")).isTrue();
        assertThat(UnitCatalogue.oddlySpaced("kg ")).isTrue();
        assertThat(UnitCatalogue.oddlySpaced("US gal")).isFalse();
    }

    /** A unit the hub does not know is legitimate: no suggestion, and never one read off a currency code. */
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"lots", "pièces/semaine", "cup", "eur", "unit"})
    void anOpaqueUnitIsUnknown(String text) {
        assertThat(UnitCatalogue.lookup(text)).isEqualTo(new Unknown());
    }

    @Test
    void currenciesComeFromTheJdk() {
        Set<String> codes = new HashSet<>();
        Currency.getAvailableCurrencies().forEach(c -> codes.add(c.getCurrencyCode()));
        codes.forEach(c -> assertThat(unit(c).dimension()).as(c).isEqualTo(Dimension.CURRENCY));
    }
}
