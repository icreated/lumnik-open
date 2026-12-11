package io.lumnik.hub.inbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.lumnik.hub.inbox.ExplanationCheck.Reason;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * #2223, spec §6: the check on the model's phrase, from the decision's evidence and message only. The fixtures are the two
 * replayed scenarios' decisions (lumnik-scenario, 2026-11-29): the replenishment one and the laboratory's Q4.
 */
class ExplanationCheckTest {

    static final String STOCK = """
        {"scope":"reappro-rg1129","margin":{"value":8.0,"column":"couverture","operator":"<","threshold":15,"distance_inside":7.0},\
        "metric":{"by":["entrepot","article","libelle"],"name":"scenario_reappro_couverture_rg1129",\
        "as_of":"2026-11-29T15:44:02.061932Z","title":"Couverture de stock par article (suivie)","generation":12,\
        "computed_at":"2026-11-29T15:44:05.008676Z","definition_version":1},\
        "values":[{"unit":"j","value":8.0,"column":"couverture","definition":"formula(round(stock / conso, 1)), by entrepot, article, libelle"}],\
        "subject":{"article":"A-1002","libelle":"Roulement 6204","entrepot":"Lyon"},"disputed":0,\
        "condition":["couverture < 15"],"entered_since":{"last_outside_generation":11}}""";
    static final String STOCK_MESSAGE = "A-1002 (Roulement 6204) à Lyon: 8 jours de stock, 240 unités pour 30 par jour";

    static final String Q4 = """
        {"scope":"veille-v1129","metric":{"name":"scenario_veille_quartile_v1129","as_of":"2026-11-29T07:00:37.876051Z",\
        "title":"Lots non conformes par instrument (suivi)","generation":4,"computed_at":"2026-11-29T07:00:40.005940Z",\
        "definition_version":1},"values":[{"unit":null,"value":"Q4","column":"nc_quartile","definition":\
        "quantile(lots_nc, bounds [25, 50, 75], labels [Q4, Q3, Q2, Q1]) within site, prior headcount, null unclassified: \
        this group's class; null when unclassified"}],"subject":{"site":"Nantes","instrument":"NTE-MS-01",\
        "mise_en_service":"2017"},"disputed":0,"condition":["nc_quartile=Q4"],"entered_since":{"last_outside_generation":3}}""";
    static final String Q4_MESSAGE = "NTE-MS-01 entre en Q4 à Nantes: 34 lots non conformes sur 817";

    static final String JOINED_MESSAGE = "A-1002 à Lyon: 34/817 lots, période 2026-11";

    /** A contains condition: its operand is a number written in a text, held by no numeric leaf. */
    static final String CONTAINS = """
        {"metric":{"name":"m","generation":3},"values":[{"column":"libelle","value":"Roulement 6204","unit":null,\
        "definition":"by libelle"}],"subject":{"libelle":"Roulement 6204"},"disputed":0,"condition":["libelle~6204"]}""";

    static String disputed(int n) {
        return STOCK.replace("\"disputed\":0", "\"disputed\":" + n);
    }

    record Case(String phrase, String evidence, String message) {}

    static Case stock(String phrase) { return new Case(phrase, STOCK, STOCK_MESSAGE); }
    static Case q4(String phrase) { return new Case(phrase, Q4, Q4_MESSAGE); }
    static Case joined(String phrase) { return new Case(phrase, STOCK, JOINED_MESSAGE); }
    static Case disputedTwo(String phrase) { return new Case(phrase, disputed(2), STOCK_MESSAGE); }

