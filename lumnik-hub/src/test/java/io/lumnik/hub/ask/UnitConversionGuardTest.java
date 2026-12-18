package io.lumnik.hub.ask;

import io.lumnik.common.unit.Vocabulary;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.extraction.spi.ask.SqlLexer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static io.lumnik.hub.testsupport.TestUnits.DEPOT;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2509, the epic's « the LLM never converts »: a column whose card shows a unit, multiplied or divided by one of the
 * catalogue's factors from that unit to another of its kind, is a conversion the model wrote — refused before it runs.
 * Measured on qwen2.5-coder:7b, the prompt's rule alone left {@code AVG("weight") * 1000 AS "poids moyen (g)"}.
 */
class UnitConversionGuardTest {

    private static final SchemaCard CARD = new SchemaCard("units", List.of(
        new SchemaCard.Table("connector.v_unit_parcel", "Colis", List.of(
            new SchemaCard.Column("code", "text", "code"),
            new SchemaCard.Column("weight", "numeric", "Poids", null, null, null, "kg"),
            new SchemaCard.Column("temp", "numeric", "temp", null, null, null, "°C"),
            new SchemaCard.Column("temp_f", "numeric", "temp_f", null, null, null, "°F"),
            new SchemaCard.Column("temp_k", "numeric", "temp_k", null, null, null, "K"),
            new SchemaCard.Column("length", "numeric", "length", null, null, null, "m"),
            new SchemaCard.Column("qty", "numeric", "qty"),
            new SchemaCard.Column("price", "numeric", "price", null, null, null, "EUR"),
            new SchemaCard.Column("lots", "numeric", "lots", null, null, null, "lots")))));

    private static Optional<UnitConversionGuard.Refusal> check(String sql, SchemaCard card) {
        return check(sql, card, Vocabulary.CATALOGUE);
    }

    private static Optional<UnitConversionGuard.Refusal> check(String sql, SchemaCard card, Vocabulary vocabulary) {
        return check(sql, card, vocabulary, Set.of());
    }

    private static Optional<UnitConversionGuard.Refusal> check(String sql, SchemaCard card, Vocabulary vocabulary,
                                                               Set<String> shared) {
        return UnitConversionGuard.check(SqlLexer.tokenize(sql), card, vocabulary, shared);
    }

    /** A shared Entity and the tenant's, each with a column {@code bags} written {@code sac}: a word, then 25 kg. */
    private static final SchemaCard BAGS = new SchemaCard("units", List.of(
        new SchemaCard.Table("connector.v_shared_bags", "Sacs partagés", List.of(
            new SchemaCard.Column("bags", "numeric", "Sacs", null, null, null, "sac"),
            new SchemaCard.Column("weight", "numeric", "Poids", null, null, null, "kg"))),
        new SchemaCard.Table("connector.v_own_bags", "Sacs", List.of(
            new SchemaCard.Column("bags", "numeric", "Sacs", null, null, null, "sac")))));

    private static final Set<String> SHARED_BAGS = Set.of("connector.v_shared_bags");

    /**
     * #2547 review: each table's units are read in its source owner's, a shared one's in the catalogue only, and an
     * operand reads the unit of the table its qualifier names. The shared {@code bags} is a word and the tenant's a sack
     * of 25 kg: their ratio scaled by 25 converts the tenant's sacks to kg — read by name alone, or both in the tenant's
     * units, the two cancelled and 25 was no factor. A shared column in kg divided by 25 is a conversion into the tenant's
     * sacks; the shared word scaled by 25 is none.
     */
    @Test
    void aSharedTablesUnitIsReadInTheCatalogue() {
        String from = " FROM \"connector\".\"v_shared_bags\" s, \"connector\".\"v_own_bags\" o";
        assertThat(check("SELECT SUM(s.\"bags\") * 25 / SUM(o.\"bags\")" + from, BAGS, DEPOT, SHARED_BAGS))
            .contains(new UnitConversionGuard.Refusal("bags", "sac"));
        assertThat(check("SELECT SUM(s.\"weight\") / 25" + from, BAGS, DEPOT, SHARED_BAGS))
            .contains(new UnitConversionGuard.Refusal("weight", "kg"));
        assertThat(check("SELECT SUM(s.\"bags\") * 25" + from, BAGS, DEPOT, SHARED_BAGS)).as("a shared word").isEmpty();
        assertThat(check("SELECT SUM(\"bags\") * 25 FROM \"connector\".\"v_shared_bags\"", BAGS, DEPOT, SHARED_BAGS))
            .as("a table the query does not read says nothing of its names").isEmpty();
    }

