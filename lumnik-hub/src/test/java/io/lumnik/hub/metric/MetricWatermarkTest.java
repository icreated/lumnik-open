package io.lumnik.hub.metric;

import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.metric.MetricWatermark.Dated;
import io.lumnik.hub.metric.MetricWatermark.Joined;
import io.lumnik.hub.metric.MetricWatermark.Landed;
import io.lumnik.hub.metric.MetricWatermark.Watermark;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MetricWatermarkTest {

    @Test
    void the_source_tables_are_the_sources_then_the_joins_schema_qualified_case_kept() {
        var m = new EntityManifestParser().parse("""
            kind: Entity
            name: AcmeLine
            match: [line_id]
            sources:
              - table: t_bl
                map: { line_id: line_id, stage: stage }
              - table: t_CC
                map: { line_id: line_id, order_no: order_no }
            joins:
              - table: t_ca
                from: order_no
                to: order_no
                map: { po: acknowledged_po }
            """);
        assertThat(MetricWatermark.tables(m)).containsExactly("connector.t_bl", "connector.t_CC", "connector.t_ca");
    }

    @Test
    void the_json_is_canonical_keys_sorted_and_null_for_no_landed_run() {
        UUID run = UUID.fromString("00000000-0000-0000-0000-000000002156");
        TreeMap<String, Landed> sources = new TreeMap<>();
        sources.put("connector.t_b", null);
        sources.put("connector.t_a", new Landed(run, Instant.parse("2026-11-23T10:00:00.123456Z")));
        Watermark w = new Watermark(sources, new TreeMap<>(), Instant.parse("2026-11-23T10:00:00.123456Z"), null);
        assertThat(w.json()).isEqualTo("{\"connector.t_a\":{\"run\":\"" + run + "\",\"endedAt\":"
            + "\"2026-11-23T10:00:00.123456Z\"},\"connector.t_b\":null}");
        assertThat(new Watermark(new TreeMap<>(), new TreeMap<>(), null, null).json()).isEqualTo("{}");
    }

    /**
     * #2349: the joined results beside the tables, in both watermarks, under a key no table takes; none, the json of a
     * metric without one is the same as before, so its generations are neither owed nor advanced on an upgrade.
     */
    @Test
    void the_joined_results_are_beside_the_tables_and_absent_without_one() {
        TreeMap<String, Landed> sources = new TreeMap<>();
        sources.put("connector.t_a", null);
        TreeMap<String, Joined> joined = new TreeMap<>();
        joined.put("echu", new Joined(42, Instant.parse("2026-12-07T06:00:00Z"), id("echu")));
        joined.put("absent", null);
        Watermark w = new Watermark(sources, joined, null, null);

        assertThat(w.json())
            .isEqualTo("{\"connector.t_a\":null,\"joined\":{\"absent\":null,\"echu\":\"2026-12-07T06:00:00Z\"}}");
        TreeMap<String, Long> counts = new TreeMap<>(Map.of("connector.t_a", 3L));
        assertThat(new MetricMutations.Digest(counts, joined).json())
            .isEqualTo("{\"connector.t_a\":3,\"joined\":{\"absent\":null,\"echu\":42}}");
        assertThat(new MetricMutations.Digest(counts, new TreeMap<>()).json()).isEqualTo("{\"connector.t_a\":3}");
    }

    /** #2349: the oldest of the tables' date and each joined result's; one without a date leaves none. */
    @Test
    void the_date_is_the_oldest_of_the_tables_and_each_joined_result() {
        Instant tables = Instant.parse("2026-12-09T06:00:00Z");
        Instant older = Instant.parse("2026-12-07T06:00:00Z");

        assertThat(at(MetricWatermark.oldest(dated(tables), Map.of()))).isEqualTo(tables);
        assertThat(at(MetricWatermark.oldest(dated(tables), Map.of("a", new Joined(1, older, id("a"))))))
            .isEqualTo(older);
        assertThat(at(MetricWatermark.oldest(dated(older), Map.of("a", new Joined(1, tables, id("a"))))))
            .isEqualTo(older);
        assertThat(at(MetricWatermark.oldest(dated(tables), Map.of("a", new Joined(1, null, id("a")))))).isNull();
        Map<String, Joined> none = new TreeMap<>();
        none.put("a", null);
        assertThat(at(MetricWatermark.oldest(dated(tables), none))).isNull();
        assertThat(at(MetricWatermark.oldest(null, Map.of("a", new Joined(1, older, id("a")))))).isNull();
    }

    /**
     * #2400: the source holding the date is decided with it: the tables' stream, or a joined result named as its
     * metric. On a tie, the tables' stream, then the first metric in name order.
     */
    @Test
    void the_source_that_holds_the_date_is_decided_with_it() {
        Instant tables = Instant.parse("2026-12-09T06:00:00Z");
        Instant older = Instant.parse("2026-12-07T06:00:00Z");
        HeldBy stream = new HeldBy.Stream(UUID.fromString("00000000-0000-0000-0000-000000002400"),
            UUID.fromString("00000000-0000-0000-0000-0000000024e1"));
        TreeMap<String, Joined> joined = new TreeMap<>();
        joined.put("b_late", new Joined(2, tables, id("b_late")));
        joined.put("a_old", new Joined(1, older, id("a_old")));
        joined.put("c_old", new Joined(3, older, id("c_old")));

        assertThat(MetricWatermark.oldest(new Dated(tables, stream), Map.of()).heldBy()).isEqualTo(stream);
        assertThat(MetricWatermark.oldest(new Dated(tables, stream), joined))
            .isEqualTo(new Dated(older, new HeldBy.Metric(id("a_old"))));
        assertThat(MetricWatermark.oldest(new Dated(older, stream), joined).heldBy())
            .as("a tie keeps the tables' source").isEqualTo(stream);
    }

    /**
     * #2400, the one rule: the first candidate in the canonical order wins a tie — the tables' source, then the metrics
     * by name, as every caller hands them; any candidate without a date leaves none.
     */
    @Test
    void one_rule_decides_the_holder_the_first_wins_a_tie() {
        Instant at = Instant.parse("2026-02-27T07:00:00Z");
        Dated alpha = new Dated(at, new HeldBy.Metric(id("alpha")));
        Dated zeta = new Dated(at, new HeldBy.Metric(id("zeta")));
        assertThat(MetricWatermark.oldest(List.of(alpha, zeta))).isSameAs(alpha);
        HeldBy x = new HeldBy.Metric(id("x"));
        assertThat(MetricWatermark.oldest(List.of(zeta, new Dated(at.minusSeconds(1), x))).heldBy()).isEqualTo(x);
        assertThat(MetricWatermark.oldest(List.of())).isNull();
        assertThat(MetricWatermark.oldest(Arrays.asList(alpha, null))).isNull();
        // the joined results are taken in name order, whatever order the map holds them in
        Map<String, Joined> joined = new LinkedHashMap<>();
        joined.put("zeta", new Joined(2, at, id("zeta")));
        joined.put("alpha", new Joined(1, at, id("alpha")));
        assertThat(MetricWatermark.oldest(new Dated(at.plusSeconds(60), null), joined).heldBy())
            .isEqualTo(new HeldBy.Metric(id("alpha")));
    }

    /** A metric's id (V141), the same for the same name in these tests. */
    private static UUID id(String metric) {
        return UUID.nameUUIDFromBytes(metric.getBytes());
    }

    private static Dated dated(Instant at) {
        return new Dated(at, null);
    }

    private static Instant at(Dated dated) {
        return dated == null ? null : dated.at();
    }

    /**
     * An Entity over another's view reads that one's tables; a lookup through a view too; each entity once, a cycle
     * included (the database refuses one, the walk does not rely on it); a view whose entity is not read stays as is.
     */
    @Test
    void reads_follows_entity_views_down_to_their_tables_each_entity_once() throws Exception {
        Map<String, String> stored = Map.of(
            "outer", entity("Outer", "v_inner", "v_lookup"),
            "inner", entity("Inner", "t_base", "v_outer"),
            "lookup", entity("Lookup", "t_ref", "v_unread"));
        Connection c = storedManifests(stored);

        assertThat(MetricWatermark.reads(c, 1L, "Outer")).hasValueSatisfying(r -> {
            assertThat(r.entities()).containsExactly("outer", "inner", "lookup");
            assertThat(r.tables()).containsExactly("connector.t_base", "connector.t_ref", "connector.v_unread");
        });
        assertThat(MetricWatermark.reads(c, 1L, "nosuch")).isEmpty();
    }

    /** A manifest whose one source is {@code source} and whose one lookup is {@code lookup}. */
    private static String entity(String name, String source, String lookup) {
        return """
            kind: Entity
            name: %s
            match: [id]
            sources:
              - table: %s
                map: { id: id }
            joins:
              - table: %s
                from: id
                to: id
                map: { label: label }
            """.formatted(name, source, lookup);
    }

    /** A connection whose manifest read answers {@code stored}'s yaml for the name it is bound to, or no row. */
    private static Connection storedManifests(Map<String, String> stored) throws Exception {
        Connection c = mock(Connection.class);
        PreparedStatement ps = mock(PreparedStatement.class);
        AtomicReference<String> name = new AtomicReference<>();
        when(c.prepareStatement(anyString())).thenReturn(ps);
        doAnswer(i -> {
            name.set(i.getArgument(1));
            return null;
        }).when(ps).setString(anyInt(), anyString());
        when(ps.executeQuery()).thenAnswer(i -> {
            ResultSet rs = mock(ResultSet.class);
            String yaml = stored.get(name.get());
            when(rs.next()).thenReturn(yaml != null);
            when(rs.getString(1)).thenReturn(yaml);
            return rs;
        });
        return c;
    }
}
