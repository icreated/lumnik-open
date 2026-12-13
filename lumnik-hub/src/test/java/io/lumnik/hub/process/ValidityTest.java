package io.lumnik.hub.process;

import io.lumnik.hub.entity.EntityManifestParser;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2419: a value past its validity reads as unknown — empty for the lines — so the subject keeps its band; its row is
 * otherwise as read.
 */
class ValidityTest {

    private static final Validity POOL = Validity.of(new EntityManifestParser().parse("""
        kind: Entity
        name: Basin
        match: [basin]
        columns:
          free_chlorine: { observed_at: seen, valid_for: "{hours}h" }
          ph: { observed_at: ph_seen, valid_for: 30m }
        sources:
          - table: t_reading
            map: { basin: basin, free_chlorine: free_chlorine, seen: seen, hours: hours, ph: ph, ph_seen: ph_seen }
        """));

    private static final Instant NOW = Instant.parse("2026-12-09T07:00:00Z");

    private static Map<String, Object> basin(String seen, Object hours, String phSeen) {
        Map<String, Object> row = new HashMap<>();
        row.put("basin", "BAS-D");
        row.put("free_chlorine", new BigDecimal("0.9"));
        row.put("seen", seen == null ? null : Timestamp.from(Instant.parse(seen)));
        row.put("hours", hours);
        row.put("ph", new BigDecimal("7.3"));
        row.put("ph_seen", phSeen == null ? null : Timestamp.from(Instant.parse(phSeen)));
        return row;
    }

    @Test
    void aFreshReadingIsReadAsItIs() {
        Map<String, Object> row = basin("2026-12-08T20:00:00Z", 12, "2026-12-09T06:40:00Z");
        assertThat(POOL.masked(row, NOW)).isEqualTo(row);
        assertThat(POOL.masked(basin("2026-12-08T19:00:00Z", 12, "2026-12-09T06:30:00Z"), NOW))
            .as("exactly as old as allowed: still attested").containsEntry("free_chlorine", new BigDecimal("0.9"))
            .containsEntry("ph", new BigDecimal("7.3"));
    }

    @Test
    void aReadingPastItsValidityIsEmptyAndOnlyIt() {
        Map<String, Object> row = basin("2026-12-08T01:10:00Z", 12, "2026-12-09T06:40:00Z");
        Map<String, Object> masked = POOL.masked(row, NOW);
        assertThat(masked).containsEntry("free_chlorine", null).containsEntry("ph", new BigDecimal("7.3"))
            .containsEntry("seen", row.get("seen"));
        assertThat(row).as("the row read is left as it is").containsEntry("free_chlorine", new BigDecimal("0.9"));
        assertThat(POOL.masked(basin("2026-12-09T06:40:00Z", 12, "2026-12-09T06:29:59Z"), NOW))
            .containsEntry("ph", null).containsEntry("free_chlorine", new BigDecimal("0.9"));
    }

    @Test
    void noInstantOrNoDurationIsNeverAttested() {
        assertThat(POOL.masked(basin(null, 12, "2026-12-09T06:40:00Z"), NOW)).containsEntry("free_chlorine", null);
        assertThat(POOL.masked(basin("2026-12-09T06:40:00Z", null, "2026-12-09T06:40:00Z"), NOW))
            .containsEntry("free_chlorine", null);
        assertThat(POOL.masked(basin("2026-12-09T06:40:00Z", "douze", "2026-12-09T06:40:00Z"), NOW))
            .containsEntry("free_chlorine", null);
    }

    /** A formula of the Entity computed from a stale reading is no fresher than it: empty too, and only it. */
    @Test
    void aFormulaOverAStaleReadingIsEmptyToo() {
        Validity v = Validity.of(new EntityManifestParser().parse("""
            kind: Entity
            name: Basin
            match: [basin]
            columns:
              free_chlorine: { observed_at: seen, valid_for: 12h }
            formulas:
              margin: { formula: "free_chlorine - chlorine_min", unit: mg/L }
              doubled: { formula: "margin * 2", unit: mg/L }
              level: { formula: "ph * 1", unit: pH }
            sources:
              - table: t_reading
                map: { basin: basin, free_chlorine: free_chlorine, seen: seen, chlorine_min: chlorine_min, ph: ph }
            """));
        Map<String, Object> row = basin("2026-12-08T01:10:00Z", 12, "2026-12-09T06:40:00Z");
        row.put("margin", new BigDecimal("0.3"));
        row.put("doubled", new BigDecimal("0.6"));
        row.put("level", new BigDecimal("7.3"));
        assertThat(v.masked(row, NOW)).containsEntry("free_chlorine", null).containsEntry("margin", null)
            .containsEntry("doubled", null).containsEntry("level", new BigDecimal("7.3"));
    }

    @Test
    void noneMasksNothing() {
        Map<String, Object> row = basin(null, null, null);
        assertThat(Validity.NONE.masked(row, NOW)).isSameAs(row);
    }
}
