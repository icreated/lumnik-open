package io.lumnik.hub.ask;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

/** #2899: a text of the question reaches the SQL as the text it is: its apostrophe, its {@code _} and its {@code %}. */
class AskedTextTest {

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
        Quel est le segment de Garage O'Brien ?          | SELECT s FROM t WHERE "nom" = 'Garage O'Brien'               | SELECT s FROM t WHERE "nom" = 'Garage O''Brien'
        Quel est le segment de Garage O'Brien ?          | SELECT s FROM t WHERE "nom" = 'Garage O''Brien'              | SELECT s FROM t WHERE "nom" = 'Garage O''Brien'
        Quel est le segment de garage o'brien ?          | SELECT s FROM t WHERE "nom" ILIKE '%O'Brien%' AND v = 'x'    | SELECT s FROM t WHERE "nom" ILIKE '%O''Brien%' AND v = 'x'
        Quel est le segment de Garage O’Brien ?          | SELECT s FROM t WHERE "nom" = 'Garage O'Brien'               | SELECT s FROM t WHERE "nom" = 'Garage O''Brien'
        La ville de L'Étoile d'Or ?                      | SELECT v FROM t WHERE nom = 'L'Étoile d'Or'                  | SELECT v FROM t WHERE nom = 'L''Étoile d''Or'
        O'Brien ou D'Angelo ?                            | SELECT v FROM t WHERE nom IN ('O'Brien', 'D'Angelo')         | SELECT v FROM t WHERE nom IN ('O''Brien', 'D''Angelo')
        O'Brien ou D'Angelo ?                            | SELECT v FROM t WHERE nom IN ('O''Brien', 'D'Angelo')        | SELECT v FROM t WHERE nom IN ('O''Brien', 'D''Angelo')
        Combien d'articles pour O'Brien ?                | SELECT COUNT(*) AS "Nombre d'articles" FROM t WHERE n = 'O'Brien' | SELECT COUNT(*) AS "Nombre d'articles" FROM t WHERE n = 'O''Brien'
        Quel est le prix d'achat moyen ?                 | SELECT AVG("prix d'achat") /* le prix d'achat /* l'x */ */ FROM t WHERE n = 'd'achat' | SELECT AVG("prix d'achat") /* le prix d'achat /* l'x */ */ FROM t WHERE n = 'd''achat'
        Combien d'articles ?                             | SELECT COUNT(*) FROM t WHERE n = 'x'                         | SELECT COUNT(*) FROM t WHERE n = 'x'
        Le segment de O'Brien ?                          | SELECT s FROM t WHERE nom = 'McO'Brienne'                    | SELECT s FROM t WHERE nom = 'McO'Brienne'
        """)
    void anApostropheOfTheQuestionIsDoubledOnce(String question, String sql, String expected) {
        assertThat(AskedText.apostrophesDoubled(sql, question)).isEqualTo(expected);
    }

    /** The model may say what it does in a comment: its apostrophe opens no literal. */
    @Test
    void anApostropheOfACommentIsNone() {
        String sql = "-- le prix d'achat\nSELECT AVG(\"prix d'achat\") FROM t";
        assertThat(AskedText.apostrophesDoubled(sql, "Quel est le prix d'achat moyen ?")).isEqualTo(sql);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
        dont la note contient « 50_mm » ?      | SELECT 1 FROM t WHERE "note" ILIKE '%50_mm%'                | SELECT 1 FROM t WHERE "note" ILIKE '%50\\_mm%'
        dont la note contient 50_MM ?          | SELECT 1 FROM t WHERE note LIKE '%50_mm%' AND a = 'b_c'     | SELECT 1 FROM t WHERE note LIKE '%50\\_mm%' AND a = 'b_c'
        dont la note contient « _ » ?          | SELECT 1 FROM t WHERE note LIKE '%_%'                       | SELECT 1 FROM t WHERE note LIKE '%\\_%'
        dont la note contient « 10% » ?        | SELECT 1 FROM t WHERE note LIKE '%10%%'                     | SELECT 1 FROM t WHERE note LIKE '%10\\%%'
        dont le chemin contient « C:\\tmp » ?  | SELECT 1 FROM t WHERE chemin NOT ILIKE '%C:\\tmp%'          | SELECT 1 FROM t WHERE chemin NOT ILIKE '%C:\\\\tmp%'
        dont la note contient « l'axe_2 » ?    | SELECT 1 FROM t WHERE note ILIKE '%l''axe_2%'               | SELECT 1 FROM t WHERE note ILIKE '%l''axe\\_2%'
        Combien ont la référence « 50% » ?     | SELECT 1 FROM t WHERE reference LIKE '50%'                 | SELECT 1 FROM t WHERE reference LIKE '50\\%'
        Combien ont la référence « %50 » ?     | SELECT 1 FROM t WHERE reference LIKE '%50'                 | SELECT 1 FROM t WHERE reference LIKE '\\%50'
        dont la note contient « 50% » ?        | SELECT 1 FROM t WHERE note LIKE '%50%'                      | SELECT 1 FROM t WHERE note LIKE '%50\\%%'
        dont la note contient « %50 » ?        | SELECT 1 FROM t WHERE note LIKE '%50%'                      | SELECT 1 FROM t WHERE note LIKE '%\\%50%'
        dont la note contient « %50% » ?       | SELECT 1 FROM t WHERE note LIKE '%50%'                      | SELECT 1 FROM t WHERE note LIKE '%\\%50\\%%'
        dont la note contient « 50% » ?        | SELECT 1 FROM t WHERE note LIKE '%50%%'                     | SELECT 1 FROM t WHERE note LIKE '%50\\%%'
        dont la note commence par « 50% » ?    | SELECT 1 FROM t WHERE note LIKE '50%'                       | SELECT 1 FROM t WHERE note LIKE '50\\%%'
        whose note starts with 50% ?           | SELECT 1 FROM t WHERE note LIKE '50%'                       | SELECT 1 FROM t WHERE note LIKE '50\\%%'
        whose note ends with %50 ?             | SELECT 1 FROM t WHERE note LIKE '%50'                       | SELECT 1 FROM t WHERE note LIKE '%\\%50'
        dont la note commence par « 50% » ?    | SELECT 1 FROM t WHERE note LIKE '%50%'                      | SELECT 1 FROM t WHERE note LIKE '50\\%%'
        dont la note commence par 50% ?        | SELECT 1 FROM t WHERE note LIKE '%50%%'                     | SELECT 1 FROM t WHERE note LIKE '50\\%%'
        dont la note commence par %50 ?        | SELECT 1 FROM t WHERE note LIKE '%50%'                      | SELECT 1 FROM t WHERE note LIKE '\\%50%'
        dont la note commence par le texte 50% ? | SELECT 1 FROM t WHERE note LIKE '%50%'                    | SELECT 1 FROM t WHERE note LIKE '50\\%%'
        dont la note ne commence pas par 50% ? | SELECT 1 FROM t WHERE note NOT LIKE '%50%'                  | SELECT 1 FROM t WHERE note NOT LIKE '50\\%%'
        les notes commençant par 50_mm ?       | SELECT 1 FROM t WHERE note LIKE '%50_mm%'                   | SELECT 1 FROM t WHERE note LIKE '50\\_mm%'
        whose note starts with 50% ?           | SELECT 1 FROM t WHERE note LIKE '%50%'                      | SELECT 1 FROM t WHERE note LIKE '50\\%%'
        dont la note finit par 50% ?           | SELECT 1 FROM t WHERE note LIKE '%50%'                      | SELECT 1 FROM t WHERE note LIKE '%50\\%'
        dont la note finit par 50% ?           | SELECT 1 FROM t WHERE note LIKE '50%'                       | SELECT 1 FROM t WHERE note LIKE '%50\\%'
        dont la note se termine par %50 ?      | SELECT 1 FROM t WHERE note LIKE '%50%'                      | SELECT 1 FROM t WHERE note LIKE '%\\%50'
        whose note ends with 50_mm ?           | SELECT 1 FROM t WHERE note LIKE '%50_mm%'                   | SELECT 1 FROM t WHERE note LIKE '%50\\_mm'
        dont la note commence par 50% ou 60% ? | SELECT 1 FROM t WHERE n LIKE '%50%' OR n LIKE '%60%'        | SELECT 1 FROM t WHERE n LIKE '50\\%%' OR n LIKE '60\\%%'
        whose note starts with or ends with 50% ? | SELECT 1 FROM t WHERE n LIKE '50%%' OR n LIKE '%50%'     | SELECT 1 FROM t WHERE n LIKE '50\\%%' OR n LIKE '%50\\%%'
        dont la note commence par ou finit par 50% ? | SELECT 1 FROM t WHERE n LIKE '%50%'                   | SELECT 1 FROM t WHERE n LIKE '%50\\%%'
        dont la note ne commence ni ne finit par 50% ? | SELECT 1 FROM t WHERE n NOT LIKE '%50%'             | SELECT 1 FROM t WHERE n NOT LIKE '%50\\%%'
        whose note neither starts with nor ends with 50% ? | SELECT 1 FROM t WHERE n NOT LIKE '%50%'         | SELECT 1 FROM t WHERE n NOT LIKE '%50\\%%'
        dont la note finit par 50% de remise ? | SELECT 1 FROM t WHERE note LIKE '%50%'                      | SELECT 1 FROM t WHERE note LIKE '%50\\%%'
        dont la note commence par 50% de remise ? | SELECT 1 FROM t WHERE note LIKE '%50%'                   | SELECT 1 FROM t WHERE note LIKE '50\\%%'
        dont la note finit par « 50% » en 2025 ? | SELECT 1 FROM t WHERE note LIKE '%50%'                    | SELECT 1 FROM t WHERE note LIKE '%50\\%'
        dont la note finit par 50% ou 60% ?    | SELECT 1 FROM t WHERE n LIKE '%50%' OR n LIKE '%60%'        | SELECT 1 FROM t WHERE n LIKE '%50\\%' OR n LIKE '%60\\%'
        whose code starts with AB, 50% discount in the note ? | SELECT 1 FROM t WHERE c LIKE 'AB%' AND n LIKE '%50%' | SELECT 1 FROM t WHERE c LIKE 'AB%' AND n LIKE '%50\\%%'
        dont la note commence par 50% ou le lieu contient 60% ? | SELECT 1 FROM t WHERE n LIKE '%50%' OR l LIKE '%60%' | SELECT 1 FROM t WHERE n LIKE '50\\%%' OR l LIKE '%60\\%%'
        whose note ends in 50% ?               | SELECT 1 FROM t WHERE note LIKE '%50%'                      | SELECT 1 FROM t WHERE note LIKE '%50\\%'
        whose note does not end in 50% ?       | SELECT 1 FROM t WHERE note NOT LIKE '%50%'                  | SELECT 1 FROM t WHERE note NOT LIKE '%50\\%'
        codes ending in _a or _b ?             | SELECT 1 FROM t WHERE c LIKE '%_a%' OR c LIKE '%_b'         | SELECT 1 FROM t WHERE c LIKE '%\\_a' OR c LIKE '%\\_b'
        les codes qui se terminent en _a ?     | SELECT 1 FROM t WHERE c LIKE '%_a%'                         | SELECT 1 FROM t WHERE c LIKE '%\\_a'
        whose note starts or ends in 50% ?     | SELECT 1 FROM t WHERE note LIKE '%50%'                      | SELECT 1 FROM t WHERE note LIKE '%50\\%%'
        whose note ends in or starts with 50% ? | SELECT 1 FROM t WHERE note LIKE '%50%'                     | SELECT 1 FROM t WHERE note LIKE '%50\\%%'
        whose note ends in 50% discount ?      | SELECT 1 FROM t WHERE note LIKE '%50%'                      | SELECT 1 FROM t WHERE note LIKE '%50\\%%'
        orders starting in zone_1 ?            | SELECT 1 FROM t WHERE zone LIKE '%zone_1%'                  | SELECT 1 FROM t WHERE zone LIKE '%zone\\_1%'
        dont la note se termine par « 50% » ? | SELECT 1 FROM t WHERE n LIKE '50%' | SELECT 1 FROM t WHERE n LIKE '%50\\%'
        dont la note se termine par 50% ? | SELECT 1 FROM t WHERE n LIKE '%50%' | SELECT 1 FROM t WHERE n LIKE '%50\\%'
        whose note ends with ‘50%’ ? | SELECT 1 FROM t WHERE n LIKE '%50%' | SELECT 1 FROM t WHERE n LIKE '%50\\%'
        whose note ends with 50% in 2025 ? | SELECT 1 FROM t WHERE n LIKE '50%' | SELECT 1 FROM t WHERE n LIKE '%50\\%%'
        dont la note finit par 50% de remise ? | SELECT 1 FROM t WHERE n LIKE '50%' | SELECT 1 FROM t WHERE n LIKE '%50\\%%'
        projects ending in the zone zone_1 ? | SELECT 1 FROM t WHERE z LIKE '%zone_1%' | SELECT 1 FROM t WHERE z LIKE '%zone\\_1%'
        les projets qui commencent avec l'agent paul_d ? | SELECT 1 FROM t WHERE a LIKE '%paul_d%' | SELECT 1 FROM t WHERE a LIKE '%paul\\_d%'
        dont la note finit par les lettres 50_mm ? | SELECT 1 FROM t WHERE n LIKE '%50_mm%' | SELECT 1 FROM t WHERE n LIKE '%50\\_mm'
        whose note starts with, or ends in, 50% ? | SELECT 1 FROM t WHERE n LIKE '50%%' OR n LIKE '%50%' | SELECT 1 FROM t WHERE n LIKE '50\\%%' OR n LIKE '%50\\%%'
        whose note starts and/or ends with 50% ? | SELECT 1 FROM t WHERE n LIKE '%50%' | SELECT 1 FROM t WHERE n LIKE '%50\\%%'
        les projets qui débutent et dont le code finit par 50% ? | SELECT 1 FROM t WHERE c LIKE '50%' | SELECT 1 FROM t WHERE c LIKE '%50\\%'
        les commandes commencées en mars dont la note finit par 50% ? | SELECT 1 FROM t WHERE n LIKE '%50%' | SELECT 1 FROM t WHERE n LIKE '%50\\%'
        les commandes terminées dont la note commence par 50% ? | SELECT 1 FROM t WHERE n LIKE '%50%' | SELECT 1 FROM t WHERE n LIKE '50\\%%'
        dont le code commence par AB et la note finit par 50% ? | SELECT 1 FROM t WHERE c LIKE 'AB%' AND n LIKE '50%' | SELECT 1 FROM t WHERE c LIKE 'AB%' AND n LIKE '%50\\%'
        les commandes terminées de référence 50% ? | SELECT 1 FROM t WHERE r LIKE '50%' | SELECT 1 FROM t WHERE r LIKE '50\\%'
        dont la note contient ou commence par 50% ? | SELECT 1 FROM t WHERE n LIKE '%50%' | SELECT 1 FROM t WHERE n LIKE '%50\\%%'
        whose note contains or ends with 50% ? | SELECT 1 FROM t WHERE n LIKE '%50%' | SELECT 1 FROM t WHERE n LIKE '%50\\%%'
        whose note does not start or does not end with 50% ? | SELECT 1 FROM t WHERE n NOT LIKE '%50%' | SELECT 1 FROM t WHERE n NOT LIKE '%50\\%%'
        with a start date in May whose note ends with 50% ? | SELECT 1 FROM t WHERE n LIKE '%50%' | SELECT 1 FROM t WHERE n LIKE '%50\\%'
        dont la note commence par AB et finit par 50% ? | SELECT 1 FROM t WHERE n LIKE 'AB%' AND n LIKE '%50%' | SELECT 1 FROM t WHERE n LIKE 'AB%' AND n LIKE '%50\\%'
        dont la note commence ou finit par 50% ? | SELECT 1 FROM t WHERE note LIKE '%50%'                    | SELECT 1 FROM t WHERE note LIKE '%50\\%%'
        dont la note commence par 50% ou contient 50% ? | SELECT 1 FROM t WHERE note LIKE '%50%'             | SELECT 1 FROM t WHERE note LIKE '%50\\%%'
        commencées en mars dont la note contient 50% ? | SELECT 1 FROM t WHERE note LIKE '%50%'              | SELECT 1 FROM t WHERE note LIKE '%50\\%%'
        le dossier terminé par paul_d ?        | SELECT 1 FROM t WHERE agent LIKE '%paul_d%'                 | SELECT 1 FROM t WHERE agent LIKE '%paul\\_d%'
        orders started by user_1 ?             | SELECT 1 FROM t WHERE agent LIKE '%user_1%'                 | SELECT 1 FROM t WHERE agent LIKE '%user\\_1%'
        dont la note contient 50_mm ?          | SELECT 1 FROM t WHERE note ILIKE '50_mm%'                   | SELECT 1 FROM t WHERE note ILIKE '50\\_mm%'
        dont la note contient 50_mm et 60_mm ? | SELECT 1 FROM t WHERE n ILIKE '%50_mm%' AND n ILIKE '%60_mm%' | SELECT 1 FROM t WHERE n ILIKE '%50\\_mm%' AND n ILIKE '%60\\_mm%'
        """)
    void aWildcardOfTheQuestionIsACharacter(String question, String sql, String expected) {
        assertThat(AskedText.wildcardsEscaped(sql, question)).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
        dont la note contient « 50_mm » ?      | SELECT 1 FROM t WHERE note ILIKE '%50\\_mm%'
        dont la note contient « 50_mm » ?      | SELECT 1 FROM t WHERE note ILIKE '%50!_mm%' ESCAPE '!'
        dont la note contient « 50_mm » ?      | SELECT 1 FROM t WHERE note = '50_mm'
        dont la note contient 50 mm ?          | SELECT 1 FROM t WHERE note ILIKE '%50_mm%'
        dont la note contient 150_mm ?         | SELECT 1 FROM t WHERE note ILIKE '%50_mm%'
        dont la note contient Badu ?           | SELECT 1 FROM t WHERE note ILIKE '%Badu%'
        dont la note commence par 50 ?         | SELECT 1 FROM t WHERE note LIKE '50%'
        dont la note commence par Badu ?       | SELECT 1 FROM t WHERE note LIKE '%Badu%'
        remisés à 50% dont la note contient 50 ? | SELECT 1 FROM t WHERE note LIKE '%50%'
        """)
    void aWildcardTheModelWroteIsItsOwn(String question, String sql) {
        assertThat(AskedText.wildcardsEscaped(sql, question)).isEqualTo(sql);
    }

    @Test
    void aLongQuestionIsReadToItsEnd() {
        String question = "dont le nom commence par " + "a, ".repeat(10_000) + "et dont la note commence par 50% ?";
        assertThat(AskedText.wildcardsEscaped("note LIKE '%50%'", question)).isEqualTo("note LIKE '50\\%%'");
        assertThat(AskedText.wildcardsEscaped("note LIKE '%50%'", "dont le nom commence par " + "a, ".repeat(10_000) + "50% ?"))
            .isEqualTo("note LIKE '%50\\%%'");
    }

    @Test
    void nothingToReadIsLeftAlone() {
        assertThat(AskedText.apostrophesDoubled(null, "O'Brien")).isNull();
        assertThat(AskedText.apostrophesDoubled("SELECT 'O'Brien'", null)).isEqualTo("SELECT 'O'Brien'");
        assertThat(AskedText.wildcardsEscaped(null, "a_b")).isNull();
        assertThat(AskedText.wildcardsEscaped("SELECT 1 FROM t WHERE a LIKE '%a_b%'", " ")).isEqualTo("SELECT 1 FROM t WHERE a LIKE '%a_b%'");
        assertThat(AskedText.wildcardsEscaped("a LIKE", "a_b")).isEqualTo("a LIKE");
    }
}