    static Stream<Arguments> refused() {
        return Stream.of(
            Arguments.of(stock("9 jours de stock"), Reason.FIGURE),          // 8.0 held; 12 is the result's generation
            Arguments.of(stock("sous le seuil de 10 jours"), Reason.FIGURE),
            Arguments.of(stock("le 2026-11-29"), Reason.FIGURE),
            Arguments.of(stock("le 29/11"), Reason.FIGURE),
            Arguments.of(stock("à 16:44"), Reason.FIGURE),
            Arguments.of(stock("8-12 jours"), Reason.FIGURE),
            Arguments.of(stock("8 - 13 jours"), Reason.FIGURE),                // spaced, 13 is a figure of its own (12 is the generation)
            Arguments.of(joined("817/34 lots"), Reason.FIGURE),
            Arguments.of(joined("34-817 lots"), Reason.FIGURE),
            Arguments.of(joined("34/8 lots"), Reason.FIGURE),
            Arguments.of(joined("817 lots"), Reason.FIGURE),
            Arguments.of(joined("sur la période 11-2026"), Reason.FIGURE),
            // the quote rule reads the corpus's texts with their joined tokens blanked too: "34/817" is not "34 817"
            Arguments.of(joined("A-1002 à Lyon, 34 817 lots"), Reason.FIGURE),
            // a spaced joined token in the message is one unit too: its groups back nothing alone
            Arguments.of(new Case("817 lots", STOCK, "A-1002 à Lyon: 34 / 817 lots"), Reason.FIGURE),
            // a text that is not only a number, as Ask reads a cell, backs nothing
            Arguments.of(new Case("5 lots", STOCK.replace("\"entrepot\":\"Lyon\"", "\"entrepot\":\"+5\""), STOCK_MESSAGE),
                Reason.FIGURE),
            Arguments.of(stock("le stock_min est bas"), Reason.IDENTIFIER),
            Arguments.of(stock("l'article A-1003"), Reason.CODE),
            Arguments.of(q4("il est passé en Q3"), Reason.CLASS),
            Arguments.of(disputedTwo("8 jours de stock"), Reason.DISPUTE),
            Arguments.of(disputedTwo("2 lignes"), Reason.DISPUTE),
            Arguments.of(disputedTwo("des lignes contestées"), Reason.DISPUTE),
            Arguments.of(disputedTwo("2 lignes sans litige"), Reason.DISPUTE),
            Arguments.of(disputedTwo("aucune des 2 lignes n'est contestée"), Reason.DISPUTE),
            Arguments.of(disputedTwo("2 lignes ne sont pas contestées"), Reason.DISPUTE),
            Arguments.of(disputedTwo("2 rows, no dispute"), Reason.DISPUTE),
            Arguments.of(disputedTwo("2 rows are not disputed"), Reason.DISPUTE),
            Arguments.of(disputedTwo("without any dispute on 2 rows"), Reason.DISPUTE),
            Arguments.of(disputedTwo("2 lignes sont contestées, les autres sans litige"), Reason.DISPUTE),
            // the count stands in a clause that says the rows are disputed, not anywhere in the phrase
            Arguments.of(disputedTwo("8 lignes sont contestées ; la marge est de 2 jours"), Reason.DISPUTE),
            Arguments.of(disputedTwo("8 rows are disputed; the margin is 2 days"), Reason.DISPUTE),
            // the count must stand as a figure of its own, not inside a joined token
            Arguments.of(new Case("2 / 34 lignes contestées", disputed(2), "A-1002: 2 / 34 lignes"), Reason.DISPUTE),
            Arguments.of(stock(""), Reason.EMPTY),
            Arguments.of(stock("   "), Reason.EMPTY),
            Arguments.of(stock("x".repeat(ExplanationCheck.MAX_LENGTH + 1)), Reason.LENGTH));
    }

    @ParameterizedTest
    @MethodSource
    void refused(Case c, Reason reason) {
        assertThat(verdict(c.phrase(), c.evidence(), c.message())).contains(reason);
    }

    static Stream<Case> accepted() {
        return Stream.of(
            stock("A-1002 à Lyon : 8 jours de stock, 7 de marge"),
            stock("8,0 jours"),
            stock("8 jours"),
            stock("240 unités pour 30 par jour"),
            stock("le Roulement 6204 à Lyon"),
            q4("il est en Q4"),
            q4("NTE-MS-01 compte 34 lots non conformes sur 817"),
            joined("34/817 lots"),
            joined("34 / 817 lots"),
            joined("sur la période 2026-11"),
            disputedTwo("2 lignes sont contestées"),
            disputedTwo("2 rows are disputed"),
            stock("1. A-1002 à Lyon : 8 jours.\n2. 240 unités pour 30 par jour."),
            // French spacing around a colon or a dash keeps two figures two figures (code review)
            q4("NTE-MS-01, mis en service en 2017 : 34 lots non conformes sur 817"),
            stock("stock 8 - 7 jours de marge"),
            // every number operand of the condition is the evidence's, a contains' too
            new Case("le libellé contient 6204", CONTAINS, "m"),
            // a backticked key of the evidence is a word of it
            stock("le champ `disputed` vaut 0"),
            // an ordinal and a short abbreviation are neither a code nor an identifier
            q4("NTE-MS-01 entre en Q4, le 4e quartile, à Nantes"),
            stock("8 jours, e.g. 240 unités"),
            stock("8 jours ".repeat(ExplanationCheck.MAX_LENGTH / 8)));   // exactly the limit
    }

    @ParameterizedTest
    @MethodSource
    void accepted(Case c) {
        assertThat(verdict(c.phrase(), c.evidence(), c.message())).isEmpty();
    }

    /** The stock decision with a count of days: its value's unit is {@code days}; 8 is its value, 7 its margin. */
    static Case periodic(String phrase) {
        return new Case(phrase, STOCK.replace("\"unit\":\"j\"", "\"unit\":\"days\""), STOCK_MESSAGE);
    }

    @Test
    void aBackedNumberHyphenatedToItsUnitIsNoCode() {
        assertThat(refusal(periodic("the quarter had 8 days, a 7-day margin"))).isEmpty();
        assertThat(refusal(periodic("a 7-days margin"))).isEmpty();
    }

    @Test
    void theSingularOfAPluralUnitIsTheUnit() {
        assertThat(refusal(periodic("the 8day reading"))).isEmpty();      // glued, singular of days
        assertThat(refusal(periodic("a 7-day margin"))).isEmpty();
        // a plural is no singular of a singular unit: the evidence's unit is "j", not "jour"
        assertThat(refusal(stock("le seuil de 15-jour"))).contains(Reason.CODE);
    }

    @Test
    void aHyphenatedWordThatIsNoUnitStaysACode() {
        assertThat(refusal(periodic("the 15-foo threshold"))).contains(Reason.CODE);
        assertThat(refusal(periodic("the 15foo threshold"))).contains(Reason.CODE);
        // a unit of no value of this evidence
        assertThat(refusal(stock("the 15-day threshold"))).contains(Reason.CODE);
        // a mixed code the corpus does not hold
        assertThat(refusal(periodic("the A-1003 threshold"))).contains(Reason.CODE);
    }

