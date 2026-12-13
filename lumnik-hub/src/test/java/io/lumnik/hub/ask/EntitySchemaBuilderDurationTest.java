package io.lumnik.hub.ask;

import static org.assertj.core.api.Assertions.assertThat;

import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityManifestParser;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * #2399: an Entity's duration is on the card as a column of the row — a number of days the chat names, filters on and
 * averages — with its label and its rule in a metric's words; never a figure the card forbids to add or average.
 */
class EntitySchemaBuilderDurationTest {

    private static final String LINES = """
        kind: Entity
        name: Ligne
        match: [ligne]
        scopes: [achats]
        zone: Europe/Paris
        sources:
          - table: t_lignes
            map: { ligne: ligne, commande_le: commande_le, recu_le: recu_le, promis_le: promis_le }
        durations:
          delai: { from: commande_le, to: recu_le }
          retard: { from: promis_le, to: recu_le }
        """;

    private static List<SchemaCard.Column> card(String yaml) {
        List<SchemaCard.Column> cols = new ArrayList<>();
        EntitySchemaBuilder.durationColumns(new EntityManifestParser().parse(yaml), Map.of("delai", "integer"), cols);
        return cols;
    }

    @Test
    void aDurationIsAColumnOfTheRowWithItsRule() {
        List<SchemaCard.Column> cols = card(LINES);

        assertThat(cols).extracting(SchemaCard.Column::name).containsExactly("delai", "retard");
        SchemaCard.Column delai = cols.get(0);
        assertThat(delai.pgType()).isEqualTo("integer");
        assertThat(delai.label()).isEqualTo("delai");
        assertThat(delai.description()).isEqualTo("a duration declared on Ligne: days from commande_le to recu_le "
            + "(Europe/Paris), an open line left empty — a whole number of days on each row");
        assertThat(delai.description()).doesNotContain(AskSentences.ROW_FORMULA.strip());
        assertThat(cols.get(1).pgType()).as("typed as the view's days before the view is read").isEqualTo("integer");
    }

    @Test
    void itsLabelAndDescriptionAreTheIntegratorsWhenDeclared() {
        List<SchemaCard.Column> cols = card(LINES + """
            columns:
              delai: { label: Délai de livraison, description: jours entre la commande et la réception, example: "12" }
            """);

        SchemaCard.Column delai = cols.get(0);
        assertThat(delai.label()).isEqualTo("Délai de livraison");
        assertThat(delai.description()).isEqualTo("jours entre la commande et la réception — a duration declared on "
            + "Ligne: days from commande_le to recu_le (Europe/Paris), an open line left empty — a whole number of days "
            + "on each row");
        assertThat(delai.example()).isEqualTo("12");
    }
}