    /**
     * #2547 review: an operand read by name — bare, or qualified by no table of the card (a CTE's) — reads every table
     * the query reads that holds the name. When they disagree, a word and the tenant's sac or kg and g, it is no one
     * unit: it never cancels, and a factor beside it is read. Qualified by their tables, kg and g never cancel either.
     */
    @Test
    void aNameTheTablesReadApartNeverCancels() {
        String ctes = "WITH s AS (SELECT \"bags\" FROM \"connector\".\"v_shared_bags\"), "
            + "o AS (SELECT \"bags\" FROM \"connector\".\"v_own_bags\") ";
        assertThat(check(ctes + "SELECT SUM(s.\"bags\") * 25 / SUM(o.\"bags\") FROM s, o", BAGS, DEPOT, SHARED_BAGS))
            .contains(new UnitConversionGuard.Refusal("bags", "sac"));
        SchemaCard grams = new SchemaCard("units", List.of(
            new SchemaCard.Table("connector.v_kilos", "kg", List.of(
                new SchemaCard.Column("w", "numeric", "w", null, null, null, "kg"))),
            new SchemaCard.Table("connector.v_grams", "g", List.of(
                new SchemaCard.Column("w", "numeric", "w", null, null, null, "g")))));
        assertThat(check("SELECT SUM(k.\"w\") * 1000 / SUM(g.\"w\") FROM \"connector\".\"v_kilos\" k, "
            + "\"connector\".\"v_grams\" g", grams)).contains(new UnitConversionGuard.Refusal("w", "kg"));
        assertThat(check("SELECT SUM(k.\"w\") / SUM(g.\"w\") * 100 FROM \"connector\".\"v_kilos\" k, "
            + "\"connector\".\"v_kilos\" g", grams)).as("one unit, one table read twice: a ratio").isEmpty();
    }