    @Test
    void anUnbackedNumberWithItsUnitStaysRefused() {
        // parted from its unit, the figure rule reads it: no longer left to the code rule
        assertThat(refusal(periodic("the 21-day threshold"))).contains(Reason.FIGURE);
        assertThat(refusal(periodic("the 21-days threshold"))).contains(Reason.FIGURE);
    }

    @Test
    void aDecimalGluedOrHyphenatedToItsUnitIsCheckedWhole() {
        // whole, as the figure rule reads any decimal: never only the "1" after the point
        assertThat(refusal(periodic("the 99.1-day threshold"))).contains(Reason.FIGURE);
        assertThat(refusal(periodic("the 99.1day threshold"))).contains(Reason.FIGURE);
        assertThat(refusal(periodic("the 99,0-day threshold"))).contains(Reason.FIGURE);
        assertThat(refusal(periodic("the 99.8-day threshold"))).contains(Reason.FIGURE);
        assertThat(refusal(stock("le seuil de 99,8j"))).contains(Reason.FIGURE);
        // a decimal the evidence backs (8.0) passes whole, hyphenated or glued
        assertThat(refusal(periodic("the 8.0-day reading"))).isEmpty();
        assertThat(refusal(stock("le seuil de 8,0j"))).isEmpty();
    }

    /**
     * A number glued or hyphenated to its unit is the whole number before it: a sign, a decimal point with no integer
     * before it, or a group separator read from mid-group made it another figure than the one checked (15 and 8 are
     * backed, -15, .8 and 1,015.0 are not). The figure rule reads the sign and the grouping; ".8" it never reads as a
     * number, so "8-day" stays glued: a code.
     */
    @Test
    void aGluedNumberIsNeverCheckedAsAPartOfItself() {
        assertThat(refusal(periodic("the -15-day threshold"))).contains(Reason.FIGURE);
        assertThat(refusal(periodic("a .8-day reading"))).contains(Reason.CODE);
        assertThat(refusal(periodic("the 1,015.0-day threshold"))).contains(Reason.FIGURE);
        assertThat(refusal(periodic("the 1,015.0day threshold"))).contains(Reason.FIGURE);
        // a grouped number the evidence backs passes whole
        Case total = new Case("a total of 41,200.0EUR", STOCK.replace("\"unit\":\"j\"", "\"unit\":\"EUR\"")
            .replace("\"value\":8.0", "\"value\":41200.0"), STOCK_MESSAGE);
        assertThat(refusal(total)).isEmpty();
        assertThat(refusal(new Case("a total of 41,201.0EUR", total.evidence(), STOCK_MESSAGE)))
            .contains(Reason.FIGURE);
    }

    /** The stock decision whose value is {@code value} in {@code unit}: that number is backed, its negative is not. */
    static Case valued(String phrase, String unit, String value) {
        return new Case(phrase, STOCK.replace("\"unit\":\"j\"", "\"unit\":\"" + unit + "\"")
            .replace("\"value\":8.0", "\"value\":" + value), STOCK_MESSAGE);
    }

    /**
     * A number glued or hyphenated to its unit is parted from it before the figure rule, which then reads its sign,
     * its grouping and its decimals as it reads any number: 20 is backed, −20 (U+2212 or "-") and 1,020.0 are not. A
     * number after a decimal point stays glued, a code: the figure rule never reads ".5" as a number.
     */
    @Test
    void aGluedNumberIsReadByTheFigureRule() {
        assertThat(refusal(valued("the \u221220-day threshold", "days", "20"))).contains(Reason.FIGURE);
        assertThat(refusal(valued("the -20-day threshold", "days", "20"))).contains(Reason.FIGURE);
        assertThat(refusal(valued("the 1,020.0-day threshold", "days", "20"))).contains(Reason.FIGURE);
        assertThat(refusal(valued("a fall of -450EUR", "EUR", "450"))).contains(Reason.FIGURE);
        assertThat(refusal(valued("a .5-day reading", "days", "5"))).contains(Reason.CODE);
        assertThat(refusal(valued("the 20-day threshold", "days", "20"))).isEmpty();
        assertThat(refusal(valued("a total of 41,200.0EUR", "EUR", "41200.0"))).isEmpty();
        assertThat(refusal(valued("a fall of 450EUR", "EUR", "450"))).isEmpty();
        assertThat(refusal(stock("le seuil de 8,0j"))).isEmpty();
    }

    /** The stock decision whose one value is a decline of 27 %: -27.0 is backed, 27 is not. */
    static Case decline(String phrase) {
        return valued(phrase, "%", "-27.0");
    }

