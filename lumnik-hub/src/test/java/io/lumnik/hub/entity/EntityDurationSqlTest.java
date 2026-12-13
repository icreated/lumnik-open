package io.lumnik.hub.entity;

import io.lumnik.hub.metric.MetricCompiler;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * #2399: an Entity's duration is computed by its view with the SQL a metric's closed duration has: one helper,
 * {@link MetricCompiler#closedDurationSql}, each day the column's as the view types it, in the Entity's zone.
 */
class EntityDurationSqlTest {

    private static final String LINES = """
        kind: Entity
        name: Ligne
        match: [ligne]
        scopes: [achats]
        zone: Europe/Paris
        sources:
          - table: t_lignes
            map: { ligne: ligne, fournisseur: fournisseur, commande_le: commande_le, recu_le: recu_le,
                   recu_local: recu_local, qte: qte }
        joins:
          - table: t_controles
            from: ligne
            to: ligne
            map: { controle_le: controle_le }
        """;

    private static final EntityViewCompiler.Sources TYPED = new EntityViewCompiler.Sources(Set.of(), Map.of(
        "t_lignes", Map.of("commande_le", "date", "recu_le", "timestamptz", "recu_local", "timestamp", "qte", "numeric"),
        "t_controles", Map.of("controle_le", "timestamp")));

    private static String view(String durations) {
        EntityManifest m = new EntityManifestParser().parse(LINES + "durations:\n" + durations);
        return new EntityViewCompiler().buildStatements(m, TYPED).get(1);
    }

    @Test
    void aDurationIsTheMetricsClosedDurationSql() {
        String create = view("""
              delai: { from: commande_le, to: recu_le }
              delai_local: { from: commande_le, to: recu_local }
              controle: { from: recu_le, to: controle_le }
            """);
        // as the view types each: a fused naive timestamp is an instant, a looked-up one its fused type too
        assertThat(create)
            .contains(MetricCompiler.closedDurationSql("commande_le", "date", "recu_le", "timestamptz", "Europe/Paris")
                + " AS \"delai\"")
            .contains(MetricCompiler.closedDurationSql("commande_le", "date", "recu_local", "timestamptz",
                "Europe/Paris") + " AS \"delai_local\"")
            .contains(MetricCompiler.closedDurationSql("recu_le", "timestamptz", "controle_le", "timestamptz",
                "Europe/Paris") + " AS \"controle\"");
        assertThat(create).as("each date its day in Paris, a date its own; never the clock")
            .contains("(date_trunc('day', \"recu_le\" AT TIME ZONE 'Europe/Paris'))::date - \"commande_le\" AS \"delai\"")
            .doesNotContain("now()").doesNotContain("current_date");
    }

    @Test
    void withoutAZoneADayIsUtcs() {
        String create = new EntityViewCompiler().buildStatements(new EntityManifestParser().parse(
            LINES.replace("zone: Europe/Paris\n", "") + "durations:\n  delai: { from: commande_le, to: recu_le }\n"),
            TYPED).get(1);
        assertThat(create).contains(MetricCompiler.closedDurationSql("commande_le", "date", "recu_le", "timestamptz",
            "UTC") + " AS \"delai\"");
    }

    @Test
    void aColumnThatIsNoDateIsRefusedNamingTheDurationAndTheField() {
        assertThatThrownBy(() -> view("  delai: { from: fournisseur, to: recu_le }\n"))
            .isInstanceOf(FormulaRefusedException.class)
            .hasMessage("durations.delai.from: fournisseur is a text column; a duration needs a date or a timestamp");
        assertThatThrownBy(() -> view("  delai: { from: commande_le, to: qte }\n"))
            .isInstanceOf(FormulaRefusedException.class)
            .hasMessage("durations.delai.to: qte is a numeric column; a duration needs a date or a timestamp");
    }
}