    /**
     * #2542: the asking tenant's own units count — a column in its sacks of 25 kg scaled by 25 is a conversion to kg,
     * one in kg divided by 25 one to its sacks; with the catalogue alone, a sack is a word and 25 no factor of kg.
     */
    @Test
    void theAskingTenantsOwnUnitsCount() {
        SchemaCard sacks = new SchemaCard("units", List.of(new SchemaCard.Table("connector.v_unit_parcel", "Colis",
            List.of(new SchemaCard.Column("weight", "numeric", "Poids", null, null, null, "kg"),
                new SchemaCard.Column("bags", "numeric", "Sacs", null, null, null, "sac")))));
        String bags = "SELECT SUM(\"bags\") * 25 FROM \"connector\".\"v_unit_parcel\"";
        String weight = "SELECT SUM(\"weight\") / 25 FROM \"connector\".\"v_unit_parcel\"";
        assertThat(check(bags, sacks, DEPOT)).contains(new UnitConversionGuard.Refusal("bags", "sac"));
        assertThat(check(weight, sacks, DEPOT)).contains(new UnitConversionGuard.Refusal("weight", "kg"));
        assertThat(check(bags, sacks)).isEmpty();
        assertThat(check(weight, sacks)).isEmpty();
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
        "SELECT AVG(\"weight\") * 1000 AS \"poids moyen (g)\" FROM \"connector\".\"v_unit_parcel\"",
        "SELECT SUM(weight) / 1000 AS total_weight_tonnes FROM \"connector\".\"v_unit_parcel\"",
        "SELECT \"weight\" * 2.2046 FROM \"connector\".\"v_unit_parcel\"",
        "SELECT SUM(\"weight\") * 0.001 FROM \"connector\".\"v_unit_parcel\"",
        "SELECT 1000 * SUM(\"weight\") FROM \"connector\".\"v_unit_parcel\"",
        "SELECT ROUND(SUM(p.\"weight\") / 1000, 2) FROM \"connector\".\"v_unit_parcel\" p",
        "SELECT SUM(\"weight\")::numeric / 1000 FROM \"connector\".\"v_unit_parcel\"",
        "SELECT \"weight\" / 0.45359237 FROM \"connector\".\"v_unit_parcel\"",
        "SELECT \"weight\" * (1000) FROM \"connector\".\"v_unit_parcel\"",
        "SELECT (SUM(\"weight\")) / 1000 FROM \"connector\".\"v_unit_parcel\"",
        "SELECT CAST(\"weight\" AS numeric) / 1000 FROM \"connector\".\"v_unit_parcel\"",
        "SELECT SUM(\"weight\")::numeric(12,3) / 1000 FROM \"connector\".\"v_unit_parcel\"",
        "SELECT SUM(\"weight\" * \"qty\") / 1000 FROM \"connector\".\"v_unit_parcel\"",
        "SELECT SUM(\"weight\") / COUNT(*) * 1000 FROM \"connector\".\"v_unit_parcel\"",
        "SELECT 2 * SUM(\"weight\") * 1000 FROM \"connector\".\"v_unit_parcel\""})
    void aUnitColumnScaledByACatalogueFactorIsRefused(String sql) {
        assertThat(check(sql, CARD)).contains(new UnitConversionGuard.Refusal("weight", "kg"));
    }

    /** A temperature's slope, written as one number or as two: 5/9 is °F to °C, 9/5 °C to °F. */
    @Test
    void aTemperatureScaledToAnotherIsRefused() {
        assertThat(check("SELECT AVG(\"temp\") * 1.8 + 32 FROM \"connector\".\"v_unit_parcel\"", CARD))
            .contains(new UnitConversionGuard.Refusal("temp", "°C"));
        assertThat(check("SELECT \"temp\" * 9 / 5 + 32 FROM \"connector\".\"v_unit_parcel\"", CARD))
            .contains(new UnitConversionGuard.Refusal("temp", "°C"));
        assertThat(check("SELECT (AVG(\"temp_f\") - 32) * 5 / 9 FROM \"connector\".\"v_unit_parcel\"", CARD))
            .contains(new UnitConversionGuard.Refusal("temp_f", "°F"));
    }

    /**
     * #2513 review: a conversion of slope 1 has no factor — °C to K is + 273.15. A sum or a difference of a temperature
     * and one of the catalogue's offsets, before or after its slope (°F to K: + 459.67, then × 5/9), is refused too.
     */
    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
        SELECT AVG("temp") + 273.15 AS "température (K)" FROM "connector"."v_unit_parcel"  | temp   | °C
        SELECT 273.15 + AVG("temp") FROM "connector"."v_unit_parcel"                       | temp   | °C
        SELECT AVG("temp_k") - 273.15 FROM "connector"."v_unit_parcel"                     | temp_k | K
        SELECT AVG("temp_f") + 459.67 FROM "connector"."v_unit_parcel"                     | temp_f | °F
        SELECT ("temp_f" - 32) FROM "connector"."v_unit_parcel"                            | temp_f | °F
        """)
    void aTemperatureShiftedByACatalogueOffsetIsRefused(String sql, String column, String unit) {
        assertThat(check(sql, CARD)).contains(new UnitConversionGuard.Refusal(column, unit));
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
        "SELECT AVG(\"temp\") + 1 FROM \"connector\".\"v_unit_parcel\"",
        "SELECT SUM(\"weight\") + 273.15 FROM \"connector\".\"v_unit_parcel\"",
        "SELECT SUM(\"weight\") AS \"total (kg)\" FROM \"connector\".\"v_unit_parcel\"",
        "SELECT \"weight\" * 2 FROM \"connector\".\"v_unit_parcel\"",
        "SELECT SUM(\"weight\") / COUNT(*) FROM \"connector\".\"v_unit_parcel\"",
        "SELECT COUNT(*) * 100.0 / (SELECT COUNT(*) FROM \"connector\".\"v_unit_parcel\") FROM \"connector\".\"v_unit_parcel\" WHERE \"weight\" > 1000",
        "SELECT \"price\" * 1000 FROM \"connector\".\"v_unit_parcel\"",
        "SELECT \"lots\" * 1000 FROM \"connector\".\"v_unit_parcel\"",
        "SELECT COUNT(*) FROM \"connector\".\"v_unit_parcel\" WHERE \"weight\" > 1000",
        "SELECT SUM(\"length\") * 100 / SUM(\"length\") FROM \"connector\".\"v_unit_parcel\"",
        "SELECT COUNT(\"weight\") * 1000 FROM \"connector\".\"v_unit_parcel\"",
        "SELECT COUNT(DISTINCT \"weight\") * 1000 FROM \"connector\".\"v_unit_parcel\""})
    void whatConvertsNoUnitIsLeftAlone(String sql) {
        assertThat(check(sql, CARD)).isEmpty();
    }

    /** A metric's measure carries its unit on the card as a column does: a factor of its own is refused the same. */
    @Test
    void aMeasureScaledByAFactorIsRefused() {
        SchemaCard metric = new SchemaCard("units", List.of(new SchemaCard.Table("connector.metric_tonnage", "Tonnage",
            List.of(new SchemaCard.Column("tonnes", "numeric", "tonnes", "sum(weight) (t)", null, List.of(), "t")))));
        assertThat(check("SELECT \"tonnes\" * 1000 FROM \"connector\".\"metric_tonnage\"", metric))
            .contains(new UnitConversionGuard.Refusal("tonnes", "t"));
    }

    @Test
    void aCardShowingNoUnitIsLeftAlone() {
        SchemaCard bare = new SchemaCard("units", List.of(new SchemaCard.Table("connector.v_unit_parcel", "Colis",
            List.of(new SchemaCard.Column("weight", "numeric", "weight")))));
        assertThat(check("SELECT SUM(\"weight\") / 1000 FROM \"connector\".\"v_unit_parcel\"", bare)).isEmpty();
    }

    @Test
    void theRefusalSaysTheUnitAndTheGesture() {
        assertThat(new UnitConversionGuard.Refusal("weight", "kg").message("fr")).isEqualTo("Je n'exécuterai pas cette "
            + "requête : « weight » est en kg, et elle le convertit avec un facteur qu'elle a écrit. lumnik ne convertit "
            + "aucune unité dans le chat : posez la question en kg.");
        assertThat(new UnitConversionGuard.Refusal("weight", "kg").message("en")).isEqualTo("I won't run this: 'weight' "
            + "is in kg, and the query converts it with a factor it wrote. lumnik converts no unit in the chat: ask in kg.");
    }
}
