package io.lumnik.hub.ask;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.extraction.spi.ask.NoSchemaException;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

@QuarkusTest
class SchemaCardStoreIT {

    @Inject SchemaCardStore store;

    @Inject
    @DataSource("admin")
    AgroalDataSource adminDs;

    @Test
    void savesAndLoadsByScope() {
        long tenant = 4242L;
        SchemaCard card = new SchemaCard("atelier", List.of(
            new SchemaCard.Table("c_order", "Sales Order",
                List.of(new SchemaCard.Column("custcol_47", "text", "N° de chantier")))));

        store.save(tenant, "legacy-erp", card);
        Optional<SchemaCard> loaded = store.load(tenant, "atelier");

        assertThat(loaded).isPresent();
        assertThat(loaded.get().tableNames()).containsExactly("c_order");
        assertThat(loaded.get().toPrompt()).contains("N° de chantier");
    }

    /**
     * #2150: a metric of one row stays one on the stored card, its measures with it; a card stored before the fields
     * reads as not one, with none. A table that is not a metric is stored without either: as it was before them.
     */
    @Test
    void aOneRowMetricSurvivesTheRoundTrip() {
        long tenant = 4244L;
        List<SchemaCard.Column> n = List.of(new SchemaCard.Column("n", "bigint", "n"));
        store.save(tenant, "legacy-erp", new SchemaCard("metrics", List.of(
            new SchemaCard.Table("connector.metric_total", "Total", n, null, List.of(), true, List.of("n")),
            new SchemaCard.Table("connector.metric_by_segment", "By segment", n, null, List.of(), false, List.of("n")),
            new SchemaCard.Table("connector.v_order", "Order", n))));

        assertThat(store.load(tenant, "metrics").orElseThrow().tables()).extracting(SchemaCard.Table::oneRow,
            SchemaCard.Table::measures).containsExactly(tuple(true, List.of("n")), tuple(false, List.of("n")),
            tuple(false, List.of()));
        List<String> raw = rawTables(tenant, "metrics");
        assertThat(raw.get(0)).contains("\"oneRow\": true", "\"measures\": [\"n\"]");
        assertThat(raw.get(1)).contains("\"measures\": [\"n\"]").doesNotContain("oneRow");
        assertThat(raw.get(2)).doesNotContain("oneRow", "measures");

        insertRawCard(tenant, "before", "{\"scope\":\"before\",\"tables\":[{\"name\":\"connector.metric_total\","
            + "\"label\":\"Total\",\"columns\":[{\"name\":\"n\",\"pgType\":\"bigint\",\"label\":\"n\"}]}]}");
        assertThat(store.load(tenant, "before").orElseThrow().tables().getFirst()).satisfies(t -> {
            assertThat(t.oneRow()).isFalse();
            assertThat(t.measures()).isEmpty();
        });
    }

    /**
     * #2161: a class distribution is stored only when the table has one, and a card stored before it reads with none.
     */
    @Test
    void aCardStoredBeforeDistributionsReadsWithNone() {
        long tenant = 4245L;
        List<SchemaCard.Column> n = List.of(new SchemaCard.Column("abc_class", "text", "abc_class"));
        SchemaCard.Distribution distribution = new SchemaCard.Distribution("abc_class", List.of("warehouse"),
            List.of("abc_class", "abc_class_count"));
        store.save(tenant, "legacy-erp", new SchemaCard("metrics", List.of(
            new SchemaCard.Table("connector.metric_stock", "Stock", n, null, List.of(), false, List.of("abc_class"),
                List.of(distribution)),
            new SchemaCard.Table("connector.metric_total", "Total", n, null, List.of(), true, List.of("abc_class")))));

        assertThat(store.load(tenant, "metrics").orElseThrow().tables()).extracting(SchemaCard.Table::distributions)
            .containsExactly(List.of(distribution), List.of());
        List<String> raw = rawTables(tenant, "metrics");
        assertThat(raw.get(0)).contains("\"distributions\"");
        assertThat(raw.get(1)).doesNotContain("distributions");

        insertRawCard(tenant, "before", "{\"scope\":\"before\",\"tables\":[{\"name\":\"connector.metric_stock\","
            + "\"label\":\"Stock\",\"columns\":[{\"name\":\"abc_class\",\"pgType\":\"text\",\"label\":\"abc_class\"}],"
            + "\"measures\":[\"abc_class\"]}]}");
        assertThat(store.load(tenant, "before").orElseThrow().tables().getFirst().distributions()).isEmpty();
    }

