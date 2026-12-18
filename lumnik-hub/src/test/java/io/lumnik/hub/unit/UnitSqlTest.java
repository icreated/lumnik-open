package io.lumnik.hub.unit;

import io.lumnik.common.unit.Unit;
import io.lumnik.common.unit.UnitCatalogue;
import io.lumnik.common.unit.UnitRef;
import io.lumnik.common.unit.Vocabulary;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** #2480: the one SQL form of a conversion; its values are proven in PostgreSQL by {@code EntitySourceUnitsIT}. */
class UnitSqlTest {

    private static Unit unit(String text) {
        return ((UnitRef.Known) UnitRef.of(text)).unit();
    }

    @ParameterizedTest(name = "{0} → {1}")
    @CsvSource(delimiter = '|', textBlock = """
        kg  | kg  | x
        €   | EUR | x
        lb  | kg  | trim_scale((x)::numeric * 0.45359237)
        g   | kg  | trim_scale((x)::numeric * 0.001)
        kg  | lb  | trim_scale(((x)::numeric * 1 + 0) / 0.45359237)
        °F  | °C  | trim_scale(((x)::numeric * 5 + (-160)) / 9)
        °C  | K   | trim_scale(((x)::numeric * 1 + 273.15) / 1)
        """)
    void aConversionIsOneNumericExpressionWithOneDivision(String from, String to, String sql) {
        assertThat(UnitSql.fixed("x", UnitCatalogue.conversion(unit(from), unit(to)))).isEqualTo(sql);
    }

    /** A simple CASE: the row's unit is read once, then each name of the dimension (#2488 review). */
    @Test
    void aUnitReadPerRowIsACaseOverEveryNameOfTheDimension() {
        String sql = UnitSql.perRow("x", "u", unit("kg"), Vocabulary.CATALOGUE);
        assertThat(sql).startsWith("CASE btrim((u)::text) WHEN 'kg' THEN x WHEN 'g' THEN trim_scale((x)::numeric * 0.001)")
            .contains(" WHEN 'lb' THEN trim_scale((x)::numeric * 0.45359237) WHEN 'lbs' THEN trim_scale((x)::numeric * "
                + "0.45359237)")
            .endsWith(" END")
            .doesNotContain("'L'").doesNotContain("'Kg'");
    }

    /** A currency converts into itself only: no rate, so no other code is a name of it. */
    @Test
    void aCurrencyReadPerRowConvertsFromItselfOnly() {
        assertThat(UnitSql.perRow("x", "u", unit("EUR"), Vocabulary.CATALOGUE))
            .isEqualTo("CASE btrim((u)::text) WHEN 'EUR' THEN x WHEN '€' THEN x END");
    }

    /** A lost value names its unit as written when it converts into none, none when it has none; no value, nothing (#2488). */
    @Test
    void anUnconvertibleUnitIsTheOneGivenAndNoneOfTheNames() {
        String u = "nullif(btrim((u)::text), '')";
        assertThat(UnitSql.unconvertible("x", "u", unit("EUR"), Vocabulary.CATALOGUE)).isEqualTo("CASE WHEN (x) IS NULL THEN NULL WHEN " + u
            + " IS NULL THEN '' WHEN " + u + " NOT IN ('EUR', '€') THEN " + u + " END");
    }

    /**
     * #2540: an owner's units are read per row beside the catalogue's, its own first; a name it defined keeps its meaning
     * even where the catalogue came to read it, and stays out of a dimension it is not.
     */
    @Test
    void anOwnersUnitsAreReadPerRowTheirOwnFirst() {
        Unit tonneau = Vocabulary.define("tonneau", List.of("tonneaux"), new BigDecimal("900"), unit("L"));
        Unit hl = Vocabulary.define("hL", List.of(), new BigDecimal("2"), unit("L"));   // as if applied before the catalogue read it
        Unit kg = Vocabulary.define("kg", List.of(), new BigDecimal("2"), unit("g"));
        Vocabulary cellar = new Vocabulary(List.of(tonneau, hl, kg));
        String sql = UnitSql.perRow("x", "u", unit("L"), cellar);
        String tonneauToL = "trim_scale(((x)::numeric * 0.9 + 0) / 0.001)";   // through the base, m³
        assertThat(sql).startsWith("CASE btrim((u)::text) WHEN 'tonneau' THEN " + tonneauToL + " WHEN 'tonneaux' THEN "
                + tonneauToL + " WHEN 'hL' THEN trim_scale(((x)::numeric * 0.002 + 0) / 0.001)")
            .contains(" WHEN 'L' THEN ").doesNotContain("'kg'");
        assertThat(sql.indexOf("'hL'")).isEqualTo(sql.lastIndexOf("'hL'"));
        // the owner's kg, 2 g, keeps its meaning where the catalogue's would be read
        assertThat(UnitSql.perRow("x", "u", unit("kg"), cellar))
            .startsWith("CASE btrim((u)::text) WHEN 'kg' THEN trim_scale((x)::numeric * 0.002) WHEN 'g' THEN ");
        assertThat(UnitSql.unconvertible("x", "u", unit("L"), cellar)).contains("'tonneau', 'tonneaux', 'hL'");
    }
}
