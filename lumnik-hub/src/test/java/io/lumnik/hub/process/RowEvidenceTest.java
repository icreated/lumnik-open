package io.lumnik.hub.process;

import io.lumnik.hub.entity.EntityManifest.ColumnMeta;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** #2411: each value a decision on a row cites, with the unit and the instant its Entity's column declares. */
class RowEvidenceTest {

    private static ColumnMeta reading(String unit, String observedAt) {
        return new ColumnMeta(null, null, null, null, null, null, unit, observedAt, null);
    }

    private static Map<String, Object> basin() {
        Map<String, Object> row = new HashMap<>();
        row.put("basin", "BAS-D");
        row.put("free_chlorine", new BigDecimal("0.90"));
        row.put("free_chlorine_unit", "mg/L");
        row.put("free_chlorine_observed_at", Timestamp.from(Instant.parse("2026-12-08T01:10:00Z")));   // as JDBC reads it
        row.put("ph", new BigDecimal("7.3"));
        row.put("ph_max", new BigDecimal("7.6"));
        row.put("cell_output_unit", "   ");
        return row;
    }

    @Test
    void eachValueIsCitedInOrderWithTheUnitAndTheInstantItsColumnDeclares() {
        Map<String, ColumnMeta> columns = Map.of(
            "free_chlorine", reading("{free_chlorine_unit}", "free_chlorine_observed_at"),
            "ph_max", reading("pH", null));
        List<Map<String, Object>> values = RowEvidence.values(new LinkedHashSet<>(List.of("free_chlorine", "ph_max",
            "basin")), basin(), columns);

        assertThat(values).extracting(v -> v.get("column")).containsExactly("free_chlorine", "ph_max", "basin");
        assertThat(values.get(0)).containsEntry("value", new BigDecimal("0.90")).containsEntry("unit", "mg/L")
            .containsEntry("observed_at", "2026-12-08T01:10:00Z");
        assertThat(values.get(1)).containsEntry("unit", "pH").containsEntry("observed_at", null);
        assertThat(values.get(2)).as("a column that declares nothing")
            .containsEntry("value", "BAS-D").containsEntry("unit", null).containsEntry("observed_at", null);
    }

    @Test
    void aUnitOrAnInstantTheRowDoesNotHoldIsNull() {
        Map<String, Object> row = basin();
        row.put("free_chlorine_unit", null);
        row.put("free_chlorine_observed_at", null);
        Map<String, ColumnMeta> columns = Map.of(
            "free_chlorine", reading("{free_chlorine_unit}", "free_chlorine_observed_at"),
            "ph", reading("{cell_output_unit}", null));
        List<Map<String, Object>> values = RowEvidence.values(new LinkedHashSet<>(List.of("free_chlorine", "ph")), row,
            columns);

        assertThat(values.get(0)).containsEntry("unit", null).containsEntry("observed_at", null);
        assertThat(values.get(1)).as("a blank unit is none").containsEntry("unit", null);
    }
}
