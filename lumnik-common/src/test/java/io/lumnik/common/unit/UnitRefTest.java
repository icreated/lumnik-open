package io.lumnik.common.unit;

import io.lumnik.common.unit.UnitRef.Known;
import io.lumnik.common.unit.UnitRef.Opaque;
import io.lumnik.common.unit.UnitRef.PerRow;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

/** #2476: a declared unit, as the hub reads it — the written text kept, its meaning compared. */
class UnitRefTest {

    @Test
    void oneColumnInBracesIsReadPerRowAndNeverLookedUp() {
        assertThat(UnitRef.of("{free_chlorine_unit}")).isEqualTo(new PerRow("free_chlorine_unit"));
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
        {a b}
        {a}{b}
        {}
        x{a}
        """)
    void anythingElseInBracesIsOpaque(String declared) {
        assertThat(UnitRef.of(declared)).isEqualTo(new Opaque(declared));
    }

    @Test
    void aKnownUnitKeepsItsWrittenText() {
        UnitRef ref = UnitRef.of("m3/h");
        assertThat(ref).isInstanceOf(Known.class);
        assertThat(((Known) ref).unit().symbol()).isEqualTo("m³/h");
        assertThat(ref.written()).isEqualTo("m3/h");
    }

    @ParameterizedTest(name = "{0} is opaque")
    @CsvSource({"Kg", "lots", "gal"})
    void aNearMissAnAmbiguousSymbolAndAnUnknownUnitAreOpaque(String declared) {
        assertThat(UnitRef.of(declared)).isEqualTo(new Opaque(declared));
    }

    @ParameterizedTest(name = "{0} ≡ {1}")
    @CsvSource(delimiter = '|', textBlock = """
        m3/h   | m³/h
        €      | EUR
        u      | pièces
        jours  | d
        kg     | kg
        lots   | lots
        {a}    | {a}
        """)
    void twoUnitsOfOneMeaningAreTheSame(String a, String b) {
        assertThat(UnitRef.of(a).sameAs(UnitRef.of(b))).isTrue();
        assertThat(UnitRef.of(b).sameAs(UnitRef.of(a))).isTrue();
    }

    @ParameterizedTest(name = "{0} ≢ {1}")
    @CsvSource(delimiter = '|', textBlock = """
        kg      | Kg
        kg      | g
        °C      | °F
        EUR     | USD
        lots    | u
        {a}     | {b}
        {a}     | a
        {kg}    | kg
        """)
    void twoUnitsOfAnotherMeaningAreNot(String a, String b) {
        assertThat(UnitRef.of(a).sameAs(UnitRef.of(b))).isFalse();
    }

    /**
     * #2477 review: a unit read per row is the same as itself — one column gives both, row by row — and never another
     * column's nor a fixed unit, whose equality nothing shows.
     */
    @Test
    void aUnitReadPerRowIsItsOwnColumnOnly() {
        assertThat(UnitRef.same("{currency}", "{currency}")).isTrue();
        assertThat(UnitRef.same("{currency}", "{billing_currency}")).isFalse();
        assertThat(UnitRef.same("{currency}", "EUR")).isFalse();
    }

    /** Null on either side reads as the same only when both are: a unit and no unit are not one. */
    @Test
    void noUnitIsTheSameAsNoUnitOnly() {
        assertThat(UnitRef.same(null, null)).isTrue();
        assertThat(UnitRef.same("kg", null)).isFalse();
        assertThat(UnitRef.same(null, "kg")).isFalse();
        assertThat(UnitRef.same("m3/h", "m³/h")).isTrue();
    }

    /** #2540: in an owner's vocabulary, its unit is known as the catalogue's are; outside it, written text only. */
    @Test
    void anOwnersUnitIsKnownInItsVocabulary() {
        Unit litre = ((Lookup.Known) UnitCatalogue.lookup("L")).unit();
        Unit tonneau = Vocabulary.define("tonneau", List.of("tonneaux"), new BigDecimal("900"), litre);
        Vocabulary cellar = new Vocabulary(List.of(tonneau));
        assertThat(UnitRef.of("tonneau", cellar)).isEqualTo(new Known(tonneau, "tonneau"));
        assertThat(UnitRef.of("tonneau")).isEqualTo(new Opaque("tonneau"));
        assertThat(UnitRef.of("{unit}", cellar)).isEqualTo(new PerRow("unit"));
        assertThat(UnitRef.same("tonneau", "tonneaux", cellar)).isTrue();
        assertThat(UnitRef.same("tonneau", "tonneaux")).isFalse();
        assertThat(UnitRef.same("L", "l", cellar)).isTrue();
    }
}