    /**
     * #2187: a metric's across columns are stored apart from its measures, only when it has some; a card stored before
     * them reads with none.
     */
    @Test
    void theAcrossColumnsAreStoredApartFromTheMeasures() {
        long tenant = 4246L;
        List<SchemaCard.Column> columns = List.of(new SchemaCard.Column("v", "numeric", "v"),
            new SchemaCard.Column("v_rank", "bigint", "v_rank"));
        store.save(tenant, "legacy-erp", new SchemaCard("metrics", List.of(
            new SchemaCard.Table("connector.metric_ranked", "Ranked", columns, null, List.of(), false, List.of("v"),
                List.of(), List.of("v_rank")),
            new SchemaCard.Table("connector.metric_plain", "Plain", columns, null, List.of(), false, List.of("v")))));

        assertThat(store.load(tenant, "metrics").orElseThrow().tables()).extracting(SchemaCard.Table::measures,
            SchemaCard.Table::across).containsExactly(tuple(List.of("v"), List.of("v_rank")), tuple(List.of("v"), List.of()));
        List<String> raw = rawTables(tenant, "metrics");
        assertThat(raw.get(0)).contains("\"across\": [\"v_rank\"]");
        assertThat(raw.get(1)).doesNotContain("across");

        insertRawCard(tenant, "before", "{\"scope\":\"before\",\"tables\":[{\"name\":\"connector.metric_ranked\","
            + "\"label\":\"Ranked\",\"columns\":[{\"name\":\"v\",\"pgType\":\"numeric\",\"label\":\"v\"}],"
            + "\"measures\":[\"v\"]}]}");
        assertThat(store.load(tenant, "before").orElseThrow().tables().getFirst().across()).isEmpty();
    }

    /**
     * #2288: an Entity's columns joined from metrics are stored with where each comes from, only when it has some; a
     * card stored before them reads with none.
     */
    @Test
    void theJoinedColumnsAreStoredWithTheirOrigin() {
        long tenant = 4247L;
        List<SchemaCard.Column> columns = List.of(new SchemaCard.Column("code", "text", "code"),
            new SchemaCard.Column("open_amount", "numeric", "open_amount"));
        SchemaCard.Joined joined = new SchemaCard.Joined("open_amount", "open_by_customer", "En cours par client",
            List.of("code"), List.of("code"), "sum(amount) (EUR)", true);
        store.save(tenant, "legacy-erp", new SchemaCard("joins", List.of(
            new SchemaCard.Table("connector.v_customerexposure", "CustomerExposure", columns, null, List.of(), false,
                List.of(), List.of(), List.of(), List.of(joined)),
            new SchemaCard.Table("connector.v_plain", "Plain", columns))));

        assertThat(store.load(tenant, "joins").orElseThrow().tables()).extracting(SchemaCard.Table::joined)
            .containsExactly(List.of(joined), List.of());
        assertThat(rawTables(tenant, "joins").get(1)).doesNotContain("joined");

        insertRawCard(tenant, "before-joins", "{\"scope\":\"before-joins\",\"tables\":[{\"name\":\"connector.v_x\","
            + "\"label\":\"X\",\"columns\":[{\"name\":\"code\",\"pgType\":\"text\",\"label\":\"code\"}]}]}");
        assertThat(store.load(tenant, "before-joins").orElseThrow().tables().getFirst().joined()).isEmpty();
    }

