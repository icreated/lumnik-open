package io.lumnik.hub.ask;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/** The anti-join rule is read only by a question about a reference to a row that does not exist (#2124). */
class OrphanReferenceIntentTest {

    @ParameterizedTest
    @ValueSource(strings = {
        "Quels horaires citent un arrêt qui n'existe pas ?", "Quels horaires citent un arrêt qui n’existe pas ?",
        "Quels horaires ont un identifiant d'arrêt absent de la liste des arrêts ?",
        "Quels horaires de passage citent un identifiant d'arrêt inconnu ?",
        "Quels horaires renvoient à un arrêt introuvable ?",
        "Quels horaires ont un arrêt qui n'est pas dans la liste des arrêts ?",
        "Quelles commandes citent un client inexistant ?", "Quelles commandes sont orphelines ?",
        "Les factures dont le client n'existe plus",
        "Which stop times name a stop that does not exist?", "Which orders name a customer that doesn't exist?",
        "Which orders reference an unknown customer?", "List the orphan stop times", "Which orders name a non-existent customer?"})
    void a_missing_reference_is_one(String q) {
        assertThat(OrphanReferenceIntent.in(q)).as(q).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        // the reverse anti-join, which the hub already writes
        "Quels arrêts ne sont desservis par aucun horaire ?", "Which customers have no order?",
        "Quels horaires desservent l'arrêt S-MAIRIE ?", "Combien d'arrêts existent ?", "Liste des arrêts",
        "Which stops exist?",
        // "inconnu", "unknown", "absent" describing a value, not a reference
        "Quelles commandes ont un statut inconnu ?", "Which customers have an unknown status?",
        "Quels salariés sont absents du 3 au 5 ?", "Quels clients ont un code postal inconnu ?",
        "Which customers have an unknown zip code?", "Which fields are missing from the invoice?",
        "Combien d'enfants dans l'orphelinat ?", "Which orphanages are open?"})
    void any_other_question_is_not_one(String q) {
        assertThat(OrphanReferenceIntent.in(q)).as(q).isFalse();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = "  ")
    void a_missing_question_is_not_one(String q) {
        assertThat(OrphanReferenceIntent.in(q)).isFalse();
    }
}