    /**
     * #2320: a magnitude a decline word governs — the word, then « de », « d' », « by » or « of » or nothing, then the
     * number; or the number, then « de moins » or « lower » — is the negative figure it states: fr and en, each word, at
     * the precision the figure rule accepts, a decimal comma or point kept inside its clause.
     */
    @ParameterizedTest
    @ValueSource(strings = {
        "le CA est en baisse de 27 %", "il a baissé de 27,0 %", "un recul de 27 %", "le CA recule de 27 %",
        "une chute de 27 %", "le CA a chuté de 27 %", "une diminution de 27 %", "le CA diminue de 27 %",
        "a decrease of 27%", "sales decreased by 27.0%", "a decline of 27%", "sales declined 27%",
        "a drop of 27%", "sales dropped 27%", "sales fell 27%", "a fall of 27%", "sales are down 27%",
        "Roulements : le trimestre à date est en baisse de 27 %, pour 30 par jour",
        "une régression de 27 %", "un repli de 27 %", "une perte de 27 %", "sales slipped 27%", "sales shrank 27%",
        "27 % de moins", "27% lower",
        // a rise word governing nothing does not matter
        "en baisse de 27 % après une hausse", "down 27% after a rise",
        // nor a negation bound to no decline word, nor the restrictive « ne … que »
        "en baisse de 27 % sans ligne contestée", "down 27% with no disputed line", "le CA ne baisse que de 27 %"})
    void aMagnitudeBesideADeclineWordIsItsNegativeFigure(String phrase) {
        assertThat(refusal(decline(phrase))).isEmpty();
    }

    /** #2320: beside a rise word, alone, in another clause, negated, or of another size, the magnitude stays unbacked. */
    @ParameterizedTest
    @ValueSource(strings = {
        "une hausse de 27 %", "le CA a augmenté de 27 %", "une augmentation de 27 %", "une progression de 27 %",
        "le CA monte de 27 %",
        "an increase of 27%", "sales increased 27%", "a rise of 27%", "sales rose 27%", "sales grew 27%",
        "sales are up 27%", "a gain of 27%",
        "27 %", "le trimestre à 27 %", "27%", "the quarter at 27%",
        // a decline word in the clause that governs another word: a level is never a magnitude
        "le CA remonte de 27 % après sa chute", "sales fell to 27%", "le CA baissera jusqu'à 27 %", "en baisse, à 27 %",
        // the decline word in another clause
        "en baisse ; 27 % du trimestre", "down; 27% of the quarter", "en baisse (27 %)",
        // negated
        "le CA ne baisse pas de 27 %", "le CA n'a pas baissé de 27 %", "sales did not decline 27%",
        "le CA n'est pas en baisse de 27 %", "sales are not down 27%", "not 27% lower",
        // another magnitude: never backed by some other negative figure
        "en baisse de 28 %", "en baisse de 26,9 %", "down 27.1%"})
    void aMagnitudeElsewhereStaysUnbacked(String phrase) {
        assertThat(refusal(decline(phrase))).contains(Reason.FIGURE);
    }

    /** A decline of 27 % whose message holds -10 too: a sign wrongly given to another number would back it. */
    static Case declineAndMinusTen(String phrase) {
        return new Case(phrase, decline("").evidence(), "Roulements : -27 % sous le seuil de -10");
    }

    /** #2320: only the number the decline word governs is its magnitude; a level or a duration in its clause is not. */
    @ParameterizedTest
    @ValueSource(strings = {
        "en baisse de 27 % depuis 10 jours", "le CA baissera jusqu'à 10 %", "le CA baisse, à 10 %", "sales fell to 10%",
        "sales fell 27% in 10 days", "le CA baisse à 10 %"})
    void onlyTheGovernedNumberIsSigned(String phrase) {
        assertThat(refusal(declineAndMinusTen("en baisse de 27 %, sous -10"))).isEmpty();
        assertThat(refusal(declineAndMinusTen(phrase))).contains(Reason.FIGURE);
    }

    /** #2320: a space-grouped magnitude is one number: the negative of 2480 must be backed, never of its parts. */
    @Test
    void aGroupedMagnitudeIsSignedWhole() {
        Case parts = new Case("une baisse de 2 480 EUR", valued("", "EUR", "480").evidence(), "A-1002 : -2 jours");
        assertThat(refusal(parts)).contains(Reason.FIGURE);
        assertThat(refusal(valued("une baisse de 2 480 EUR", "EUR", "-2480"))).isEmpty();
    }

    /** #2320: the precision the figure rule accepts: -22.1 backs a decline of 22.1 and of 22, not of 22.2. */
    @Test
    void aDeclineIsReadAtThePhrasesPrecision() {
        assertThat(refusal(valued("sales decreased by 22.1%", "%", "-22.1"))).isEmpty();
        assertThat(refusal(valued("une baisse de 22,1 %", "%", "-22.1"))).isEmpty();
        assertThat(refusal(valued("une baisse de 22 %", "%", "-22.1"))).isEmpty();
        assertThat(refusal(valued("une baisse de 22,2 %", "%", "-22.1"))).contains(Reason.FIGURE);
        assertThat(refusal(valued("un recul de 11 700 EUR", "EUR", "-11700"))).isEmpty();
        assertThat(refusal(valued("un recul de 11 701 EUR", "EUR", "-11700"))).contains(Reason.FIGURE);
    }

