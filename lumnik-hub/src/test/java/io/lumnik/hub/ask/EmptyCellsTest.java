package io.lumnik.hub.ask;

import static org.assertj.core.api.Assertions.assertThat;

import io.lumnik.extraction.spi.ask.SchemaCard;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** #2883: a customer without a city is not in Lyon either: a negation keeps the rows whose cell is empty. */
class EmptyCellsTest {

    private static final String QUESTION = "Combien de clients ne sont pas à Lyon ?";

    private static String kept(String sql, String question) {
        return EmptyCells.kept(sql, question, new SchemaCard("x", List.of()));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
        SELECT * FROM t WHERE "ville" != 'Lyon'                | SELECT * FROM t WHERE "ville" IS DISTINCT FROM 'Lyon'
        SELECT * FROM t WHERE c.ville <> 'Lyon' AND a = 1      | SELECT * FROM t WHERE c.ville IS DISTINCT FROM 'Lyon' AND a = 1
        SELECT * FROM t WHERE lower(ville) <> 'lyon'           | SELECT * FROM t WHERE lower(ville) IS DISTINCT FROM 'lyon'
        SELECT * FROM t WHERE ville<>'L''Isle'                 | SELECT * FROM t WHERE ville IS DISTINCT FROM 'L''Isle'
        SELECT * FROM t WHERE "note" NOT ILIKE '%pompe%'       | SELECT * FROM t WHERE ("note" NOT ILIKE '%pompe%' OR "note" IS NULL)
        SELECT * FROM t WHERE c."note" not like '%pompe%'      | SELECT * FROM t WHERE (c."note" not like '%pompe%' OR c."note" IS NULL)
        SELECT * FROM t WHERE lower(c.note) NOT LIKE '%pompe%' | SELECT * FROM t WHERE (lower(c.note) NOT LIKE '%pompe%' OR lower(c.note) IS NULL)
        SELECT * FROM t WHERE note::text NOT ILIKE '%pompe%'   | SELECT * FROM t WHERE (note::text NOT ILIKE '%pompe%' OR note::text IS NULL)
        SELECT * FROM t WHERE note NOT ILIKE '50!%' ESCAPE '!' | SELECT * FROM t WHERE (note NOT ILIKE '50!%' ESCAPE '!' OR note IS NULL)
        SELECT * FROM t WHERE ville NOT IN ('Lyon', 'Paris')   | SELECT * FROM t WHERE (ville NOT IN ('Lyon', 'Paris') OR ville IS NULL)
        SELECT * FROM t WHERE NOT (ville = 'Lyon')             | SELECT * FROM t WHERE (NOT (ville = 'Lyon') OR ville IS NULL)
        SELECT * FROM t WHERE NOT ville = 'Lyon' LIMIT 5       | SELECT * FROM t WHERE (NOT ville = 'Lyon' OR ville IS NULL) LIMIT 5
        SELECT * FROM t WHERE NOT (c.note ILIKE '%pompe%')     | SELECT * FROM t WHERE (NOT (c.note ILIKE '%pompe%') OR c.note IS NULL)
        SELECT * FROM t WHERE NOT ville IN ('Lyon')            | SELECT * FROM t WHERE (NOT ville IN ('Lyon') OR ville IS NULL)
        SELECT * FROM t WHERE a <> 'x' AND b NOT ILIKE '%y%'   | SELECT * FROM t WHERE a IS DISTINCT FROM 'x' AND (b NOT ILIKE '%y%' OR b IS NULL)
        SELECT * FROM t WHERE a <> 'x'::text AND b = 1         | SELECT * FROM t WHERE a IS DISTINCT FROM 'x'::text AND b = 1
        SELECT COUNT(*) FILTER (WHERE a <> 'x') FROM t         | SELECT COUNT(*) FILTER (WHERE a IS DISTINCT FROM 'x') FROM t
        """)
    void aNegationKeepsTheEmptyCells(String sql, String expected) {
        assertThat(kept(sql, QUESTION)).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT * FROM t WHERE ville = 'Lyon'",
        "SELECT * FROM t WHERE debit <> credit",
        "SELECT * FROM t WHERE montant <> 0",
        "SELECT * FROM t HAVING SUM(a) <> SUM(b)",
        // the values themselves are what these list: an empty one is none
        "SELECT ville, COUNT(*) AS n FROM t WHERE ville <> 'Lyon' GROUP BY ville ORDER BY n DESC LIMIT 3",
        "SELECT c.\"ville\", COUNT(*) FROM t c WHERE c.\"ville\" NOT IN ('Lyon') GROUP BY c.\"segment\", c.\"ville\"",
        "SELECT DISTINCT ville FROM t WHERE ville NOT ILIKE '%lyon%'",
        // a filled cell is what these ask for
        "SELECT * FROM t WHERE email <> ''",
        "SELECT * FROM t WHERE email <> '  '",
        "SELECT * FROM t WHERE email NOT LIKE ''",
        "SELECT * FROM t WHERE email NOT LIKE '%'",
        "SELECT * FROM t WHERE email NOT IN ('', 'N/A')",
        "SELECT * FROM t WHERE code NOT IN (SELECT client FROM u)",
        "SELECT * FROM t WHERE NOT EXISTS (SELECT 1 FROM u WHERE u.a = 'x')",
        "SELECT * FROM t WHERE NOT (a = 'x' OR b = 'y')",
        // a row of the other table that an outer join did not find is no row whose cell is empty
        "SELECT * FROM t LEFT JOIN u ON u.id = t.id WHERE u.ville <> 'Lyon'",
        "SELECT * FROM t WHERE a = 'ville <> ''Lyon'''",
        // PostgreSQL chains no IS: the query reads its empty cells itself
        "SELECT * FROM t WHERE ville <> 'Lyon' IS NOT FALSE",
        "SELECT * FROM t WHERE ville <> 'Lyon'::text IS TRUE",
        "SELECT * FROM t WHERE ville IS DISTINCT FROM 'Lyon'"})
    void anythingElseIsLeftAsWritten(String sql) {
        assertThat(kept(sql, QUESTION)).isEqualTo(sql);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Combien de clients ne sont pas à Lyon ?", "Les clients pas à Lyon", "Tous les clients sauf ceux de Lyon",
        "Les clients hors Lyon", "How many customers are not in Lyon?", "Customers that aren't in Lyon", "All customers except Lyon",
        "Commandes non livrées", "Combien de commandes dont la note ne contient pas pompe ?"})
    void whatTheQuestionLeavesOut(String question) {
        assertThat(kept("SELECT * FROM t WHERE a <> 'x'", question)).endsWith("a IS DISTINCT FROM 'x'");
    }

    /** No negation, or a cell the question wants filled: the query keeps what it says. */
    @ParameterizedTest
    @ValueSource(strings = {"Quels clients sont dans une autre ville que Lyon ?", "Customers in another city than Lyon",
        "Customers in a city other than Lyon",
        "Combien de clients d'une autre ville que Lyon n'ont pas commandé ?", "Customers in another city than Lyon who have not ordered",
        "Les clients dont la ville est renseignée et n'est pas Lyon", "Clients dont la ville est connue, sauf Lyon",
        "Clients with a known city, not Lyon", "Clients dont la ville n'est pas vide et n'est pas Lyon", "", "  "})
    void theQuestionsThatWantAValue(String question) {
        String sql = "SELECT * FROM t WHERE a <> 'x' AND b NOT ILIKE '%y%'";
        assertThat(kept(sql, question)).isEqualTo(sql);
    }

    /** The cell to fill is another column's, and the query says so: the city may still be empty. */
    @Test
    void anotherColumnFilledDoesNotFillThisOne() {
        assertThat(kept("SELECT COUNT(*) FROM t WHERE email IS NOT NULL AND ville <> 'Lyon'",
            "Combien de clients dont l'email est renseigné ne sont pas à Lyon ?"))
            .isEqualTo("SELECT COUNT(*) FROM t WHERE email IS NOT NULL AND ville IS DISTINCT FROM 'Lyon'");
        assertThat(kept("SELECT COUNT(*) FROM t WHERE ville <> 'Lyon'", "Combien de clients connus ne sont pas à Lyon ?"))
            .isEqualTo("SELECT COUNT(*) FROM t WHERE ville IS DISTINCT FROM 'Lyon'");
    }

    /** #2959 review: a filter on the email says nothing of the city the question wants known. */
    @ParameterizedTest
    @ValueSource(strings = {
        "Combien de clients ont un email renseigné et une ville connue qui n'est pas Lyon ?",
        "Combien de clients ont une ville connue qui n'est pas Lyon et un email renseigné ?",
        "Combien de clients avec un email dont la ville est connue et n'est pas Lyon ?",
        "How many customers with an email and a known ville are not in Lyon?",
        "Combien de clients dont la commune est renseignée ne sont pas à Lyon ?"})
    void aFilterOnAnotherColumnDoesNotSayTheCityMayBeEmpty(String question) {
        String sql = "SELECT COUNT(*) FROM connector.v_client WHERE email IS NOT NULL AND ville <> 'Lyon'";
        assertThat(kept(sql, question)).isEqualTo(sql);
    }

    /** « ville » names both columns: the one filled may be the other. */
    @Test
    void aWordThatNamesTwoColumnsSaysNothing() {
        String sql = "SELECT COUNT(*) FROM connector.v_client WHERE ville_livraison IS NOT NULL AND ville <> 'Lyon'";
        assertThat(kept(sql, "Les clients avec une ville connue qui n'est pas Lyon")).isEqualTo(sql);
        String two = "SELECT COUNT(*) FROM connector.v_client WHERE ville_a IS NOT NULL AND ville_b IS NOT NULL AND ville_c <> 'Lyon'";
        assertThat(kept(two, "Les clients avec une ville connue qui n'est pas Lyon")).isEqualTo(two);
    }

    /** #2959 second review: the filled cell is the one compared, of the same table's row, and on every row the query keeps. */
    @ParameterizedTest
    @ValueSource(strings = {
        "FROM connector.v_client a JOIN connector.v_client b ON b.parrain = a.code WHERE b.ville IS NOT NULL AND a.ville <> 'Lyon'",
        "FROM connector.v_client a, connector.v_client b WHERE b.parrain = a.code AND b.ville IS NOT NULL AND a.ville NOT IN ('Lyon')",
        "FROM connector.v_client a WHERE (a.ville IS NOT NULL OR a.email = 'x') AND a.ville <> 'Lyon'",
        "FROM connector.v_client a WHERE a.ville IS NOT NULL AND a.email = 'x' OR a.ville <> 'Lyon'",
        "FROM connector.v_client a WHERE NOT (a.ville IS NOT NULL) AND a.ville <> 'Lyon'",
        "FROM connector.v_client a WHERE a.ville <> 'Lyon' AND a.code IN (SELECT parrain FROM connector.v_client WHERE ville IS NOT NULL)",
        "FROM connector.v_client a WHERE a.ville <> 'Lyon' AND a.code IN (SELECT a.parrain FROM connector.v_client a WHERE a.ville IS NOT NULL)",
        "FROM connector.v_client a WHERE a.ville <> 'Lyon' AND CASE WHEN a.ville IS NOT NULL THEN true ELSE true END",
        "FROM connector.v_client a WHERE a.ville <> 'Lyon' AND (a.ville IS NOT NULL) IS NOT NULL",
        "FROM connector.v_client a JOIN connector.v_client b ON b.parrain = a.code WHERE b.ville IS NOT NULL AND lower(a.ville) <> 'lyon'",
        "FROM connector.v_client a JOIN connector.v_client b ON b.parrain = a.code WHERE b.ville IS NOT NULL AND a.ville::text NOT ILIKE '%lyon%'",
        "FROM connector.v_client a JOIN connector.v_client b ON b.parrain = a.code WHERE b.ville IS NOT NULL AND NOT (a.ville = 'Lyon')",
        // filled for sure: the condition as written keeps the very rows asked
        "FROM connector.v_client a WHERE a.ville IS NOT NULL AND a.ville <> 'Lyon'"})
    void theCityFilledElsewhereDoesNotFillTheOneCompared(String from) {
        String sql = "SELECT COUNT(*) " + from;
        assertThat(kept(sql, "Combien de clients ont une ville connue qui n'est pas Lyon ?")).isEqualTo(sql);
    }

    /** The alias and the function of a grouped column are not the column: « par segment » says nothing of the city. */
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT c.segment, COUNT(*) FROM connector.v_client c WHERE c.ville <> 'Lyon' GROUP BY c.segment",
        "SELECT lower(segment), COUNT(*) FROM connector.v_client WHERE lower(ville) <> 'lyon' GROUP BY lower(segment)",
        "SELECT segment::text, COUNT(*) FROM connector.v_client WHERE ville::text <> 'Lyon' GROUP BY segment::text"})
    void theGroupsAreOfAnotherColumn(String sql) {
        assertThat(kept(sql, "Combien de clients ne sont pas à Lyon par segment ?")).isEqualTo(sql.replace("<>", "IS DISTINCT FROM"));
    }

    /** The city under another name is the city: « connue » is said of it. */
    @Test
    void theCityRenamedIsTheCity() {
        SchemaCard card = new SchemaCard("x", List.of(new SchemaCard.Table("connector.v_client", "Client", List.of(new SchemaCard.Column("code", "text", "Code"),
            new SchemaCard.Column("parrain", "text", "Parrain"), new SchemaCard.Column("email", "text", "Email"), new SchemaCard.Column("ville", "text", "Ville")))));
        String filled = " AS v, a.email FROM connector.v_client a JOIN connector.v_client b ON b.parrain = a.code WHERE b.ville IS NOT NULL AND a.email IS NOT NULL) x WHERE x.v <> 'Lyon'";
        for (String city : List.of("a.ville", "upper(a.ville)")) {
            String sql = "SELECT COUNT(*) FROM (SELECT " + city + filled;
            assertThat(EmptyCells.kept(sql, "Combien de clients ont une ville connue qui n'est pas Lyon ?", card)).isEqualTo(sql);
        }
        assertThat(EmptyCells.kept("SELECT COUNT(*) FROM (SELECT a.ville" + filled, "Combien de clients dont l'email est renseigné ne sont pas à Lyon ?", card))
            .endsWith("x.v IS DISTINCT FROM 'Lyon'");
    }

    /** The city is another matter than the email, on whichever row the email is filled. */
    @Test
    void theOtherConditionIsStillRewritten() {
        assertThat(kept("SELECT email FROM t WHERE (email IS NOT NULL OR a = 1) AND lower(ville) <> 'lyon'", "Combien de clients dont l'email est renseigné ne sont pas à Lyon ?"))
            .isEqualTo("SELECT email FROM t WHERE (email IS NOT NULL OR a = 1) AND lower(ville) IS DISTINCT FROM 'lyon'");
        assertThat(kept("SELECT ville FROM t WHERE ville::text <> 'Lyon' GROUP BY ville", QUESTION)).isEqualTo("SELECT ville FROM t WHERE ville::text <> 'Lyon' GROUP BY ville");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "Combien de clients dont l'email est bien renseigné ne sont pas à Lyon ?",
        "How many customers with a known email are not in Lyon?",
        "How many customers whose email is known are not in Lyon?",
        "How many customers whose email is not empty are not in Lyon?",
        "Combien de clients dont le courriel est renseigné ne sont pas à Lyon ?",
        "Combien de clients dont l'email n'est pas vide ne sont pas à Lyon ?"})
    void theColumnTheQuestionWantsFilledIsTheOneTheQueryFills(String question) {
        SchemaCard card = new SchemaCard("x", List.of(new SchemaCard.Table("connector.v_client", "Client", List.of(
            new SchemaCard.Column("email", "text", "Courriel"), new SchemaCard.Column("ville", "text", "Ville")))));
        assertThat(EmptyCells.kept("SELECT COUNT(*) FROM connector.v_client c WHERE c.\"email\" IS NOT NULL AND c.ville <> 'Lyon'", question, card))
            .isEqualTo("SELECT COUNT(*) FROM connector.v_client c WHERE c.\"email\" IS NOT NULL AND c.ville IS DISTINCT FROM 'Lyon'");
    }

    @Test
    void nothingToRead() {
        assertThat(kept(null, QUESTION)).isNull();
        assertThat(kept("", QUESTION)).isEmpty();
        assertThat(kept("SELECT <> 'x'", null)).isEqualTo("SELECT <> 'x'");
        assertThat(kept("NOT ILIKE 'x'", QUESTION)).isEqualTo("NOT ILIKE 'x'");
    }
}
