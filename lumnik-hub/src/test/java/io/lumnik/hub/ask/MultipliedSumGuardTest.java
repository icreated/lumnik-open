package io.lumnik.hub.ask;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.extraction.spi.ask.SqlLexer;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * #2882: a customer with two orders counts twice in the sum of the customers' credit limits once the query joins the
 * orders. Refused when the join multiplies the rows whose column is added; left alone when each joined row is the one
 * the added row names.
 */
class MultipliedSumGuardTest {

    private static final SchemaCard CARD = new SchemaCard("desk", List.of(
        table("connector.v_client", "Client", List.of("code"), "code", "nom", "encours", "siret"),
        table("connector.v_commande", "Commande", List.of("numero"), "numero", "client", "statut", "montant", "jour:date"),
        table("connector.v_ligne", "Ligne", List.of("commande", "rang"), "commande", "rang", "article", "qte"),
        table("connector.v_article", "Article", List.of("ref"), "ref", "prix"),
        table("connector.v_paiement", "Paiement", List.of("id"), "id", "client", "recu"),
        table("connector.v_stock", "Stock", List.of("article", "depot"), "article", "depot", "qte_stock"),
        table("connector.v_livraison", "Livraison", List.of("id"), "id:integer", "client", "cout"),
        table("connector.v_passage", "Passage", List.of("client", "moment"), "client", "moment:timestamp without time zone"),
        table("connector.v_scan", "Scan", List.of("client", "lu"), "client", "lu:timestamp with time zone"),
        table("connector.v_visite", "Visite", List.of("client", "date"), "client", "date:date"),
        table("connector.v_livraison2", "Livraison datee", List.of("id"), "id", "commande", "jour:date"),
        table("connector.v_poste", "Poste", List.of("id"), "id", "debut:timestamp without time zone", "fin:timestamp without time zone"),
        table("connector.v_pause", "Pause", List.of("id"), "id", "poste", "debut:timestamp without time zone", "fin:timestamp without time zone"),
        table("connector.v_tournee", "Tournee", List.of("id"), "id", "client", "zone"),
        table("connector.v_meteo", "Meteo", List.of("date"), "date:date", "temperature"),
        table("connector.v_colis", "Colis", List.of("ref"), "ref:character varying", "client"),
        table("connector.v_pesee", "Pesee", List.of("poids"), "poids:bigint", "client", "mesure:double precision"),
        table("connector.t_scan", "t_scan", List.of(), "client", "lu:TIMESTAMPTZ"),
        table("connector.t_commandes", "t_commandes", List.of(), "num", "client", "total"),
        table("connector.t_clients", "t_clients", List.of(), "num", "code", "plafond"),
        metric("connector.metric_open", "En cours", List.of("client"), false, "client", "open_amount"),
        metric("connector.metric_ca", "CA", List.of("client", "month"), false, "client", "month:timestamp without time zone:month of jour (Europe/Paris)", "ca"),
        metric("connector.metric_day", "CA jour", List.of("client", "day"), false, "client", "day:date:day of jour (Europe/Paris)", "ca"),
        metric("connector.metric_by_column", "CA par colonne", List.of("client", "month"), false, "client", "month:timestamp without time zone:month of the order", "ca"),
        metric("connector.metric_all", "Total", List.of(), true, "grand_total"),
        metric("connector.metric_old", "Ancien", List.of(), false, "client", "old_amount")));

    private static SchemaCard.Table table(String name, String label, List<String> key, String... columns) {
        return new SchemaCard.Table(name, label, columns(columns), null, List.of(), false, List.of(), List.of(), List.of(),
            List.of(), List.of(), List.of(), key);
    }

    private static SchemaCard.Table metric(String name, String label, List<String> key, boolean oneRow, String... columns) {
        return new SchemaCard.Table(name, label, columns(columns), null, List.of(), oneRow,
            List.of(columns[columns.length - 1]), List.of(), List.of(), List.of(), List.of(), List.of(), key);
    }

    private static List<SchemaCard.Column> columns(String... names) {
        return Arrays.stream(names).map(c -> c.split(":"))
            .map(c -> new SchemaCard.Column(c[0], c.length > 1 ? c[1] : "text", c[0], c.length > 2 ? c[2] : null, null, null)).toList();
    }

    private static Optional<MultipliedSumGuard.Refusal> check(String sql) {
        return MultipliedSumGuard.check(SqlLexer.tokenize(sql), CARD);
    }