    /**
     * #2320: a figure backed as written stays itself — a positive one beside a decline word as before — and a decline's
     * magnitude never backs the same magnitude in a rise clause of the same phrase.
     */
    @Test
    void aDeclineBacksOnlyItsOwnClause() {
        assertThat(refusal(decline("en baisse de 27 %, contre 8 jours de stock"))).isEmpty();
        assertThat(refusal(decline("en baisse de 27 %, après une hausse de 27 %"))).contains(Reason.FIGURE);
        assertThat(refusal(decline("down 27%, after a 27% rise"))).contains(Reason.FIGURE);
        // a positive figure stays backed as written: the check reads no sign of a figure the evidence holds
        assertThat(refusal(valued("en baisse de 27 %", "%", "27.0"))).isEmpty();
    }

    /** A word of the corpus glued to a part of the number ("1j" in the message) backs no other figure. */
    @Test
    void aCorpusWordInsideAGluedNumberBacksNothing() {
        assertThat(refusal(new Case("le seuil de 99,1j", STOCK, "A-1002 : marge de 1j"))).contains(Reason.FIGURE);
    }

    /**
     * A glued token the corpus holds as a word — a key's value quoted verbatim — is that word, never a number parted
     * from a unit of the evidence: "20kg" names the family, though kg is a value's unit and 20 backs no figure.
     */
    @Test
    void aGluedTokenTheCorpusHoldsAsAWordStaysWhole() {
        String family = valued("", "kg", "8.0").evidence().replace("\"entrepot\":\"Lyon\"", "\"entrepot\":\"20kg\"");
        assertThat(refusal(new Case("the 20kg family", family, STOCK_MESSAGE))).isEmpty();
        assertThat(refusal(new Case("the 21kg family", family, STOCK_MESSAGE))).contains(Reason.FIGURE);
        assertThat(refusal(new Case("the 20 kg family", family, STOCK_MESSAGE))).contains(Reason.FIGURE);
    }

    /** {@code days}, the one unit the hub coins (a periods entry's days), has a singular; no other unit has one. */
    @Test
    void daysAloneHasASingular() {
        assertThat(refusal(valued("the 20day threshold", "days", "20"))).isEmpty();
        assertThat(refusal(valued("the 20-days threshold", "days", "20"))).isEmpty();
        assertThat(refusal(valued("15-unit", "units", "15"))).contains(Reason.CODE);
        assertThat(refusal(valued("15-unit", "unit", "15"))).isEmpty();
    }

    @Test
    void theSingularRuleAddsNoPluralToASingularUnit() {
        Case eur = new Case("the 8eurs reading", STOCK.replace("\"unit\":\"j\"", "\"unit\":\"EUR\""), STOCK_MESSAGE);
        assertThat(refusal(eur)).contains(Reason.CODE);
        assertThat(refusal(new Case("the 8eur reading", eur.evidence(), STOCK_MESSAGE))).isEmpty();
    }

    /**
     * A periodic decision (#2304): its days cited with the window they were cut at, as the evidence writes it — the
     * window object and the definition's window, the coverage last, an instant in UTC (22:00, 23:00 in Paris).
     */
    static final String PERIODIC = """
        {"metric":{"name":"croissance","as_of":"2026-11-10T22:00:41.512304Z","generation":418,\
        "computed_at":"2026-11-10T22:01:03.208611Z","definition_version":1},\
        "values":[{"unit":"days","value":40,"column":"trimestre_days","window":{"days":40,"entry":"trimestre",\
        "current_end":"2026-11-10","previous_end":"2026-08-10","current_start":"2026-10-01",\
        "coverage_as_of":"2026-11-10T22:00:00Z","previous_start":"2026-07-01"},"definition":"over date_piece, the \
        quarter to date against the previous quarter to the same day (Europe/Paris): the complete days in the current \
        window; current [2026-10-01, 2026-11-10), previous [2026-07-01, 2026-08-10), 40 complete days, coverage \
        2026-11-10T22:00:00Z"}],"subject":{"famille":"Outillage"},"disputed":0,"condition":["trimestre_days>=20"],\
        "entered_since":{"period_started":[{"entry":"trimestre","start":"2026-10-01"}]}}""";

    static Case periodicWindow(String phrase) {
        return new Case(phrase, PERIODIC, "Outillage : 40 jours du trimestre");
    }

    /**
     * A periodic value's coverage is an instant in UTC, as the metric's {@code as_of}: the reader sees it in their own
     * time, never as the evidence writes it. Neither its window's {@code coverage_as_of} nor the coverage its
     * definition ends with backs a phrase; its days and its four bounds, which the reader sees, still do.
     */
    @Test
    void aPeriodicValuesCoverageInstantBacksNothing() {
        assertThat(refusal(periodicWindow("covered up to 2026-11-10T22:00:00Z"))).contains(Reason.CODE);
        assertThat(refusal(periodicWindow("the window is covered up to 22:00:00Z"))).contains(Reason.CODE);
        assertThat(refusal(periodicWindow("the window is covered up to 22:00"))).contains(Reason.FIGURE);
        assertThat(refusal(periodicWindow("Outillage counts 40 complete days, from 2026-10-01 to 2026-11-10"))).isEmpty();
        assertThat(refusal(periodicWindow("the previous window ran from 2026-07-01 to 2026-08-10"))).isEmpty();
        assertThat(refusal(periodicWindow("the 40-day quarter to date"))).isEmpty();
    }

