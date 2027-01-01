package io.lumnik.hub.ask;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.extraction.spi.ask.SqlLexer;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** #2883: « Combien de commandes ne sont pas livrées ? » is every order but the delivered ones, not the open ones alone. */
class DeniedValueTest {

    private static final List<String> STATUTS = List.of("EN_COURS", "LIVREE", "ANNULEE", "FACTUREE");
    private static final SchemaCard CARD = new SchemaCard("x", List.of(
        new SchemaCard.Table("connector.v_commande", "Commande", List.of(new SchemaCard.Column("numero", "text", "numero"),
            new SchemaCard.Column("statut", "text", "statut", null, null, STATUTS),
            new SchemaCard.Column("client", "text", "client"))),
        new SchemaCard.Table("connector.v_client", "Client", List.of(new SchemaCard.Column("code", "text", "code"),
            new SchemaCard.Column("segment", "text", "segment", null, null, List.of("GOLD", "SILVER"))))));

    private static final String COUNT = "SELECT COUNT(*) FROM connector.v_commande WHERE ";

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
        Combien de commandes ne sont pas livrées ?                | "statut" = 'EN_COURS'               | "statut" IS DISTINCT FROM 'LIVREE'
        Combien de commandes ne sont pas encore livrées ?         | statut IN ('EN_COURS', 'FACTUREE')  | statut IS DISTINCT FROM 'LIVREE'
        Combien de commandes non livrées ?                        | statut = 'ANNULEE' LIMIT 5          | statut IS DISTINCT FROM 'LIVREE' LIMIT 5
        Les commandes qui ne sont plus en cours                   | statut = 'LIVREE'                   | statut IS DISTINCT FROM 'EN_COURS'
        Combien de commandes ne sont pas livrées ?                | statut = 'LIVREE'                   | statut IS DISTINCT FROM 'LIVREE'
        Combien de commandes ne sont pas au statut LIVREE ?       | statut = 'EN_COURS'                 | statut IS DISTINCT FROM 'LIVREE'
        Combien de commandes des 30 derniers jours ne sont pas livrées ? | statut = 'EN_COURS' AND le >= CURRENT_DATE - INTERVAL '30 days' | statut IS DISTINCT FROM 'LIVREE' AND le >= CURRENT_DATE - INTERVAL '30 days'
        Combien de commandes de C1 ne sont pas livrées ?          | client <> 'C2' AND statut = 'EN_COURS' | client <> 'C2' AND statut IS DISTINCT FROM 'LIVREE'
        Combien de commandes sauf les livrées ?                   | statut = 'EN_COURS'                 | statut IS DISTINCT FROM 'LIVREE'
        All orders except the livree ones                         | statut = 'EN_COURS'                 | statut IS DISTINCT FROM 'LIVREE'
        How many orders are not LIVREE?                           | statut = 'EN_COURS'                 | statut IS DISTINCT FROM 'LIVREE'
        How many orders aren't annulee yet?                       | statut = 'EN_COURS'                 | statut IS DISTINCT FROM 'ANNULEE'
        """)
    void theValueTheQuestionDeniesIsTheOneLeftOut(String question, String where, String expected) {
        assertThat(DeniedValue.leftOut(COUNT + where, question, CARD)).isEqualTo(COUNT + expected);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
        Combien de commandes sont livrées ?                       | statut = 'LIVREE'
        Combien de commandes ne sont pas livrées ?                | statut <> 'LIVREE'
        Combien de commandes ne sont pas livrées ?                | NOT statut = 'LIVREE'
        Combien de commandes ne sont pas livrées ?                | statut IS DISTINCT FROM 'LIVREE'
        Combien de commandes en cours ne sont pas livrées ?       | statut = 'EN_COURS'
        Combien de commandes ne sont pas livrées ?                | client = 'C1'
        Combien de commandes ne sont pas livrées ?                | statut = 'EN_COURS' OR statut = 'ANNULEE'
        Quels clients n'ont pas de commande livrée ?              | NOT EXISTS (SELECT 1 FROM connector.v_commande WHERE statut = 'LIVREE')
        Quelles sont les commandes les plus livrées ?             | statut = 'LIVREE'
        Combien de commandes livrées et non livrées ?             | statut = 'LIVREE'
        Combien de commandes ouvertes ne sont pas encore livrées ? | statut = 'EN_COURS'
        How many open commandes are not livree?                   | statut = 'EN_COURS'
        Combien de commandes ne sont pas livrées ?                | statut = 'EN_COURS' AND statut <> 'LIVREE'
        Combien de clients ne sont pas livrés ?                   | numero NOT IN (SELECT numero FROM connector.v_commande WHERE statut = 'LIVREE')
        Combien de commandes ne sont pas livrées ?                | client = CASE WHEN statut = 'LIVREE' THEN 'non' ELSE client END
        """)
    void anyOtherQueryIsLeftAsWritten(String question, String where) {
        assertThat(DeniedValue.leftOut(COUNT + where, question, CARD)).isEqualTo(COUNT + where);
    }

    /** The question denies in words no declared value has, and the query keeps one value the question never named. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
        How many orders are not delivered?                        | statut = 'ANNULEE'                          | ANNULEE
        How many orders haven't been delivered?                   | "statut" IN ('EN_COURS', 'ANNULEE')         | EN_COURS, ANNULEE
        Combien de commandes ne sont pas parties ?                | statut = 'EN_COURS' AND client IS NOT NULL  | EN_COURS
        How many orders of the last month are not delivered?      | statut = 'ANNULEE' AND le > CURRENT_DATE - INTERVAL '1 month' | ANNULEE
        Combien de commandes ne sont pas livrées ?                | statut = 'EN_COURS' OR statut = 'ANNULEE'   | EN_COURS
        """)
    void aValueTheQuestionNeverNamedIsRefused(String question, String where, String kept) {
        assertThat(DeniedValue.check(SqlLexer.tokenize(COUNT + where), question, CARD)).contains(
            new DeniedValue.Refusal("statut", List.of(kept.split(", ")), STATUTS));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
        How many orders are delivered?                            | statut = 'LIVREE'
        How many orders are not delivered?                        | statut <> 'LIVREE'
        How many orders are not delivered?                        | NOT (statut = 'LIVREE')
        How many orders are not delivered?                        | statut IS DISTINCT FROM 'LIVREE'
        How many en cours orders have not been invoiced?          | statut = 'EN_COURS'
        How many open orders do not name a customer?              | statut = 'EN_COURS' AND client IS NULL
        How many open orders have no line, that is not one?       | statut = 'EN_COURS' AND lignes = 0
        How many orders of C1 are not delivered?                  | client = 'C1'
        Quel est le montant hors taxes des commandes ouvertes ?   | statut = 'EN_COURS'
        Combien de commandes ouvertes ne dépassent pas 1000 € ?   | statut = 'EN_COURS' AND montant <= 1000
        How many orders are not delivered?                        | statut IN ('EN_COURS', 'ANNULEE', 'FACTUREE')
        How many open commandes are not delivered?                | statut = 'EN_COURS'
        How many orders are not delivered?                        | client = CASE WHEN statut = 'ANNULEE' THEN 'x' ELSE 'y' END
        """)
    void aQueryThatLeavesSomethingOutOrKeepsWhatIsNamedRuns(String question, String where) {
        assertThat(DeniedValue.check(SqlLexer.tokenize(COUNT + where), question, CARD)).isEmpty();
    }

    /** The value kept is the denial itself: a flag's no, a value whose word is the one denied, the only other value. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
        Combien d'articles ne sont pas actifs ?        | NON       | OUI,NON,A_VOIR
        How many invoices are not paid?                | N         | Y,N,P
        How many invoices are not paid?                | UNPAID    | PAID,UNPAID,PARTIAL
        Quelles factures ne sont pas payées ?          | IMPAYEE   | PAYEE,IMPAYEE,LITIGE
        Quels articles ne sont pas actifs ?            | INACTIF   | ACTIF,INACTIF,ARCHIVE
        Which orders are not open?                     | CLOSED    | OPEN,CLOSED
        """)
    void theValueKeptMaySayNoItself(String question, String kept, String values) {
        SchemaCard card = new SchemaCard("x", List.of(new SchemaCard.Table("connector.v_f", "F", List.of(
            new SchemaCard.Column("etat", "text", "etat", null, null, List.of(values.split(",")))))));
        String sql = "SELECT COUNT(*) FROM connector.v_f WHERE etat = '" + kept + "'";
        assertThat(DeniedValue.check(SqlLexer.tokenize(sql), question, card)).isEmpty();
    }

    /** A count taken from a count leaves out what it counts. */
    @Test
    void aSubtractionOfCountsIsLeftAsWritten() {
        String sql = "SELECT COUNT(*) - COUNT(*) FILTER (WHERE statut = 'LIVREE') FROM connector.v_commande";
        assertThat(DeniedValue.leftOut(sql, "Combien de commandes ne sont pas livrées ?", CARD)).isEqualTo(sql);
        assertThat(DeniedValue.check(SqlLexer.tokenize(sql), "How many orders are not delivered?", CARD)).isEmpty();
    }

    /** #2959 review: an account has a status too, with values of its own. */
    private static final SchemaCard TWO = new SchemaCard("x", List.of(CARD.tables().getFirst(),
        new SchemaCard.Table("connector.v_compte", "Compte", List.of(new SchemaCard.Column("code", "text", "code"),
            new SchemaCard.Column("statut", "text", "statut", null, null, List.of("ACTIF", "BLOQUE"))))));

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
        FROM connector.v_commande o JOIN connector.v_compte c ON c.code = o.client WHERE c.statut = 'ACTIF'                        | FROM connector.v_commande o JOIN connector.v_compte c ON c.code = o.client WHERE c.statut = 'ACTIF'
        FROM connector.v_commande o JOIN connector.v_compte c ON c.code = o.client WHERE c.statut = 'ACTIF' AND o.statut = 'EN_COURS' | FROM connector.v_commande o JOIN connector.v_compte c ON c.code = o.client WHERE c.statut = 'ACTIF' AND o.statut IS DISTINCT FROM 'LIVREE'
        FROM connector.v_commande JOIN connector.v_compte ON code = client WHERE v_compte.statut = 'ACTIF'                         | FROM connector.v_commande JOIN connector.v_compte ON code = client WHERE v_compte.statut = 'ACTIF'
        FROM connector.v_commande WHERE client IN (SELECT code FROM connector.v_compte WHERE statut = 'ACTIF')                     | FROM connector.v_commande WHERE client IN (SELECT code FROM connector.v_compte WHERE statut = 'ACTIF')
        FROM connector.v_commande WHERE client IN (SELECT code FROM connector.v_compte WHERE statut = 'ACTIF') AND statut = 'EN_COURS' | FROM connector.v_commande WHERE client IN (SELECT code FROM connector.v_compte WHERE statut = 'ACTIF') AND statut IS DISTINCT FROM 'LIVREE'
        FROM connector.v_commande o WHERE EXISTS (SELECT 1 FROM connector.v_compte c WHERE c.code = o.client AND o.statut = 'EN_COURS') | FROM connector.v_commande o WHERE EXISTS (SELECT 1 FROM connector.v_compte c WHERE c.code = o.client AND o.statut IS DISTINCT FROM 'LIVREE')
        FROM (SELECT statut FROM connector.v_commande) s WHERE s.statut = 'EN_COURS'                                               | FROM (SELECT statut FROM connector.v_commande) s WHERE s.statut IS DISTINCT FROM 'LIVREE'
        FROM connector.v_commande JOIN connector.v_compte ON connector.v_commande.client = connector.v_compte.code WHERE connector.v_commande.statut = 'EN_COURS' | FROM connector.v_commande JOIN connector.v_compte ON connector.v_commande.client = connector.v_compte.code WHERE connector.v_commande.statut IS DISTINCT FROM 'LIVREE'
        FROM (SELECT * FROM connector.v_commande) o JOIN connector.v_compte c ON c.code = o.client WHERE o.statut = 'EN_COURS' | FROM (SELECT * FROM connector.v_commande) o JOIN connector.v_compte c ON c.code = o.client WHERE o.statut IS DISTINCT FROM 'LIVREE'
        FROM (SELECT x.* FROM (SELECT * FROM connector.v_commande) x) o, connector.v_compte c WHERE c.code = o.client AND o.statut = 'EN_COURS' | FROM (SELECT x.* FROM (SELECT * FROM connector.v_commande) x) o, connector.v_compte c WHERE c.code = o.client AND o.statut IS DISTINCT FROM 'LIVREE'
        FROM (SELECT * FROM connector.v_compte) s JOIN connector.v_commande o ON o.client = s.code WHERE s.statut = 'ACTIF'        | FROM (SELECT * FROM connector.v_compte) s JOIN connector.v_commande o ON o.client = s.code WHERE s.statut = 'ACTIF'
        """)
    void theConditionRewrittenIsTheOneOfTheTableThatDeclaresTheValue(String from, String expected) {
        assertThat(DeniedValue.leftOut("SELECT COUNT(*) " + from, "Combien de commandes ne sont pas livrées ?", TWO))
            .isEqualTo("SELECT COUNT(*) " + expected);
    }

    @Test
    void aNameOfAWithIsItsTables() {
        String with = "WITH o AS (SELECT client, statut FROM connector.v_commande) SELECT COUNT(*) FROM o x JOIN connector.v_compte c ON c.code = x.client WHERE ";
        assertThat(DeniedValue.leftOut(with + "x.statut = 'EN_COURS'", "Combien de commandes ne sont pas livrées ?", TWO))
            .isEqualTo(with + "x.statut IS DISTINCT FROM 'LIVREE'");
        assertThat(DeniedValue.leftOut(with + "c.statut = 'ACTIF'", "Combien de commandes ne sont pas livrées ?", TWO)).isEqualTo(with + "c.statut = 'ACTIF'");
        assertThat(DeniedValue.check(SqlLexer.tokenize(with + "x.statut = 'ANNULEE'"), "How many orders are not delivered?", TWO)).isPresent();
        String itself = "WITH RECURSIVE o AS (SELECT * FROM o x JOIN o y ON x.a = y.a) SELECT 1 FROM o WHERE o.statut = 'EN_COURS'";
        assertThat(DeniedValue.leftOut(itself, "Combien de commandes ne sont pas livrées ?", TWO)).isEqualTo(itself);
        StringBuilder many = new StringBuilder("WITH w0 AS (SELECT * FROM connector.v_commande)");
        for (int i = 1; i <= 20; i++) many.append(", w").append(i).append(" AS (SELECT * FROM w").append(i - 1).append((", w" + (i - 1)).repeat(20)).append(")");
        many.append(" SELECT COUNT(*) FROM w20 WHERE statut = 'EN_COURS'");
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> assertThat(DeniedValue.leftOut(many.toString(),
            "Combien de commandes ne sont pas livrées ?", TWO)).endsWith("WHERE statut IS DISTINCT FROM 'LIVREE'"));
    }

    private static final SchemaCard BOTH = new SchemaCard("x", List.of(CARD.tables().get(0), CARD.tables().get(1), TWO.tables().get(1)));

    /** #2959 second review: a name a subquery gives is the column it projects there, not one a table it reads happens to have. */
    @ParameterizedTest
    @ValueSource(strings = {
        "WITH c AS (SELECT o.numero, k.segment AS statut FROM connector.v_commande o JOIN connector.v_client k ON k.code = o.client) SELECT COUNT(*) FROM c WHERE c.statut = 'EN_COURS'",
        "WITH c AS (SELECT o.numero, k.segment AS statut FROM connector.v_commande o JOIN connector.v_client k ON k.code = o.client) SELECT COUNT(*) FROM c WHERE statut = 'EN_COURS'",
        "SELECT COUNT(*) FROM (SELECT o.numero, k.segment statut FROM connector.v_commande o JOIN connector.v_client k ON k.code = o.client) c WHERE c.statut = 'EN_COURS'",
        "SELECT COUNT(*) FROM (SELECT numero, client AS statut FROM connector.v_commande) c WHERE c.statut = 'EN_COURS'",
        "SELECT COUNT(*) FROM (SELECT numero, UPPER(statut) AS statut FROM connector.v_commande) c WHERE c.statut = 'EN_COURS'",
        "SELECT COUNT(*) FROM (SELECT numero, CASE WHEN client = 'C1' THEN statut END AS statut FROM connector.v_commande) c WHERE c.statut = 'EN_COURS'",
        "SELECT COUNT(*) FROM (SELECT numero, client AS statut, statut AS etat FROM connector.v_commande) c WHERE statut = 'EN_COURS'",
        "SELECT COUNT(*) FROM (SELECT x.statut FROM (SELECT o.numero, k.segment AS statut FROM connector.v_commande o JOIN connector.v_client k ON k.code = o.client) x) c WHERE c.statut = 'EN_COURS'",
        "SELECT COUNT(*) FROM (SELECT statut FROM connector.v_commande UNION ALL SELECT statut FROM connector.v_compte) c WHERE c.statut = 'EN_COURS'",
        "SELECT COUNT(*) FROM (SELECT statut FROM connector.v_compte UNION ALL SELECT statut FROM connector.v_commande) c WHERE c.statut = 'EN_COURS'",
        "SELECT COUNT(*) FROM connector.v_commande o JOIN (SELECT client AS code, numero AS statut FROM connector.v_commande) c ON c.code = o.client WHERE c.statut = 'EN_COURS'",
        "SELECT COUNT(*) FROM connector.v_commande AS c(numero, x, statut) WHERE c.statut = 'EN_COURS'",
        "WITH c(numero, statut) AS (SELECT numero, client FROM connector.v_commande) SELECT COUNT(*) FROM c WHERE c.statut = 'EN_COURS'",
        "SELECT COUNT(*) FROM (SELECT numero, statut FROM connector.v_commande) AS c(statut, y) WHERE c.statut = 'EN_COURS'",
        // one name given by two WITH: the nearest is read
        "WITH c AS (SELECT numero, statut FROM connector.v_commande) SELECT COUNT(*) FROM (WITH c AS (SELECT o.numero, k.segment AS statut FROM connector.v_commande o JOIN connector.v_client k ON k.code = o.client) SELECT * FROM c WHERE c.statut = 'EN_COURS') x",
        "WITH c AS (SELECT numero, statut FROM connector.v_commande) SELECT COUNT(*) FROM (WITH c AS (SELECT o.numero, k.segment AS statut FROM connector.v_commande o JOIN connector.v_client k ON k.code = o.client) SELECT * FROM c) x WHERE x.statut = 'EN_COURS'",
        "WITH c AS (SELECT o.numero, k.segment AS statut FROM connector.v_commande o JOIN connector.v_client k ON k.code = o.client) SELECT COUNT(*) FROM (WITH b AS (SELECT * FROM c), c AS (SELECT numero, statut FROM connector.v_commande) SELECT * FROM b) x WHERE x.statut = 'EN_COURS'",
        "WITH b AS (WITH c AS (SELECT numero, statut FROM connector.v_commande) SELECT * FROM c), c AS (SELECT o.numero, k.segment AS statut FROM connector.v_commande o JOIN connector.v_client k ON k.code = o.client) SELECT COUNT(*) FROM c WHERE c.statut = 'EN_COURS'",
        "WITH c AS (SELECT numero, statut FROM connector.v_commande) SELECT COUNT(*) FROM (WITH c(numero, statut) AS (SELECT numero, client FROM connector.v_commande) SELECT * FROM c) x WHERE x.statut = 'EN_COURS'",
        "SELECT COUNT(*) FROM (SELECT numero, statut::varchar(8) AS statut FROM connector.v_commande) c WHERE c.statut = 'EN_COURS'"})
    void aNameThatIsAnotherColumnIsLeftAsWritten(String sql) {
        assertThat(DeniedValue.leftOut(sql, "Combien de commandes ne sont pas livrées ?", BOTH)).isEqualTo(sql);
        assertThat(DeniedValue.check(SqlLexer.tokenize(sql), "How many orders are not delivered?", BOTH)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "WITH c AS (SELECT o.numero, o.statut FROM connector.v_commande o JOIN connector.v_compte k ON k.code = o.client) SELECT COUNT(*) FROM c WHERE c.statut = 'EN_COURS'",
        "WITH c AS (SELECT o.numero, o.statut AS statut FROM connector.v_commande o JOIN connector.v_compte k ON k.code = o.client) SELECT COUNT(*) FROM c WHERE statut = 'EN_COURS'",
        "SELECT COUNT(*) FROM (SELECT o.*, k.segment FROM connector.v_commande o JOIN connector.v_client k ON k.code = o.client) c WHERE c.statut = 'EN_COURS'",
        "SELECT COUNT(*) FROM (SELECT DISTINCT numero, statut FROM connector.v_commande WHERE client = 'C1' UNION SELECT numero, statut FROM connector.v_commande WHERE client = 'C2') c WHERE c.statut = 'EN_COURS'",
        // a WITH beside it that gives no such name, read twice, opened by a WITH of its own
        "WITH c AS (SELECT code FROM connector.v_client WHERE segment = 'GOLD' UNION SELECT code FROM connector.v_client WHERE segment = 'SILVER') SELECT COUNT(*) FROM c JOIN connector.v_commande o ON o.client = c.code WHERE statut = 'EN_COURS'",
        "WITH c AS (SELECT numero, statut FROM connector.v_commande) SELECT COUNT(*) FROM (SELECT * FROM c UNION SELECT * FROM c) x WHERE x.statut = 'EN_COURS'",
        "SELECT COUNT(*) FROM (WITH z AS (SELECT * FROM connector.v_commande) SELECT * FROM z) x WHERE x.statut = 'EN_COURS'",
        // what else the FROM holds: an IS DISTINCT FROM, a function
        "SELECT COUNT(*) FROM connector.v_commande o JOIN connector.v_client c ON c.code IS NOT DISTINCT FROM o.client WHERE statut = 'EN_COURS'",
        "SELECT COUNT(*) FROM connector.v_commande o CROSS JOIN generate_series(1, 1) g WHERE statut = 'EN_COURS'",
        // one name given by two WITH: the nearest is read
        "WITH c AS (SELECT o.numero, k.segment AS statut FROM connector.v_commande o JOIN connector.v_client k ON k.code = o.client) SELECT COUNT(*) FROM (WITH c AS (SELECT numero, statut FROM connector.v_commande) SELECT * FROM c WHERE c.statut = 'EN_COURS') x",
        "WITH c AS (SELECT numero, statut FROM connector.v_commande) SELECT COUNT(*) FROM (WITH c AS (SELECT * FROM c) SELECT * FROM c) x WHERE x.statut = 'EN_COURS'",
        "WITH b AS (WITH c AS (SELECT o.numero, k.segment AS statut FROM connector.v_commande o JOIN connector.v_client k ON k.code = o.client) SELECT * FROM c), c AS (SELECT numero, statut FROM connector.v_commande) SELECT COUNT(*) FROM c WHERE c.statut = 'EN_COURS'",
        "WITH c AS (SELECT o.numero, k.segment AS statut FROM connector.v_commande o JOIN connector.v_client k ON k.code = o.client) SELECT COUNT(*) FROM (WITH RECURSIVE b AS (SELECT * FROM c), c AS (SELECT numero, statut FROM connector.v_commande) SELECT * FROM b) x WHERE x.statut = 'EN_COURS'",
        "SELECT COUNT(*) FROM (SELECT numero, statut::text AS statut FROM connector.v_commande) c WHERE c.statut = 'EN_COURS'"})
    void aNameThatIsTheColumnIsRewritten(String sql) {
        assertThat(DeniedValue.leftOut(sql, "Combien de commandes ne sont pas livrées ?", BOTH)).isEqualTo(sql.replace("= 'EN_COURS'", "IS DISTINCT FROM 'LIVREE'"));
    }

    /** #2959 third review: a UNION goes by place, and a star takes as many places as its relation has columns. */
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT COUNT(*) FROM (SELECT o.* FROM connector.v_commande o UNION ALL SELECT numero, client, statut FROM connector.v_commande) x WHERE x.statut = 'EN_COURS'",
        "SELECT COUNT(*) FROM (SELECT * FROM connector.v_commande UNION ALL SELECT client, statut, numero FROM connector.v_commande) x WHERE x.statut = 'EN_COURS'",
        "SELECT COUNT(*) FROM (SELECT o.numero, o.statut FROM connector.v_commande o UNION ALL SELECT o.* FROM connector.v_commande o) x WHERE x.statut = 'EN_COURS'",
        "SELECT COUNT(*) FROM (SELECT o.*, o.statut AS s FROM connector.v_commande o UNION ALL SELECT 'x', o.* FROM connector.v_commande o) x WHERE x.statut = 'EN_COURS'",
        "SELECT COUNT(*) FROM (SELECT 1 AS z, o.* FROM connector.v_commande o UNION ALL SELECT o.*, 1 FROM connector.v_commande o) x WHERE x.statut = 'EN_COURS'",
        "SELECT COUNT(*) FROM (SELECT k.*, o.statut FROM connector.v_commande o JOIN connector.v_client k ON k.code = o.client UNION ALL SELECT o.*, o.statut FROM connector.v_commande o) x WHERE x.statut = 'EN_COURS'",
        "SELECT COUNT(*) FROM (SELECT o.* FROM connector.v_commande o UNION ALL SELECT p.* FROM connector.v_compte p) x WHERE x.statut = 'EN_COURS'",
        "SELECT COUNT(*) FROM (SELECT * FROM connector.v_commande o JOIN connector.v_client k ON k.code = o.client UNION ALL SELECT * FROM connector.v_client k JOIN connector.v_commande o ON k.code = o.client) x WHERE x.statut = 'EN_COURS'",
        "SELECT COUNT(*) FROM (SELECT * FROM connector.v_commande o JOIN connector.v_client k ON k.code = o.client UNION ALL SELECT * FROM connector.v_commande o JOIN connector.v_client client USING (client)) x WHERE x.statut = 'EN_COURS'",
        "SELECT COUNT(*) FROM (SELECT numero, statut FROM connector.v_commande UNION ALL (SELECT numero, statut FROM connector.v_commande) UNION ALL SELECT statut, client FROM connector.v_commande) x WHERE x.statut = 'EN_COURS'",
        "SELECT COUNT(*) FROM ((SELECT statut, client AS x FROM connector.v_commande) UNION ALL SELECT numero, statut FROM connector.v_commande) x WHERE x.statut = 'EN_COURS'",
        "SELECT COUNT(*) FROM (VALUES ('x', 'EN_COURS') UNION ALL SELECT numero, statut FROM connector.v_commande) x WHERE x.statut = 'EN_COURS'",
        "SELECT COUNT(*) FROM (SELECT numero, statut FROM connector.v_commande UNION ALL VALUES ('x', 'EN_COURS') UNION ALL SELECT statut, client FROM connector.v_commande) x WHERE x.statut = 'EN_COURS'",
        "WITH w AS (SELECT numero, statut FROM connector.v_commande), v AS (SELECT statut, numero FROM connector.v_commande) SELECT COUNT(*) FROM (SELECT * FROM w UNION ALL SELECT * FROM v) x WHERE x.statut = 'EN_COURS'"})
    void aPlaceAStarMovesIsLeftAsWritten(String sql) {
        assertThat(DeniedValue.leftOut(sql, "Combien de commandes ne sont pas livrées ?", BOTH)).isEqualTo(sql);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT COUNT(*) FROM (SELECT o.* FROM connector.v_commande o WHERE client = 'C1' UNION ALL SELECT a.* FROM connector.v_commande AS a WHERE client = 'C2') x WHERE x.statut = 'EN_COURS'",
        "SELECT COUNT(*) FROM (SELECT o.*, 1 AS z FROM connector.v_commande o UNION ALL SELECT o.*, 2 FROM connector.v_commande o) x WHERE x.statut = 'EN_COURS'",
        "SELECT COUNT(*) FROM (SELECT 1 AS z, o.* FROM connector.v_commande o UNION ALL SELECT 2, o.* FROM connector.v_commande o) x WHERE x.statut = 'EN_COURS'",
        "SELECT COUNT(*) FROM (SELECT k.*, o.statut FROM connector.v_commande o JOIN connector.v_client k ON k.code = o.client UNION ALL SELECT k.*, o.statut FROM connector.v_commande o JOIN connector.v_client k ON k.code = o.client) x WHERE x.statut = 'EN_COURS'",
        "SELECT COUNT(*) FROM (SELECT * FROM connector.v_commande o JOIN connector.v_client k ON k.code = o.client UNION ALL SELECT * FROM connector.v_commande a JOIN connector.v_client b ON b.code = a.client) x WHERE x.statut = 'EN_COURS'",
        "SELECT COUNT(*) FROM (SELECT numero, statut, k.code FROM connector.v_commande o JOIN connector.v_client k ON k.code = o.client UNION ALL SELECT client, statut, k.* FROM connector.v_commande o JOIN connector.v_client k ON k.code = o.client) x WHERE x.statut = 'EN_COURS'",
        "WITH w AS (SELECT numero, statut FROM connector.v_commande) SELECT COUNT(*) FROM (SELECT * FROM w UNION ALL SELECT * FROM w) x WHERE x.statut = 'EN_COURS'"})
    void aStarOfTheSameRelationsKeepsThePlace(String sql) {
        assertThat(DeniedValue.leftOut(sql, "Combien de commandes ne sont pas livrées ?", BOTH)).isEqualTo(sql.replace("= 'EN_COURS'", "IS DISTINCT FROM 'LIVREE'"));
    }

    /** The other table's column is judged on its own values. */
    @Test
    void theValueRefusedIsTheOneOfTheTableThatDeclaresIt() {
        String sql = "SELECT COUNT(*) FROM connector.v_commande o JOIN connector.v_compte c ON c.code = o.client "
            + "WHERE o.statut = 'ANNULEE' AND c.code = 'C1'";
        assertThat(DeniedValue.check(SqlLexer.tokenize(sql), "How many orders are not delivered?", TWO))
            .contains(new DeniedValue.Refusal("statut", List.of("ANNULEE"), STATUTS));
        assertThat(DeniedValue.check(SqlLexer.tokenize(sql.replace("o.statut = 'ANNULEE'", "c.statut = 'ACTIF'")),
            "How many orders are not delivered?", TWO)).isEmpty();   // two values: the one kept may be the denial
    }

    /** Whatever the model cut short, the three rules of #2883 read it without an error. */
    @Test
    void aQueryCutShortIsRead() {
        String sql = "SELECT COUNT(*) FROM connector.v_commande o LEFT JOIN connector.v_compte c ON (c.code = o.client) WHERE c.code IS NULL AND "
            + "(NOT EXISTS (SELECT 1 FROM connector.v_compte x WHERE x.code = o.client AND statut = 'ACTIF') OR o.client IS NOT NULL) "
            + "AND o.statut IN ('EN_COURS') AND NOT (o.numero <> 'x') UNION SELECT 1 FROM connector.v_commande WHERE client NOT IN (SELECT code FROM connector.v_compte)";
        String question = "Quelles commandes non livrées dont le client est renseigné citent un compte qui n'existe pas ?";
        List<SqlLexer.Token> t = SqlLexer.tokenize(sql);
        for (SqlLexer.Token token : t) {
            for (String cut : List.of(sql.substring(0, token.end()), sql.substring(token.start()))) {
                assertThatCode(() -> {
                    DeniedValue.leftOut(cut, question, TWO);
                    DeniedValue.check(SqlLexer.tokenize(cut), question, TWO);
                    EmptyCells.kept(cut, question, TWO);
                    OrphanReferences.given(cut, question, TWO);
                }).as(cut).doesNotThrowAnyException();
            }
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
        o.statut='EN_COURS'         | o.statut IS DISTINCT FROM 'LIVREE'
        "statut"='EN_COURS' AND 1=1 | "statut" IS DISTINCT FROM 'LIVREE' AND 1=1
        o.statut IN('EN_COURS')     | o.statut IS DISTINCT FROM 'LIVREE'
        (o.statut='EN_COURS')       | (o.statut IS DISTINCT FROM 'LIVREE')
        """)
    void aConditionWrittenWithoutSpacesIsRewrittenWithThem(String where, String expected) {
        String sql = "SELECT COUNT(*) FROM connector.v_commande o WHERE ";
        assertThat(DeniedValue.leftOut(sql + where, "Combien de commandes ne sont pas livrées ?", CARD)).isEqualTo(sql + expected);
    }

    @Test
    void nothingToRead() {
        assertThat(DeniedValue.leftOut(null, "pas livrées", CARD)).isNull();
        assertThat(DeniedValue.leftOut(COUNT + "statut = 'EN_COURS'", null, CARD)).isEqualTo(COUNT + "statut = 'EN_COURS'");
        assertThat(DeniedValue.check(SqlLexer.tokenize(COUNT + "statut = 'EN_COURS'"), " ", CARD)).isEmpty();
    }

    @Test
    void theRefusalNamesWhatWasKeptAndTheValuesToChooseFrom() {
        DeniedValue.Refusal refusal = new DeniedValue.Refusal("statut", List.of("EN_COURS"), STATUTS);
        assertThat(refusal.message("fr")).startsWith("Je n'exécuterai pas cette requête")
            .contains("statut", "EN_COURS", "LIVREE, ANNULEE, FACTUREE");
        assertThat(refusal.message("en")).startsWith("I won't run this").contains("statut", "EN_COURS", "LIVREE, ANNULEE, FACTUREE");
    }
}