    /**
     * #2300: an Entity's formulas are stored with the metrics each is composed from, only when it has some; a card
     * stored before them reads with none.
     */
    @Test
    void theFormulasAreStoredWithTheirMetrics() {
        long tenant = 4248L;
        List<SchemaCard.Column> columns = List.of(new SchemaCard.Column("commercial", "text", "commercial"),
            new SchemaCard.Column("taux_encaisse", "numeric", "taux_encaisse"));
        SchemaCard.Composed composed = new SchemaCard.Composed("taux_encaisse",
            "formula(encaisse / ca) (%); encaisse ← ef_encaisse: sum(montant), by commercial",
            List.of("ef_encaisse", "ef_ventes"), "encaisse / ca");
        store.save(tenant, "legacy-erp", new SchemaCard("formulas", List.of(
            new SchemaCard.Table("connector.v_efcommercial", "EfCommercial", columns, null, List.of(), false, List.of(),
                List.of(), List.of(), List.of(), List.of(composed)),
            new SchemaCard.Table("connector.v_plain", "Plain", columns))));

        assertThat(store.load(tenant, "formulas").orElseThrow().tables()).extracting(SchemaCard.Table::composed)
            .containsExactly(List.of(composed), List.of());
        assertThat(rawTables(tenant, "formulas").get(1)).doesNotContain("composed");

        insertRawCard(tenant, "before-formulas", "{\"scope\":\"before-formulas\",\"tables\":[{\"name\":\"connector.v_x\","
            + "\"label\":\"X\",\"columns\":[{\"name\":\"code\",\"pgType\":\"text\",\"label\":\"code\"}]}]}");
        assertThat(store.load(tenant, "before-formulas").orElseThrow().tables().getFirst().composed()).isEmpty();
    }

    /** The stored tables as PostgreSQL prints each jsonb object. */
    private List<String> rawTables(long tenant, String scope) {
        return Jdbc.query(adminDs, "SchemaCardStoreIT.rawTables", "SELECT t::text FROM connector.schema_card, "
            + "jsonb_array_elements(card -> 'tables') AS t WHERE tenant_id = ? AND scope = ?", ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, scope);
            }, rs -> rs.getString(1));
    }

    @Test
    void loadMissingScopeReturnsEmpty() {
        assertThat(store.load(4242L, "does-not-exist")).isEmpty();
    }

    /**
     * The unvalidated path. `SchemaCardStore` deserializes raw JSONB, so a corrupt or hand-edited row
     * is the one input that can carry a name no builder could write — and every reader of a card
     * dereferences that name. It used to reach them: the prompt rendered the literal `null`, the model
     * was called and paid for, and the crash landed in `LeakGuard` or `UndocumentedColumnGuard` as an
     * anonymous 500. The record refuses such a name now, and the store turns that refusal into the same
     * TYPED exception the chat door already renders as an honest 409.
     */
    @Test
    void aCorruptStoredCardIsRefusedByNameRatherThanCrashingLater() {
        long tenant = 4243L;
        insertRawCard(tenant, "corrupt-scope",
            "{\"scope\":\"corrupt-scope\",\"tables\":[{\"name\":\"connector.t_x\",\"label\":\"x\","
                + "\"columns\":[{\"name\":null,\"pgType\":\"text\",\"label\":\"x\"}]}]}");

        assertThatThrownBy(() -> store.load(tenant, "corrupt-scope"))
            .as("a card that cannot be read is owed a refusal that names the scope and the cause")
            .isInstanceOf(NoSchemaException.class)
            .hasMessageContaining("corrupt-scope")
            .hasMessageContaining("column name")
            .hasMessageContaining("discovery");
    }

    /** Writes a card as raw JSONB, bypassing {@code save} — the only way to make an unreadable row. */
    private void insertRawCard(long tenant, String scope, String json) {
        try (var c = adminDs.getConnection(); var st = c.prepareStatement(
                "INSERT INTO connector.schema_card (tenant_id, scope, source_type, card, discovered) "
                    + "VALUES (?, ?, 'test', ?::jsonb, true) "
                    + "ON CONFLICT (tenant_id, scope) DO UPDATE SET card = EXCLUDED.card")) {
            st.setLong(1, tenant);
            st.setString(2, scope);
            st.setString(3, json);
            st.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("seeding a corrupt card failed", e);
        }
    }
}