    private static final String JOINED = " FROM connector.v_client c JOIN connector.v_commande o ON c.code = o.client";

    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT SUM(c.encours)" + JOINED + " WHERE o.statut = 'EN_COURS'",
        "SELECT AVG(c.encours)" + JOINED,
        "SELECT \"sum\"(c.encours)" + JOINED,
        "SELECT pg_catalog.sum(c.encours)" + JOINED,
        "SELECT SUM(encours)" + JOINED,                                          // a bare name only one table has
        "SELECT SUM(COALESCE(c.encours, 0) * 1.2)" + JOINED,
        "SELECT SUM(c.encours::numeric)" + JOINED,
        "SELECT SUM(DISTINCT c.encours)" + JOINED,                               // two equal amounts are one: no total
        "SELECT SUM(CASE WHEN o.statut = 'EN_COURS' THEN c.encours END)" + JOINED,
        "SELECT SUM(c.encours) FILTER (WHERE o.statut = 'EN_COURS')" + JOINED,
        "SELECT SUM(c.encours) OVER ()" + JOINED,
        "SELECT c.nom, SUM(c.encours)" + JOINED + " GROUP BY c.nom",
        "SELECT c.nom" + JOINED + " GROUP BY c.nom HAVING SUM(c.encours) > 1000",
        "SELECT c.nom" + JOINED + " GROUP BY c.nom ORDER BY SUM(c.encours) DESC",
        "SELECT SUM(c.encours) FROM connector.v_commande o JOIN connector.v_client c ON (o.client = c.code)",
        "SELECT SUM(c.encours) FROM connector.v_client AS c LEFT OUTER JOIN connector.v_commande AS o ON o.client = c.code AND o.statut = 'X'",
        "SELECT SUM(c.encours) FROM connector.v_client c, connector.v_commande o WHERE o.client = c.code",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_commande o ON c.code::text = o.client::text",
        "SELECT SUM(v_client.encours) FROM connector.v_client JOIN connector.v_commande ON v_client.code = v_commande.client",
        "SELECT SUM(\"connector\".\"v_client\".\"encours\") FROM \"connector\".\"v_client\" JOIN \"connector\".\"v_commande\""
            + " ON \"connector\".\"v_client\".\"code\" = \"connector\".\"v_commande\".\"client\"",
        "SELECT x.total FROM (SELECT SUM(c.encours) AS total" + JOINED + ") x",
        "WITH x AS (SELECT SUM(c.encours) AS total" + JOINED + ") SELECT total FROM x",
        "SELECT 1 UNION ALL SELECT SUM(c.encours)" + JOINED,
        "SELECT SUM(c.encours)" + JOINED + " WHERE c.nom IS DISTINCT FROM 'X' AND (o.statut = 'A' OR o.statut = 'B')"})
    void aCustomersFigureAddedOverTheirOrdersIsRefused(String sql) {
        assertThat(check(sql)).as(sql).contains(new MultipliedSumGuard.Refusal("encours", "Client", "Commande"));
    }

    /** The table on the many side has no declared key (a connector's own), or is written as a subquery. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.t_commandes o ON c.code = o.client | t_commandes",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client FROM connector.v_commande) o ON o.client = c.code | o",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code "
            + "JOIN connector.v_ligne l ON l.commande = o.numero | Commande",
        "SELECT SUM(o.montant) FROM connector.v_commande o JOIN connector.v_ligne l ON l.commande = o.numero | Ligne",
        // two lists of one customer: each order counts once per payment
        "SELECT SUM(o.montant) FROM connector.v_commande o JOIN connector.v_client c ON c.code = o.client "
            + "JOIN connector.v_paiement p ON p.client = c.code | Paiement",
        "SELECT SUM(o.montant) FROM connector.v_commande o JOIN connector.v_client c ON c.code = o.client "
            + "JOIN connector.v_paiement p ON p.client = c.code WHERE c.code = 'C1' | Paiement",
        "SELECT SUM(m.open_amount) FROM connector.metric_open m JOIN connector.v_commande o ON o.client = m.client | Commande",
        "SELECT SUM(a.prix) FROM connector.v_article a JOIN connector.v_stock s ON s.article = a.ref | Stock",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.metric_ca m ON m.client = c.code WHERE m.month >= '2026-01-01' AND m.month < '2026-04-01' | CA",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.metric_ca m ON m.client = c.code WHERE m.month >= '2026-01-01' | CA",
        "WITH co AS (SELECT client FROM connector.v_commande WHERE statut = 'EN_COURS') SELECT SUM(c.encours) FROM connector.v_client c JOIN co ON co.client = c.code | co",
        "WITH x AS (SELECT 1), co AS NOT MATERIALIZED (SELECT client FROM connector.v_commande) SELECT SUM(c.encours) FROM connector.v_client c JOIN co z ON z.client = c.code | z",
        // an empty cell of a row that is there, a window, a key given several values: the rows still repeat
        "SELECT SUM(c.encours) FROM connector.v_client c LEFT JOIN connector.v_commande o ON o.client = c.code WHERE o.montant IS NULL | Commande",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code AND o.numero = ANY(ARRAY['1','2']) | Commande",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client, MAX(numero) OVER () AS n FROM connector.v_commande) o ON o.client = c.code | o",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT o.client, x.code FROM connector.v_client x JOIN connector.v_commande o ON o.client = x.code) s ON s.client = c.code | s",
        // #2958 review: what a DISTINCT, a GROUP BY or a UNION leaves once is all its columns together, not the one joined on
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT DISTINCT client, statut FROM connector.v_commande) o ON o.client = c.code | o",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client, statut FROM connector.v_commande GROUP BY client, statut) o ON o.client = c.code | o",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client FROM connector.v_commande GROUP BY client, statut) o ON o.client = c.code | o",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client, statut, COUNT(*) AS n FROM connector.v_commande GROUP BY 1, 2) o ON o.client = c.code | o",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client FROM connector.v_commande UNION ALL SELECT client FROM connector.v_paiement) o ON o.client = c.code | o",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client, statut FROM connector.v_commande UNION SELECT client, recu FROM connector.v_paiement) o ON o.client = c.code | o",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT DISTINCT ON (statut) client, statut FROM connector.v_commande) o ON o.client = c.code | o",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client FROM connector.v_commande ORDER BY montant DESC LIMIT 10) o ON o.client = c.code | o",
        "WITH o AS (SELECT DISTINCT client, statut FROM connector.v_commande) SELECT SUM(c.encours) FROM connector.v_client c JOIN o ON o.client = c.code | o",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client, ROW_NUMBER() OVER (PARTITION BY client ORDER BY numero DESC) AS rn FROM connector.v_commande) d ON d.client = c.code | d",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client, ROW_NUMBER() OVER (PARTITION BY statut ORDER BY numero DESC) AS rn FROM connector.v_commande) d ON d.client = c.code AND d.rn = 1 | d",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client, RANK() OVER (PARTITION BY client ORDER BY montant) AS rn FROM connector.v_commande) d ON d.client = c.code AND d.rn = 1 | d",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client, TRIM(statut) AS s FROM connector.v_commande GROUP BY client, TRIM(statut)) o ON o.client = c.code | o",
        "SELECT SUM(c.encours) FROM connector.v_client c, connector.v_commande o WHERE o.client = c.code AND CASE WHEN o.montant > 1 THEN 'A' ELSE 'B' END = 'A' | Commande",
        // the subquery gives its table's key, and the join is on another column
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT numero, client FROM connector.v_commande) o ON o.client = c.code | o",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT * FROM connector.v_commande) o ON o.client = c.code | o",
        "SELECT SUM(o.total) FROM (SELECT client, SUM(montant) AS total FROM connector.v_commande GROUP BY client) o JOIN connector.v_paiement p ON p.client = o.client | Paiement",
        // one branch of an OR gives other months of the same customer
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.metric_ca m ON m.client = c.code WHERE (m.month >= '2026-03-01' AND m.month < '2026-04-01') OR m.ca > 1000 | CA",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.metric_ca m ON m.client = c.code WHERE m.month >= '2026-03-01' AND (m.month < '2026-04-01' OR m.ca > 1000) | CA",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.metric_ca m ON m.client = c.code WHERE NOT (m.month >= '2026-03-01' AND m.month < '2026-04-01') | CA",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.metric_ca m ON m.client = c.code WHERE CASE WHEN m.ca > 1 AND m.month = '2026-03-01' THEN true ELSE true END | CA",
        // #2958 second review: a bound is a day and nothing more, one row is ONLY one, INTERSECT comes before UNION
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.metric_ca m ON m.client = c.code WHERE m.month >= DATE '2026-03-01' AND m.month < DATE '2026-04-01' + INTERVAL '1 month' | CA",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.metric_ca m ON m.client = c.code WHERE m.month >= '2026-03-01' AND m.month < '2026-04-01'::date + 31 | CA",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.metric_ca m ON m.client = c.code WHERE m.month >= DATE '2026-03-01' - INTERVAL '1 month' AND m.month < DATE '2026-04-01' | CA",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.metric_ca m ON m.client = c.code WHERE m.month >= '2026-03-01' AND NOT m.month < '2026-04-01' | CA",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client FROM connector.v_commande ORDER BY montant DESC FETCH FIRST ROW WITH TIES) o ON o.client = c.code | o",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client FROM connector.v_commande ORDER BY montant DESC FETCH FIRST 1 ROWS WITH TIES) o ON o.client = c.code | o",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client FROM connector.v_commande LIMIT 1 + 1) o ON o.client = c.code | o",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client FROM connector.v_commande UNION ALL SELECT client FROM connector.v_paiement INTERSECT SELECT client FROM connector.v_commande) o ON o.client = c.code | o",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client FROM connector.v_commande EXCEPT ALL SELECT client FROM connector.v_paiement INTERSECT SELECT code FROM connector.v_client) o ON o.client = c.code | o",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client FROM connector.v_commande UNION SELECT client FROM connector.v_paiement UNION ALL SELECT code FROM connector.v_client) o ON o.client = c.code | o",
        // a value written from the column's own row gives it no single value
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code WHERE o.numero = UPPER(o.numero) | Commande",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT DISTINCT client, statut FROM connector.v_commande WHERE statut = TRIM(statut)) o ON o.client = c.code | o",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code WHERE NOT 'SO-1' = o.numero | Commande",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code WHERE o.numero = 'SO-1' IS NOT TRUE | Commande",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client, UNNEST(ARRAY[1, 2]) AS n FROM connector.v_commande GROUP BY client) o ON o.client = c.code | o",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT MAX(client) AS client, GENERATE_SERIES(1, 2) AS n FROM connector.v_commande) o ON o.client = c.code | o",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client, SUM(montant) AS t FROM connector.v_commande WHERE statut = 'X' GROUP BY client, ROLLUP(statut)) o ON o.client = c.code | o",
        // what the ON of an outer join says holds only where the other table's row is there
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT o.client FROM connector.v_commande o LEFT JOIN connector.v_client x ON x.code = o.client AND o.numero = 'SO-1') s ON s.client = c.code | s",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT DISTINCT o.client, o.statut FROM connector.v_commande o LEFT JOIN connector.v_client x ON x.code = o.client AND o.statut = 'A') s ON s.client = c.code | s",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT DISTINCT o.client, x.nom FROM connector.v_commande o LEFT JOIN connector.v_client x ON x.code = o.client AND o.statut = 'A') s ON s.client = c.code | s",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code LEFT JOIN connector.v_paiement p ON p.client = c.code AND o.numero = 'SO-1' WHERE p.id = 'P1' | Commande",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code LEFT JOIN connector.v_commande k ON k.numero = c.siret AND k.statut = o.numero | Commande",
        "SELECT SUM(c.encours) FROM connector.v_client c FULL JOIN connector.v_commande o ON o.client = c.code AND o.numero = 'SO-1' | Commande",
        "SELECT SUM(c.encours) FROM connector.v_client c RIGHT JOIN connector.v_commande o ON o.client = c.code RIGHT JOIN connector.v_paiement p ON p.client = c.code | Commande",
        "SELECT SUM(c.encours) FROM connector.v_client c FULL JOIN connector.v_commande o ON o.client = c.code FULL JOIN connector.v_paiement p ON p.client = c.code | Commande",
        // an empty cell is no missing row when the ON does not ask that cell itself
        "SELECT SUM(c.encours) FROM connector.v_client c LEFT JOIN connector.v_commande o ON o.client = c.code AND c.nom = COALESCE(o.statut, 'G') WHERE o.statut IS NULL | Commande",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code LEFT JOIN connector.v_paiement p ON p.id = c.siret AND p.recu = o.statut WHERE o.statut IS NULL | Commande",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code FULL JOIN connector.v_article a ON a.ref = o.statut WHERE o.statut IS NULL | Commande",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code WHERE o.numero = (SELECT MAX(x.numero) FROM connector.v_commande x WHERE x.numero <= o.numero) | Commande",
        // a customer may be there twice, once on each side, when the FULL JOIN asks more than its key
        "SELECT SUM(c.encours) FROM connector.v_client a FULL JOIN (SELECT client, MAX(statut) AS statut FROM connector.v_commande GROUP BY client) b ON a.code = b.client AND a.nom = b.statut JOIN connector.v_client c ON c.code = COALESCE(a.code, b.client) | Client",
        "SELECT SUM(c.encours) FROM connector.v_client a FULL JOIN (SELECT client, MAX(statut) AS statut FROM connector.v_commande GROUP BY client) b ON a.code = b.client AND a.nom = 'X' JOIN connector.v_client c ON c.code = COALESCE(a.code, b.client) | Client",
        "SELECT SUM(c.encours) FROM connector.v_client a FULL JOIN (SELECT client, MAX(statut) AS statut FROM connector.v_commande GROUP BY client) b ON a.code = b.client AND a.code <> 'C1' JOIN connector.v_client c ON c.code = COALESCE(a.code, b.client) | Client",
        "SELECT SUM(c.encours) FROM connector.v_client c LEFT JOIN connector.metric_ca m ON m.client = c.code AND m.month = '2026-03-01' JOIN connector.v_commande o ON o.client = COALESCE(m.client, c.code) | Commande",
        // an alias used again deeper is not the one around it
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code WHERE o.numero = (SELECT MAX(x.numero) FROM connector.v_commande x WHERE x.statut = o.statut AND x.client IN (SELECT o.client FROM connector.v_commande o)) | Commande",
        // 30 and 31 January are both a month before 28 February
        "SELECT SUM(m.ca) FROM connector.metric_day m JOIN connector.metric_day p ON p.client = m.client AND p.day + INTERVAL '1 month' = m.day | CA jour"})
    void whateverHoldsTheSeveralRows(String sql, String many) {
        assertThat(check(sql)).as(sql).map(MultipliedSumGuard.Refusal::many).contains(many);
    }

    /** Each row added is there once: every other table gives it at most one row, or nothing says it gives more. */
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT SUM(encours) FROM connector.v_client",
        "SELECT SUM(o.montant)" + JOINED,
        "SELECT SUM(o.montant)" + JOINED + " WHERE c.nom = 'Alpha' GROUP BY c.code",
        "SELECT COUNT(*), MAX(c.encours)" + JOINED,
        "SELECT c.code, c.encours" + JOINED,
        "SELECT SUM(c.encours) FROM connector.v_client c WHERE EXISTS (SELECT 1 FROM connector.v_commande o WHERE o.client = c.code)",
        "SELECT SUM(c.encours) FROM connector.v_client c WHERE c.code IN (SELECT client FROM connector.v_commande)",
        "SELECT SUM(x.encours) FROM (SELECT DISTINCT c.code, c.encours" + JOINED + ") x",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT DISTINCT client FROM connector.v_commande) o ON o.client = c.code",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client FROM connector.v_commande GROUP BY client) o ON o.client = c.code",
        "WITH o AS (SELECT DISTINCT client FROM connector.v_commande) SELECT SUM(c.encours) FROM connector.v_client c JOIN o ON o.client = c.code",
        // one row of the other table: its key is given, or is what the groups are
        "SELECT SUM(c.encours)" + JOINED + " WHERE o.numero = 'SO-1'",
        "SELECT o.numero, SUM(c.encours)" + JOINED + " GROUP BY o.numero",
        "SELECT SUM(l.qte * a.prix) FROM connector.v_ligne l JOIN connector.v_article a ON a.ref = l.article",
        "SELECT SUM(l.qte * a.prix) FROM connector.v_commande o JOIN connector.v_ligne l ON l.commande = o.numero "
            + "JOIN connector.v_article a ON a.ref = l.article JOIN connector.v_client c ON c.code = o.client",
        "SELECT SUM(s.qte_stock) FROM connector.v_stock s JOIN connector.v_article a ON a.ref = s.article",
        // the same customer twice, and a metric by customer: one row each
        "SELECT SUM(a.encours) FROM connector.v_client a JOIN connector.v_client b ON a.code = b.code",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.metric_open m ON m.client = c.code",
        "SELECT SUM(c.encours) FROM connector.v_client c CROSS JOIN connector.metric_all t",
        // the rows the other table does not have: each is there once
        "SELECT SUM(c.encours) FROM connector.v_client c LEFT JOIN connector.v_commande o ON o.client = c.code WHERE o.numero IS NULL",
        "SELECT SUM(c.encours) FROM connector.v_client c LEFT JOIN connector.v_commande o ON o.client = c.code AND o.statut = 'X' WHERE (o.client IS NULL) AND c.nom <> 'A'",
        "SELECT SUM(c.encours) FROM connector.v_client c LEFT JOIN connector.t_commandes o ON o.client = c.code WHERE o.client IS NULL",
        // a subquery of one row, or of one row per key
        "SELECT SUM(o.montant) FROM connector.v_commande o JOIN (SELECT MAX(numero) AS n FROM connector.v_commande) s ON o.numero = s.n",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT code FROM connector.v_client WHERE nom = 'A') s ON s.code = c.code",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT * FROM connector.v_client x) s ON s.code = c.code",
        // what makes a subquery's row its own is what the join gives it, or what the subquery fixes or derives from it
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT DISTINCT client, statut FROM connector.v_commande WHERE statut = 'EN_COURS') o ON o.client = c.code",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT DISTINCT client, statut FROM connector.v_commande) o ON o.client = c.code WHERE o.statut = 'EN_COURS'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client, COUNT(*) AS n, COALESCE(SUM(montant), 0) AS m FROM connector.v_commande GROUP BY client) o ON o.client = c.code",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client AS k, COUNT(*) FROM connector.v_commande GROUP BY 1) o ON o.k = c.code",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT DISTINCT client, 'x' AS src FROM connector.v_commande) o ON o.client = c.code",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client FROM connector.v_commande UNION SELECT client FROM connector.v_paiement) o ON o.client = c.code",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT DISTINCT ON (client) client, statut FROM connector.v_commande ORDER BY client, numero DESC) o ON o.client = c.code",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT x.code, x.nom, SUM(o.montant) AS m FROM connector.v_client x JOIN connector.v_commande o ON o.client = x.code GROUP BY x.code, x.nom) s ON s.code = c.code",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT o.client, x.nom FROM connector.v_commande o JOIN connector.v_client x ON x.code = o.client GROUP BY o.client, x.nom) s ON s.client = c.code",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT DISTINCT client, UPPER(client) AS u FROM connector.v_commande) o ON o.client = c.code",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client FROM connector.v_commande ORDER BY montant DESC LIMIT 1) o ON o.client = c.code",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT COALESCE(MAX(numero), '') AS n FROM connector.v_commande) s ON s.n = c.siret",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT o.*, ROW_NUMBER() OVER (PARTITION BY o.client ORDER BY numero DESC) AS rn FROM connector.v_commande o) d ON d.client = c.code AND d.rn = 1",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client, ROW_NUMBER() OVER (PARTITION BY client ORDER BY numero DESC) AS rn FROM connector.v_commande) d ON d.client = c.code WHERE d.rn = 1",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT x.client FROM (SELECT client, ROW_NUMBER() OVER (PARTITION BY client ORDER BY numero DESC) AS rn FROM connector.v_commande) x WHERE x.rn = 1) d ON d.client = c.code",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT TRIM(o.client) AS client, COUNT(*) AS n FROM connector.v_commande o GROUP BY TRIM(o.client)) s ON s.client = c.code",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT TRIM(o.client) AS k FROM connector.v_commande o GROUP BY trim(client)) s ON s.k = c.code",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT DISTINCT client FROM connector.v_commande GROUP BY client, statut HAVING COUNT(*) > 1) o ON o.client = c.code",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT a.client FROM connector.v_commande a NATURAL JOIN connector.v_ligne GROUP BY a.client) s ON s.client = c.code",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.metric_ca m ON m.client = c.code WHERE m.month = '2026-03-01' AND CASE WHEN m.ca > 1000 OR m.ca < 1 THEN 'A' ELSE 'B' END = 'A'",
        "WITH RECURSIVE r AS (SELECT code FROM connector.v_client UNION SELECT code FROM r) SELECT SUM(c.encours) FROM connector.v_client c JOIN r ON r.code = c.code",
        "SELECT SUM(a.t) FROM (SELECT client, SUM(montant) AS t FROM connector.v_commande GROUP BY client) a FULL JOIN (SELECT client, COUNT(*) AS n FROM connector.v_paiement GROUP BY client) b USING (client)",
        // one month of a metric by month: one row a customer
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.metric_ca m ON m.client = c.code WHERE m.month = '2026-03-01'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.metric_ca m ON m.client = c.code WHERE m.month >= '2026-03-01' AND m.month < '2026-04-01' AND m.ca > 1000",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.metric_ca m ON m.client = c.code AND m.month < DATE '2027-01-01' AND m.month >= DATE '2026-12-01'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.metric_ca m ON m.client = c.code AND m.month >= '2026-03-01' WHERE (m.month < '2026-04-01') AND (m.ca > 1000 OR c.nom = 'A')",
        // a WITH that gives a table's whole key
        "WITH s AS MATERIALIZED (SELECT code FROM connector.v_client WHERE nom = 'A') SELECT SUM(c.encours) FROM connector.v_client c JOIN s ON s.code = c.code",
        // a part of the key met by an expression: it may be one row
        "SELECT SUM(o.montant) FROM connector.v_commande o JOIN connector.v_client c ON c.code = o.client "
            + "JOIN connector.v_stock s ON s.article = c.code AND s.depot = date_trunc('month', o.statut)",
        "SELECT SUM(c.encours)" + JOINED + " AND o.numero = (SELECT MAX(numero) FROM connector.v_commande x WHERE x.client = c.code)",
        // an outer join whose own table is the one added, or is one row for each added
        "SELECT SUM(o.montant) FROM connector.v_client c LEFT JOIN connector.v_commande o ON o.client = c.code",
        "SELECT SUM(o.montant) FROM connector.v_client c LEFT JOIN connector.v_commande o ON o.client = c.code AND c.nom = 'A' LEFT JOIN connector.metric_open m ON m.client = c.code",
        "SELECT SUM(c.encours) FROM connector.v_client c LEFT JOIN connector.v_commande o ON o.client = c.code AND o.numero = 'SO-1'",
        "SELECT SUM(l.qte) FROM connector.v_client c LEFT JOIN connector.v_commande o ON o.client = c.code LEFT JOIN connector.v_ligne l ON l.commande = o.numero",
        "SELECT SUM(o.montant) FROM connector.v_commande o RIGHT JOIN connector.v_client c ON c.code = o.client",
        "SELECT SUM(c.encours) FROM connector.v_client c LEFT JOIN connector.metric_ca m ON m.client = c.code AND m.month >= '2026-03-01' AND m.month < '2026-04-01'",
        "SELECT SUM(c.encours) FROM connector.v_client c LEFT JOIN connector.metric_ca m ON m.client = c.code AND m.month = '2026-03-01'",
        "SELECT SUM(c.encours) FROM connector.v_client c LEFT JOIN (SELECT client, SUM(montant) AS t FROM connector.v_commande GROUP BY client) o ON o.client = c.code AND c.nom = 'A'",
        // the latest row of each customer, a month and the one before, totals side by side
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code WHERE o.numero = (SELECT MAX(x.numero) FROM connector.v_commande x WHERE x.client = o.client)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code AND o.numero = (SELECT x.numero FROM connector.v_commande x WHERE x.client = o.client ORDER BY x.montant DESC LIMIT 1)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.metric_ca m ON m.client = c.code WHERE m.month = (SELECT MAX(m.month) FROM connector.metric_ca m)",
        "SELECT SUM(c.encours) FROM connector.v_client a FULL JOIN (SELECT client, MAX(statut) AS statut FROM connector.v_commande GROUP BY client) b ON a.code = b.client JOIN connector.v_client c ON c.code = COALESCE(a.code, b.client)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.metric_ca m ON m.client = c.code WHERE m.month = (SELECT MAX(m.month) FROM connector.metric_ca m WHERE m.ca > (SELECT MIN(x.ca) FROM connector.metric_ca x WHERE x.client = m.client))",
        "SELECT SUM(c.encours) FROM connector.v_client c LEFT JOIN (SELECT MAX(month) AS mo FROM connector.metric_ca) x ON true LEFT JOIN connector.metric_ca m ON m.client = c.code AND m.month = x.mo",
        "SELECT SUM(m.ca) FROM connector.metric_ca m LEFT JOIN connector.metric_ca p ON p.client = m.client AND p.month + INTERVAL '1 month' = m.month",
        "SELECT SUM(m.ca) FROM connector.metric_ca m LEFT JOIN connector.metric_ca p ON p.client = m.client AND (p.month + INTERVAL '1 month')::date = m.month",
        "SELECT SUM(m.ca) FROM connector.metric_ca m LEFT JOIN connector.metric_ca p ON p.client = m.client AND p.month = m.month - INTERVAL '1 month'",
        "SELECT SUM(m.ca) FROM connector.metric_day m LEFT JOIN connector.metric_day p ON p.client = m.client AND p.day + 1 = m.day",
        "SELECT SUM(m.ca) FROM connector.metric_day m LEFT JOIN connector.metric_day p ON p.client = m.client AND m.day = p.day + INTERVAL '7 days'",
        "SELECT SUM(a.n) FROM (SELECT client, COUNT(*) AS n FROM connector.v_commande GROUP BY client) a FULL JOIN (SELECT client, COUNT(*) AS n FROM connector.v_paiement GROUP BY client) b ON b.client = a.client FULL JOIN (SELECT client, COUNT(*) AS n FROM connector.t_commandes GROUP BY client) d ON d.client = a.client",
        "SELECT SUM(a.n) FROM (SELECT client, COUNT(*) AS n FROM connector.v_commande GROUP BY client) a FULL JOIN (SELECT client, COUNT(*) AS n FROM connector.v_paiement GROUP BY client) b ON b.client = a.client FULL JOIN (SELECT client, COUNT(*) AS n FROM connector.t_commandes GROUP BY client) d ON d.client = COALESCE(a.client, b.client)",
        "SELECT SUM(b.n) FROM (SELECT client, COUNT(*) AS n FROM connector.v_commande GROUP BY client) a FULL JOIN (SELECT client, COUNT(*) AS n FROM connector.v_paiement GROUP BY client) b ON b.client = a.client FULL JOIN (SELECT client, COUNT(*) AS n FROM connector.t_commandes GROUP BY client) d ON d.client = a.client",
        "SELECT SUM(b.n) FROM (SELECT client, COUNT(*) AS n FROM connector.v_commande GROUP BY client) a FULL JOIN (SELECT client, COUNT(*) AS n FROM connector.v_paiement GROUP BY client) b ON b.client = a.client FULL JOIN (SELECT client, COUNT(*) AS n FROM connector.t_commandes GROUP BY client) d ON d.client = COALESCE(a.client, b.client)",
        "SELECT SUM(d.n) FROM (SELECT client, COUNT(*) AS n FROM connector.v_commande GROUP BY client) a FULL JOIN (SELECT client, COUNT(*) AS n FROM connector.v_paiement GROUP BY client) b ON b.client = a.client FULL JOIN (SELECT client, COUNT(*) AS n FROM connector.t_commandes GROUP BY client) d ON d.client = a.client",
        "SELECT SUM(d.n) FROM (SELECT client, COUNT(*) AS n FROM connector.v_commande GROUP BY client) a FULL JOIN (SELECT client, COUNT(*) AS n FROM connector.v_paiement GROUP BY client) b ON b.client = a.client FULL JOIN (SELECT client, COUNT(*) AS n FROM connector.t_commandes GROUP BY client) d ON d.client = COALESCE(a.client, b.client)",
        // #2958 second review: a day cast or not, one row and no more, the UNION that leaves each row once
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.metric_ca m ON m.client = c.code WHERE m.month >= CAST('2026-03-01' AS date) AND m.month = '2026-03-01'::date",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.metric_ca m ON m.client = c.code WHERE m.month >= '2026-03-01'::date AND m.month < DATE '2026-04-01'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.metric_ca m ON m.client = c.code WHERE m.month >= ('2026-03-01') AND m.month < ('2026-04-01'::date)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client FROM connector.v_commande ORDER BY montant DESC FETCH FIRST ROW ONLY) o ON o.client = c.code",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client FROM connector.v_commande ORDER BY montant DESC FETCH NEXT 1 ROWS ONLY) o ON o.client = c.code",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client FROM connector.v_commande ORDER BY montant DESC LIMIT 1 OFFSET 2) o ON o.client = c.code",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client FROM connector.v_commande UNION SELECT client FROM connector.v_paiement INTERSECT ALL SELECT client FROM connector.v_commande) o ON o.client = c.code",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client FROM connector.v_commande INTERSECT SELECT client FROM connector.v_paiement) o ON o.client = c.code",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client FROM connector.v_commande UNION ALL SELECT client FROM connector.v_paiement UNION SELECT client FROM connector.v_commande) o ON o.client = c.code",
        "SELECT \"SUM\"(c.encours)" + JOINED,
        "SELECT SUM(1)" + JOINED,
        "SELECT SUM(c.encours",
        "SELECT SUM(c.encours) FROM LEFT ON o.client = c.code",
        "SELECT SUM(c.encours) FROM USING (client)",
        "SELECT",
        ""})
    void aRowAddedOnceIsLeftAlone(String sql) {
        assertThat(check(sql)).as(sql).isEmpty();
    }

    /** '1' and '01' are two orders and one integer: a cast that makes two values one says nothing of a single row. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_commande o ON c.code = o.client WHERE o.numero::integer = 1 | Commande",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_commande o ON c.code = o.client WHERE 1 = (o.numero)::pg_catalog.int8 | Commande",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_commande o ON c.code = o.client WHERE o.numero::text::integer = 1 | Commande",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_commande o ON c.code = o.client WHERE o.numero::varchar(3) = 'SO-' | Commande",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_commande o ON c.code = o.client WHERE o.numero::char = 'S' | Commande",
        "SELECT SUM(c.encours) FROM connector.v_client c LEFT JOIN connector.v_commande o ON c.code = o.client AND o.numero::integer = 1 | Commande",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_commande o ON c.code = o.client GROUP BY o.numero::integer | Commande",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment::date = '2026-03-01' | Passage",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_livraison l ON l.client = c.code WHERE l.id::varchar(2) = '10' | Livraison",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT numero::integer AS n, client FROM connector.v_commande) o ON o.client = c.code WHERE o.n = 1 | o",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT numero, client FROM connector.v_commande) o ON o.client = c.code WHERE o.numero::integer = 1 | o",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT numero, client FROM connector.v_commande UNION SELECT id, client FROM connector.v_paiement) o ON o.client = c.code AND o.numero::integer = 1 | o",
        "SELECT SUM(c.encours) FROM connector.v_client c, connector.v_commande o WHERE o.numero::integer = 1 | Commande",
        // the customer's own table: 'C1' written two ways is two customers
        "SELECT SUM(o.montant) FROM connector.v_commande o JOIN connector.v_client c ON c.code::integer = o.client::integer | Client",
        "SELECT SUM(o.montant) FROM connector.v_commande o JOIN connector.v_client c ON c.code::varchar(4) = o.client | Client",
        "SELECT SUM(o.montant) FROM connector.v_commande o JOIN connector.v_client c ON TRIM(c.code) = TRIM(o.client) | Client",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_commande o ON o.client::integer = c.code::integer | Commande",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_commande o ON o.client = TRIM(c.code) | Commande",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.metric_ca m ON m.client = c.code JOIN connector.metric_ca p ON p.client = m.client AND (p.month + INTERVAL '1 month')::varchar(4) = m.month AND m.month = '2026' | CA"})
    void aCastThatMakesTwoValuesOneNamesNoSingleRow(String sql, String many) {
        assertThat(check(sql)).as(sql).map(MultipliedSumGuard.Refusal::many).contains(many);
    }

    /** A cast that leaves two values two, or is on the side whose row is known. */
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT SUM(c.encours)" + JOINED + " WHERE o.numero::text = 'SO-1'",
        "SELECT SUM(c.encours)" + JOINED + " WHERE o.numero::varchar = 'SO-1'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_livraison l ON l.client = c.code WHERE l.id::bigint = 1",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_livraison l ON l.client = c.code WHERE l.id::numeric = 1",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_livraison l ON l.client = c.code WHERE l.id::text::integer = 1",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment::timestamp = '2026-03-01 10:00'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT id::text AS id, client FROM connector.v_livraison) l ON l.client = c.code WHERE l.id::integer = 1",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT DISTINCT numero::integer AS n, client FROM connector.v_commande) o ON o.client = c.code WHERE o.n = 1",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.metric_ca m ON m.client = c.code WHERE m.month::date = '2026-03-01'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.metric_ca m ON m.client = c.code WHERE m.month::date >= '2026-03-01' AND m.month::date < '2026-04-01'",
        "WITH x AS (SELECT client, DATE_TRUNC('month', jour)::date AS month, SUM(montant) AS t FROM connector.v_commande GROUP BY 1, 2) SELECT SUM(a.t) FROM x a LEFT JOIN x b ON b.client = a.client AND (b.month + INTERVAL '1 month')::date = a.month",
        "SELECT SUM(o.montant) FROM connector.v_commande o JOIN connector.v_client c ON c.code = o.client::varchar(4)",
        "SELECT SUM(o.montant) FROM connector.v_commande o JOIN connector.v_client c ON c.code = TRIM(o.client)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN ((SELECT DISTINCT client FROM connector.v_paiement)) o ON o.client = c.code",
        "SELECT SUM(c.encours) FROM connector.v_client c LEFT JOIN connector.v_commande o ON c.code = o.client WHERE o.numero::integer IS NULL"})
    void aCastThatKeepsEveryValueApartStillNamesARow(String sql) {
        assertThat(check(sql)).as(sql).isEmpty();
    }

    /** #2958 third review: what a column holds is read where it is computed, never told by its name; what a star gives, by the rows it reads. */
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client, moment + INTERVAL '1 hour' AS month FROM connector.v_passage GROUP BY 1, 2) p ON p.client = c.code WHERE p.month::date = DATE '2026-03-01'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client, DATE_TRUNC('hour', moment) AS month, COUNT(*) AS n FROM connector.v_passage GROUP BY 1, 2) p ON p.client = c.code WHERE p.month::date = DATE '2026-03-01'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client, moment AS month FROM connector.v_passage UNION SELECT client, moment FROM connector.v_passage) p ON p.client = c.code WHERE p.month::date = DATE '2026-03-01'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client, DATE_TRUNC('hour', moment) AS month FROM connector.v_passage GROUP BY 1, 2) p ON p.client = c.code WHERE p.month >= '2026-03-01' AND p.month < '2026-04-01'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client, moment AS month FROM connector.v_passage) p ON p.client = c.code WHERE p.month >= '2026-03-01' AND p.month < '2026-04-01'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client, DATE_TRUNC('day', moment) AS month FROM connector.v_passage GROUP BY 1, 2) p ON p.client = c.code WHERE p.month >= '2026-03-01' AND p.month < '2026-04-01'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client, DATE_TRUNC('month', moment) + (moment - DATE_TRUNC('day', moment)) AS month FROM connector.v_passage GROUP BY 1, 2) p ON p.client = c.code WHERE p.month::date = DATE '2026-03-01'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client, DATE_TRUNC('month', moment)::date AS mois FROM connector.v_passage GROUP BY 1, 2) p ON p.client = c.code WHERE p.mois >= '2026-03-01' AND p.mois < '2026-05-01'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.metric_by_column p ON p.client = c.code WHERE p.month::date = DATE '2026-03-01'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.metric_by_column p ON p.client = c.code WHERE p.month >= '2026-03-01' AND p.month < '2026-04-01'",
        "WITH x AS (SELECT client, moment::date AS month, COUNT(*) AS t FROM connector.v_passage GROUP BY 1, 2) SELECT SUM(a.t) FROM x a LEFT JOIN x b ON b.client = a.client AND b.month + INTERVAL '1 month' = a.month",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT * FROM connector.t_commandes UNION SELECT * FROM connector.t_commandes) p ON p.client = c.code WHERE TRUE",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client, x.* FROM connector.t_commandes x UNION SELECT client, x.* FROM connector.t_commandes x) p ON p.client = c.code WHERE TRUE",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT DISTINCT * FROM connector.t_commandes) p ON p.client = c.code WHERE p.num = '1' AND p.total = '2'"})
    void aColumnNamedLikeAPeriodProvesNone(String sql) {
        assertThat(check(sql)).as(sql).isPresent();
    }

    /** What the same page may write another way: a CAST, DATE(d), a month moved in its subquery, parts of a UNION in brackets. */
    @ParameterizedTest
    @ValueSource(strings = {
        "WITH x AS (SELECT client, jour::date AS j, COUNT(*) AS t FROM connector.v_commande GROUP BY 1, 2) SELECT SUM(a.t) FROM x a LEFT JOIN x b ON b.client = a.client AND a.j = b.j::date + 1",
        "SELECT SUM(montant) FROM connector.v_commande WHERE jour = jour::date - 7 OR numero::bigint * 10 = 20",
        "SELECT SUM(montant) FROM connector.v_commande WHERE jour = jour::date + 1",
        "SELECT SUM(o.montant) FROM connector.v_commande o JOIN connector.v_client c ON CAST(c.code AS text) = CAST(o.client AS text)",
        "SELECT SUM(o.montant) FROM connector.v_commande o JOIN connector.metric_ca m ON m.client = o.client AND DATE_TRUNC('month', m.month) = DATE_TRUNC('month', o.jour)",
        "SELECT SUM(o.montant) FROM connector.v_commande o JOIN connector.metric_ca m ON m.client = o.client AND TO_CHAR(m.month, 'YYYY-MM') = TO_CHAR(o.jour, 'YYYY-MM')",
        "WITH x AS (SELECT client, DATE_TRUNC('month', jour) AS mois, SUM(montant) AS t FROM connector.v_commande GROUP BY 1, 2), y AS (SELECT client, DATE_TRUNC('month', jour) + INTERVAL '1 month' AS mois, SUM(montant) AS t FROM connector.v_commande GROUP BY 1, 2) SELECT SUM(x.t) FROM x LEFT JOIN y ON y.client = x.client AND y.mois = x.mois",
        "SELECT SUM(s.lu) FROM connector.v_scan s JOIN (SELECT client, TO_CHAR(lu, 'YYYY-MM') AS mois, COUNT(*) AS n FROM connector.v_scan GROUP BY 1, 2) p ON p.client = s.client AND p.mois = TO_CHAR(s.lu, 'YYYY-MM')",
        "SELECT SUM(s.lu) FROM connector.v_scan s JOIN (SELECT client, DATE(lu) AS jour, COUNT(*) AS n FROM connector.v_scan GROUP BY 1, 2) p ON p.client = s.client AND p.jour = DATE(s.lu)",
        "SELECT SUM(s.lu) FROM connector.v_scan s JOIN (SELECT client, EXTRACT(YEAR FROM lu) AS an, COUNT(*) AS n FROM connector.v_scan GROUP BY 1, 2) p ON p.client = s.client AND p.an = EXTRACT(YEAR FROM s.lu)",
        "WITH x AS (SELECT client, DATE(jour) AS j, COUNT(*) AS t FROM connector.v_commande GROUP BY 1, 2) SELECT SUM(a.t) FROM x a LEFT JOIN x b ON b.client = a.client AND b.j + INTERVAL '1 day' = a.j",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN ((SELECT client FROM connector.v_commande) UNION (SELECT client FROM connector.v_paiement)) o ON o.client = c.code",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT DISTINCT client, lu FROM connector.t_scan) s ON s.client = c.code WHERE s.lu::timestamptz = '2026-03-01 10:00+00'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.metric_ca m ON m.client = c.code WHERE m.month::timestamptz = '2026-03-01'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client, DATE_TRUNC('month', jour) AS month FROM connector.v_commande UNION SELECT client, DATE_TRUNC('month', moment) AS month FROM connector.v_passage) p ON p.client = c.code WHERE p.month >= '2026-03-01' AND p.month < '2026-04-01'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = '2026-03-01 10:00'::timestamp without time zone"})
    void anotherWayToWriteAProofIsOne(String sql) {
        assertThat(check(sql)).as(sql).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "WITH x AS (SELECT client, lu AS j, COUNT(*) AS t FROM connector.t_scan GROUP BY 1, 2) SELECT SUM(a.t) FROM x a LEFT JOIN x b ON b.client = a.client AND b.j + INTERVAL '1 day' = a.j",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN ((SELECT client FROM connector.v_commande) UNION ALL (SELECT client FROM connector.v_paiement)) o ON o.client = c.code",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client, DATE_TRUNC('month', jour) AS month FROM connector.v_commande UNION SELECT client, moment FROM connector.v_passage) p ON p.client = c.code WHERE p.month >= '2026-03-01' AND p.month < '2026-04-01'",
        "SELECT SUM(o.montant) FROM connector.v_commande o JOIN connector.metric_day m ON m.client = o.client AND DATE_TRUNC('month', m.day) = DATE_TRUNC('month', o.jour)",
        "SELECT SUM(o.montant) FROM connector.v_commande o JOIN connector.metric_day m ON m.client = o.client AND TO_CHAR(m.day, 'YYYY-MM') = TO_CHAR(o.jour, 'YYYY-MM')",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = TIMESTAMP WITH TIME ZONE '2026-03-29 02:30'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = ('2026-03-29 02:30'::timestamp AT TIME ZONE 'Europe/London')"})
    void anotherWayToWriteAnyOtherIsNone(String sql) {
        assertThat(check(sql)).as(sql).isPresent();
    }

    /** #2958 fourth review: a day of London starts at 00:00 then at 23:00 of one UTC day; a zone or a type may bring two values together. */
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client, DATE_TRUNC('day', lu, 'Europe/London') AS j FROM connector.v_scan GROUP BY 1, 2) p ON p.client = c.code WHERE p.j::date = DATE '2026-03-29'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client, DATE_TRUNC('day', lu, 'Europe/London') AS j FROM connector.v_scan GROUP BY 1, 2) p ON p.client = c.code WHERE p.j::timestamp = '2026-03-29'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client, DATE_TRUNC('day', lu, 'Europe/London') AS j FROM connector.v_scan GROUP BY 1, 2) p ON p.client = c.code WHERE p.j >= '2026-03-29' AND p.j < '2026-03-30'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client, DATE_TRUNC('month', lu, 'Europe/London')::timestamptz AS j FROM connector.v_scan GROUP BY 1, 2) p ON p.client = c.code WHERE p.j >= '2026-03-01' AND p.j < '2026-04-01'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client, lu AS j FROM connector.v_scan GROUP BY 1, 2) p ON p.client = c.code WHERE p.j::date = DATE '2026-03-29'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client, lu AS j FROM connector.v_scan GROUP BY 1, 2) p ON p.client = c.code WHERE p.j::timestamp = '2026-10-25 01:30'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client, moment AS j FROM connector.v_passage GROUP BY 1, 2) p ON p.client = c.code WHERE p.j::timestamptz = '2026-03-29 02:30'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client, moment AS j FROM connector.v_passage GROUP BY 1, 2) p ON p.client = c.code WHERE p.j = '2026-03-29 02:30'::timestamptz",
        "WITH x AS (SELECT client, lu AS j, COUNT(*) AS t FROM connector.v_scan GROUP BY 1, 2) SELECT SUM(a.t) FROM x a LEFT JOIN x b ON b.client = a.client AND b.j + INTERVAL '1 day' = a.j",
        "WITH x AS (SELECT client, DATE_TRUNC('day', lu) AS j, COUNT(*) AS t FROM connector.v_scan GROUP BY 1, 2) SELECT SUM(a.t) FROM x a LEFT JOIN x b ON b.client = a.client AND (b.j + INTERVAL '24 hours')::date = a.j::date",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_scan s ON s.client = c.code JOIN connector.v_passage p ON p.client = c.code AND p.moment = s.lu WHERE s.lu = '2026-03-29 02:30'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_pesee p ON p.client = c.code WHERE p.poids = '9007199254740992'::float8",
        // a day of Havana starts at 01:00 the night its clock skips midnight
        "WITH x AS (SELECT client, DATE_TRUNC('day', lu)::timestamp AS j, COUNT(*) AS t FROM connector.v_scan GROUP BY 1, 2) SELECT SUM(a.t) FROM x a LEFT JOIN x b ON b.client = a.client AND (b.j + INTERVAL '23 hours')::date = a.j",
        // a date made an instant in its subquery: 23 hours later may be the same day
        "WITH x AS (SELECT client, jour::text::timestamptz AS j, COUNT(*) AS t FROM connector.v_commande GROUP BY 1, 2) SELECT SUM(a.t) FROM x a LEFT JOIN x b ON b.client = a.client AND a.j = (b.j + INTERVAL '23 hours')::date",
        "WITH x AS (SELECT * FROM (SELECT client, jour::timestamptz AS j, COUNT(*) AS t FROM connector.v_commande GROUP BY 1, 2) q) SELECT SUM(a.t) FROM x a LEFT JOIN x b ON b.client = a.client AND a.j = (b.j + INTERVAL '23 hours')::date"})
    void aValueReadInAnotherZoneOrTypeProvesNoSingleRow(String sql) {
        assertThat(check(sql)).as(sql).isPresent();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client, DATE_TRUNC('day', lu) AS j FROM connector.v_scan GROUP BY 1, 2) p ON p.client = c.code WHERE p.j::date = DATE '2026-03-29'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client, DATE_TRUNC('day', lu) AS j FROM connector.v_scan GROUP BY 1, 2) p ON p.client = c.code WHERE p.j >= '2026-03-29' AND p.j < '2026-03-30'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client, DATE_TRUNC('day', lu AT TIME ZONE 'Europe/London') AS j FROM connector.v_scan GROUP BY 1, 2) p ON p.client = c.code WHERE p.j::date = DATE '2026-03-29'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client, DATE_TRUNC('day', lu, 'Europe/London')::date AS j FROM connector.v_scan GROUP BY 1, 2) p ON p.client = c.code WHERE p.j::date = DATE '2026-03-29'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client, DATE_TRUNC('day', lu, 'Europe/London') AS j FROM connector.v_scan GROUP BY 1, 2) p ON p.client = c.code WHERE p.j = '2026-03-29 00:00+00'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client, lu AS j FROM connector.v_scan GROUP BY 1, 2) p ON p.client = c.code WHERE p.j::text = '2026-03-29 00:00:00+00'",
        "WITH x AS (SELECT client, DATE_TRUNC('day', lu) AS j, COUNT(*) AS t FROM connector.v_scan GROUP BY 1, 2) SELECT SUM(a.t) FROM x a LEFT JOIN x b ON b.client = a.client AND (b.j + INTERVAL '1 day')::date = a.j::date",
        "WITH x AS (SELECT client, lu AS j, COUNT(*) AS t FROM connector.v_scan GROUP BY 1, 2) SELECT SUM(a.t) FROM x a LEFT JOIN x b ON b.client = a.client AND b.j + INTERVAL '24 hours' = a.j",
        "WITH x AS (SELECT client, moment AS j, COUNT(*) AS t FROM connector.v_passage GROUP BY 1, 2) SELECT SUM(a.t) FROM x a LEFT JOIN x b ON b.client = a.client AND b.j + INTERVAL '1 day' = a.j",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_scan s ON s.client = c.code JOIN connector.v_passage p ON p.client = c.code AND s.lu = p.moment WHERE p.moment = '2026-03-29 02:30'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_pesee p ON p.client = c.code WHERE p.poids = '12'::numeric"})
    void aDayOfTheSessionsOwnZoneIsOne(String sql) {
        assertThat(check(sql)).as(sql).isEmpty();
    }

    /** #2958 fifth review: the type of the other side is read before it proves anything; one that is not told proves nothing. */
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = (SELECT MAX(lu) FROM connector.v_scan)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = (SELECT lu FROM connector.v_scan ORDER BY lu DESC LIMIT 1)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = ((SELECT MAX(s.lu) FROM connector.v_scan s WHERE s.client = c.code))",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = (SELECT MAX(z.m) FROM (SELECT lu AS m FROM connector.v_scan) z)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = (WITH z AS (SELECT MAX(lu) AS m FROM connector.v_scan) SELECT m FROM z)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = (SELECT MAX(moment) FROM connector.v_passage UNION SELECT MAX(lu) FROM connector.v_scan)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = ((SELECT MAX(moment) FROM connector.v_passage) UNION (SELECT MAX(lu) FROM connector.v_scan))",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = (SELECT MAX(lu) FROM connector.v_scan) + INTERVAL '1 hour'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = COALESCE((SELECT MAX(lu) FROM connector.v_scan), '2026-03-29')",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = GREATEST('2026-03-29 02:30'::timestamp, (SELECT MAX(lu) FROM connector.v_scan))",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = (CASE WHEN c.nom = 'x' THEN '2026-03-29 02:30'::timestamp ELSE (SELECT MAX(lu) FROM connector.v_scan) END)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = (SELECT MAX(lu) OVER (PARTITION BY client) FROM connector.v_scan LIMIT 1)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = (CASE WHEN c.nom = 'x' THEN NOW() ELSE NOW() AT TIME ZONE 'UTC' END)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = TO_TIMESTAMP(1774747800)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_pesee p ON p.client = c.code WHERE p.poids = (SELECT MAX(poids)::double precision FROM connector.v_pesee)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = '2026-03-29'::a_type_nobody_told_of",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = MAKE_TIMESTAMPTZ(2026, 3, 29, 1, 30, 0)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = (SELECT a_function_nobody_told_of(client) FROM connector.v_scan LIMIT 1)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = a_function_nobody_told_of('2026-03-29')",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = (SELECT lu FROM connector.a_table_of_no_card LIMIT 1)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_pesee p ON p.client = c.code WHERE p.poids = (SELECT AVG(mesure) FROM connector.v_pesee)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_pesee p ON p.client = c.code WHERE p.poids = (SELECT MAX(mesure) FROM connector.v_pesee)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_pesee p ON p.client = c.code WHERE p.poids = POWER(2, 53)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_pesee p ON p.client = c.code WHERE p.poids = CEIL(9007199254740992)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_pesee p ON p.client = c.code WHERE p.poids = (SELECT MAX(poids) * 1.0::float8 FROM connector.v_pesee)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code JOIN (SELECT a_function_nobody_told_of(client) AS m FROM connector.v_scan LIMIT 1) s ON p.moment = s.m",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code JOIN (SELECT (SELECT MAX(lu) FROM connector.v_scan) AS moment) s USING (moment)",
        "WITH x AS (SELECT client, POWER(poids, 2) AS k, COUNT(*) AS t FROM connector.v_pesee GROUP BY 1, 2) SELECT SUM(a.t) FROM x a LEFT JOIN x b ON b.client = a.client AND b.k + 1 = a.k",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = (SELECT z.lu FROM (SELECT lu AT TIME ZONE 'UTC', lu FROM connector.v_scan) z LIMIT 1)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code JOIN (SELECT lu AT TIME ZONE 'UTC', lu FROM connector.v_scan LIMIT 1) z ON p.moment = z.lu",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_pesee p ON p.client = c.code WHERE p.poids = (SELECT z.mesure FROM (SELECT mesure::bigint + 1, mesure FROM connector.v_pesee) z LIMIT 1)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_pesee p ON p.client = c.code WHERE p.poids = |/ 81129638414606681695789005144064",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_pesee p ON p.client = c.code WHERE p.poids = @ 9007199254740992::float8",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_pesee p ON p.client = c.code WHERE p.poids = (point '(0,0)' <-> point '(9007199254740992,0)')",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_pesee p ON p.client = c.code WHERE p.poids = +'9007199254740992'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_pesee p ON p.client = c.code WHERE p.poids = - '9007199254740992'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_pesee p ON p.client = c.code WHERE p.poids = 9007199254740992 * +'1'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_pesee p ON p.client = c.code WHERE p.poids = (SELECT PERCENTILE_CONT(0.5) WITHIN GROUP (ORDER BY poids) FROM connector.v_pesee)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_pesee p ON p.client = c.code WHERE p.poids = 1e3::float8",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = (SELECT PERCENTILE_DISC(0.5) WITHIN GROUP (ORDER BY lu) FROM connector.v_scan)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = DATE '2026-03-29' + TIME WITH TIME ZONE '01:30+00'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = TIMESTAMP '2026-03-29 01:30'::timestamptz",
        "WITH d(m) AS (SELECT MAX(lu) FROM connector.v_scan) SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = (SELECT m FROM d)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = (SELECT MAX(d.m) FROM (SELECT lu FROM connector.v_scan) AS d(m))",
        "WITH s(k) AS (SELECT client FROM connector.v_commande) SELECT SUM(c.encours) FROM connector.v_client c JOIN s ON s.k = c.code",
        "WITH d(client, lu) AS (SELECT client, moment FROM connector.v_passage) SELECT SUM(c.encours) FROM connector.v_client c JOIN d ON d.client = c.code",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client, numero FROM connector.v_commande) AS o(numero, client) ON o.numero = c.code WHERE o.numero = '1'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_scan s ON s.client = c.code JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = (SELECT GREATEST(MAX(q.moment), s.lu) FROM connector.v_passage q)",
        "WITH x(k, client) AS (SELECT COUNT(*) + 0, o.client || '' FROM connector.v_commande o GROUP BY o.client) SELECT SUM(l.cout) FROM connector.v_livraison l JOIN x ON x.k = l.id",
        "SELECT SUM(l.cout) FROM connector.v_livraison l JOIN (SELECT COUNT(*) + 0 FROM connector.v_commande o GROUP BY o.client) x(k) ON x.k = l.id",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = (SELECT MAX(moment) FROM connector.v_passage JOIN generate_series(NOW(), NOW(), INTERVAL '1 day') AS g(moment) USING (moment))",
        "WITH days(moment) AS (VALUES (NOW())) SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = (SELECT MAX(moment) FROM days JOIN connector.v_passage USING (moment))",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage x ON x.client = c.code AND x.moment = '2026-03-29' JOIN connector.v_passage p ON p.client = c.code AND p.moment = (SELECT MAX(x.moment) FROM (connector.t_scan x CROSS JOIN connector.v_article k))",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_colis o ON o.client = c.code WHERE o.ref = 'C1'::char(5)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_colis o ON o.client = c.code WHERE o.ref = a_function_nobody_told_of('C1')",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code WHERE o.numero::varchar = 'C1'::char(5)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = (SELECT LOWER(TSTZRANGE(MAX(lu), NULL)) FROM connector.v_scan)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_pesee p ON p.client = c.code WHERE p.poids = ROUND(1000000000000000001)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_pesee p ON p.client = c.code WHERE p.poids = FLOOR(9223372036854775807)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_pesee p ON p.client = c.code WHERE p.poids = LENGTH(LSEG '[(0,0),(1,1)]')",
        "SELECT SUM(l.cout) FROM connector.v_livraison l JOIN (SELECT DISTINCT poids::dec AS k FROM connector.v_pesee) x ON x.k = 0.1::float8",
        "SELECT SUM(l.cout) FROM connector.v_livraison l JOIN (SELECT DISTINCT client::char(5) AS k FROM connector.v_commande) x ON x.k::char = l.client",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code WHERE o.numero::\"char\" = 'C'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code WHERE o.numero::bpchar = 'C'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = (SELECT TIMESTAMPTZ '2026-03-29 01:30+00' WHERE 1 = 1)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = (SELECT ANY_VALUE(lu ORDER BY client IS NULL, lu) FROM connector.v_scan)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = (SELECT NOW() ORDER BY 1 = 1 LIMIT 1)"})
    void aValueOfAnotherTypeOrOfNoneToldProvesNoSingleRow(String sql) {
        assertThat(check(sql)).as(sql).isPresent();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = (SELECT MAX(moment) FROM connector.v_passage)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = (SELECT moment FROM connector.v_passage ORDER BY moment DESC LIMIT 1)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = (SELECT MAX(q.moment) FROM connector.v_passage q WHERE q.client = c.code)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = (SELECT MAX(z.m) FROM (SELECT moment AS m FROM connector.v_passage) z)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = (SELECT MAX(moment) FROM connector.v_passage UNION SELECT MAX(jour) FROM connector.v_commande)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = (SELECT MAX(jour) FROM connector.v_commande) + 2 * INTERVAL '1 day'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = (SELECT MAX(lu) AT TIME ZONE 'Europe/Paris' FROM connector.v_scan)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = COALESCE((SELECT MAX(moment) FROM connector.v_passage), '2026-03-29')",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = GREATEST('2026-03-29 02:30'::timestamp, (SELECT MAX(jour) FROM connector.v_commande))",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = (CASE WHEN c.nom = 'x' THEN '2026-03-29 02:30'::timestamp ELSE NULL END)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = (SELECT LAG(moment) OVER (ORDER BY moment) FROM connector.v_passage LIMIT 1)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = CAST('2026-03-29 02:30' AS timestamp without time zone)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = TIMESTAMP '2026-03-29 02:30' - INTERVAL '1 hour'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = CURRENT_DATE - 1",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = (SELECT MAX(moment)::timestamp without time zone FROM connector.v_passage)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = DATE_TRUNC('hour', LOCALTIMESTAMP)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_pesee p ON p.client = c.code WHERE p.poids = (SELECT MAX(poids) FROM connector.v_pesee)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_pesee p ON p.client = c.code WHERE p.poids = (SELECT SUM(poids) / COUNT(*) FROM connector.v_pesee)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_pesee p ON p.client = c.code WHERE p.poids = (SELECT ROUND(AVG(poids), 2)::numeric(12, 2) FROM connector.v_pesee)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_pesee p ON p.client = c.code WHERE p.poids = -1 + 2 * 3",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_pesee p ON p.client = c.code WHERE p.poids = ABS(-12)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_pesee p ON p.client = c.code WHERE p.poids = LENGTH(c.nom)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_pesee p ON p.client = c.code WHERE p.poids = EXTRACT(YEAR FROM CURRENT_DATE)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_pesee p ON p.client = c.code WHERE p.poids = 12",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_scan s ON s.client = c.code WHERE s.lu = (SELECT MAX(moment) FROM connector.v_passage)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_scan s ON s.client = c.code WHERE s.lu = (SELECT MAX(lu) FROM connector.v_scan)",
        "WITH x AS (SELECT client, UPPER(statut) AS k, COUNT(*) AS t FROM connector.v_commande GROUP BY 1, 2) SELECT SUM(a.t) FROM x a LEFT JOIN x b ON b.client = a.client AND b.k = a.k",
        "WITH x AS (SELECT client, COALESCE(statut, 'X') || '-' || client AS k, COUNT(*) AS t FROM connector.v_commande GROUP BY 1, 2) SELECT SUM(a.t) FROM x a LEFT JOIN x b ON b.client = a.client AND b.k = a.k",
        "WITH x AS (SELECT client, CASE WHEN statut = 'A' THEN 'oui' ELSE 'non' END AS k, COUNT(*) AS t FROM connector.v_commande GROUP BY 1, 2) SELECT SUM(a.t) FROM x a LEFT JOIN x b ON b.client = a.client AND b.k = a.k",
        "WITH x AS (SELECT client, statut = 'A' AS k, COUNT(*) AS t FROM connector.v_commande GROUP BY 1, 2) SELECT SUM(a.t) FROM x a LEFT JOIN x b ON b.client = a.client AND b.k = a.k",
        "WITH x AS (SELECT client, EXTRACT(YEAR FROM jour) AS k, COUNT(*) AS t FROM connector.v_commande GROUP BY 1, 2) SELECT SUM(a.t) FROM x a LEFT JOIN x b ON b.client = a.client AND b.k = a.k",
        "WITH x AS (SELECT client, jour - DATE '2026-01-01' AS k, COUNT(*) AS t FROM connector.v_commande GROUP BY 1, 2) SELECT SUM(a.t) FROM x a LEFT JOIN x b ON b.client = a.client AND b.k = a.k",
        "WITH x AS (SELECT client, ROUND(mesure) AS k, COUNT(*) AS t FROM connector.v_pesee GROUP BY 1, 2) SELECT SUM(a.t) FROM x a LEFT JOIN x b ON b.client = a.client AND b.k = a.k",
        "WITH x AS (SELECT client, poids % 10 AS k, COUNT(*) AS t FROM connector.v_pesee GROUP BY 1, 2) SELECT SUM(a.t) FROM x a LEFT JOIN x b ON b.client = a.client AND b.k = a.k",
        "WITH x AS (SELECT client, moment - INTERVAL '1 hour' AS k, COUNT(*) AS t FROM connector.v_passage GROUP BY 1, 2) SELECT SUM(a.t) FROM x a LEFT JOIN x b ON b.client = a.client AND b.k = a.k",
        "WITH x AS (SELECT client, LEFT(statut, 2) AS k, COUNT(*) AS t FROM connector.v_commande GROUP BY 1, 2) SELECT SUM(a.t) FROM x a LEFT JOIN x b ON b.client = a.client AND b.k = a.k",
        "WITH x AS (SELECT client, moment, ROW_NUMBER() OVER (PARTITION BY client ORDER BY moment) AS n, 1 AS t FROM connector.v_passage) SELECT SUM(a.t) FROM x a LEFT JOIN x b ON b.client = a.client AND b.n + 1 = a.n",
        "WITH x AS (SELECT client, EXTRACT(YEAR FROM jour) AS k, COUNT(*) AS t FROM connector.v_commande GROUP BY 1, 2) SELECT SUM(a.t) FROM x a LEFT JOIN x b ON b.client = a.client AND b.k + 1 = a.k",
        "WITH f AS (SELECT client, SUM(a.ca) AS t FROM connector.metric_ca a JOIN connector.metric_open b USING (client) GROUP BY client), g AS (SELECT client, SUM(a.ca) AS u FROM connector.metric_ca a JOIN connector.metric_open b USING (client) GROUP BY client) SELECT SUM(f.t), SUM(g.u) FROM f JOIN g ON g.client = f.client",
        "WITH x AS (SELECT client, A_FUNCTION_NOBODY_TOLD_OF(statut) AS k, COUNT(*) AS t FROM connector.v_commande GROUP BY 1, 2) SELECT SUM(a.t) FROM x a LEFT JOIN x b ON b.client = a.client AND b.k = a.k",
        "WITH x AS (SELECT client, statut ~ '^A' AS k, COUNT(*) AS t FROM connector.v_commande GROUP BY 1, 2) SELECT SUM(a.t) FROM x a LEFT JOIN x b ON b.client = a.client AND b.k = a.k",
        "WITH x AS (SELECT client, statut COLLATE \"C\" AS k, COUNT(*) AS t FROM connector.v_commande GROUP BY 1, 2) SELECT SUM(a.t) FROM x a LEFT JOIN x b ON b.client = a.client AND b.k = a.k",
        "WITH x AS (SELECT client, (REGEXP_MATCH(statut, 'A'))[1] AS k, COUNT(*) AS t FROM connector.v_commande GROUP BY 1, 2) SELECT SUM(a.t) FROM x a LEFT JOIN x b ON b.client = a.client AND b.k = a.k",
        "WITH x AS (SELECT client, jour - '2026-01-01' AS k, COUNT(*) AS t FROM connector.v_commande GROUP BY 1, 2) SELECT SUM(a.t) FROM x a LEFT JOIN x b ON b.client = a.client AND b.k = a.k",
        "WITH x AS (SELECT client, '2026-12-31' - jour AS k, COUNT(*) AS t FROM connector.v_commande GROUP BY 1, 2) SELECT SUM(a.t) FROM x a LEFT JOIN x b ON b.client = a.client AND b.k = a.k",
        "WITH x AS (SELECT client, DIV(poids, 100) AS k, COUNT(*) AS t FROM connector.v_pesee GROUP BY 1, 2) SELECT SUM(a.t) FROM x a LEFT JOIN x b ON b.client = a.client AND b.k = a.k",
        "WITH x AS (SELECT client, SQRT(poids) AS k, COUNT(*) AS t FROM connector.v_pesee GROUP BY 1, 2) SELECT SUM(a.t) FROM x a LEFT JOIN x b ON b.client = a.client AND b.k = a.k",
        "WITH x AS (SELECT client, poids * 1e3 AS k, COUNT(*) AS t FROM connector.v_pesee GROUP BY 1, 2) SELECT SUM(a.t) FROM x a LEFT JOIN x b ON b.client = a.client AND b.k = a.k",
        "WITH x AS (SELECT client, poids * 1.5e-3 AS k, COUNT(*) AS t FROM connector.v_pesee GROUP BY 1, 2) SELECT SUM(a.t) FROM x a LEFT JOIN x b ON b.client = a.client AND b.k = a.k",
        "WITH x AS (SELECT client, WIDTH_BUCKET(poids, 0, 100, 4) AS k, COUNT(*) AS t FROM connector.v_pesee GROUP BY 1, 2) SELECT SUM(a.t) FROM x a LEFT JOIN x b ON b.client = a.client AND b.k = a.k",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = DATE '2026-03-29' + TIME '01:30'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = DATE '2026-03-29'::timestamp",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = TIMESTAMP '2026-03-29 01:00'::date",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = (SELECT MAX(jour + TIME '01:30') FROM connector.v_commande)",
        "WITH d(m) AS (SELECT MAX(moment) FROM connector.v_passage) SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = (SELECT m FROM d)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = (SELECT MAX(d.m) FROM (SELECT moment FROM connector.v_passage) AS d(m))",
        "WITH d(k) AS (SELECT DISTINCT client FROM connector.v_commande) SELECT SUM(c.encours) FROM connector.v_client c JOIN d ON d.k = c.code",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_pesee p ON p.client = c.code WHERE p.poids = 1e3",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_pesee p ON p.client = c.code WHERE p.poids = .5",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_pesee p ON p.client = c.code WHERE p.poids = 1.5E+3",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_pesee p ON p.client = c.code WHERE p.poids = -.5",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_pesee p ON p.client = c.code WHERE p.poids = 12 * -1",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = (SELECT PERCENTILE_DISC(0.5) WITHIN GROUP (ORDER BY moment DESC) FROM connector.v_passage)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code JOIN connector.metric_day d ON d.client = c.code AND d.day = '2026-03-29' WHERE p.moment = (SELECT GREATEST(MAX(q.moment), d.day) FROM connector.v_passage q)",
        "SELECT SUM(x.t) FROM (SELECT (SELECT SUM(l.cout) FROM connector.v_livraison l JOIN connector.v_pesee q ON q.client = l.client AND q.poids = p.poids) AS t FROM connector.v_pesee p) x",
        "SELECT SUM(y.t) FROM connector.v_passage p JOIN LATERAL (SELECT SUM(l.cout) AS t FROM connector.v_livraison l JOIN connector.v_passage q ON q.client = l.client AND q.moment = p.moment WHERE q.client = p.client) y ON TRUE",
        "SELECT p.client, (SELECT SUM(l.cout) FROM connector.v_livraison l JOIN (SELECT DISTINCT client FROM connector.v_passage WHERE moment = p.moment) q ON q.client = l.client) FROM connector.v_passage p",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_colis o ON o.client = c.code WHERE o.ref = 'C1'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_colis o ON o.client = c.code WHERE o.ref = c.nom AND o.ref::text = UPPER('c1')",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_colis o ON o.client = c.code WHERE o.ref = (SELECT MAX(ref) FROM connector.v_colis)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_pesee p ON p.client = c.code WHERE p.poids = ROUND(9223372036854775808)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = (SELECT a.v FROM (SELECT client IS DISTINCT FROM 'x' AS b, moment AS v FROM connector.v_passage) a LIMIT 1)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code WHERE p.moment = (SELECT TIMESTAMP '2026-03-29 01:30' WHERE 1 = 1)"})
    void aValueOfATypeThatKeepsTheColumnsApartProvesOne(String sql) {
        assertThat(check(sql)).as(sql).isEmpty();
    }

    /** A LATERAL subquery is tied to the table before it by what it says inside. */
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN LATERAL (SELECT o.numero FROM connector.v_commande o WHERE o.client = c.code) s ON TRUE",
        "SELECT SUM(c.encours) FROM connector.v_client c LEFT JOIN LATERAL (SELECT o.numero FROM connector.v_commande o WHERE o.client = c.code) s ON TRUE",
        "SELECT SUM(c.encours) FROM connector.v_client c CROSS JOIN LATERAL (SELECT client, statut FROM connector.v_commande WHERE client = c.code GROUP BY client, statut) s",
        "SELECT SUM(c.encours) FROM connector.v_client c , LATERAL (SELECT o.numero FROM connector.v_commande o WHERE o.client = c.code) s WHERE s.numero > '1'"})
    void aLateralSubqueryOfSeveralRowsIsRefused(String sql) {
        assertThat(check(sql)).as(sql).isPresent();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN LATERAL (SELECT o.numero FROM connector.v_commande o WHERE o.client = c.code LIMIT 1) s ON TRUE",
        "SELECT SUM(c.encours) FROM connector.v_client c LEFT JOIN LATERAL (SELECT SUM(o.montant) AS t FROM connector.v_commande o WHERE o.client = c.code) s ON TRUE",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN LATERAL (SELECT o.client, COUNT(*) AS n FROM connector.v_commande o WHERE o.client = c.code GROUP BY o.client) s ON TRUE",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN LATERAL (SELECT DISTINCT o.client FROM connector.v_commande o WHERE o.client = c.code) s ON s.client = c.code",
        "SELECT SUM(o.montant) FROM connector.v_commande o JOIN LATERAL (SELECT c.nom FROM connector.v_client c WHERE c.code = o.client) s ON TRUE"})
    void aLateralSubqueryOfOneRowIsNot(String sql) {
        assertThat(check(sql)).as(sql).isEmpty();
    }

    /** #2958: no total unless each added row is shown to meet one row at most; a column nobody declared as a key shows nothing. */
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT SUM(o.montant) FROM connector.v_commande o JOIN connector.v_client c ON c.siret = o.client",
        "SELECT SUM(o.total) FROM connector.t_commandes o JOIN connector.t_clients c ON c.code = o.client",
        "SELECT SUM(o.montant) FROM connector.v_commande o JOIN connector.t_clients c ON c.code = o.client",
        "SELECT SUM(c.encours) FROM connector.v_client c, connector.v_article a WHERE TRIM(a.ref) = 'X'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN generate_series(1, 5) g ON c.encours > g",
        "SELECT SUM(c.encours) FROM connector.v_client c CROSS JOIN connector.v_article a WHERE prix = 3",
        "SELECT SUM(c.encours) FROM connector.v_client c CROSS JOIN connector.t_clients p",
        "SELECT SUM(o.montant) FROM connector.v_commande o JOIN connector.v_paiement p ON p.client = o.client",
        "SELECT SUM(o.montant) FROM connector.v_commande o LEFT JOIN connector.v_paiement p ON p.client = o.client",
        "SELECT AVG(o.montant) FROM connector.v_commande o JOIN connector.v_paiement p USING (client)",
        "SELECT SUM(o.montant) FROM connector.v_commande o JOIN (SELECT client, recu FROM connector.v_paiement) p ON p.client = o.client",
        "SELECT SUM(o.montant) FROM connector.v_commande o JOIN (SELECT client, recu, COUNT(*) AS n FROM connector.v_paiement GROUP BY client, recu) p ON p.client = o.client",
        "SELECT SUM(o.montant) FROM connector.v_commande o JOIN connector.metric_ca m ON m.client = o.client",
        "SELECT SUM(o.montant) FROM connector.v_commande o JOIN connector.metric_day m ON o.jour >= m.day",
        "SELECT SUM(o.montant + p.recu) FROM connector.v_commande o JOIN connector.v_paiement p ON p.client = o.client",
        "SELECT SUM(l.qte - c.encours) FROM connector.v_ligne l JOIN connector.v_commande o ON o.numero = l.commande JOIN connector.v_client c ON c.code = o.client",
        "SELECT SUM(o.montant) FROM connector.v_commande o JOIN a.table_of_no_card x ON x.numero = o.numero",
        "SELECT SUM(c.encours) FROM connector.v_client c LEFT JOIN (connector.v_commande o JOIN connector.v_ligne l ON l.commande = o.numero) ON o.client = c.code",
        "SELECT SUM(m.grand_total) FROM connector.metric_all m NATURAL JOIN (SELECT client FROM connector.v_commande) o",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code AND (o.numero = '1' OR o.numero = '2')"})
    void aJoinThatMayRepeatTheAddedRowIsRefused(String sql) {
        assertThat(check(sql)).as(sql).isPresent();
    }

    /** #2958 seventh review. */
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT SUM(x.encours) FROM connector.v_commande o JOIN LATERAL (SELECT code, encours FROM connector.v_client WHERE code = o.client) x ON x.code = o.client",
        "SELECT SUM(x.encours) FROM connector.v_commande o JOIN LATERAL (SELECT c.encours FROM connector.v_client c WHERE c.code = o.client) x ON TRUE",
        "SELECT SUM(x.t) FROM connector.v_paiement p JOIN LATERAL (SELECT client, SUM(montant) AS t FROM connector.v_commande GROUP BY client) x ON x.client = p.client",
        "SELECT SUM(x.t) FROM connector.v_paiement p JOIN LATERAL (SELECT SUM(o.montant) AS t FROM connector.v_commande o WHERE o.client = p.client) x ON TRUE",
        "SELECT SUM(y.t) FROM connector.v_passage p JOIN LATERAL (SELECT SUM(l.cout) AS t FROM connector.v_livraison l JOIN connector.v_passage q ON q.client = l.client AND q.moment = p.moment) y ON TRUE",
        "SELECT SUM(x.t) FROM connector.v_client c LEFT JOIN LATERAL (SELECT o.montant AS t FROM connector.v_commande o LEFT JOIN connector.v_article a ON a.ref = c.code) x ON TRUE",
        "WITH k AS (SELECT code, encours FROM connector.v_client) SELECT SUM(z.du) FROM connector.v_commande o JOIN k AS z(client, du) ON z.client = o.client",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code NATURAL JOIN (SELECT 1 AS un) k",
        "SELECT SUM(x.encours) FROM (connector.v_client c JOIN connector.v_commande o ON o.client = c.code) AS x",
        "SELECT SUM(c.encours) FROM connector.v_client c NATURAL JOIN connector.v_commande o",
        "SELECT SUM(c.encours) FROM connector.v_client c CROSS JOIN jsonb_each('{\"a\":1,\"b\":2}'::jsonb) AS e(k, v)",
        "SELECT SUM(c.encours) FROM connector.v_client c CROSS JOIN connector.v_article AS a(r, p)",
        "SELECT SUM(c.encours) FROM connector.v_client c CROSS JOIN ROWS FROM (generate_series(1, 2)) AS g(n)",
        "SELECT SUM(c.encours) FROM connector.v_client c CROSS JOIN connector.v_article a WHERE a.ref IN ('R1', 'R2')",
        "SELECT SUM(c.encours) FROM connector.v_client c CROSS JOIN jsonb_each_text('{}'::jsonb) e WHERE value <> 'z'",
        "SELECT SUM(c.encours) FROM connector.v_client c CROSS JOIN ((VALUES (1), (2))) v",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code CROSS JOIN ((VALUES (1))) v",
        "SELECT SUM(l.cout) FROM connector.v_livraison l JOIN generate_series(1, 5, 0.5) g ON l.id = g::integer",
        "SELECT SUM(o.montant) FROM connector.v_commande o JOIN generate_series(DATE '2026-10-20'::timestamptz, DATE '2026-10-30'::timestamptz, INTERVAL '1 day', 'UTC') d ON o.jour = d::date",
        "SELECT SUM(o.montant) FROM connector.v_commande o JOIN generate_series(TIMESTAMP '2026-01-01 12:00', TIMESTAMP '2026-03-01', INTERVAL '12 hours') d ON o.jour = d::date",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN unnest(ARRAY['C1', 'C1']) AS u(code) ON u.code = c.code",
        "SELECT SUM(l.cout) FROM connector.v_livraison l JOIN (VALUES ('1'::integer), ('01'::integer)) v(id) ON v.id = l.id",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_livraison l ON l.client = c.code AND l.id = (SELECT MAX(z.id) FROM connector.v_livraison z WHERE z.client = c.code AND random() > 0.5)",
        "SELECT a.prix, SUM(c.encours) FROM connector.v_client c CROSS JOIN connector.v_article a GROUP BY 1"})
    void aTotalOfRowsMetAgainIsRefusedHoweverItIsWritten(String sql) {
        assertThat(check(sql)).as(sql).isPresent();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT SUM(x.t) FROM connector.v_client c LEFT JOIN LATERAL (SELECT SUM(o.montant) AS t FROM connector.v_commande o WHERE o.client = c.code) x ON TRUE",
        "SELECT SUM(x.montant) FROM connector.v_client c JOIN LATERAL (SELECT montant FROM connector.v_commande WHERE client = c.code ORDER BY jour DESC LIMIT 3) x ON TRUE",
        "SELECT SUM(o.montant) FROM connector.v_commande o JOIN generate_series(TIMESTAMP '2026-01-01', TIMESTAMP '2026-03-01', INTERVAL '1 day') d ON o.jour = d::date",
        "SELECT SUM(o.montant) FROM connector.v_commande o JOIN generate_series(DATE '2026-03-01', DATE '2026-01-01', INTERVAL '-1 day') d ON o.jour = d::date",
        "SELECT SUM(o.montant) FROM connector.v_commande o JOIN generate_series(DATE '2026-01-01', DATE '2026-03-01', INTERVAL '1' DAY) d ON o.jour = d::date",
        "SELECT to_char(m, 'YYYY-MM'), SUM(o.montant) FROM generate_series(DATE '2026-01-01', DATE '2026-12-01', INTERVAL '1 month') m LEFT JOIN connector.v_commande o ON to_char(o.jour, 'YYYY-MM') = to_char(m, 'YYYY-MM') GROUP BY 1",
        "SELECT a.ref, SUM(c.encours) FROM connector.v_client c CROSS JOIN connector.v_article a GROUP BY 1",
        "SELECT g.n AS annee, SUM(c.encours) FROM connector.v_client c CROSS JOIN generate_series(1, 3) g(n) GROUP BY annee",
        "SELECT o.numero AS n, SUM(c.encours) FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code GROUP BY n",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_visite v ON v.client = c.code AND v.date = DATE '2026-01-05' JOIN connector.v_meteo m ON m.date = v.date",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_visite v ON v.client = c.code AND v.date = date('2026-01-05') JOIN connector.v_meteo m ON m.date = v.date",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN unnest(ARRAY['C1', 'C2']) AS u(code) ON u.code = c.code",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (VALUES ('C1'::text), ('C2'::text)) v(code) ON v.code = c.code",
        "SELECT SUM(c.encours) FROM connector.v_client c CROSS JOIN LATERAL to_jsonb(c.nom) AS j",
        "SELECT SUM(c.encours) FROM connector.v_client c CROSS JOIN LATERAL string_to_array(c.nom, ',') a",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN LATERAL jsonb_array_length(to_jsonb(c.nom)) n ON TRUE",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_livraison l ON l.client = c.code AND l.id = (SELECT id FROM connector.v_livraison ORDER BY random() LIMIT 1)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_livraison l ON l.client = c.code AND l.id = (SELECT floor(random() * 20)::integer)"})
    void aTotalOfRowsMetOnceRunsHoweverItIsWritten(String sql) {
        assertThat(check(sql)).as(sql).isEmpty();
    }

    /** The figure itself is what is counted again, wherever the join is written and whatever wraps it. */
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT SUM(CASE WHEN o.statut = 'X' THEN c.encours - o.montant ELSE 0 END) FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code",
        "SELECT SUM(CAST(c.encours - o.montant AS numeric)) FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code",
        "SELECT SUM(-(c.encours - o.montant)) FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code",
        "SELECT SUM(CASE WHEN o.statut = 'X' THEN c.encours ELSE o.montant END) FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code",
        "SELECT SUM(COALESCE(o.montant, c.encours)) FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code",
        "SELECT SUM(CASE o.statut WHEN 'X' THEN c.encours ELSE 0 END) FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code",
        "SELECT SUM(c.encours * (o.statut = 'X')::int) FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code",
        "WITH enc AS (SELECT c.code, c.encours FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code WHERE o.statut = 'EN_COURS') SELECT SUM(encours) FROM enc",
        "SELECT SUM(x.e) FROM (SELECT c.encours * 2 AS e FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code) x",
        "SELECT SUM(x.e) FROM (SELECT y.e FROM (SELECT c.encours AS e, o.numero FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code) y) x",
        "SELECT SUM(x.encours) FROM (SELECT DISTINCT c.code, c.encours, o.statut FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code) x",
        "SELECT SUM(x.encours) FROM (SELECT c.encours FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code UNION ALL SELECT 1) x",
        "SELECT SUM(x.encours) FROM (SELECT * FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code) x",
        "WITH e(v) AS (SELECT c.encours FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code) SELECT AVG(v) FROM e",
        "SELECT SUM((SELECT c.encours FROM connector.v_client c WHERE c.code = o.client)) FROM connector.v_commande o",
        "SELECT SUM(1 + (SELECT c.encours FROM connector.v_client c WHERE c.code = o.client)) FROM connector.v_commande o",
        "SELECT SUM(rows) FROM (SELECT * FROM connector.t_unknown) x JOIN connector.v_commande o ON o.client = x.client",
        "SELECT SUM(plafond_brut) FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code",
        "SELECT SUM(o.montant) FROM connector.v_commande o JOIN connector.metric_ca m ON m.client = o.client AND m.month BETWEEN '2026-03-01' AND '2026-04-01'",
        "SELECT SUM(l.qte) FROM connector.v_ligne l JOIN connector.v_stock s ON s.article = l.article WHERE s.depot IN ('D1', 'D2')",
        "SELECT SUM(l.qte) FROM connector.v_ligne l JOIN connector.v_stock s ON s.article = l.article WHERE s.depot NOT IN ('D1')",
        "SELECT SUM(l.qte) FROM connector.v_ligne l JOIN connector.v_stock s ON s.article = l.article WHERE s.depot IN (SELECT ref FROM connector.v_article)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.metric_old m ON m.client = c.code",
        "SELECT SUM(c.encours - o.montant) FROM (SELECT code, encours FROM connector.v_client WHERE code = 'C1') c JOIN connector.v_commande o ON o.client = c.code",
        "SELECT SUM((SELECT encours FROM connector.v_client WHERE code = 'C1') - o.montant) FROM connector.v_commande o",
        "SELECT SUM(t.total - p.recu) FROM (SELECT SUM(montant) AS total FROM connector.v_commande) t CROSS JOIN connector.v_paiement p",
        "SELECT SUM(GREATEST(c.encours - o.montant, 0)) FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code",
        "SELECT SUM(CEIL(c.encours - o.montant)) FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code",
        "SELECT SUM(NULLIF(c.encours - o.montant, 0)) FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code",
        "SELECT SUM((s.fin - s.debut) - (p.fin - p.debut)) FROM connector.v_poste s JOIN connector.v_pause p ON p.poste = s.id",
        "SELECT SUM(l.qte) FROM connector.v_ligne l JOIN connector.v_stock s ON s.article = l.article WHERE s.depot IN ((SELECT ref FROM connector.v_article) UNION (SELECT depot FROM connector.v_stock))",
        "SELECT SUM(l.qte) FROM connector.v_ligne l JOIN connector.v_stock s ON s.article = l.article WHERE s.depot IN ((SELECT depot FROM connector.v_stock))",
        "SELECT SUM(l.qte) FROM connector.v_ligne l JOIN connector.v_stock s ON s.article = l.article WHERE s.depot IN (TABLE connector.v_article)",
        "SELECT SUM(x.encours) FROM (SELECT * FROM connector.v_client UNION ALL SELECT c.code, c.nom, c.encours, c.siret FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code) x",
        "SELECT SUM(x.encours) FROM (SELECT * FROM connector.v_client UNION ALL SELECT c.code, c.nom, c.encours + 1, c.siret FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code) x",
        "SELECT SUM((SELECT MAX(prix) FROM connector.v_article) * c.encours) FROM connector.v_client c LEFT JOIN (connector.v_commande o JOIN connector.v_ligne l ON l.commande = o.numero) ON o.client = c.code",
        "WITH j AS (SELECT c.code, c.encours, o.numero, o.statut FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code), d AS (SELECT DISTINCT code, encours, statut FROM j) SELECT SUM(encours) FROM d",
        "WITH j AS (SELECT c.code, c.encours, o.numero, o.statut FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code), d AS (SELECT code, encours FROM j) SELECT SUM(encours) FROM d",
        "WITH j AS (SELECT c.code, c.encours, o.numero, o.statut FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code), b AS (SELECT statut, encours FROM j) SELECT statut, SUM(encours) FROM b GROUP BY statut",
        "SELECT SUM((SELECT SUM(l.cout) FROM connector.v_livraison l WHERE l.id > o.numero)) FROM connector.v_commande o",
        "SELECT SUM(x.encours) FROM (SELECT encours, unnest(ARRAY[1, 2]) AS n FROM connector.v_client) x",
        "SELECT SUM(x.m) FROM (SELECT c.encours * l.qte AS m FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code JOIN connector.v_ligne l ON l.commande = o.numero JOIN connector.v_stock s ON s.article = l.article) x",
        "SELECT SUM(o.montant) FROM connector.v_commande o JOIN connector.v_paiement p ON p.client = o.client WHERE o.jour <= '+999999999-12-31'",
        "SELECT SUM(o.montant) FROM connector.v_commande o JOIN connector.v_paiement p ON p.client = o.client WHERE o.jour < '+999999999-12-31'::date + INTERVAL '1 year'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client, SUBSTRING(statut FROM 1 FOR 2) AS dep, SUM(montant) AS ca FROM connector.v_commande GROUP BY client, SUBSTRING(statut FROM 1 FOR 2)) o ON o.client = c.code",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client, COALESCE(zone, 'inconnue') AS z FROM connector.v_tournee GROUP BY client, COALESCE(zone, 'inconnue')) o ON o.client = c.code",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT DISTINCT client, UPPER(zone) FROM connector.v_tournee) o ON o.client = c.code",
        "SELECT SUM(x.n) FROM (SELECT o.numero, (SELECT COUNT(*) FROM connector.v_paiement p WHERE p.client = o.client) AS n FROM connector.v_commande o) x",
        "SELECT SUM((SELECT COUNT(*) FROM connector.v_paiement p WHERE p.client = o.client)) FROM connector.v_commande o",
        "SELECT SUM((SELECT COUNT(*) FROM connector.v_livraison l WHERE l.id > o.numero)) FROM connector.v_commande o",
        "SELECT SUM((SELECT COUNT(*) FROM connector.v_ligne l WHERE l.commande = o.numero OR l.rang = o.numero)) FROM connector.v_commande o",
        "WITH j AS (SELECT o.numero, o.montant - c.encours AS reste, l.article FROM connector.v_commande o JOIN connector.v_client c ON c.code = o.client JOIN connector.v_ligne l ON l.commande = o.numero), d AS (SELECT DISTINCT numero, reste FROM j) SELECT SUM(reste) FROM d"})
    void aFigureCountedAgainIsRefusedWhereverTheJoinIs(String sql) {
        assertThat(check(sql)).as(sql).isPresent();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT AVG(l.jour - o.jour) FROM connector.v_livraison2 l JOIN connector.v_commande o ON o.numero = l.commande",
        "SELECT SUM(l.jour - o.jour) FROM connector.v_livraison2 l JOIN connector.v_commande o ON o.numero = l.commande",
        "SELECT SUM(ABS(o.montant - m.moy)) FROM connector.v_commande o JOIN (SELECT client, AVG(montant) AS moy FROM connector.v_commande GROUP BY client) m ON m.client = o.client",
        "SELECT SUM(POWER(o.montant - m.moy, 2)) FROM connector.v_commande o CROSS JOIN (SELECT AVG(montant) AS moy FROM connector.v_commande) m",
        "SELECT AVG(o.montant - m.moy) FROM connector.v_commande o CROSS JOIN (SELECT AVG(montant) AS moy FROM connector.v_commande) m",
        "SELECT SUM(o.montant - m.moy) FROM connector.v_commande o CROSS JOIN (SELECT AVG(montant) AS moy FROM connector.v_commande) m",
        "SELECT SUM(l.qte * (l.rang - a.prix)) FROM connector.v_ligne l JOIN connector.v_article a ON a.ref = l.article",
        "SELECT SUM(l.qte * CASE WHEN l.rang = '1' THEN a.prix ELSE 0 END) FROM connector.v_ligne l JOIN connector.v_article a ON a.ref = l.article",
        "SELECT SUM(CASE WHEN o.statut = 'X' THEN 1 ELSE 0 END) FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code",
        "SELECT SUM((o.statut = 'X')::int) FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code",
        "SELECT SUM(CASE o.statut WHEN 'X' THEN 1 ELSE 0 END) FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code",
        "SELECT SUM(x.encours) FROM (SELECT DISTINCT c.code, c.encours FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code) x",
        "SELECT SUM(x.encours) FROM (SELECT c.code, c.encours FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code GROUP BY c.code, c.encours) x",
        "WITH enc AS (SELECT c.code, MAX(c.encours) AS encours FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code GROUP BY c.code) SELECT SUM(encours) FROM enc",
        "SELECT SUM(x.montant) FROM (SELECT o.montant, c.nom FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code) x",
        "SELECT SUM(x.m) FROM (SELECT l.qte * a.prix AS m FROM connector.v_ligne l JOIN connector.v_article a ON a.ref = l.article) x",
        "SELECT SUM(x.n) FROM (SELECT c.code, COUNT(*) AS n FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code GROUP BY c.code) x",
        "SELECT SUM(encours) FROM (SELECT encours FROM connector.v_client UNION ALL SELECT recu FROM connector.v_paiement) x",
        "SELECT SUM(x.encours) FROM (SELECT c.encours, o.numero FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code) x WHERE x.numero = '1'",
        "SELECT SUM((SELECT COUNT(*) FROM connector.v_ligne l WHERE l.commande = o.numero)) FROM connector.v_commande o",
        "SELECT SUM(l.qte * (SELECT MAX(a.prix) FROM connector.v_article a WHERE a.ref = l.article)) FROM connector.v_ligne l",
        "SELECT SUM(o.montant - (SELECT AVG(montant) FROM connector.v_commande)) FROM connector.v_commande o",
        "SELECT SUM(l.qte) FROM connector.v_ligne l JOIN connector.v_stock s ON s.article = l.article WHERE s.depot IN ('D1')",
        "SELECT SUM(l.qte) FROM connector.v_ligne l JOIN connector.v_stock s ON s.article = l.article WHERE s.depot = ANY (ARRAY['D1'])",
        "SELECT SUM(l.qte) FROM connector.v_ligne l JOIN connector.v_stock s ON (s.article, s.depot) = (l.article, 'D1')",
        "SELECT SUM(o.montant) FROM connector.v_commande o JOIN connector.metric_ca m ON m.client = o.client AND m.month BETWEEN '2026-03-01' AND '2026-03-31'",
        "SELECT SUM(o.montant) FROM connector.v_commande o JOIN connector.metric_ca m ON m.client = o.client AND m.month >= '2026-03-01' AND m.month <= '2026-03-31'",
        "SELECT SUM(o.montant) FROM connector.v_commande o JOIN connector.metric_ca m ON m.client = o.client AND m.month >= DATE '2026-03-01' AND m.month < DATE '2026-03-01' + INTERVAL '1 month'",
        "SELECT SUM(o.montant) FROM connector.v_commande o NATURAL JOIN (SELECT client, SUM(recu) AS recu FROM connector.v_paiement GROUP BY client) p",
        "WITH x AS (SELECT l.qte, a.prix FROM connector.v_ligne l JOIN connector.v_article a ON a.ref = l.article) SELECT SUM(qte * prix) FROM x",
        "WITH x AS (SELECT l.*, a.prix FROM connector.v_ligne l JOIN connector.v_article a ON a.ref = l.article) SELECT commande, SUM(qte * prix) FROM x GROUP BY commande",
        "WITH x AS (SELECT l.jour AS livre, o.jour AS commande FROM connector.v_livraison2 l JOIN connector.v_commande o ON o.numero = l.commande) SELECT AVG(livre - commande) FROM x",
        "WITH j AS (SELECT c.code, c.encours, o.numero, o.statut FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code), d AS (SELECT DISTINCT code, encours FROM j) SELECT SUM(encours) FROM d",
        "WITH j AS (SELECT c.code, c.encours, o.numero, o.statut FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code), d AS (SELECT code, encours FROM j GROUP BY code, encours) SELECT SUM(encours) FROM d",
        "WITH j AS (SELECT c.code, c.encours, o.numero, o.statut FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code), d AS (SELECT DISTINCT ON (code) code, encours FROM j) SELECT SUM(encours) FROM d",
        "WITH j AS (SELECT c.code, c.encours, o.numero, o.statut FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code), d AS (SELECT code, encours, ROW_NUMBER() OVER (PARTITION BY code ORDER BY numero) AS rn FROM j) SELECT SUM(encours) FROM d WHERE rn = 1",
        "WITH j AS (SELECT c.code, c.encours, o.numero, o.statut FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code), b AS (SELECT numero, encours FROM j) SELECT numero, SUM(encours) FROM b GROUP BY numero",
        "WITH j AS (SELECT c.code, c.encours, o.numero, o.statut FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code), d AS (SELECT DISTINCT code, encours FROM j), e AS (SELECT encours FROM d) SELECT SUM(encours) FROM e",
        "SELECT SUM(x.encours) FROM (SELECT DISTINCT o.client, c.encours FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code) x",
        "SELECT SUM(x.encours) FROM (SELECT o.client, c.encours FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code GROUP BY o.client, c.encours) x",
        "SELECT SUM(x.encours) FROM (SELECT c.encours, ROW_NUMBER() OVER (PARTITION BY o.client ORDER BY o.numero) AS rn FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code) x WHERE x.rn = 1",
        "SELECT SUM(x.n) FROM (SELECT unnest(ARRAY[c.encours, 2]) AS n FROM connector.v_client c) x",
        "SELECT SUM(x.v) FROM (SELECT (jsonb_array_elements(nom::jsonb)->>'prix')::numeric AS v FROM connector.v_client) x",
        "SELECT AVG(x.m) FROM (SELECT o.statut, PERCENTILE_CONT(0.5) WITHIN GROUP (ORDER BY o.montant) AS m FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code GROUP BY o.statut) x",
        "SELECT SUM(CAST(SUBSTRING(l.article FROM 2 FOR 3) AS integer)) FROM connector.v_ligne l JOIN connector.v_article a ON a.ref = l.article",
        "SELECT SUM(x.montant) FROM (SELECT numero, montant, EXTRACT(YEAR FROM jour) AS annee FROM connector.v_commande GROUP BY numero, montant, EXTRACT(YEAR FROM jour)) x",
        "SELECT SUM(x.n) FROM (SELECT client, moment, 1 AS n, DATE_TRUNC('month', moment AT TIME ZONE 'Europe/Paris') AS m FROM connector.v_passage GROUP BY client, moment, DATE_TRUNC('month', moment AT TIME ZONE 'Europe/Paris')) x",
        "SELECT SUM(x.encours) FROM (SELECT * FROM connector.v_client UNION ALL SELECT code, nom, encours, siret FROM connector.v_client) x",
        "SELECT SUM(x.montant) FROM (SELECT * FROM connector.v_commande UNION ALL SELECT o.numero, o.client, o.statut, o.montant, c.encours FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code) x",
        "WITH j AS (SELECT o.numero, o.montant - o.numero::numeric AS reste, l.article FROM connector.v_commande o JOIN connector.v_ligne l ON l.commande = o.numero), d AS (SELECT DISTINCT numero, reste FROM j) SELECT SUM(reste) FROM d",
        "SELECT SUM(x.n) FROM (SELECT o.numero, (SELECT COUNT(*) FROM connector.v_ligne l WHERE l.commande = o.numero) AS n FROM connector.v_commande o) x",
        "SELECT SUM(x.montant) FROM (SELECT numero, montant, SUBSTRING(statut FROM 1 FOR 2) AS d FROM connector.v_commande GROUP BY numero, montant, SUBSTRING(statut FROM 1 FOR 2)) x"})
    void aFigureOfTheRowItselfRuns(String sql) {
        assertThat(check(sql)).as(sql).isEmpty();
    }

    /** #2958 eighth review: a figure written in the query is of the row that chooses it, 100 for a delivered order. */
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT SUM(CASE WHEN o.statut = 'LIVREE' THEN 100 ELSE 50 END) FROM connector.v_commande o JOIN connector.v_paiement p ON p.client = o.client",
        "SELECT AVG(CASE WHEN o.statut = 'LIVREE' THEN 100 ELSE 50 END) FROM connector.v_commande o JOIN connector.v_paiement p ON p.client = o.client",
        "SELECT SUM(CASE o.statut WHEN 'LIVREE' THEN 100 ELSE 50 END) FROM connector.v_commande o JOIN connector.v_paiement p ON p.client = o.client",
        "SELECT SUM(CASE WHEN o.statut = 'LIVREE' THEN 100 END) FROM connector.v_commande o JOIN connector.v_paiement p ON p.client = o.client",
        "SELECT SUM(CASE WHEN o.statut IN ('LIVREE', 'SOLDEE') AND o.montant > 10 THEN 100.5 ELSE 0 END) FROM connector.v_commande o JOIN connector.v_paiement p ON p.client = o.client",
        "SELECT SUM(100 * (o.statut = 'LIVREE')::int) FROM connector.v_commande o JOIN connector.v_paiement p ON p.client = o.client",
        "SELECT SUM((o.statut = 'LIVREE')::int) FROM connector.v_commande o JOIN connector.v_paiement p ON p.client = o.client",
        "SELECT SUM(COALESCE(CASE WHEN o.statut = 'LIVREE' THEN 100 ELSE 50 END, 0)) FROM connector.v_commande o JOIN connector.v_paiement p ON p.client = o.client",
        "SELECT SUM(ABS(CASE WHEN o.statut = 'LIVREE' THEN 100 ELSE 50 END)) FROM connector.v_commande o JOIN connector.v_paiement p ON p.client = o.client",
        "SELECT SUM(ROUND(CASE WHEN o.statut = 'LIVREE' THEN 100 ELSE 50 END * 1.2, 2)::numeric) FROM connector.v_commande o JOIN connector.v_paiement p ON p.client = o.client",
        "SELECT SUM(100) FILTER (WHERE o.statut = 'LIVREE') FROM connector.v_commande o JOIN connector.v_paiement p ON p.client = o.client",
        "SELECT SUM(l.qte + CASE WHEN o.statut = 'EXPRESS' THEN 10 ELSE 0 END) FROM connector.v_ligne l JOIN connector.v_commande o ON o.numero = l.commande",
        "SELECT SUM(CASE WHEN o.statut = 'EXPRESS' THEN 10 ELSE 0 END) FROM connector.v_ligne l JOIN connector.v_commande o ON o.numero = l.commande",
        "SELECT SUM(x.m) FROM (SELECT CASE WHEN o.statut = 'LIVREE' THEN 100 ELSE 50 END AS m FROM connector.v_commande o JOIN connector.v_paiement p ON p.client = o.client) x",
        "WITH x AS (SELECT o.statut FROM connector.v_commande o JOIN connector.v_paiement p ON p.client = o.client) SELECT SUM(CASE WHEN statut = 'LIVREE' THEN 100 ELSE 50 END) FROM x",
        "SELECT SUM(CASE WHEN x.livree THEN 100 ELSE 50 END) FROM (SELECT o.statut = 'LIVREE' AS livree FROM connector.v_commande o JOIN connector.v_paiement p ON p.client = o.client) x",
        "SELECT SUM(CASE WHEN EXISTS (SELECT 1 FROM connector.v_ligne l WHERE l.commande = o.numero) THEN 100 ELSE 50 END) FROM connector.v_commande o JOIN connector.v_paiement p ON p.client = o.client",
        "SELECT SUM(CASE WHEN o.statut = 'A' THEN CASE WHEN o.jour > '2026-01-01' THEN 100 ELSE 50 END ELSE 0 END) FROM connector.v_commande o JOIN connector.v_paiement p ON p.client = o.client",
        "SELECT SUM(CASE WHEN p.recu > 10 THEN 1 ELSE 0 END + CASE WHEN o.statut = 'A' THEN 5 ELSE 0 END) FROM connector.v_commande o JOIN connector.v_paiement p ON p.client = o.client",
        "SELECT SUM(CASE WHEN o.statut = 'EXPRESS' THEN 10 WHEN l.qte > '5' THEN 5 ELSE 0 END) FROM connector.v_ligne l JOIN connector.v_commande o ON o.numero = l.commande",
        "SELECT SUM(CASE WHEN o.statut = 'LIVREE' THEN 100 WHEN d.id IS NOT NULL THEN 50 ELSE 0 END) FROM connector.v_commande o LEFT JOIN connector.v_livraison2 d ON d.commande = o.numero",
        "SELECT SUM(CASE WHEN c.encours > 1000 THEN 20 WHEN o.montant > 500 THEN 10 ELSE 5 END) FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code",
        "SELECT SUM(CASE WHEN x.rn = 1 OR x.statut = 'LIVREE' THEN 100 ELSE 0 END) FROM (SELECT o.numero, o.statut, o.montant, ROW_NUMBER() OVER (PARTITION BY o.numero ORDER BY p.id) AS rn FROM connector.v_commande o JOIN connector.v_paiement p ON p.client = o.client) x",
        "SELECT SUM(CASE WHEN x.rn = 1 AND x.statut = 'LIVREE' THEN 100 ELSE 50 END) FROM (SELECT o.numero, o.statut, o.montant, ROW_NUMBER() OVER (PARTITION BY o.numero ORDER BY p.id) AS rn FROM connector.v_commande o JOIN connector.v_paiement p ON p.client = o.client) x",
        "SELECT SUM(CASE WHEN x.rn > 1 THEN x.montant ELSE 0 END) FROM (SELECT o.numero, o.statut, o.montant, ROW_NUMBER() OVER (PARTITION BY o.numero ORDER BY p.id) AS rn FROM connector.v_commande o JOIN connector.v_paiement p ON p.client = o.client) x",
        "SELECT SUM(CASE WHEN p.recu IS NULL THEN 1 ELSE 0 END * o.montant) FROM connector.v_commande o JOIN connector.v_paiement p ON p.client = o.client",
        "SELECT SUM(CASE WHEN o.statut = 'A' AND p.id IS NOT NULL THEN 100 ELSE 0 END) FROM connector.v_commande o LEFT JOIN connector.v_paiement p ON p.client = o.client AND o.jour > '2026-01-01' JOIN connector.v_stock s ON s.article = o.statut",
        "SELECT SUM(CASE WHEN client = 'C1' THEN 100 ELSE 0 END) FROM connector.v_commande JOIN connector.v_paiement USING (client)",
        "SELECT AVG(CASE WHEN p.id IS NULL THEN 1.0 ELSE 0 END) FROM connector.v_commande o LEFT JOIN connector.v_paiement p ON p.client = o.client",
        "SELECT AVG(CASE WHEN x.rn = 1 THEN x.montant ELSE 0 END) FROM (SELECT o.numero, o.statut, o.montant, o.montant AS autre, ROW_NUMBER() OVER (PARTITION BY o.numero ORDER BY p.id) AS rn FROM connector.v_commande o JOIN connector.v_paiement p ON p.client = o.client) x",
        "SELECT AVG(COALESCE(CASE WHEN x.rn = 1 THEN x.montant END, 0)) FROM (SELECT o.numero, o.statut, o.montant, o.montant AS autre, ROW_NUMBER() OVER (PARTITION BY o.numero ORDER BY p.id) AS rn FROM connector.v_commande o JOIN connector.v_paiement p ON p.client = o.client) x",
        "SELECT AVG((p.id IS NULL)::int) FROM connector.v_commande o LEFT JOIN connector.v_paiement p ON p.client = o.client",
        "SELECT AVG(y.v) FROM (SELECT CASE WHEN x.rn = 1 THEN x.montant ELSE 0 END AS v FROM (SELECT o.numero, o.statut, o.montant, o.montant AS autre, ROW_NUMBER() OVER (PARTITION BY o.numero ORDER BY p.id) AS rn FROM connector.v_commande o JOIN connector.v_paiement p ON p.client = o.client) x) y",
        "SELECT SUM(CASE WHEN NOT x.impayee THEN 1 ELSE 0 END) FROM (SELECT o.numero, p.id IS NULL AS impayee FROM connector.v_commande o LEFT JOIN connector.v_paiement p ON p.client = o.client) x",
        "SELECT SUM(CASE WHEN x.impayee THEN 0 ELSE 100 END) FROM (SELECT o.numero, p.id IS NULL AS impayee FROM connector.v_commande o LEFT JOIN connector.v_paiement p ON p.client = o.client) x",
        "SELECT SUM(CASE WHEN x.impayee = 1 THEN 0 ELSE 100 END) FROM (SELECT o.numero, CASE WHEN p.id IS NULL THEN 1 ELSE 0 END AS impayee FROM connector.v_commande o LEFT JOIN connector.v_paiement p ON p.client = o.client) x",
        "SELECT SUM(1 - x.impayee) FROM (SELECT o.numero, CASE WHEN p.id IS NOT NULL THEN 1 ELSE 0 END AS impayee FROM connector.v_commande o LEFT JOIN connector.v_paiement p ON p.client = o.client) x",
        "SELECT SUM(CASE WHEN open_amount > 1000 AND client <> 'C9' THEN 50 ELSE 0 END) FROM connector.v_commande JOIN connector.metric_open USING (client)",
        "SELECT SUM(50) FILTER (WHERE open_amount > 1000 AND client <> 'C9') FROM connector.v_commande JOIN connector.metric_open USING (client)",
        "SELECT SUM(CASE WHEN o.statut = 'EXPRESS' AND d.id IS NULL THEN 20 ELSE 0 END) FROM connector.v_commande o JOIN connector.v_ligne l ON l.commande = o.numero LEFT JOIN connector.v_livraison2 d ON d.commande = l.commande",
        "SELECT SUM(CASE WHEN m.month = '2026-03-01' THEN c.encours WHEN m.month = '2026-04-01' THEN c.encours ELSE 0 END) FROM connector.v_client c JOIN connector.metric_ca m ON m.client = c.code",
        "SELECT SUM(CASE WHEN s.depot = 'PARIS' THEN a.prix WHEN s.depot = 'LYON' THEN a.prix * 0.9 ELSE 0 END) FROM connector.v_article a JOIN connector.v_stock s ON s.article = a.ref",
        "SELECT SUM(CASE WHEN s.depot = 'PARIS' THEN a.prix ELSE 0 END + CASE WHEN s.depot = 'LYON' THEN a.prix ELSE 0 END) FROM connector.v_article a JOIN connector.v_stock s ON s.article = a.ref",
        "SELECT SUM(a.prix * (1 - CASE WHEN s.depot = 'PARIS' THEN 0.1 ELSE 0 END)) FROM connector.v_article a JOIN connector.v_stock s ON s.article = a.ref",
        "SELECT SUM(o.montant * (1 + CASE WHEN p.id IS NULL THEN 0.1 ELSE 0 END)) FROM connector.v_commande o LEFT JOIN connector.v_paiement p ON p.client = o.client",
        "SELECT SUM(a.prix * COALESCE(CASE WHEN s.depot = 'PARIS' THEN 0.9 END, 1)) FROM connector.v_article a JOIN connector.v_stock s ON s.article = a.ref",
        "SELECT SUM(a.prix * CASE WHEN s.depot = 'PARIS' THEN 0.9 ELSE 1 END) FROM connector.v_article a JOIN connector.v_stock s ON s.article = a.ref",
        "SELECT SUM(y.v) FROM (SELECT a.prix * (1 - CASE WHEN s.depot = 'PARIS' THEN 0.1 ELSE 0 END) AS v FROM connector.v_article a JOIN connector.v_stock s ON s.article = a.ref) y",
        "SELECT SUM(ABS(debit - credit)) FROM (SELECT o.montant AS debit, 0 AS credit FROM connector.v_commande o JOIN connector.v_ligne l ON l.commande = o.numero UNION ALL SELECT 0, recu FROM connector.v_paiement) m",
        "SELECT SUM(POWER(debit - credit, 2)) FROM (SELECT o.montant AS debit, 0 AS credit FROM connector.v_commande o JOIN connector.v_ligne l ON l.commande = o.numero UNION ALL SELECT 0, recu FROM connector.v_paiement) m",
        "SELECT SUM(ABS(COALESCE(debit, 0) - COALESCE(credit, 0))) FROM (SELECT o.montant AS debit, NULL::numeric AS credit FROM connector.v_commande o JOIN connector.v_ligne l ON l.commande = o.numero UNION ALL SELECT NULL, recu FROM connector.v_paiement) m",
        "SELECT AVG(ABS(debit - credit)) FROM (SELECT o.montant AS debit, 0 AS credit FROM connector.v_commande o JOIN connector.v_ligne l ON l.commande = o.numero UNION ALL SELECT 0, recu FROM connector.v_paiement) m",
        "SELECT SUM(ABS(m.v - m.w)) FROM (SELECT o.montant AS v, CASE WHEN l.rang = '1' THEN 1 ELSE 0 END AS w FROM connector.v_commande o JOIN connector.v_ligne l ON l.commande = o.numero) m"})
    void aFigureARowChoosesIsCountedAsItsOwn(String sql) {
        assertThat(check(sql)).as(sql).isPresent();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT SUM(CASE WHEN o.statut = 'LIVREE' THEN 100 ELSE 50 END) FROM connector.v_commande o",
        "SELECT SUM(CASE WHEN o.statut = 'LIVREE' THEN 100 ELSE 50 END) FROM connector.v_commande o JOIN (SELECT client, SUM(recu) AS recu FROM connector.v_paiement GROUP BY client) p ON p.client = o.client",
        "SELECT SUM(CASE WHEN o.statut = 'LIVREE' THEN 100 ELSE 50 END) FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code",
        "SELECT SUM(CASE WHEN o.statut = 'LIVREE' THEN l.qte ELSE 0 END) FROM connector.v_ligne l JOIN connector.v_commande o ON o.numero = l.commande",
        "SELECT SUM(CASE WHEN o.statut = 'LIVREE' THEN l.qte ELSE NULL END) FROM connector.v_ligne l JOIN connector.v_commande o ON o.numero = l.commande",
        "SELECT SUM(l.qte * CASE WHEN o.statut = 'LIVREE' THEN 0.9 ELSE 1 END) FROM connector.v_ligne l JOIN connector.v_commande o ON o.numero = l.commande",
        "SELECT SUM(CASE WHEN l.rang = '1' AND o.statut = 'LIVREE' THEN 100 ELSE 50 END) FROM connector.v_ligne l JOIN connector.v_commande o ON o.numero = l.commande",
        "SELECT SUM(x.m) FROM (SELECT DISTINCT o.numero, CASE WHEN o.statut = 'LIVREE' THEN 100 ELSE 50 END AS m FROM connector.v_commande o JOIN connector.v_paiement p ON p.client = o.client) x",
        "SELECT SUM(x.m) FROM (SELECT CASE WHEN o.statut = 'LIVREE' THEN 100 ELSE 50 END AS m FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code) x",
        "SELECT SUM(100) FILTER (WHERE o.statut = 'LIVREE') FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code",
        "SELECT COUNT(CASE WHEN o.statut = 'LIVREE' THEN 1 END) FROM connector.v_commande o JOIN connector.v_paiement p ON p.client = o.client",
        "SELECT SUM(CASE WHEN NOW() > '2026-01-01' THEN o.montant ELSE 0 END) FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code",
        "SELECT SUM(CASE WHEN l.qte > '5' THEN 5 WHEN l.rang = '1' AND o.statut = 'A' THEN 10 ELSE 0 END) FROM connector.v_ligne l JOIN connector.v_commande o ON o.numero = l.commande",
        "SELECT SUM(a.prix * CASE WHEN l.qte > '10' THEN 10 ELSE l.qte END) FROM connector.v_ligne l JOIN connector.v_article a ON a.ref = l.article",
        "SELECT SUM(CASE WHEN l.qte IS NULL THEN 1 ELSE l.qte END * a.prix) FROM connector.v_ligne l JOIN connector.v_article a ON a.ref = l.article",
        "SELECT SUM(CASE WHEN a.ref IS NULL THEN 1 ELSE 0 END) FROM connector.v_ligne l LEFT JOIN connector.v_article a ON a.ref = l.article",
        "SELECT SUM(CASE WHEN p.client IS NULL THEN 1 ELSE 0 END) FROM connector.v_commande o LEFT JOIN (SELECT client, SUM(recu) AS recu FROM connector.v_paiement GROUP BY client) p ON p.client = o.client",
        "SELECT SUM(CASE WHEN p.id IS NULL THEN 1 ELSE 0 END) FROM connector.v_commande o LEFT JOIN connector.v_paiement p ON p.client = o.client",
        "SELECT SUM(CASE WHEN p.id IS NULL THEN o.montant ELSE 0 END) FROM connector.v_commande o LEFT JOIN connector.v_paiement p ON p.client = o.client",
        "SELECT SUM(CASE WHEN x.livree AND x.nom <> 'X' THEN 1 ELSE 0 END) FROM (SELECT o.statut = 'LIVREE' AS livree, c.nom FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code) x",
        "SELECT SUM(CASE WHEN x.etat = 'ok' AND x.nom <> 'X' THEN 1 ELSE 0 END) FROM (SELECT CASE WHEN o.statut = 'LIVREE' THEN 'ok' ELSE 'late' END AS etat, c.nom FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code) x",
        "SELECT SUM(CASE WHEN x.rn = 1 AND x.statut = 'LIVREE' THEN 100 ELSE 0 END) FROM (SELECT o.numero, o.statut, o.montant, ROW_NUMBER() OVER (PARTITION BY o.numero ORDER BY p.id) AS rn FROM connector.v_commande o JOIN connector.v_paiement p ON p.client = o.client) x",
        "SELECT SUM(100) FILTER (WHERE x.rn = 1 AND x.statut = 'LIVREE') FROM (SELECT o.numero, o.statut, o.montant, ROW_NUMBER() OVER (PARTITION BY o.numero ORDER BY p.id) AS rn FROM connector.v_commande o JOIN connector.v_paiement p ON p.client = o.client) x",
        "SELECT SUM(CASE WHEN x.rn = 1 THEN x.montant ELSE 0 END) FROM (SELECT o.numero, o.statut, o.montant, ROW_NUMBER() OVER (PARTITION BY o.numero ORDER BY p.id) AS rn FROM connector.v_commande o JOIN connector.v_paiement p ON p.client = o.client) x",
        "SELECT SUM(x.montant) FILTER (WHERE x.rn = 1) FROM (SELECT o.numero, o.statut, o.montant, ROW_NUMBER() OVER (PARTITION BY o.numero ORDER BY p.id) AS rn FROM connector.v_commande o JOIN connector.v_paiement p ON p.client = o.client) x",
        "SELECT SUM(CASE x.rn WHEN 1 THEN x.montant END) FROM (SELECT o.numero, o.statut, o.montant, ROW_NUMBER() OVER (PARTITION BY o.numero ORDER BY p.id) AS rn FROM connector.v_commande o JOIN connector.v_paiement p ON p.client = o.client) x",
        "SELECT SUM(CASE WHEN statut = 'LIVREE' AND client <> 'C9' THEN 1 ELSE 0 END) FROM connector.v_commande JOIN connector.metric_open USING (client)",
        "SELECT SUM(CASE WHEN client = 'C1' THEN 1 ELSE 0 END) FROM connector.v_commande JOIN connector.metric_open USING (client)",
        "SELECT AVG(CASE WHEN x.rn = 1 THEN x.montant END) FROM (SELECT o.numero, o.statut, o.montant, o.montant AS autre, ROW_NUMBER() OVER (PARTITION BY o.numero ORDER BY p.id) AS rn FROM connector.v_commande o JOIN connector.v_paiement p ON p.client = o.client) x",
        "SELECT AVG(x.montant) FILTER (WHERE x.rn = 1) FROM (SELECT o.numero, o.statut, o.montant, o.montant AS autre, ROW_NUMBER() OVER (PARTITION BY o.numero ORDER BY p.id) AS rn FROM connector.v_commande o JOIN connector.v_paiement p ON p.client = o.client) x",
        "SELECT SUM(x.montant + x.autre) FILTER (WHERE x.rn = 1) FROM (SELECT o.numero, o.statut, o.montant, o.montant AS autre, ROW_NUMBER() OVER (PARTITION BY o.numero ORDER BY p.id) AS rn FROM connector.v_commande o JOIN connector.v_paiement p ON p.client = o.client) x",
        "SELECT SUM(CASE WHEN x.rn = 1 THEN x.montant * 1.2 ELSE 0 END) FROM (SELECT o.numero, o.statut, o.montant, o.montant AS autre, ROW_NUMBER() OVER (PARTITION BY o.numero ORDER BY p.id) AS rn FROM connector.v_commande o JOIN connector.v_paiement p ON p.client = o.client) x",
        "SELECT SUM(COALESCE(CASE WHEN x.rn = 1 THEN x.montant END, 0)) FROM (SELECT o.numero, o.statut, o.montant, o.montant AS autre, ROW_NUMBER() OVER (PARTITION BY o.numero ORDER BY p.id) AS rn FROM connector.v_commande o JOIN connector.v_paiement p ON p.client = o.client) x",
        "SELECT AVG(CASE WHEN o.statut = 'LIVREE' THEN l.qte ELSE 0 END) FROM connector.v_ligne l JOIN connector.v_commande o ON o.numero = l.commande",
        "SELECT SUM(a.prix * CASE WHEN s.depot = 'PARIS' THEN 0.9 ELSE 0 END) FROM connector.v_article a JOIN connector.v_stock s ON s.article = a.ref",
        "SELECT SUM(l.qte * a.prix * (1 - CASE WHEN a.famille = 'X' THEN 0.1 ELSE 0 END)) FROM connector.v_ligne l JOIN connector.v_article a ON a.ref = l.article",
        "SELECT SUM(CASE WHEN x.impayee THEN 1 ELSE 0 END) FROM (SELECT o.numero, NOT EXISTS (SELECT 1 FROM connector.v_paiement p WHERE p.client = o.client) AS impayee FROM connector.v_commande o) x",
        "SELECT SUM(ABS(debit - credit)) FROM (SELECT montant AS debit, 0 AS credit FROM connector.v_commande UNION ALL SELECT 0, recu FROM connector.v_paiement) m",
        "SELECT SUM(ABS(COALESCE(debit, 0) - COALESCE(credit, 0))) FROM (SELECT montant AS debit, NULL::numeric AS credit FROM connector.v_commande UNION ALL SELECT NULL, recu FROM connector.v_paiement) m",
        "SELECT SUM(debit - credit) FROM (SELECT montant AS debit, 0 AS credit FROM connector.v_commande UNION ALL SELECT 0, recu FROM connector.v_paiement) m"})
    void aFigureChosenByARowMetOnceRuns(String sql) {
        assertThat(check(sql)).as(sql).isEmpty();
    }

    @Test
    void theRefusalSaysWhatChoosesTheFigure() {
        MultipliedSumGuard.Refusal refusal = check("SELECT SUM(CASE WHEN o.statut = 'LIVREE' THEN 100 ELSE 50 END) FROM connector.v_commande o JOIN connector.v_paiement p ON p.client = o.client").orElseThrow();
        assertThat(refusal.message("fr")).contains("un montant choisi selon « statut » de « Commande »", "« Paiement »", "risque de compter certaines lignes plusieurs fois");
        assertThat(refusal.message("en")).contains("a figure chosen by 'statut' of 'Commande'", "'Paiement'", "may count some rows several times");
    }

    /** A declared key, or a subquery of one row per customer. */
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT SUM(o.montant) FROM connector.v_commande o JOIN (SELECT client, SUM(recu) AS recu FROM connector.v_paiement GROUP BY client) p ON p.client = o.client",
        "SELECT SUM(o.montant) FROM connector.v_commande o LEFT JOIN (SELECT DISTINCT client FROM connector.v_paiement) p ON p.client = o.client",
        "WITH p AS (SELECT client, COUNT(*) AS n FROM connector.v_paiement GROUP BY client) SELECT SUM(o.montant) FROM connector.v_commande o JOIN p USING (client)",
        "SELECT SUM(o.montant) FROM connector.v_commande o JOIN connector.v_client c ON c.code = o.client",
        "SELECT SUM(o.montant) FROM connector.v_commande o WHERE EXISTS (SELECT 1 FROM connector.v_paiement p WHERE p.client = o.client)",
        "SELECT SUM(o.montant) FROM connector.v_commande o WHERE o.client IN (SELECT client FROM connector.v_paiement)",
        "SELECT SUM(l.qte * a.prix) FROM connector.v_ligne l JOIN connector.v_article a ON a.ref = l.article",
        "SELECT SUM(l.qte * a.prix - l.rang) FROM connector.v_ligne l JOIN connector.v_article a ON a.ref = l.article",
        "SELECT SUM(COALESCE(a.open_amount, 0) + COALESCE(b.ca, 0)) FROM connector.metric_open a FULL JOIN (SELECT client, SUM(ca) AS ca FROM connector.metric_ca GROUP BY client) b ON b.client = a.client",
        "SELECT SUM(o.total) FROM connector.t_commandes o JOIN (SELECT code, MAX(plafond) AS plafond FROM connector.t_clients GROUP BY code) c ON c.code = o.client",
        "SELECT COUNT(*) FROM connector.v_commande o JOIN connector.v_paiement p ON p.client = o.client",
        "SELECT SUM(o.montant) FROM connector.v_commande o JOIN connector.metric_ca m ON m.client = o.client AND m.month = '2026-03-01'"})
    void aJoinOfOneRowAtMostRuns(String sql) {
        assertThat(check(sql)).as(sql).isEmpty();
    }

    /** #2958 sixth review: whatever a FROM reads may give several rows, a function, a VALUES or a join in brackets as well. */
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN LATERAL generate_series(1, char_length(c.code)) g ON TRUE",
        "SELECT SUM(c.encours) FROM connector.v_client c CROSS JOIN LATERAL generate_series(1, 2 + char_length(c.code)) AS g(n)",
        "SELECT SUM(c.encours) FROM connector.v_client c , unnest(string_to_array(c.nom, ',')) AS mot",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN regexp_split_to_table(nom, ',') m ON TRUE",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN LATERAL jsonb_array_elements(to_jsonb(c.nom)) WITH ORDINALITY AS e(v, n) ON TRUE",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN LATERAL (SELECT n FROM generate_series(1, char_length(c.code)) n) s ON TRUE",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN LATERAL (SELECT unnest(string_to_array(nom, ',')) AS mot) s ON TRUE",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN LATERAL a_function_nobody_told_of(c.code) f ON TRUE",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN LATERAL jsonb_path_query_tz(to_jsonb(c.nom), '$[*]') q ON TRUE",
        "SELECT SUM(c.encours) FROM connector.v_client c CROSS JOIN LATERAL (VALUES ('a', c.nom), ('b', c.siret)) v(k, x)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (VALUES ('C1', 1), ('C1', 2)) v(code, n) ON v.code = c.code",
        "WITH v(code) AS (VALUES ('C1'), ('C1')) SELECT SUM(c.encours) FROM connector.v_client c JOIN v ON v.code = c.code",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_commande AS o(num, cli) ON o.cli = c.code",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_livraison l ON l.client = c.code JOIN generate_series(1, 5) g ON l.id = g",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_livraison l ON l.client = c.code JOIN unnest(ARRAY[1, 2]) AS u(id) ON u.id = l.id",
        "SELECT SUM(c.encours) FROM (connector.v_client c JOIN connector.v_commande o ON o.client = c.code)",
        "SELECT SUM(c.encours) FROM connector.v_article a CROSS JOIN (connector.v_client c LEFT JOIN connector.v_commande o ON o.client = c.code) WHERE a.ref = 'A'",
        "SELECT SUM(f.open_amount) FROM connector.metric_open f NATURAL JOIN connector.v_commande o",
        "SELECT SUM(f.open_amount) FROM connector.metric_open f NATURAL LEFT JOIN connector.v_commande o",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN LATERAL (SELECT c.code AS k) k ON TRUE JOIN connector.v_commande o ON o.client = k.k",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_passage p ON p.client = c.code JOIN LATERAL generate_series(1, char_length(p.client)) g(n) ON g.n = 1",
        "SELECT SUM(x.t) FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code JOIN LATERAL (SELECT c.encours AS t) x ON TRUE",
        // nothing ties it and nothing filters it: each of its rows repeats every customer
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN unnest(ARRAY[1, 1]) AS s(n) ON s.n = 1", "SELECT SUM(c.encours) FROM connector.v_client c CROSS JOIN (VALUES (1, 'A'), (1, 'A')) v(n, k) WHERE c.nom = 'A' AND (v.n = 1 OR v.n = 2)",
        "SELECT SUM(c.encours) FROM connector.v_client c CROSS JOIN connector.v_article a", "SELECT SUM(c.encours) FROM connector.v_client c , connector.v_article a WHERE c.nom = 'A'", "SELECT SUM(c.encours) FROM connector.v_client c CROSS JOIN generate_series(1, 2) g", "SELECT SUM(c.encours) FROM connector.v_client c CROSS JOIN (VALUES (1), (2)) v(n)",
        "SELECT SUM(c.encours) FROM connector.v_client c CROSS JOIN (SELECT ref FROM connector.v_article) a", "SELECT SUM(c.encours) FROM connector.v_client c JOIN unnest(ARRAY[1, 2]) AS u(id) ON TRUE"})
    void rowsOfAnyKindAreCounted(String sql) {
        assertThat(check(sql)).as(sql).isPresent();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT SUM(c.encours) FROM connector.v_client c CROSS JOIN LATERAL date_trunc('month', now()) AS m",
        "SELECT SUM(c.encours) FROM connector.v_client c CROSS JOIN (SELECT MAX(prix) AS m FROM connector.v_article) a", "SELECT SUM(c.encours) FROM connector.v_client c CROSS JOIN (VALUES (1), (2)) v(n) WHERE c.nom = 'A' AND v.n = 1", "SELECT SUM(c.encours) FROM connector.v_client c CROSS JOIN connector.metric_all m", "SELECT SUM(c.encours) FROM connector.v_client c CROSS JOIN connector.v_article a WHERE a.ref = 'X'",
        
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN LATERAL upper(c.nom) u ON TRUE",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN LATERAL generate_series(1, char_length(c.code)) g(n) ON g.n = 1",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN LATERAL jsonb_array_elements(to_jsonb(c.nom)) WITH ORDINALITY AS e(v, n) ON e.n = 1",
        "SELECT SUM(c.encours) FROM connector.v_client c CROSS JOIN LATERAL (VALUES (c.nom || 'x')) v(x)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (VALUES ('C1', 1), ('C2', 2)) v(code, n) ON v.code = c.code",
        "WITH v(code) AS (VALUES ('C1'), ('C2')) SELECT SUM(c.encours) FROM connector.v_client c JOIN v ON v.code = c.code",
        "SELECT SUM(o.montant) FROM generate_series(DATE '2026-01-01', DATE '2026-12-01', INTERVAL '1 month') m LEFT JOIN connector.v_commande o ON DATE_TRUNC('month', o.jour) = m",
        "SELECT m.mois, SUM(o.montant) FROM generate_series('2026-01-01'::date, '2026-12-01'::date, '1 month') AS m(mois) JOIN connector.v_commande o ON o.jour = m.mois::date GROUP BY m.mois",
        "SELECT SUM(o.montant) FROM connector.v_client c JOIN LATERAL generate_series(DATE '2026-01-01', CURRENT_DATE, INTERVAL '1 day') AS d(jour) ON TRUE JOIN connector.v_commande o ON o.client = c.code AND o.jour = d.jour::date",
        "SELECT SUM(o.montant) FROM (connector.v_commande o JOIN connector.v_client c ON o.client = c.code)",
        "SELECT SUM(a.ca) FROM connector.metric_ca a NATURAL JOIN connector.metric_open b"})
    void aSourceOfOneRowPerAddedRowRuns(String sql) {
        assertThat(check(sql)).as(sql).isEmpty();
    }

    /** #2958 sixth review: PostgreSQL computes random() again for each row, which then meets several keys. */
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_livraison l ON l.client = c.code AND l.id = floor(random() * 20)::integer",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_livraison l ON l.client = c.code AND l.id = char_length(c.nom) + floor(random() * 3)::integer",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_livraison l ON l.client = c.code AND l.id = ('x' || gen_random_uuid())::integer",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_livraison l ON l.client = c.code AND l.id = other.some_function(1)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_livraison l ON l.client = c.code AND l.id = date_part('second', clock_timestamp())::integer",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_livraison l ON l.client = c.code AND l.id = (SELECT MAX(id) + floor(random() * 3)::integer FROM connector.v_livraison z WHERE z.client = c.code)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_livraison l ON l.client = c.code AND floor(random() * 20)::integer = l.id",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_livraison l ON l.client = c.code AND l.id = CASE WHEN random() > 0.5 THEN 1 ELSE 2 END",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client, floor(random() * 3) AS k FROM connector.v_commande GROUP BY 1, 2) o ON o.client = c.code",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT DISTINCT client, random() FROM connector.v_commande) o ON o.client = c.code",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT DISTINCT client || random()::text, client FROM connector.v_commande) o ON o.client = c.code",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_livraison l ON l.client = c.code JOIN a_function_nobody_told_of(1) f ON l.id = valeur"})
    void aValueComputedAgainForEachRowProvesNone(String sql) {
        assertThat(check(sql)).as(sql).isPresent();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_livraison l ON l.client = c.code AND l.id = date_part('day', now())::integer",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_livraison l ON l.client = c.code AND l.id = (SELECT MAX(id) FROM connector.v_livraison)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_livraison l ON l.client = c.code AND l.id = extract(year FROM current_date)::integer",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_livraison l ON l.client = c.code AND l.id = char_length(c.nom)",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN connector.v_livraison l ON l.client = c.code AND l.id = CAST('3' AS integer) + 2 * 5"})
    void aValueOfTheWholeQueryIsOneKey(String sql) {
        assertThat(check(sql)).as(sql).isEmpty();
    }

    /** A query whose first part is in brackets starts there, not at the first SELECT outside them. */
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN ((SELECT client FROM connector.v_commande) UNION ALL SELECT DISTINCT client FROM connector.v_paiement) o ON o.client = c.code",
        "WITH o AS ((SELECT client FROM connector.v_commande) UNION ALL SELECT DISTINCT client FROM connector.v_paiement) SELECT SUM(c.encours) FROM connector.v_client c JOIN o ON o.client = c.code",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (WITH z AS (SELECT DISTINCT client FROM connector.v_paiement) (SELECT client FROM connector.v_commande) UNION ALL SELECT DISTINCT client FROM z) o ON o.client = c.code",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (((SELECT client FROM connector.v_commande))) o ON o.client = c.code"})
    void aPartInBracketsIsReadAsWell(String sql) {
        assertThat(check(sql)).as(sql).isPresent();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client, DATE_TRUNC('month', moment) AS month FROM connector.v_passage GROUP BY 1, 2) p ON p.client = c.code WHERE p.month::date = DATE '2026-03-01'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client, DATE_TRUNC('month', moment)::date AS mois FROM connector.v_passage GROUP BY 1, 2) p ON p.client = c.code WHERE p.mois >= '2026-03-01' AND p.mois < '2026-04-01'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client, CAST(DATE_TRUNC('month', moment) AS date) AS month FROM connector.v_passage GROUP BY 1, 2) p ON p.client = c.code WHERE p.month >= '2026-03-01' AND p.month < '2026-04-01'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client, moment::date AS jour FROM connector.v_passage GROUP BY 1, 2) p ON p.client = c.code WHERE p.jour::date = '2026-03-01'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT client, moment::date AS jour FROM connector.v_passage GROUP BY 1, 2) p ON p.client = c.code WHERE p.jour >= '2026-03-01' AND p.jour < '2026-03-02'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT z.client, z.m FROM (SELECT client, DATE_TRUNC('quarter', moment) AS m FROM connector.v_passage GROUP BY 1, 2) z) p ON p.client = c.code WHERE p.m >= '2026-01-01' AND p.m < '2026-04-01'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT * FROM connector.metric_ca) p ON p.client = c.code WHERE p.month >= '2026-03-01' AND p.month < '2026-04-01'",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT * FROM (SELECT client FROM connector.v_commande) x UNION SELECT client FROM connector.v_passage) p ON p.client = c.code WHERE TRUE",
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT DISTINCT * FROM (SELECT client FROM connector.v_commande) x) p ON p.client = c.code WHERE TRUE"})
    void aPeriodComputedAsOneIsOneWhateverItsName(String sql) {
        assertThat(check(sql)).as(sql).isEmpty();
    }

    /** One name given twice, by a {@code WITH} and by one inside it: each is read where PostgreSQL reads it. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "WITH co AS (SELECT DISTINCT client FROM connector.v_commande) SELECT SUM(c.encours) FROM connector.v_client c JOIN (WITH co AS (SELECT client FROM connector.v_commande) SELECT client FROM co) o ON o.client = c.code | o",
        "WITH co AS (SELECT client FROM connector.v_commande) SELECT SUM(c.encours) FROM connector.v_client c JOIN (WITH co AS (SELECT DISTINCT client FROM connector.v_commande) SELECT client FROM co) o ON o.client = c.code | ",
        "WITH a AS (WITH co AS (SELECT DISTINCT client FROM connector.v_commande) SELECT client FROM co), co AS (SELECT client FROM connector.v_commande) SELECT SUM(c.encours) FROM connector.v_client c JOIN co ON co.client = c.code | co",
        "WITH co AS (SELECT client FROM connector.v_commande) SELECT SUM(c.encours) FROM connector.v_client c JOIN (WITH b AS (SELECT client FROM co), co AS (SELECT DISTINCT client FROM connector.v_commande) SELECT client FROM b) o ON o.client = c.code | o",
        "WITH co AS (SELECT client FROM connector.v_commande) SELECT SUM(c.encours) FROM connector.v_client c JOIN (WITH RECURSIVE b AS (SELECT client FROM co), co AS (SELECT DISTINCT client FROM connector.v_commande) SELECT client FROM b) o ON o.client = c.code | ",
        "WITH co AS (SELECT client FROM connector.v_commande) SELECT SUM(c.encours) FROM connector.v_client c JOIN (WITH co AS (SELECT DISTINCT client FROM co) SELECT client FROM co) o ON o.client = c.code | ",
        "WITH co AS (SELECT DISTINCT client FROM connector.v_commande) SELECT SUM(c.encours) FROM connector.v_client c JOIN (WITH co AS (SELECT x.client FROM co x JOIN connector.v_commande y ON y.client = x.client) SELECT client FROM co) o ON o.client = c.code | o"})
    void aNameGivenTwiceIsTheNearestOne(String sql, String many) {
        assertThat(check(sql).map(MultipliedSumGuard.Refusal::many)).as(sql).isEqualTo(Optional.ofNullable(many));
    }

    /** Names of a WITH that read one another, many times over or themselves: each is read once. */
    @Test
    void aLongChainOfNamesIsReadInTime() {
        String star = "SELECT * FROM connector.v_commande";
        for (String each : List.of("SELECT * FROM %s", "SELECT x.* FROM %s x JOIN %<s y ON x.client = y.client",
            "SELECT * FROM %s x, %<s y", "SELECT * FROM %s x, %<s y UNION SELECT * FROM %<s x, %<s y", "(SELECT * FROM %s x, %<s y) UNION (SELECT * FROM %<s)", "SELECT DISTINCT x.client, y.statut FROM %s x JOIN %<s y ON x.numero = y.numero")) {
            StringBuilder sql = new StringBuilder("WITH w0 AS (" + star + ")");
            for (int i = 1; i <= 40; i++) sql.append(", w").append(i).append(" AS (").append(each.formatted("w" + (i - 1))).append(")");
            sql.append(" SELECT SUM(c.encours) FROM connector.v_client c JOIN w40 o ON o.client = c.code");
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> check(sql.toString()), each);
        }
        // a figure added to itself from name to name: each is judged once
        for (String each : List.of("v + v AS v, w", "v + w AS v, v - w AS w", "(v + w) * (v - w) AS v, v + w AS w", "CASE WHEN v > w THEN v + w ELSE v - w END AS v, COALESCE(v, w) AS w")) {
            StringBuilder sql = new StringBuilder("WITH w0 AS (SELECT c.encours AS v, c.nom AS w FROM connector.v_client c JOIN connector.v_commande o ON o.client = c.code)");
            for (int i = 1; i <= 40; i++) sql.append(", w").append(i).append(" AS (SELECT ").append(each).append(" FROM w").append(i - 1).append(")");
            sql.append(" SELECT SUM(v) FROM w40");
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> assertThat(check(sql.toString())).as(each).isPresent(), each);
        }
        String itself = "WITH RECURSIVE w AS (SELECT * FROM " + "w, ".repeat(30) + "w) SELECT SUM(c.encours) FROM connector.v_client c JOIN w ON w.client = c.code";
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> check(itself));
    }

    /** Whatever the model cut short is read without an error. */
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT SUM(c.encours) FROM connector.v_client c JOIN (SELECT DISTINCT ON (o.client, 1) o.client AS k, * FROM connector.v_commande o FETCH FIRST ROW ONLY) s ON s.k = c.code GROUP BY 1, (c.nom, 2)",
        "WITH a AS (SELECT client, SUM(montant) FILTER (WHERE statut = 'X') OVER (PARTITION BY client) t FROM connector.v_commande GROUP BY 9, client LIMIT 1), "
            + "b AS (SELECT * FROM a UNION ALL SELECT x.* FROM b x) SELECT SUM(b.t) FROM b JOIN a USING (client) WHERE NOT (a.month >= DATE '2026-03-01' AND a.month < '2026-04-01'::date) OR a.t = ANY (SELECT 1)",
        "WITH x AS ((SELECT client, DATE_TRUNC('month', CAST(jour AS date)) + INTERVAL '1 month' AS j, DATE(jour) AS k FROM connector.v_commande) UNION (VALUES ('a', 1))) SELECT SUM(c.encours) FROM connector.v_client c JOIN x ON CAST(x.client AS text) = c.code "
            + "AND (x.j + INTERVAL '1 day')::date = jour::date + 1 AND TO_CHAR(x.j, 'YYYY-MM') = DATE_TRUNC('day', x.k, 'UTC') AT TIME ZONE 'UTC' AND x.k = TIMESTAMP WITH TIME ZONE '2026-03-01'",
        "WITH RECURSIVE a(x) AS (WITH b AS NOT MATERIALIZED (SELECT numero::integer::varchar(3) AS n FROM a) SELECT n FROM b) SELECT SUM(c.encours) FROM connector.v_client c JOIN a ON TRIM(c.code) = a.x::numeric(4, 2)",
        "SELECT SUM(c.encours - 1) FROM connector.v_client c JOIN regexp_split_to_table() m ON TRUE CROSS JOIN generate_series() g CROSS JOIN unnest() WITH ORDINALITY u JOIN LATERAL () x ON x.a = c.code",
        "SELECT SUM(ROUND(c.encours * (1 + 2), 2)) FROM connector.v_client c JOIN LATERAL (SELECT MAX(o.jour) AS j FROM connector.v_commande o WHERE o.client = c.code AND o.jour = ANY (SELECT 1)) x ON TRUE "
            + "JOIN unnest(ARRAY['a'::text, 'b']) AS u(k) ON u.k = c.code CROSS JOIN (VALUES (1, 'a'), ()) v(n) NATURAL JOIN connector.v_article a GROUP BY 1, x.j"})
    void aQueryCutShortIsRead(String sql) {
        List<SqlLexer.Token> t = SqlLexer.tokenize(sql);
        for (int end = 0; end <= t.size(); end++) {
            List<SqlLexer.Token> cut = t.subList(0, end);
            assertThatCode(() -> MultipliedSumGuard.check(cut, CARD)).as("%d tokens", end).doesNotThrowAnyException();
        }
    }

    /** A card stored before the keys were kept on it, or of connectors' own tables alone: no key shows that a row is met once. */
    @Test
    void aCardWithoutKeysShowsNothing() {
        SchemaCard old = new SchemaCard("desk", CARD.tables().stream()
            .map(t -> new SchemaCard.Table(t.name(), t.label(), t.columns())).toList());
        assertThat(MultipliedSumGuard.check(SqlLexer.tokenize("SELECT SUM(c.encours)" + JOINED), old)).isPresent();
        assertThat(MultipliedSumGuard.check(SqlLexer.tokenize("SELECT SUM(encours) FROM connector.v_client"), old)).isEmpty();
    }

    @Test
    void theRefusalSaysWhyAndWhatToAsk() {
        MultipliedSumGuard.Refusal refusal = new MultipliedSumGuard.Refusal("encours", "Client", "Commande");
        assertThat(refusal.message("fr")).startsWith("Je n'exécuterai pas cette requête")
            .contains("« encours »", "« Client »", "« Commande »", "risque de compter certaines lignes plusieurs fois", "clé", "une seule ligne");
        assertThat(refusal.message("en")).startsWith("I won't run this")
            .contains("'encours'", "'Client'", "'Commande'", "may count some rows several times", "key", "one row");
        MultipliedSumGuard.Refusal unread = new MultipliedSumGuard.Refusal("encours", "", "");
        assertThat(unread.message("fr")).contains("« encours »", "risque de compter certaines lignes plusieurs fois").doesNotContain("«  »");
        assertThat(unread.message("en")).contains("'encours'", "may count some rows several times").doesNotContain("''");
    }
}
