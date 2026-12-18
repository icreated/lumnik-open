package io.lumnik.hub.export;

import io.lumnik.common.unit.Conversion;
import io.lumnik.common.unit.UnitCatalogue;
import io.lumnik.common.unit.UnitRef;
import io.lumnik.hub.export.format.ColumnFormatter;
import io.lumnik.hub.unit.UnitSql;
import io.lumnik.hub.view.ColumnKind;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2508: a column read into its receiver's unit is projected converted under its own name; the filter and the order
 * read the view's column as it is — the order by its relation's name, which the output's same name would shadow.
 */
class EntitySnapshotSqlTest {

    @Test
    void aConvertedColumnIsProjectedConvertedAndOrderedAsItIs() {
        List<String> columns = List.of("code", "weight");
        Conversion kgToLb = UnitCatalogue.conversion(((UnitRef.Known) UnitRef.of("kg")).unit(),
            ((UnitRef.Known) UnitRef.of("lb")).unit());
        SnapshotShape shape = new SnapshotShape(columns, columns,
            Collections.nCopies(columns.size(), ColumnFormatter.IDENTITY),
            List.of(new ExportManifest.Filter("weight", List.of("1"))), Map.of("weight", kgToLb));
        String view = "connector.\"v_parcel\"";

        assertThat(EntitySnapshotStreamer.snapshotSql(view, shape, List.of(), List.of("code"), List.of(),
            Map.of("weight", ColumnKind.NUMBER))).isEqualTo("SELECT \"code\", "
                + UnitSql.fixed("\"weight\"", kgToLb) + " AS \"weight\" FROM " + view
                + " WHERE \"weight\"::numeric = ANY(?::numeric[])"
                + " ORDER BY \"code\" COLLATE \"C\" NULLS LAST, " + view + ".\"weight\" NULLS LAST");
    }
}