    /**
     * #2362: a definition's parts say it again, cut up for the app, and the check reads none of them: the corpus is
     * the one without them. A periodic formula's last part is its window, coverage instant included, which the check
     * takes out of the definition: through a part it would back « 22:00:00Z ».
     */
    @Test
    void aDefinitionsPartsBackNothing() {
        ObjectNode evidence = (ObjectNode) DecisionReading.tree(PERIODIC);
        ((ObjectNode) evidence.get("values").get(0)).putArray("parts")
            .add("over date_piece, the quarter to date against the previous quarter to the same day (Europe/Paris): "
                + "the complete days in the current window")
            .add("current [2026-10-01, 2026-11-10), previous [2026-07-01, 2026-08-10), 40 complete days, coverage "
                + "2026-11-10T22:00:00Z");
        String parted = evidence.toString();
        assertThat(refusal(new Case("covered up to 2026-11-10T22:00:00Z", parted, "Outillage : 40 jours du trimestre")))
            .contains(Reason.CODE);
        assertThat(refusal(new Case("the window is covered up to 22:00:00Z", parted, "Outillage : 40 jours du trimestre")))
            .contains(Reason.CODE);
        ExplanationCheck.Corpus with = ExplanationCheck.corpus(DecisionReading.tree(parted), null);
        ExplanationCheck.Corpus without = ExplanationCheck.corpus(DecisionReading.tree(PERIODIC), null);
        assertThat(with.words()).isEqualTo(without.words());
        assertThat(with.backed()).isEqualTo(without.backed());
        assertThat(with.quotable()).isEqualTo(without.quotable());
        assertThat(with.joined()).isEqualTo(without.joined());
    }

    /**
     * The same window an Entity joins (#2304): cited in {@code metrics[].values[]} and {@code formulas[]}, its coverage
     * is an instant in UTC there too, and backs nothing; its days and bounds still do. The condition's value stays in
     * {@code values}, without a window: without it the condition has no reading, and nothing is explained (#2326).
     */
    private static Case joinedWindow(String phrase) {
        ObjectNode evidence = (ObjectNode) DecisionReading.tree(PERIODIC);
        JsonNode value = evidence.get("values").get(0).deepCopy();
        ((ObjectNode) evidence.get("values").get(0)).remove("window");
        ((ObjectNode) evidence.get("values").get(0)).put("definition", "the complete days");
        ArrayNode formulas = evidence.putArray("formulas");
        formulas.add(value.deepCopy());
        ObjectNode metric = evidence.putArray("metrics").addObject();
        metric.putArray("values").add(value);
        return new Case(phrase, evidence.toString(), "Outillage : 40 jours du trimestre");
    }

    @Test
    void aJoinedWindowsCoverageInstantBacksNothing() {
        assertThat(refusal(joinedWindow("covered up to 2026-11-10T22:00:00Z"))).contains(Reason.CODE);
        assertThat(refusal(joinedWindow("the window is covered up to 22:00:00Z"))).contains(Reason.CODE);
        assertThat(refusal(joinedWindow("the window is covered up to 22:00"))).contains(Reason.FIGURE);
        assertThat(refusal(joinedWindow("Outillage counts 40 complete days, from 2026-10-01 to 2026-11-10"))).isEmpty();
        assertThat(refusal(joinedWindow("the 40-day quarter to date"))).isEmpty();
    }

