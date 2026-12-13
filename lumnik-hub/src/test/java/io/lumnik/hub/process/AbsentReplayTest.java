package io.lumnik.hub.process;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.JoinedWindows.WindowRead;
import io.lumnik.hub.metric.MetricManifest;
import io.lumnik.hub.metric.MetricManifestParser;
import io.lumnik.hub.view.ViewFilter;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2304, ruling 10: a publication changing what a row with no group reads replays a row Process only when a line of its
 * condition reading a changed column can change its verdict. A line on the window columns of that read alone is judged
 * on the read before and after; any other line reading a changed column replays.
 */
class AbsentReplayTest {

    private static final String METRIC = "pc_croissance";
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final MetricManifest GROWTH = MetricManifestParser.INSTANCE.parse("""
        apiVersion: apps.lumnik.io/v1
        kind: Metric
        metadata:
          name: pc_croissance
        spec:
          scope: credit
          title: Croissance
          source: { entity: PcVente }
          materialize: true
          by: [client]
          measures:
            ca: { sum: montant, unit: EUR }
          periods:
            trimestre: { on: date_piece, period: quarter, compare: to_date, measures: [ca] }
        """);

    private static final EntityManifest CLIENTS = new EntityManifestParser().parse("""
        kind: Entity
        name: PcClient
        scopes: [credit]
        match: [client]
        sources:
          - table: t_pc_clients
            map: { client: client, seuil: seuil }
        joins:
          - metric: pc_croissance
            on: { client: client }
            map:
              trimestre_ca_current: ca_trim
              trimestre_ca_previous: ca_trim_prec
              trimestre_days: jours_trim
              trimestre_current_start: debut_trim
        formulas:
          recul: { formula: "ca_trim - ca_trim_prec", unit: EUR }
        """);

    /** The window the Process reads, as its watch lists it. */
    private static final WindowRead QUARTER = new WindowRead(METRIC, "trimestre", "jours_trim");

    private static WindowRead replayed(String line, JsonNode before, JsonNode now) {
        return replayed(List.of(line), before, now);
    }

    private static WindowRead replayed(List<String> lines, JsonNode before, JsonNode now) {
        return AbsentReplay.replayed(CLIENTS, lines.stream().map(ViewFilter::parseProcessCondition).toList(), METRIC,
            GROWTH, before, now, List.of(QUARTER), Instant.now());
    }

    /**
     * What a row with no group reads with {@code days} complete days in the quarter starting {@code start}, as a join's
     * memory stores it: each side 0 once a day is complete, unknown before.
     */
    private static JsonNode absent(int days, String start) {
        ObjectNode read = JSON.createObjectNode();
        read.put("ca_trim", days > 0 ? 0 : null);
        read.put("ca_trim_prec", days > 0 ? 0 : null);
        read.put("debut_trim", start);
        read.put("jours_trim", days);
        return read;
    }

    private static JsonNode day(int days) {
        return absent(days, "2026-10-01");
    }

    @Test
    void aThresholdStillMissedReplaysNothing() {
        assertThat(replayed("jours_trim>=20", day(3), day(4))).isNull();
    }

    @Test
    void aThresholdCrossedReplays() {
        assertThat(replayed("jours_trim>=20", day(19), day(20))).isEqualTo(QUARTER);
    }

    @Test
    void aSideFromUnknownToZeroReplays() {
        assertThat(replayed("ca_trim<1000", day(0), day(1))).isEqualTo(QUARTER);
    }

    @Test
    void aSideStillZeroReplaysNothing() {
        assertThat(replayed("ca_trim<1000", day(3), day(4))).isNull();
    }

    @Test
    void aLineBetweenASideAndChangedDaysReplays() {
        assertThat(replayed("ca_trim<{jours_trim}", day(3), day(4)))
            .as("0 < 3, then 0 < 4 for a row with no group; a row with a group reads its own side beside them")
            .isEqualTo(QUARTER);
    }

    @Test
    void aLineBesideAColumnOfTheRowReplays() {
        assertThat(replayed("jours_trim>={seuil}", day(3), day(4))).isEqualTo(QUARTER);
    }

    @Test
    void aLineOnAFormulaOverAChangedWindowReplays() {
        assertThat(replayed("recul<0", day(0), day(1))).isEqualTo(QUARTER);
    }

    @Test
    void aLineOnAChangedDateBoundReplays() {
        assertThat(replayed("debut_trim>=2026-01-01", absent(3, "2026-07-01"), absent(3, "2026-10-01")))
            .as("a date is not rebuilt: true both times, replayed all the same").isEqualTo(QUARTER);
    }

    /** #2301: a table's conditions are every band's lines; a column only a lower band's line reads still moves. */
    @Test
    void aLineOfAnyBandCanReplay() {
        List<String> table = List.of("ca_trim>=1000", "jours_trim>=20", "ca_trim>=100");   // the lines of two bands, the date one the lower's
        assertThat(replayed(table, day(19), day(20))).isEqualTo(QUARTER);
        assertThat(replayed(table, day(3), day(4))).as("no line can change its verdict").isNull();
    }
}
