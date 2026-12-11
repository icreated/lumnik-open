package io.lumnik.hub.ask;

import static org.assertj.core.api.Assertions.assertThat;

import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.extraction.spi.ask.SqlLexer;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * #2288: a column an Entity joins from a metric is its group's figure, the same on each of the group's rows. Added up, or
 * averaged, over rows that are not the groups, it counts each group once per row: refused. Over rows that are the groups
 * (the join meets the whole match key) it is each row's own figure. #2300: an Entity's formula is never added at all.
 */
class JoinedSumGuardTest {

    private static SchemaCard card() {
        SchemaCard.Table orders = new SchemaCard.Table("connector.v_orders", "Orders", List.of(
            new SchemaCard.Column("order_no", "text", "order_no"), new SchemaCard.Column("client_code", "text",
                "client_code"), new SchemaCard.Column("amount", "numeric", "amount"), new SchemaCard.Column("open_amount", "numeric",
                "open_amount")), null, List.of(), false, List.of(), List.of(), List.of(), List.of(
            new SchemaCard.Joined("open_amount", "open_by_customer", "En cours par client", List.of("code"),
                List.of("client_code"), "sum(amount) (EUR)", false)));
        SchemaCard.Table customers = new SchemaCard.Table("connector.v_customerexposure", "CustomerExposure", List.of(
            new SchemaCard.Column("code", "text", "code"), new SchemaCard.Column("open_amount", "numeric", "open_amount")),
            null, List.of(), false, List.of(), List.of(), List.of(), List.of(
            new SchemaCard.Joined("open_amount", "open_by_customer", "En cours par client", List.of("code"),
                List.of("code"), "sum(amount) (EUR)", true)));
        return new SchemaCard("desk", List.of(orders, customers));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT code, sum(open_amount) FROM connector.v_orders GROUP BY code",
        "SELECT avg(o.open_amount) FROM connector.v_orders o",
        "SELECT SUM(\"open_amount\") FROM connector.v_orders",
        "SELECT sum(open_amount * 2) FROM connector.v_orders",
        "SELECT sum(r.open_amount) FROM (SELECT code, open_amount FROM connector.v_orders) r",
        // the function named as PostgreSQL reads a quoted name (its exact text), or qualified by its schema
        "SELECT \"sum\"(\"open_amount\") FROM connector.v_orders",
        "SELECT \"avg\"(open_amount) FROM connector.v_orders",
        "SELECT pg_catalog.sum(open_amount) FROM connector.v_orders",
        "SELECT \"pg_catalog\".\"avg\"(open_amount) FROM connector.v_orders"})
    void aGroupsFigureAddedOverRowsThatAreNotTheGroupsIsRefused(String sql) {
        assertThat(JoinedSumGuard.check(SqlLexer.tokenize(sql), card())).as(sql)
            .contains(new JoinedSumGuard.Refusal.Joined("open_amount", "En cours par client", List.of("client_code")));
    }

    /** Rows that are the groups, multiplied — by a join, to themselves too, a union or a set of rows: not the groups. */
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT sum(c.open_amount) FROM connector.v_customerexposure c JOIN connector.v_orders o ON o.code = c.code",
        "SELECT sum(a.open_amount) FROM connector.v_customerexposure a JOIN connector.v_customerexposure b ON a.code = b.code",
        "SELECT sum(open_amount) FROM (SELECT open_amount FROM connector.v_customerexposure UNION ALL "
            + "SELECT open_amount FROM connector.v_customerexposure) x",
        "SELECT sum(open_amount) FROM connector.v_customerexposure CROSS JOIN LATERAL generate_series(1, 3)",
        "SELECT sum(open_amount) FROM connector.v_customerexposure, generate_series(1, 3)"})
    void theGroupsRowsMultipliedAreNotTheGroupsAnyMore(String sql) {
        assertThat(JoinedSumGuard.check(SqlLexer.tokenize(sql), card())).as(sql).isPresent();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT max(open_amount) FROM connector.v_orders",
        "SELECT code, open_amount FROM connector.v_orders WHERE open_amount > 1500",
        "SELECT sum(amount) FROM connector.v_orders",
        "SELECT sum(open_amount) FROM connector.v_customerexposure",
        "SELECT count(open_amount) FROM connector.v_orders",
        // a quoted name is its exact text: "SUM" is no function PostgreSQL has
        "SELECT \"SUM\"(open_amount) FROM connector.v_orders"})
    void anythingElseIsLeftAlone(String sql) {
        assertThat(JoinedSumGuard.check(SqlLexer.tokenize(sql), card())).as(sql).isEmpty();
    }

    @Test
    void theRefusalSaysWhyAndWhatToAsk() {
        assertThat(new JoinedSumGuard.Refusal.Joined("open_amount", "En cours par client", List.of("client_code")).message("fr"))
            .contains("« open_amount »", "« En cours par client »", "client_code");
    }

    /**
     * #2300: the commercial's row, one per sales code — the groups of the two metrics it joins — with the collection rate
     * its Entity computes from them, and its ceiling doubled, computed from the row alone.
     */
    private static SchemaCard formulaCard() {
        SchemaCard.Table commercials = new SchemaCard.Table("connector.v_efcommercial", "EfCommercial", List.of(
            new SchemaCard.Column("commercial", "text", "commercial"), new SchemaCard.Column("plafond", "numeric",
                "plafond"), new SchemaCard.Column("encaisse", "numeric", "encaisse"), new SchemaCard.Column("ca",
                "numeric", "ca"), new SchemaCard.Column("taux_encaisse", "numeric", "taux_encaisse"),
            new SchemaCard.Column("plafond_x2", "numeric", "plafond_x2")), null, List.of(), false, List.of(), List.of(),
            List.of(), List.of(
                new SchemaCard.Joined("encaisse", "ef_encaisse", "Encaissé", List.of("commercial"), List.of("commercial"),
                    "sum(montant) (EUR)", true),
                new SchemaCard.Joined("ca", "ef_ventes", "Ventes", List.of("commercial"), List.of("commercial"),
                    "sum(greatest(montant_ht, 0)) (EUR)", true)),
            List.of(
                new SchemaCard.Composed("taux_encaisse", "formula(round((encaisse / ca) * 100, 1)) (%); "
                    + "encaisse ← ef_encaisse: sum(montant), by commercial; "
                    + "ca ← ef_ventes: sum(greatest(montant_ht, 0)), by commercial", List.of("ef_encaisse", "ef_ventes"), "round((encaisse / ca) * 100, 1)"),
                new SchemaCard.Composed("plafond_x2", "formula(plafond * 2) (EUR); plafond ← the row", List.of(), "plafond * 2")));
        return new SchemaCard("ventes", List.of(commercials));
    }

    /**
     * #2300: a formula is computed on each row — a rate, a ratio — and its sum or average over rows is never that figure
     * over them: refused even over the groups' rows, naming the metrics it reads by their titles.
     */
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT sum(taux_encaisse) FROM connector.v_efcommercial",
        "SELECT avg(\"taux_encaisse\") FROM connector.v_efcommercial",
        "SELECT commercial, AVG(c.taux_encaisse) FROM connector.v_efcommercial c GROUP BY commercial"})
    void aFormulaIsNeverAdded(String sql) {
        assertThat(JoinedSumGuard.check(SqlLexer.tokenize(sql), formulaCard())).as(sql)
            .contains(new JoinedSumGuard.Refusal.Composed("taux_encaisse", List.of("Encaissé", "Ventes")));
    }

    /** #2300: a formula over the row alone is not added either; it reads no metric, so its refusal names none. */
    @Test
    void aFormulaOverTheRowAloneIsNeverAddedEither() {
        assertThat(JoinedSumGuard.check(SqlLexer.tokenize("SELECT sum(plafond_x2) FROM connector.v_efcommercial"),
            formulaCard())).contains(new JoinedSumGuard.Refusal.Composed("plafond_x2", List.of()));
    }

    /** #2300: read as it is, compared, or its maximum — and the joined figure added over the rows that are its groups. */
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT commercial, taux_encaisse FROM connector.v_efcommercial WHERE taux_encaisse >= 90",
        "SELECT max(taux_encaisse) FROM connector.v_efcommercial",
        "SELECT sum(encaisse) FROM connector.v_efcommercial"})
    void aFormulaReadAsItIsPasses(String sql) {
        assertThat(JoinedSumGuard.check(SqlLexer.tokenize(sql), formulaCard())).as(sql).isEmpty();
    }

    /** #2300: the refusal says the figure is computed on each row, and offers the metrics it reads, by their titles. */
    @Test
    void theFormulaRefusalNamesTheMetricsItReads() {
        JoinedSumGuard.Refusal two = new JoinedSumGuard.Refusal.Composed("taux_encaisse", List.of("Encaissé", "Ventes"));
        assertThat(two.message("fr")).contains("« taux_encaisse »", "calcule sur chaque ligne", "comme un taux",
            "par ligne").endsWith(", ou lisez les métriques « Encaissé », « Ventes ».");
        assertThat(two.message("en")).contains("'taux_encaisse'", "computes on each row", "such as a rate", "per row")
            .endsWith(", or read the metrics 'Encaissé', 'Ventes'.");
        JoinedSumGuard.Refusal one = new JoinedSumGuard.Refusal.Composed("taux_encaisse", List.of("Encaissé"));
        assertThat(one.message("fr")).endsWith(", ou lisez la métrique « Encaissé ».");
        assertThat(one.message("en")).endsWith(", or read the metric 'Encaissé'.");
    }

    /**
     * #2304: a family's growth, a periods entry's formula on its metric's own entry — marked one by its measure, as
     * every metric's entry is — beside a side of its windows.
     */
    private static SchemaCard periodsCard() {
        SchemaCard.Table growth = new SchemaCard.Table("connector.metric_croissance", "Croissance par famille", List.of(
            new SchemaCard.Column("famille", "text", "famille"), new SchemaCard.Column("ca", "numeric", "ca"),
            new SchemaCard.Column("trimestre_ca_current", "numeric", "trimestre_ca_current"),
            new SchemaCard.Column("trimestre_croissance_ca", "numeric", "trimestre_croissance_ca")), null, List.of(),
            false, List.of("ca"), List.of(), List.of("trimestre_ca_current", "trimestre_croissance_ca"), List.of(),
            List.of(
                new SchemaCard.Composed("trimestre_croissance_ca", "formula(…) (%)", List.of("croissance"), null)));
        return new SchemaCard("ventes", List.of(growth));
    }

    /**
     * #2304: a periods entry's formula — a growth — is computed for each group of its metric from its two windows: never
     * added nor averaged over groups. Its refusal says so, naming the metric by its title, never by its technical name,
     * and never as an Entity's formula.
     */
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT sum(trimestre_croissance_ca) FROM connector.metric_croissance",
        "SELECT avg(m.\"trimestre_croissance_ca\") FROM connector.metric_croissance m"})
    void aPeriodFormulaIsNotAdded(String sql) {
        assertThat(JoinedSumGuard.check(SqlLexer.tokenize(sql), periodsCard()).map(r -> r.message("en"))).as(sql)
            .contains("I won't run this: 'trimestre_croissance_ca' is a figure the metric 'Croissance par famille' "
                + "computes for each group from its two windows, such as a growth: it is read per group, never added or "
                + "averaged over groups. Ask for it per group.");
    }

    @Test
    void aPeriodFormulaIsNotAddedSaidInFrench() {
        assertThat(JoinedSumGuard.check(SqlLexer.tokenize("SELECT sum(trimestre_croissance_ca) FROM "
            + "connector.metric_croissance"), periodsCard()).map(r -> r.message("fr"))).contains("Je n'exécuterai pas "
            + "cette requête : « trimestre_croissance_ca » est un chiffre que la métrique « Croissance par famille » "
            + "calcule pour chaque groupe à partir de ses deux fenêtres, comme une croissance : il se lit groupe par "
            + "groupe, jamais additionné ni moyenné sur les groupes. Demandez-le par groupe.");
    }

    /** #2304: read as it is, the period formula passes; a side summed over the groups is a figure of each. */
    @Test
    void aPeriodFormulaReadAsItIsPasses() {
        assertThat(JoinedSumGuard.check(SqlLexer.tokenize("SELECT famille, trimestre_croissance_ca, "
            + "sum(trimestre_ca_current) OVER () FROM connector.metric_croissance"), periodsCard())).isEmpty();
    }

    /** #2300: a formula over the row alone reads no metric: its refusal offers none, never one that does not exist. */
    @Test
    void theRefusalOfAFormulaOverTheRowOffersNoMetric() {
        JoinedSumGuard.Refusal none = new JoinedSumGuard.Refusal.Composed("plafond_x2", List.of());
        assertThat(none.message("fr")).contains("« plafond_x2 »", "par ligne").doesNotContain("métrique")
            .endsWith("Demandez-le par ligne.");
        assertThat(none.message("en")).contains("'plafond_x2'", "per row").doesNotContain("metric")
            .endsWith("Ask for it per row.");
    }

    /**
     * #2304: a joined side of a window is its metric's figure for the row's group, added over rows that are not its
     * groups as any joined figure is: refused. Over the rows that are the groups, it is read once each.
     */
    @Test
    void aJoinedSideOfAWindowIsNotAddedOverRowsThatAreNotItsGroups() {
        SchemaCard.Table lines = new SchemaCard.Table("connector.v_famille", "Famille", List.of(
            new SchemaCard.Column("famille", "text", "famille"), new SchemaCard.Column("t_now", "numeric", "t_now")),
            null, List.of(), false, List.of(), List.of(), List.of(), List.of(
                new SchemaCard.Joined("t_now", "croissance", "Croissance par famille", List.of("famille"),
                    List.of("famille"), "sum(greatest(montant_ht, 0)) (EUR)", false)), List.of());
        SchemaCard card = new SchemaCard("ventes", List.of(lines));
        assertThat(JoinedSumGuard.check(SqlLexer.tokenize("SELECT sum(t_now) FROM connector.v_famille"), card))
            .contains(new JoinedSumGuard.Refusal.Joined("t_now", "Croissance par famille", List.of("famille")));
        assertThat(JoinedSumGuard.check(SqlLexer.tokenize("SELECT famille, t_now FROM connector.v_famille"), card))
            .isEmpty();
    }
}
