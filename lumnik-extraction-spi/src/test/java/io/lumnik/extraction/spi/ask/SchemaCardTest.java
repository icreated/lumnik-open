package io.lumnik.extraction.spi.ask;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SchemaCardTest {

    SchemaCard card() {
        return new SchemaCard("atelier", List.of(
            new SchemaCard.Table("c_order", "Sales Order", List.of(
                new SchemaCard.Column("documentno", "text", "Document No"),
                new SchemaCard.Column("custcol_47", "text", "N° de chantier")
            ))
        ));
    }

    @Test
    void rendersTablesAndBusinessLabelsForThePrompt() {
        String p = card().toPrompt();
        assertThat(p).contains("c_order");
        assertThat(p).contains("Sales Order");
        assertThat(p).contains("custcol_47");
        assertThat(p).contains("N° de chantier");      // the moat: custom column labelled
        assertThat(p).contains("documentno");
    }

    /** #1974: a table with a point tells the model which two columns it is, and the function that measures it. */
    @Test
    void aTableWithAPointNamesItsColumnsAndTheDistanceFunction() {
        SchemaCard c = new SchemaCard("sites", List.of(new SchemaCard.Table("connector.v_customer", "Customer", List.of(
            new SchemaCard.Column("latitude", "numeric", "Latitude"),
            new SchemaCard.Column("longitude", "numeric", "Longitude")), null,
            List.of(new SchemaCard.Point("site", "latitude", "longitude")))));

        assertThat(c.toPrompt()).contains("  -- point \"site\" = (\"latitude\", \"longitude\"), WGS84 degrees. "
            + "Metres between two points, latitude first: connector.distance_m(lat1, lon1, lat2, lon2)\n");
    }

    /** #1974: a hub with no point declared sends the card it sent before — not a word about distance. */
    @Test
    void aTableWithoutAPointSaysNothingAboutDistance() {
        assertThat(card().toPrompt()).doesNotContain("distance_m").doesNotContain("point");
        assertThat(card().tables().getFirst().points()).isEmpty();
    }

    @Test
    void listsAllowedTableNames() {
        assertThat(card().tableNames()).containsExactly("c_order");
    }

    /**
     * A name is the one field of a card that everything downstream dereferences: two guards fold it to
     * lower case ({@code LeakGuard}, {@code UndocumentedColumnGuard}), five apply-time resolvers compare
     * it, and the renderer quotes it. A {@code null} there is not a degraded card, it is an unusable one
     * — and it used to travel: the render appended the literal {@code null} and the crash landed in a
     * guard, one model call later. Refusing it at construction is the shape that PREVENTS the whole
     * class rather than a null check per reader.
     *
     * <p>No code path produces one — {@code connector.dynamic_table.table_name} is NOT NULL and JSON
     * object keys cannot be null — so this closes a corrupt or hand-edited row, which is exactly the
     * input that reaches {@code SchemaCardStore.load} unvalidated.
     */
    @ParameterizedTest(name = "a column named {0} is refused at construction")
    @NullSource
    @ValueSource(strings = {"", "   "})
    void aColumnNameThatNamesNothingIsRefused(String name) {
        assertThatThrownBy(() -> new SchemaCard.Column(name, "text", "label"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("column name");
    }

    @ParameterizedTest(name = "a table named {0} is refused at construction")
    @NullSource
    @ValueSource(strings = {"", "   "})
    void aTableNameThatNamesNothingIsRefused(String name) {
        assertThatThrownBy(() -> new SchemaCard.Table(name, "label", List.of()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("table name");
    }

    /** #2670: the lists every reader walks are refused null, or holding a null, where the card is built. */
    @Test
    void aCardOrATableWithoutItsListIsRefused() {
        assertThatThrownBy(() -> new SchemaCard("s", null))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("tables must be a list with no null in it");
        assertThatThrownBy(() -> new SchemaCard("s", Arrays.asList((SchemaCard.Table) null)))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("tables must be a list with no null in it");
        assertThatThrownBy(() -> new SchemaCard.Table("connector.t", "label", null))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("columns must be a list with no null in it");
    }

    /** The label and the grounding stay optional — only the NAME is load-bearing. */
    @Test
    void everythingElseMayStillBeAbsent() {
        var c = new SchemaCard.Column("segment", null, null, null, null, null);
        assertThat(new SchemaCard("s", List.of(new SchemaCard.Table("connector.v", null, List.of(c))))
            .toPrompt()).contains("\"segment\"");
    }

    /** #2161: a table with no distribution reads as none, whichever way it is built, and the list is a copy. */
    @Test
    void aTableWithoutDistributionsHasNone() {
        List<SchemaCard.Column> cols = List.of(new SchemaCard.Column("a", "text", "a"));
        List<SchemaCard.Distribution> mutable = new ArrayList<>(List.of(
            new SchemaCard.Distribution("a", List.of(), List.of("a"))));

        assertThat(new SchemaCard.Table("t", "t", cols, null, List.of(), false, List.of(), null).distributions())
            .isEmpty();
        assertThat(new SchemaCard.Table("t", "t", cols, null, List.of(), false, List.of()).distributions()).isEmpty();
        SchemaCard.Table with = new SchemaCard.Table("t", "t", cols, null, List.of(), false, List.of(), mutable);
        mutable.clear();
        assertThat(with.distributions()).hasSize(1);
        assertThatThrownBy(() -> with.distributions().clear()).isInstanceOf(UnsupportedOperationException.class);
    }
}
