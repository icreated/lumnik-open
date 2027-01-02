package io.lumnik.hub.ask;

import static org.assertj.core.api.Assertions.assertThat;

import io.lumnik.extraction.spi.ask.SchemaCard;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** #2883: an order that names no customer names none that is missing: it is no orphan. */
class OrphanReferencesTest {

    private static final String QUESTION = "Combien de commandes citent un client qui n'existe pas ?";
    private static final SchemaCard CARD = new SchemaCard("x", List.of(
        table("connector.v_commande", "numero", "client", "montant"), table("connector.v_client", "code", "nom")));

    private static SchemaCard.Table table(String name, String... columns) {
        return new SchemaCard.Table(name, name, Arrays.stream(columns).map(c -> new SchemaCard.Column(c, "text", c)).toList());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
        SELECT COUNT(*) FROM "connector"."v_commande" r WHERE NOT EXISTS (SELECT 1 FROM "connector"."v_client" x WHERE x."code" = r."client") | SELECT COUNT(*) FROM "connector"."v_commande" r WHERE r."client" IS NOT NULL AND NOT EXISTS (SELECT 1 FROM "connector"."v_client" x WHERE x."code" = r."client")
        SELECT SUM(montant) FROM connector.v_commande WHERE NOT EXISTS (SELECT 1 FROM connector.v_client WHERE v_commande.client = v_client.code) | SELECT SUM(montant) FROM connector.v_commande WHERE v_commande.client IS NOT NULL AND NOT EXISTS (SELECT 1 FROM connector.v_client WHERE v_commande.client = v_client.code)
        SELECT numero FROM connector.v_commande WHERE NOT EXISTS (SELECT 1 FROM connector.v_client WHERE code = client) | SELECT numero FROM connector.v_commande WHERE client IS NOT NULL AND NOT EXISTS (SELECT 1 FROM connector.v_client WHERE code = client)
        SELECT numero FROM connector.v_commande r WHERE montant > 1 AND NOT EXISTS (SELECT 1 FROM connector.v_client x WHERE x.nom = 'a' AND x.code = r.client) LIMIT 5 | SELECT numero FROM connector.v_commande r WHERE montant > 1 AND r.client IS NOT NULL AND NOT EXISTS (SELECT 1 FROM connector.v_client x WHERE x.nom = 'a' AND x.code = r.client) LIMIT 5
        SELECT o.numero FROM connector.v_commande o LEFT JOIN connector.v_client c ON o.client = c.code WHERE c.code IS NULL | SELECT o.numero FROM connector.v_commande o LEFT JOIN connector.v_client c ON o.client = c.code WHERE c.code IS NULL AND o.client IS NOT NULL
        SELECT o.numero FROM connector.v_commande AS o LEFT OUTER JOIN connector.v_client AS c ON c.code = o.client WHERE c.code IS NULL ORDER BY 1 | SELECT o.numero FROM connector.v_commande AS o LEFT OUTER JOIN connector.v_client AS c ON c.code = o.client WHERE c.code IS NULL AND o.client IS NOT NULL ORDER BY 1
        SELECT o.numero FROM connector.v_commande o LEFT JOIN connector.v_client c ON c.code = o.client WHERE NOT EXISTS (SELECT 1 FROM connector.v_client x WHERE x.nom = o.numero) AND c.code IS NULL | SELECT o.numero FROM connector.v_commande o LEFT JOIN connector.v_client c ON c.code = o.client WHERE o.numero IS NOT NULL AND NOT EXISTS (SELECT 1 FROM connector.v_client x WHERE x.nom = o.numero) AND c.code IS NULL AND o.client IS NOT NULL
        SELECT r.numero FROM connector.v_commande r WHERE NOT EXISTS (SELECT 1 FROM connector.v_client x JOIN (SELECT client FROM connector.v_contrat) y ON y.client = x.code WHERE x.code = r.client) | SELECT r.numero FROM connector.v_commande r WHERE r.client IS NOT NULL AND NOT EXISTS (SELECT 1 FROM connector.v_client x JOIN (SELECT client FROM connector.v_contrat) y ON y.client = x.code WHERE x.code = r.client)
        SELECT COUNT(*) FROM (SELECT c.code, o.client FROM connector.v_commande o LEFT JOIN connector.v_client c ON c.code = o.client WHERE c.code IS NULL) c WHERE c.code IS NULL | SELECT COUNT(*) FROM (SELECT c.code, o.client FROM connector.v_commande o LEFT JOIN connector.v_client c ON c.code = o.client WHERE c.code IS NULL AND o.client IS NOT NULL) c WHERE c.code IS NULL
        SELECT COUNT(*) FROM connector.v_commande r WHERE NOT EXISTS (SELECT 1 FROM connector.v_client x WHERE x."code"::text = r."client"::text) | SELECT COUNT(*) FROM connector.v_commande r WHERE r."client" IS NOT NULL AND NOT EXISTS (SELECT 1 FROM connector.v_client x WHERE x."code"::text = r."client"::text)
        SELECT COUNT(*) FROM connector.v_commande r WHERE NOT EXISTS (SELECT 1 FROM connector.v_client x WHERE UPPER(r.client) = TRIM(x.code)) | SELECT COUNT(*) FROM connector.v_commande r WHERE r.client IS NOT NULL AND NOT EXISTS (SELECT 1 FROM connector.v_client x WHERE UPPER(r.client) = TRIM(x.code))
        SELECT COUNT(CASE WHEN c.code IS NULL THEN 1 END) FROM connector.v_commande o LEFT JOIN connector.v_client c ON c.code = o.client | SELECT COUNT(CASE WHEN c.code IS NULL AND o.client IS NOT NULL THEN 1 END) FROM connector.v_commande o LEFT JOIN connector.v_client c ON c.code = o.client
        SELECT o.numero FROM connector.v_commande o LEFT JOIN connector.v_client c ON code = client WHERE code IS NULL | SELECT o.numero FROM connector.v_commande o LEFT JOIN connector.v_client c ON code = client WHERE code IS NULL AND client IS NOT NULL
        SELECT COUNT(*) FROM connector.v_commande o LEFT JOIN connector.v_client c ON c.code = o.client AND c.nom = o.numero WHERE c.code IS NULL | SELECT COUNT(*) FROM connector.v_commande o LEFT JOIN connector.v_client c ON c.code = o.client AND c.nom = o.numero WHERE c.code IS NULL AND o.client IS NOT NULL AND o.numero IS NOT NULL
        SELECT numero FROM connector.v_commande WHERE client NOT IN (SELECT code FROM connector.v_client) | SELECT numero FROM connector.v_commande WHERE client IS NOT NULL AND client NOT IN (SELECT code FROM connector.v_client WHERE code IS NOT NULL)
        SELECT COUNT(*) FROM connector.v_commande o WHERE NOT EXISTS (SELECT 1 FROM connector.v_client x WHERE x.code = o.client AND o.client IS NOT NULL) | SELECT COUNT(*) FROM connector.v_commande o WHERE o.client IS NOT NULL AND NOT EXISTS (SELECT 1 FROM connector.v_client x WHERE x.code = o.client AND o.client IS NOT NULL)
        SELECT COUNT(*) FROM connector.v_commande o WHERE o.montant > 1 AND (NOT EXISTS (SELECT 1 FROM connector.v_client x WHERE x.code = o.client) OR o.numero = 'x' AND o.client IS NOT NULL) | SELECT COUNT(*) FROM connector.v_commande o WHERE o.montant > 1 AND (o.client IS NOT NULL AND NOT EXISTS (SELECT 1 FROM connector.v_client x WHERE x.code = o.client) OR o.numero = 'x' AND o.client IS NOT NULL)
        SELECT COUNT(*) FROM connector.v_commande o WHERE NOT (o.client IS NOT NULL) AND NOT EXISTS (SELECT 1 FROM connector.v_client x WHERE x.code = o.client) | SELECT COUNT(*) FROM connector.v_commande o WHERE NOT (o.client IS NOT NULL) AND o.client IS NOT NULL AND NOT EXISTS (SELECT 1 FROM connector.v_client x WHERE x.code = o.client)
        SELECT COUNT(o.client IS NOT NULL) FROM connector.v_commande o WHERE NOT EXISTS (SELECT 1 FROM connector.v_client x WHERE x.code = o.client) | SELECT COUNT(o.client IS NOT NULL) FROM connector.v_commande o WHERE o.client IS NOT NULL AND NOT EXISTS (SELECT 1 FROM connector.v_client x WHERE x.code = o.client)
        SELECT COUNT(*) FROM connector.v_commande o LEFT JOIN connector.v_client c ON c.code = o.client AND o.client IS NOT NULL WHERE c.code IS NULL | SELECT COUNT(*) FROM connector.v_commande o LEFT JOIN connector.v_client c ON c.code = o.client AND o.client IS NOT NULL WHERE c.code IS NULL AND o.client IS NOT NULL
        SELECT COUNT(*) FROM connector.v_commande o LEFT JOIN connector.v_client c ON c.code = o.client WHERE c.code IS NULL OR o.client IS NOT NULL AND o.montant > 5 | SELECT COUNT(*) FROM connector.v_commande o LEFT JOIN connector.v_client c ON c.code = o.client WHERE c.code IS NULL AND o.client IS NOT NULL OR o.client IS NOT NULL AND o.montant > 5
        SELECT numero FROM connector.v_commande WHERE client NOT IN (SELECT code FROM connector.v_client WHERE client IS NOT NULL) | SELECT numero FROM connector.v_commande WHERE client IS NOT NULL AND client NOT IN (SELECT code FROM connector.v_client WHERE client IS NOT NULL AND code IS NOT NULL)
        """)
    void aRowWithoutAReferenceIsNoOrphan(String sql, String expected) {
        assertThat(OrphanReferences.given(sql, QUESTION, CARD)).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT COUNT(*) FROM connector.v_commande r WHERE r.client IS NOT NULL AND NOT EXISTS (SELECT 1 FROM connector.v_client x WHERE x.code = r.client)",
        "SELECT o.numero FROM connector.v_commande o LEFT JOIN connector.v_client c ON o.client = c.code WHERE c.code IS NULL AND o.client IS NOT NULL",
        "SELECT COUNT(*) FROM connector.v_commande r WHERE NOT EXISTS (SELECT 1 FROM connector.v_client x WHERE x.code = r.client) AND montant > 1 AND r.client IS NOT NULL LIMIT 5",
        "SELECT o.numero FROM connector.v_commande o LEFT JOIN connector.v_client c ON o.client = c.code",
        "SELECT o.numero FROM connector.v_commande o JOIN connector.v_client c ON o.client = c.code WHERE c.nom IS NULL",
        "SELECT numero FROM connector.v_commande WHERE NOT EXISTS (SELECT 1 FROM connector.v_client)",
        "SELECT numero FROM connector.v_commande WHERE client NOT IN ('C1')",
        "SELECT numero FROM connector.v_commande WHERE client = 'NOT EXISTS'",
        "SELECT NOT EXISTS (",
        ""})
    void whatIsWrittenOrNotReadIsLeftAlone(String sql) {
        assertThat(OrphanReferences.given(sql, QUESTION, CARD)).isEqualTo(sql);
    }

    /** #2962: one order that names no customer, and {@code NOT IN} kept no customer at all. Whatever the question. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
        SELECT "code" FROM v_client WHERE "code" NOT IN (SELECT "client" FROM v_commande) | SELECT "code" FROM v_client WHERE "code" NOT IN (SELECT "client" FROM v_commande WHERE "client" IS NOT NULL)
        SELECT code FROM v_client WHERE code NOT IN (SELECT client FROM v_commande WHERE montant > 1) LIMIT 5 | SELECT code FROM v_client WHERE code NOT IN (SELECT client FROM v_commande WHERE montant > 1 AND client IS NOT NULL) LIMIT 5
        SELECT code FROM v_client WHERE code NOT IN (SELECT client FROM v_commande WHERE montant > 1 OR numero = 'a') | SELECT code FROM v_client WHERE code NOT IN (SELECT client FROM v_commande WHERE (montant > 1 OR numero = 'a') AND client IS NOT NULL)
        SELECT code FROM v_client WHERE code NOT IN (SELECT client FROM v_commande WHERE client IS NOT NULL OR numero = 'a') | SELECT code FROM v_client WHERE code NOT IN (SELECT client FROM v_commande WHERE (client IS NOT NULL OR numero = 'a') AND client IS NOT NULL)
        SELECT code FROM v_client c WHERE c.code NOT IN (SELECT DISTINCT o.client FROM v_commande o) | SELECT code FROM v_client c WHERE c.code NOT IN (SELECT DISTINCT o.client FROM v_commande o WHERE o.client IS NOT NULL)
        SELECT code FROM v_client WHERE code NOT IN (SELECT client AS c FROM v_commande GROUP BY client HAVING COUNT(*) > 1) | SELECT code FROM v_client WHERE code NOT IN (SELECT client AS c FROM v_commande WHERE client IS NOT NULL GROUP BY client HAVING COUNT(*) > 1)
        SELECT code FROM v_client WHERE code NOT IN (SELECT client c FROM v_commande ORDER BY 1) LIMIT 3 | SELECT code FROM v_client WHERE code NOT IN (SELECT client c FROM v_commande WHERE client IS NOT NULL ORDER BY 1) LIMIT 3
        SELECT code FROM v_client WHERE code NOT IN (SELECT client::text FROM v_commande) | SELECT code FROM v_client WHERE code NOT IN (SELECT client::text FROM v_commande WHERE client IS NOT NULL)
        SELECT code FROM v_client WHERE UPPER(code) NOT IN (SELECT UPPER(client) FROM v_commande) | SELECT code FROM v_client WHERE UPPER(code) NOT IN (SELECT UPPER(client) FROM v_commande WHERE client IS NOT NULL)
        SELECT code FROM v_client WHERE code NOT IN (SELECT client FROM v_commande UNION ALL SELECT client FROM v_contrat WHERE fin IS NULL) | SELECT code FROM v_client WHERE code NOT IN (SELECT client FROM v_commande WHERE client IS NOT NULL UNION ALL SELECT client FROM v_contrat WHERE fin IS NULL AND client IS NOT NULL)
        SELECT code FROM v_client WHERE code NOT IN (SELECT o.client FROM v_commande o JOIN v_ligne l ON l.numero = o.numero) | SELECT code FROM v_client WHERE code NOT IN (SELECT o.client FROM v_commande o JOIN v_ligne l ON l.numero = o.numero WHERE o.client IS NOT NULL)
        SELECT code FROM v_client WHERE NOT code IN (SELECT client FROM v_commande) | SELECT code FROM v_client WHERE NOT code IN (SELECT client FROM v_commande WHERE client IS NOT NULL)
        SELECT code FROM v_client WHERE NOT (code IN (SELECT client FROM v_commande)) | SELECT code FROM v_client WHERE NOT (code IN (SELECT client FROM v_commande WHERE client IS NOT NULL))
        SELECT code FROM v_client WHERE NOT (code IN (SELECT client FROM v_commande)) AND actif | SELECT code FROM v_client WHERE NOT (code IN (SELECT client FROM v_commande WHERE client IS NOT NULL)) AND actif
        SELECT code FROM v_client WHERE NOT (actif OR code NOT IN (SELECT client FROM v_commande)) | SELECT code FROM v_client WHERE NOT (actif OR code NOT IN (SELECT client FROM v_commande WHERE client IS NOT NULL))
        SELECT code FROM v_client WHERE NOT (prefixe + code IN (SELECT client FROM v_commande)) | SELECT code FROM v_client WHERE NOT (prefixe + code IN (SELECT client FROM v_commande WHERE client IS NOT NULL))
        SELECT code FROM v_client WHERE NOT ((prefixe + code) IN (SELECT client FROM v_commande)) | SELECT code FROM v_client WHERE NOT ((prefixe + code) IN (SELECT client FROM v_commande WHERE client IS NOT NULL))
        SELECT code FROM v_client WHERE unaccent(code) NOT IN (SELECT unaccent(client) FROM v_commande) | SELECT code FROM v_client WHERE unaccent(code) NOT IN (SELECT unaccent(client) FROM v_commande WHERE client IS NOT NULL)
        SELECT code FROM v_client WHERE code <> ALL (SELECT client FROM v_commande) | SELECT code FROM v_client WHERE code <> ALL (SELECT client FROM v_commande WHERE client IS NOT NULL)
        SELECT code FROM v_client WHERE code NOT IN (SELECT client FROM v_commande WHERE numero NOT IN (SELECT numero FROM v_ligne)) | SELECT code FROM v_client WHERE code NOT IN (SELECT client FROM v_commande WHERE numero NOT IN (SELECT numero FROM v_ligne WHERE numero IS NOT NULL) AND client IS NOT NULL)
        """)
    void anEmptyReferenceHidesNoRowFromANotIn(String sql, String expected) {
        assertThat(OrphanReferences.given(sql, "Quels clients n'ont aucune commande ?", CARD)).isEqualTo(expected);
        assertThat(OrphanReferences.given(sql, null, null)).isEqualTo(expected);
        assertThat(OrphanReferences.given(expected, null, null)).as("said already").isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT code FROM v_client WHERE code IN (SELECT client FROM v_commande)",
        "SELECT code FROM v_client WHERE code NOT IN ('C1', 'C2')",
        "SELECT code FROM v_client WHERE prefixe + code IN (SELECT client FROM v_commande)",
        "SELECT code FROM v_client WHERE NOT (code IN (SELECT client FROM v_commande) OR actif)",
        "SELECT code FROM v_client WHERE NOT (actif OR (code IN (SELECT client FROM v_commande)))",
        "SELECT code FROM v_client WHERE NOT (code IN (SELECT client FROM v_commande) AND nom = 'a')",
        "SELECT code FROM v_client WHERE (code IN (SELECT client FROM v_commande)) IS FALSE",
        "SELECT code FROM v_client EXCEPT SELECT code FROM v_client WHERE code IN (SELECT client FROM v_commande)",
        "SELECT code FROM v_client WHERE code NOT IN (SELECT mienne(client) FROM v_commande)",
        "SELECT code FROM v_client WHERE code NOT IN (SELECT client FROM v_commande WHERE client IS NOT NULL)",
        "SELECT code FROM v_client WHERE code NOT IN (SELECT client FROM v_commande WHERE montant > 1 AND client IS NOT NULL)",
        "SELECT code FROM v_client WHERE (code, nom) NOT IN (SELECT client, nom FROM v_commande)",
        "SELECT code FROM v_client WHERE code NOT IN (SELECT client FROM v_commande ORDER BY d DESC LIMIT 3)",
        "SELECT code FROM v_client WHERE code NOT IN (SELECT client FROM v_commande UNION SELECT client FROM v_contrat ORDER BY 1 FETCH FIRST 3 ROWS ONLY)",
        "SELECT code FROM v_client WHERE code NOT IN (SELECT NULL::text EXCEPT SELECT client FROM v_commande)",
        "SELECT code FROM v_client WHERE code NOT IN (SELECT client FROM v_commande EXCEPT ALL SELECT client FROM v_contrat)",
        "SELECT code FROM v_client WHERE code NOT IN (SELECT client FROM v_commande UNION SELECT client FROM v_contrat EXCEPT SELECT nom FROM v_client)",
        "SELECT code FROM v_client WHERE code NOT IN (SELECT MAX(client) FROM v_commande GROUP BY nom HAVING COUNT(*) > 2)",
        "SELECT code FROM v_client WHERE code NOT IN (SELECT COUNT(client) FROM v_commande GROUP BY nom)",
        "SELECT code FROM v_client WHERE code NOT IN (SELECT * FROM v_commande)",
        "SELECT code FROM v_client WHERE code NOT IN (SELECT client || 'x' FROM v_commande)",
        "SELECT code FROM v_client WHERE code NOT IN (SELECT COALESCE(client, '') FROM v_commande)",
        "SELECT code FROM v_client WHERE code NOT IN (SELECT unnest(ARRAY['a']))",
        "SELECT code FROM v_client WHERE code NOT IN (SELECT client FROM",
        "SELECT code FROM v_client WHERE code NOT IN (SELECT client FROM v_commande WHERE)",
        "SELECT code FROM v_client WHERE nom = 'NOT IN (SELECT client FROM v_commande)'",
        "NOT IN (SELECT", "IN (SELECT a FROM b)"})
    void anyOtherReadingIsLeftAlone(String sql) {
        assertThat(OrphanReferences.given(sql, null, CARD)).isEqualTo(sql);
    }

    @Test
    void onlyForAQuestionAboutAMissingRow() {
        String sql = "SELECT COUNT(*) FROM connector.v_commande r WHERE NOT EXISTS (SELECT 1 FROM connector.v_client x WHERE x.code = r.client)";
        assertThat(OrphanReferences.given(sql, "Combien de commandes n'ont pas de client ?", CARD)).isEqualTo(sql);
        assertThat(OrphanReferences.given(sql, null, CARD)).isEqualTo(sql);
        assertThat(OrphanReferences.given(null, QUESTION, CARD)).isNull();
    }
}
