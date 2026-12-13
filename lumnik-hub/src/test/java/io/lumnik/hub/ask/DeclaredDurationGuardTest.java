package io.lumnik.hub.ask;

import static org.assertj.core.api.Assertions.assertThat;

import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.extraction.spi.ask.SqlLexer;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * #2399: an Entity declares a duration, the days from one date of its row to another in its zone; the chat reads that
 * column and never counts the days again from the two dates — in the session's zone, by another rule. The formula
 * guard's seam ({@link DeclaredFormulaGuard}): the duration is the figure {@code to - from}, in any spelling its reader
 * sees. The column itself stays a number of the row: averaged, filtered, summed.
 */
class DeclaredDurationGuardTest {

    private static final String LINES = "connector.v_buyleadtime";

    private static SchemaCard.Column col(String name, String type) {
        return new SchemaCard.Column(name, type, name);
    }

    private static SchemaCard card() {
        SchemaCard.Table lines = new SchemaCard.Table(LINES, "BuyLeadTime", List.of(col("ligne", "text"),
            col("fournisseur", "text"), col("commande_le", "date"), col("promis_le", "date"),
            col("recu_le", "timestamp with time zone"), col("delai_livraison", "integer")), null, List.of(), false,
            List.of(), List.of(), List.of(), List.of(), List.of(),
            List.of(new SchemaCard.Duration("delai_livraison", "commande_le", "recu_le")));
        return new SchemaCard("buy", List.of(lines));
    }

    private static Optional<DeclaredFormulaGuard.Refusal> check(String sql) {
        return DeclaredFormulaGuard.check(SqlLexer.tokenize(sql), card());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT fournisseur, AVG(EXTRACT(EPOCH FROM (recu_le - commande_le)) / 86400) FROM connector.v_buyleadtime "
            + "GROUP BY fournisseur",
        "SELECT ligne FROM connector.v_buyleadtime WHERE recu_le::date - commande_le > 20",
        "SELECT recu_le::date - commande_le::date AS jours FROM connector.v_buyleadtime",
        "SELECT CAST(recu_le AS date) - CAST(commande_le AS date) FROM connector.v_buyleadtime",
        "SELECT DATE(recu_le) - DATE(commande_le) FROM connector.v_buyleadtime",
        "SELECT EXTRACT(DAY FROM recu_le - commande_le) FROM connector.v_buyleadtime",
        "SELECT date_part('day', recu_le - commande_le) FROM connector.v_buyleadtime",
        "SELECT age(recu_le, commande_le) FROM connector.v_buyleadtime",
        "SELECT AVG(recu_le - commande_le) FROM connector.v_buyleadtime",
        "SELECT l.ligne FROM connector.v_buyleadtime l WHERE l.recu_le - l.commande_le > interval '20 days'",
        "SELECT commande_le - recu_le FROM connector.v_buyleadtime",
        "SELECT date_trunc('day', recu_le) - date_trunc('day', commande_le) FROM connector.v_buyleadtime"})
    void theDaysCountedAgainFromItsTwoDatesAreRefused(String sql) {
        assertThat(check(sql)).as(sql).contains(new DeclaredFormulaGuard.Refusal("delai_livraison", true));
    }

    /** A term of 0 added or taken away changes nothing, on either date or around the difference. */
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT recu_le::date - (commande_le::date + 0) FROM connector.v_buyleadtime",
        "SELECT (recu_le + 0) - commande_le FROM connector.v_buyleadtime",
        "SELECT recu_le - (0 + commande_le) FROM connector.v_buyleadtime",
        "SELECT recu_le - (commande_le - 0.0) FROM connector.v_buyleadtime",
        "SELECT recu_le - 0 - commande_le FROM connector.v_buyleadtime",
        "SELECT 0 + recu_le - commande_le FROM connector.v_buyleadtime",
        "SELECT recu_le - commande_le + 0 FROM connector.v_buyleadtime",
        "SELECT recu_le::date - (commande_le::date + (-0)) FROM connector.v_buyleadtime",
        "SELECT recu_le - (commande_le - -0.0) FROM connector.v_buyleadtime",
        "SELECT recu_le - (-(-commande_le)) FROM connector.v_buyleadtime"})
    void aNeutralTermChangesNothing(String sql) {
        assertThat(check(sql)).as(sql).contains(new DeclaredFormulaGuard.Refusal("delai_livraison", true));
    }

    /** A string or NULL is a constant the guard does not read: never taken for a zero. */
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT recu_le::date - (commande_le::date + '1') FROM connector.v_buyleadtime",
        "SELECT recu_le - (commande_le + NULL) FROM connector.v_buyleadtime",
        "SELECT recu_le - ('2' + commande_le) FROM connector.v_buyleadtime"})
    void aConstantItDoesNotReadIsNotAZero(String sql) {
        assertThat(check(sql)).as(sql).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT recu_le - (commande_le + 1) FROM connector.v_buyleadtime",
        "SELECT fournisseur, AVG(delai_livraison) FROM connector.v_buyleadtime GROUP BY fournisseur",
        "SELECT ligne FROM connector.v_buyleadtime WHERE delai_livraison > 20",
        "SELECT SUM(delai_livraison) FROM connector.v_buyleadtime",
        "SELECT ligne FROM connector.v_buyleadtime WHERE recu_le > commande_le",
        "SELECT recu_le - promis_le FROM connector.v_buyleadtime",
        "SELECT max(recu_le) - min(commande_le) FROM connector.v_buyleadtime",
        "SELECT recu_le, commande_le FROM connector.v_buyleadtime"})
    void readingTheColumnOrTheDatesOtherwisePasses(String sql) {
        assertThat(check(sql)).as(sql).isEmpty();
    }

    @Test
    void theRefusalNamesTheColumnToRead() {
        assertThat(new DeclaredFormulaGuard.Refusal("delai_livraison", true).message("fr"))
            .contains("« delai_livraison »").contains("durée");
        assertThat(new DeclaredFormulaGuard.Refusal("delai_livraison", true).message("en"))
            .contains("'delai_livraison'").contains("duration");
    }
}
