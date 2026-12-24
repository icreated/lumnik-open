package io.lumnik.common.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;

/** #2539: a tenant's own units beside the catalogue — never in its place, converting as any unit of the catalogue does. */
class VocabularyTest {

    private static Unit known(String text) {
        return ((Lookup.Known) UnitCatalogue.lookup(text)).unit();
    }

    private static final Unit TONNEAU = Vocabulary.define("tonneau", List.of("tonneaux"), new BigDecimal("900"), known("L"));
    private static final Vocabulary CELLAR = new Vocabulary(List.of(TONNEAU));

    @Test
    void aTenantUnitIsItsBasesDimensionAndConvertsExactly() {
        assertThat(TONNEAU.dimension()).isEqualTo(Dimension.VOLUME);
        assertThat(TONNEAU.scale()).isEqualTo(Scale.RATIO);
        assertThat(UnitCatalogue.conversion(TONNEAU, known("L")).apply(new BigDecimal("2"))).isEqualByComparingTo("1800");
        assertThat(UnitCatalogue.conversion(known("hL"), TONNEAU).apply(new BigDecimal("18"))).isEqualByComparingTo("2");
        assertThat(UnitCatalogue.refusal(TONNEAU, known("kg"))).isPresent();
    }

    @Test
    void itsNamesReadItAndTheCatalogueKeepsItsOwn() {
        assertThat(CELLAR.lookup("tonneau")).isEqualTo(new Lookup.Known(TONNEAU));
        assertThat(CELLAR.lookup("tonneaux")).isEqualTo(new Lookup.Known(TONNEAU));
        assertThat(CELLAR.lookup("L")).isEqualTo(new Lookup.Known(known("L")));
        assertThat(CELLAR.lookup("barrique")).isInstanceOf(Lookup.Unknown.class);
        assertThat(Vocabulary.CATALOGUE.lookup("tonneau")).isInstanceOf(Lookup.Unknown.class);
        assertThat(CELLAR.units()).containsExactly(TONNEAU);
    }

    /**
     * #2542: an owner's name but for its case or its spaces is a near miss of it, as the catalogue's are — never a word
     * of its own: the warnings say it, parse-quantity refuses it. The catalogue reads its own as before.
     */
    @Test
    void anOwnersNameButForItsCaseOrItsSpacesIsANearMissOfIt() {
        assertThat(CELLAR.lookup("Tonneau")).isEqualTo(new Lookup.NearMiss(List.of("tonneau")));
        assertThat(CELLAR.lookup("TONNEAUX")).isEqualTo(new Lookup.NearMiss(List.of("tonneau")));
        assertThat(CELLAR.lookup(" tonneau ")).isEqualTo(new Lookup.NearMiss(List.of("tonneau")));
        assertThat(CELLAR.lookup("ton neau")).isEqualTo(new Lookup.NearMiss(List.of("tonneau")));
        assertThat(CELLAR.lookup("Kg")).isEqualTo(new Lookup.NearMiss(List.of("kg")));
        assertThat(CELLAR.lookup("Barrique")).isInstanceOf(Lookup.Unknown.class);
        assertThat(Vocabulary.CATALOGUE.lookup("Tonneau")).isInstanceOf(Lookup.Unknown.class);
    }

    /** A name is written as one: a letter, then letters, digits and . _ / — no space, no brace. */
    @Test
    void aNameIsWrittenAsOne() {
        assertThat(Vocabulary.nameRefusal("tonneau")).isEmpty();
        assertThat(Vocabulary.nameRefusal("bt/6")).isEmpty();
        assertThat(Vocabulary.nameRefusal("{unit}")).isPresent();
        assertThat(Vocabulary.nameRefusal(" tonneau")).isPresent();
        assertThat(Vocabulary.nameRefusal("12")).isPresent();
        assertThat(Vocabulary.nameRefusal("")).isPresent();
        assertThat(Vocabulary.nameRefusal("a".repeat(33))).isPresent();
        assertThatThrownBy(() -> new Vocabulary(List.of(TONNEAU, Vocabulary.define("tonneaux", List.of(), BigDecimal.ONE, known("L")))))
            .isInstanceOf(IllegalArgumentException.class);
    }