    /** A decision of the real-model lane: its message and its evidence, as the fixture holds them. */
    static Case fixture(String name, String phrase) {
        String path = "/inbox/explanation/" + name;
        try (InputStream in = ExplanationCheckTest.class.getResourceAsStream(path)) {
            assertThat(in).as("the fixture %s", path).isNotNull();
            JsonNode d = DecisionReading.tree(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            return new Case(phrase, d.get("evidence").toString(), d.get("message").asText());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** A condition on a date: its operand is a day, its value another. */
    static final String DUE = """
        {"metric":{"name":"m","generation":3},"values":[{"column":"due","value":"2026-11-20","unit":null,\
        "definition":"max(due), by code"}],"subject":{"code":"K-7"},"disputed":0,"condition":["due<2026-12-01"]}""";

    /**
     * #2326, #2321: the hub states the condition and what ends it; a sentence that states a threshold — a condition's
     * operand that no value of the evidence holds — is refused, whatever the words around it, the figure alone, a
     * decline's magnitude, or a day. Each sentence below was accepted before: its threshold is in the evidence.
     */
    static Stream<Case> statesAThreshold() {
        return Stream.of(
            stock("sous le seuil de 15"),
            stock("A-1002 à Lyon : 8 jours de stock, 7 sous le seuil de 15"),
            stock("la décision prendrait fin à `couverture >= 15`"),
            stock("1. A-1002 à Lyon : 8 jours.\n2. Fin à 15 jours ou plus."),
            periodic("the 15-day threshold"),
            fixture("two-line-when.json", "CLT-1042 : CA 2480 EUR, au-dessus de 1000 EUR"),
            fixture("two-line-when.json", "CLT-1042 : un CA de 2480 EUR pour un minimum de 1 000 EUR"),
            fixture("two-line-when-bare.json", "CLT-1042 : le taux de marge de 34 % dépasse 30 %"),
            // #2321's sentences, on its decision: trimestre_days>=20
            fixture("growth-threshold.json", "The decision ends with fewer than 20 days remaining."),
            fixture("growth-threshold.json", "Le nombre de jours doit être inférieur à 20."),
            // the threshold -10 said as a decline's size
            fixture("growth-threshold.json", "Outillage : une baisse de 22,1 %, contre une baisse de 10 % attendue"),
            new Case("due before 2026-12-01", DUE, "K-7"));
    }

    @ParameterizedTest
    @MethodSource
    void statesAThreshold(Case c) {
        assertThat(refusal(c)).contains(Reason.CONDITION);
    }

    /**
     * #2326: a sentence saying only what the evidence shows passes — the values, a column operand's value, a figure of
     * the message, a class, a contains' text — and so does a figure a threshold shares with a value.
     */
    static Stream<Case> saysWhatTheEvidenceShows() {
        return Stream.of(
            fixture("two-line-when.json", "CLT-1042 : un CA de 2480 EUR et un taux de marge de 34 %."),
            fixture("two-line-when-bare.json", "CLT-1042 a un CA de 2 480 EUR et une marge de 34 %."),
            fixture("growth-threshold.json", "Outillage : le CA du trimestre est en baisse de 22,1 %, sur 40 jours."),
            fixture("growth-main.json", "Outillage : 41200 EUR ce trimestre contre 52900 EUR."),
            fixture("quarter-decline.json", "Roulements : une baisse de 27 %, 1970 € contre 2700 €."),
            stock("A-1002 à Lyon : 8 jours de stock, 240 unités pour 30 par jour"),
            q4("NTE-MS-01 entre en Q4 à Nantes"),
            new Case("le libellé contient 6204", CONTAINS, "m"),
            new Case("due on 2026-11-20", DUE, "K-7"),
            valued("15 units", "units", "15"));
    }

    @ParameterizedTest
    @MethodSource
    void saysWhatTheEvidenceShows(Case c) {
        assertThat(refusal(c)).isEmpty();
    }

    /** The stock decision on {@code condition}, its one value {@code value}: no margin, which would state a threshold. */
    static Case on(String phrase, String condition, String value, String message) {
        return new Case(phrase, STOCK.replace("\"couverture < 15\"", "\"" + condition + "\"")
            .replace("\"value\":8.0", "\"value\":" + value)
            .replaceFirst("\"margin\":\\{[^}]*},", ""), message);
    }

    /**
     * Code review of #2326: a figure the sentence may write for another reason is never refused as a threshold — the
     * disputed count, a figure of the message, a window's days — though it equals one.
     */
    @Test
    void aFigureBackedOtherwiseIsNoThreshold() {
        Case lateTwo = new Case("2 lignes sont contestées", STOCK.replace("\"couverture < 15\"", "\"couverture >= 2\"")
            .replace("\"disputed\":0", "\"disputed\":2"), STOCK_MESSAGE);
        assertThat(refusal(lateTwo)).isEmpty();
        assertThat(refusal(on("8 jours, seuil 15", "couverture < 15", "8.0", "A-1002 : 8 jours, seuil 15"))).isEmpty();
        assertThat(refusal(on("8 jours, seuil 15", "couverture < 15", "8.0", "A-1002 : 8 jours"))).contains(Reason.CONDITION);
        // a window's days (#2304) equal to the days threshold
        assertThat(refusal(new Case("Outillage counts 20 complete days", PERIODIC.replace("\"days\":40", "\"days\":20"),
            "Outillage"))).isEmpty();
    }

    /**
     * Code review of #2326: no rounding on either side. A value is the threshold's figure only when it equals it at the
     * token's precision; a threshold is stated only by a token equal to it.
     */
    @Test
    void aThresholdIsMatchedExactly() {
        assertThat(refusal(on("sous le seuil de 15", "couverture < 15", "14.6", "A-1002"))).contains(Reason.CONDITION);
        assertThat(refusal(on("14,6 jours", "couverture < 15", "14.6", "A-1002"))).isEmpty();
        assertThat(refusal(on("au-dessus de 4 500", "couverture > 4500", "4500.40", "A-1002"))).contains(Reason.CONDITION);
        assertThat(refusal(on("4 500,40 commandés", "couverture > 4500", "4500.40", "A-1002"))).isEmpty();
        assertThat(refusal(on("15 jours", "couverture >= 15", "15", "A-1002"))).isEmpty();
        assertThat(refusal(on("environ 3 jours", "couverture < 2.5", "8.0", "A-1002"))).isNotEqualTo(Optional.of(Reason.CONDITION));
        assertThat(refusal(on("sous 2,5 jours", "couverture < 2.5", "8.0", "A-1002"))).contains(Reason.CONDITION);
        assertThat(refusal(on("0 jour de retard", "couverture > 0.4", "8.0", "A-1002"))).isNotEqualTo(Optional.of(Reason.CONDITION));
        assertThat(refusal(on("au-dessus de 0,4", "couverture > 0.4", "8.0", "A-1002"))).contains(Reason.CONDITION);
    }

    /** The same rule reads a message: 14.6 does not make its « 15 » a value; 4500 does make « 4 500 » one. */
    @Test
    void aMessageStatesAThresholdByTheSameRule() {
        assertThat(messageStatesAThreshold(on("", "couverture < 15", "14.6", "A-1002 : sous 15 jours"))).isTrue();
        assertThat(messageStatesAThreshold(on("", "couverture < 15", "14.6", "A-1002 : 14,6 jours"))).isFalse();
        assertThat(messageStatesAThreshold(on("", "couverture > 4500", "4500", "P-1003 : 4 500 €"))).isFalse();
        assertThat(messageStatesAThreshold(on("", "couverture > 4500", "5090", "P-1003 dépasse 4 500 € — 5090 €"))).isTrue();
        // a figure that rounds to a threshold is none
        assertThat(messageStatesAThreshold(on("", "couverture < 2.5", "8.0", "A-1002 : 3 jours"))).isFalse();
    }

    private static boolean messageStatesAThreshold(Case c) {
        return ExplanationCheck.corpus(DecisionReading.tree(c.evidence()), null).statesAThreshold(c.message());
    }

    /** Code review of #2326: a date-time value counts for its day: « on 2026-12-01 » is the value's, not the threshold's. */
    @Test
    void aDateTimeValueCountsForItsDay() {
        String due = DUE.replace("\"2026-11-20\"", "\"2026-12-01T09:00:00Z\"").replace("due<2026-12-01", "due>=2026-12-01");
        assertThat(refusal(new Case("due on 2026-12-01", due, "K-7"))).isEmpty();
        String early = DUE.replace("\"2026-11-20\"", "\"2026-11-20T09:00:00Z\"");
        assertThat(refusal(new Case("due before 2026-12-01", early, "K-7"))).contains(Reason.CONDITION);
    }

    /**
     * Code review of #2326: a condition the hub cannot read — it names a column the evidence holds no value of, or it
     * does not parse — has no reading: the decision is not explainable, so nothing of it reaches the model unchecked.
     */
    @Test
    void anUnreadableConditionIsNotExplainable() {
        assertThat(explainable(STOCK.replace("couverture < 15", "stock_min < 15"))).isFalse();
        assertThat(explainable(STOCK.replace("couverture < 15", "couverture"))).isFalse();
        assertThat(refusal(stock("8 jours").evidence().replace("couverture < 15", "stock_min < 15")))
            .contains(Reason.EVIDENCE);
    }

    private static Optional<Reason> refusal(String evidence) {
        return verdict("8 jours", evidence, STOCK_MESSAGE);
    }

    /** The check's verdict on {@code phrase} about an entry: the corpus of its evidence and message, as the door builds it. */
    static Optional<Reason> verdict(String phrase, String evidenceJson, String message) {
        return verdict(phrase, evidenceJson, null, null, message);
    }

    /** The same for a decision that carries {@code bandJson}, its model input written in {@code lang} (#2327). */
    static Optional<Reason> verdict(String phrase, String evidenceJson, String bandJson, String lang, String message) {
        ExplanationCheck.Corpus corpus = ExplanationCheck.corpus(DecisionReading.tree(evidenceJson),
            BandDescent.of(bandJson, lang));
        return ExplanationCheck.refusal(phrase, corpus == null ? null : corpus.with(message));
    }

    private static Optional<Reason> refusal(Case c) {
        return verdict(c.phrase(), c.evidence(), c.message());
    }

    @Test
    void theEvidenceOfAMetricDecisionIsExplainable() {
        assertThat(explainable(STOCK)).isTrue();
        assertThat(explainable(Q4)).isTrue();
        assertThat(explainable(disputed(2))).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "[]", "{}", "not json", "2"})
    void anythingElseIsNot(String evidence) {
        assertThat(explainable(evidence)).isFalse();
    }

    @Test
    void norANullNoMetricOrAnUnreadableDisputedCount() {
        assertThat(explainable(null)).isFalse();
        assertThat(explainable(STOCK.replace("\"metric\":", "\"metrique\":"))).isFalse();
        assertThat(explainable(STOCK.replace("\"disputed\":0,", ""))).isFalse();
        assertThat(explainable(STOCK.replace("\"disputed\":0", "\"disputed\":\"2\""))).isFalse();
        assertThat(explainable(STOCK.replace("\"disputed\":0", "\"disputed\":-1"))).isFalse();
        assertThat(explainable(STOCK.replace("\"disputed\":0", "\"disputed\":1.5"))).isFalse();
    }

    /** A band descent's evidence has no condition: no entry reading is built, so the model is not asked (#2301). */
    @Test
    void anEvidenceWithoutConditionIsNotExplainable() {
        String descent = STOCK.replace(",\"condition\":[\"couverture < 15\"]", "")
            .replace(",\"entered_since\":{\"last_outside_generation\":11}", "");
        assertThat(descent).doesNotContain("condition");
        assertThat(explainable(descent)).isFalse();
        assertThat(explainable(STOCK.replace("[\"couverture < 15\"]", "\"couverture < 15\""))).isFalse();
        assertThat(explainable(STOCK.replace("[\"couverture < 15\"]", "null"))).isFalse();
    }

    private static boolean explainable(String evidence) {
        return ExplanationCheck.explainable(evidence, null);
    }

    @Test
    void theWireNamesAreLowerCase() {
        assertThat(Stream.of(Reason.values()).map(Reason::wire)).containsExactly(
            "empty", "length", "figure", "condition", "identifier", "code", "class", "dispute", "evidence");
    }
}
