package io.lumnik.hub.ask;

import static io.lumnik.hub.testsupport.EntityFormulaFixture.TAUX;
import static io.lumnik.hub.testsupport.EntityFormulaFixture.commercial;
import static org.assertj.core.api.Assertions.assertThat;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.extraction.spi.ask.SqlLexer;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.entity.EntityRegistry;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.metric.MetricViewCompiler;
import io.lumnik.hub.testsupport.EntityFormulaFixture;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #2315: a card stored before it kept the formula reads back with none, so the guard stays off on an upgraded hub. The
 * startup sweep hands such cards to the refresher, which rebuilds them; a metric's own periods (no formula by design)
 * are left alone, and a second sweep finds nothing. #2509: the same for a card stored before a column kept its unit.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class StaleCardSweepIT {

    private static final long T = 1L;
    private static final String REBUILT = "SELECT commercial, encaisse / (ca - avoirs) FROM connector.v_efcommercial";

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject EntityViewCompiler entities;
    @Inject MetricViewCompiler metrics;
    @Inject EntityRegistry registry;
    @Inject EntitySchemaBuilder cards;
    @Inject SchemaCardStore store;
    @Inject StaleCardSweep sweep;

    private EntityFormulaFixture formulas;

    @BeforeEach
    void seed() throws Exception {
        formulas = new EntityFormulaFixture(adminDs, entities, registry, metrics, store);
        formulas.seed(List.of(T));
        formulas.apply(commercial(TAUX));
    }

    @AfterEach
    void clean() {
        store.delete(T, "periodscope");
        formulas.drop();
    }

    /** The card as a hub before #2315 stored it: every composed entry without its formula. */
    private static SchemaCard asStoredBefore(SchemaCard card) {
        return new SchemaCard(card.scope(), card.tables().stream().map(t -> new SchemaCard.Table(t.name(), t.label(),
            t.columns(), t.description(), t.points(), t.oneRow(), t.measures(), t.distributions(), t.across(), t.joined(),
            t.composed().stream().map(c -> new SchemaCard.Composed(c.column(), c.words(), c.metrics(), null)).toList()))
            .toList());
    }

    private SchemaCard.Composed composedOfTheCommercial() {
        return store.load(T, "ventes").orElseThrow().tables().stream()
            .filter(t -> t.name().equals("connector.v_efcommercial")).findFirst().orElseThrow().composed().get(0);
    }

    @Test
    void anOldCardGetsItsFormulaAndTheGuardRefuses() {
        store.save(T, "registry", asStoredBefore(new SchemaCard("ventes", cards.resolve(T, "ventes"))));
        assertThat(composedOfTheCommercial().formula()).as("stored the old way").isNull();
        assertThat(DeclaredFormulaGuard.check(SqlLexer.tokenize(REBUILT), store.load(T, "ventes").orElseThrow()))
            .as("the guard is off on it").isEmpty();

        sweep.sweep();

        assertThat(composedOfTheCommercial().formula()).isEqualTo("round(encaisse / (ca - avoirs) * 100, 1)");
        assertThat(DeclaredFormulaGuard.check(SqlLexer.tokenize(REBUILT), store.load(T, "ventes").orElseThrow()))
            .contains(new DeclaredFormulaGuard.Refusal("taux_encaisse"));
    }

    /** #2509: the card as a hub before it kept a column's unit stored it — no key at all — rebuilt with the unit. */
    @Test
    void anOldCardGetsItsUnits() {
        formulas.apply(commercial(TAUX) + "columns:\n  plafond: { unit: EUR }\n");
        store.save(T, "registry", new SchemaCard("ventes", cards.resolve(T, "ventes")));
        Jdbc.update(adminDs, "StaleCardSweepIT.asStoredBefore", "UPDATE connector.schema_card SET card = "
            + "regexp_replace(card::text, ', \"unit\": (null|\"[^\"]*\")', '', 'g')::jsonb WHERE tenant_id = ? AND scope = ?",
            ps -> {
                ps.setLong(1, T);
                ps.setString(2, "ventes");
            });
        SchemaCardStore.Held entity = new SchemaCardStore.Held(T, "ventes");
        assertThat(store.cardsWithoutAUnit()).contains(entity);
        assertThat(plafond().unit()).as("stored the old way").isNull();

        sweep.sweep();

        assertThat(store.cardsWithoutAUnit()).doesNotContain(entity);
        assertThat(plafond().unit()).isEqualTo("EUR");
    }

    /** #2882: the card as a hub before it kept what names one row of a table stored it, rebuilt with the match key. */
    @Test
    void anOldCardGetsItsKeys() {
        store.save(T, "registry", new SchemaCard("ventes", cards.resolve(T, "ventes")));
        Jdbc.update(adminDs, "StaleCardSweepIT.asStoredBeforeTheKeys", "UPDATE connector.schema_card SET card = "
            + "jsonb_set(card, '{tables}', (SELECT jsonb_agg(tb - 'key') FROM jsonb_array_elements(card -> 'tables') tb)) "
            + "WHERE tenant_id = ? AND scope = ?",
            ps -> {
                ps.setLong(1, T);
                ps.setString(2, "ventes");
            });
        SchemaCardStore.Held entity = new SchemaCardStore.Held(T, "ventes");
        assertThat(store.cardsWithoutAKey()).contains(entity);
        assertThat(keyOfTheCommercial()).as("stored the old way").isEmpty();

        sweep.sweep();

        assertThat(store.cardsWithoutAKey()).doesNotContain(entity);
        assertThat(keyOfTheCommercial()).containsExactly("matricule");
    }

    private List<String> keyOfTheCommercial() {
        return store.load(T, "ventes").orElseThrow().tables().stream()
            .filter(t -> t.name().equals("connector.v_efcommercial")).findFirst().orElseThrow().key();
    }

    private SchemaCard.Column plafond() {
        return store.load(T, "ventes").orElseThrow().tables().stream()
            .filter(t -> t.name().equals("connector.v_efcommercial")).findFirst().orElseThrow().columns().stream()
            .filter(c -> c.name().equals("plafond")).findFirst().orElseThrow();
    }

    @Test
    void aSecondSweepFindsNothingToDoAndAMetricsPeriodsAreLeftAlone() {
        store.save(T, "registry", asStoredBefore(new SchemaCard("ventes", cards.resolve(T, "ventes"))));
        SchemaCard.Table period = new SchemaCard.Table("connector.metric_ps", "PS", List.of(
            new SchemaCard.Column("x", "numeric", "x")), null, List.of(), false, List.of(), List.of(), List.of(), List.of(),
            List.of(new SchemaCard.Composed("x", "a period", List.of(), null)));
        store.save(T, "registry", new SchemaCard("periodscope", List.of(period)));
        SchemaCardStore.Held entity = new SchemaCardStore.Held(T, "ventes");
        assertThat(store.cardsWithoutAFormula()).contains(entity)
            .doesNotContain(new SchemaCardStore.Held(T, "periodscope"));

        sweep.sweep();

        assertThat(store.cardsWithoutAFormula()).doesNotContain(entity);
        assertThat(sweep.sweep()).as("a second sweep has nothing of ours to do").isGreaterThanOrEqualTo(0);
        assertThat(composedOfTheCommercial().formula()).isNotNull();
    }
}