    /** A name the catalogue reads in any way — a unit, a symbol that reads several ways, a near miss — is its own. */
    @Test
    void theCatalogueKeepsItsNames() {
        assertThat(Vocabulary.catalogueRefusal("tonneau")).isEmpty();
        assertThat(Vocabulary.catalogueRefusal("L")).contains("a name of the catalogue's L: a tenant unit never takes it");
        assertThat(Vocabulary.catalogueRefusal("gal")).hasValueSatisfying(w -> assertThat(w).startsWith("a name that reads"));
        assertThat(Vocabulary.catalogueRefusal("KG")).hasValueSatisfying(w -> assertThat(w).startsWith("a name that reads like kg"));
    }

    /**
     * A name the catalogue came to read after the owner applied it keeps the owner's meaning (#2540): nothing moves under
     * the data it holds, and a newer catalogue never makes a stored vocabulary unreadable, nor forgets what it defined.
     */
    @Test
    void aNameTheCatalogueCameToReadKeepsTheOwnersMeaning() {
        Unit kg = Vocabulary.define("kg", List.of(), new BigDecimal("2"), known("g"));
        Vocabulary older = new Vocabulary(List.of(kg));
        assertThat(older.lookup("kg")).isEqualTo(new Lookup.Known(kg));
        assertThat(Vocabulary.CATALOGUE.lookup("kg")).isEqualTo(new Lookup.Known(known("kg")));
        assertThat(older.defines("kg")).isTrue();
        assertThat(Vocabulary.CATALOGUE.drops(older)).contains("kg");
    }

    /** One quantity written two ways — 900 L, 0.9 m³ — is one unit, record for record. */
    @Test
    void oneQuantityWrittenTwoWaysIsOneUnit() {
        assertThat(Vocabulary.define("tonneau", List.of("tonneaux"), new BigDecimal("0.90"), known("m³"))).isEqualTo(TONNEAU);
    }

    /** Linear on a unit whose zero means none of it, never a currency, by a factor above zero. */
    @Test
    void aDefinitionIsLinearOnAMeasure() {
        assertThatThrownBy(() -> Vocabulary.define("x", List.of(), BigDecimal.ONE, known("°C")))
            .hasMessageContaining("°C has a shifted zero");
        assertThatThrownBy(() -> Vocabulary.define("x", List.of(), BigDecimal.ONE, known("EUR")))
            .hasMessageContaining("EUR is a currency: the hub never converts one");
        assertThatThrownBy(() -> Vocabulary.define("x", List.of(), BigDecimal.ZERO, known("L")))
            .hasMessageContaining("a factor above zero");
    }

    /** Append only: every name a vocabulary read, the next one reads as the same quantity; a new name is free. */
    @Test
    void theFirstNameDroppedOrChangedIsNamed() {
        Unit same = Vocabulary.define("tonneau", List.of("tonneaux"), new BigDecimal("0.9"), known("m³"));
        Unit barrique = Vocabulary.define("barrique", List.of(), new BigDecimal("225"), known("L"));
        assertThat(new Vocabulary(List.of(same, barrique)).drops(CELLAR)).isEmpty();
        assertThat(new Vocabulary(List.of(barrique)).drops(CELLAR)).contains("tonneau");
        assertThat(new Vocabulary(List.of(Vocabulary.define("tonneau", List.of(), new BigDecimal("900"), known("L"))))
            .drops(CELLAR)).contains("tonneaux");
        assertThat(new Vocabulary(List.of(Vocabulary.define("tonneau", List.of("tonneaux"), new BigDecimal("1000"), known("L"))))
            .drops(CELLAR)).contains("tonneau");
        assertThat(CELLAR.drops(Vocabulary.CATALOGUE)).isEmpty();
    }
}
