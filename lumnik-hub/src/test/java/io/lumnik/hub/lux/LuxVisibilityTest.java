package io.lumnik.hub.lux;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2336: what a caller is told of an attestation path, the pure part — a path cut after the last node of its longest
 * prefix the caller may know, a table known through a writer the caller may know, a hidden component never named; and
 * the reasons ordered and capped only by what the caller is told, never by a hidden name.
 */
class LuxVisibilityTest {

    private static final String VITAL = "vital:overdue-share";
    private static final String METRIC = "metric:overdue_share";
    private static final String ENTITY = "entity:customer";
    private static final String TABLE = "table:connector.t_open_items";
    private static final String ENDPOINT = "endpoint:accounting/default";
    private static final String JOINED = "metric:credit_lines";
    private static final Instant SINCE = Instant.parse("2026-12-01T06:00:00Z");
    private static final Instant JUDGED = Instant.parse("2026-12-01T06:05:00Z");
    private static final UUID ACCOUNTING = UUID.fromString("00000000-0000-0000-0000-0000000000a1");

    private static final TrustReason MISSED = new TrustReason("delivery.missed", TrustState.LATE, ENDPOINT,
        ACCOUNTING, SINCE, "Europe/Paris", JUDGED, List.of(VITAL, METRIC, ENTITY, TABLE, ENDPOINT));

    /** The table is written by the endpoint only. */
    private static final Function<String, List<String>> WRITERS = Map.of(TABLE, List.of(ENDPOINT))::get;

    @Test
    void aHiddenEndpointCutsThePathAboveItsTable() {
        TrustReason r = LuxVisibility.redact(MISSED, knowsAllBut(ENDPOINT), WRITERS);

        assertThat(r.path()).containsExactly(VITAL, METRIC, ENTITY);
        assertThat(r.component()).isNull();
        assertThat(r.code()).isEqualTo("delivery.missed");
        assertThat(r.state()).as("it still counts").isEqualTo(TrustState.LATE);
        assertThat(r.since()).isEqualTo(SINCE);
        assertThat(r.zone()).as("its declaration's zone is the hidden source's").isNull();
        assertThat(r.judgedAt()).isNull();
        assertThat(r.writer()).as("nothing of the hidden source is kept").isNull();
    }

    /** The dates of an older export put back are the hidden source's (#2840): told to who may know it, and only so. */
    @Test
    void aHiddenSourceKeepsTheDatesOfItsExports() {
        TrustReason back = TrustReason.steppedBack(ACCOUNTING, List.of(VITAL, METRIC, ENTITY, TABLE, ENDPOINT), SINCE, JUDGED);

        TrustReason r = LuxVisibility.redact(back, knowsAllBut(ENDPOINT), WRITERS);

        assertThat(r.code()).isEqualTo(ReasonCodes.DELIVERY_STEPPED_BACK);
        assertThat(r.holds()).isNull();
        assertThat(r.held()).isNull();
        assertThat(LuxVisibility.redact(back, node -> true, WRITERS)).isEqualTo(back);
    }

    @Test
    void allKnownIsUnchanged() {
        assertThat(LuxVisibility.redact(MISSED, node -> true, WRITERS)).isEqualTo(MISSED);
    }

    @Test
    void aTableIsKnownThroughAnotherWriter() {
        String other = "endpoint:returns/default";

        TrustReason r = LuxVisibility.redact(MISSED, knowsAllBut(ENDPOINT), Map.of(TABLE, List.of(ENDPOINT, other))::get);

        assertThat(r.path()).containsExactly(VITAL, METRIC, ENTITY, TABLE);
        assertThat(r.component()).isNull();
    }

    @Test
    void aTableNoWriterNamesIsHidden() {
        TrustReason none = new TrustReason("attestation.none", TrustState.UNKNOWN, TABLE, null, null, null, null,
            List.of(VITAL, METRIC, ENTITY, TABLE));

        TrustReason r = LuxVisibility.redact(none, node -> true, table -> List.of());

        assertThat(r.path()).containsExactly(VITAL, METRIC, ENTITY);
        assertThat(r.component()).isNull();
    }

    /** Nothing below a hidden node is named, even what the caller may know: no hint of where it sits. */
    @Test
    void aHiddenJoinedMetricHidesEverythingBelowIt() {
        TrustReason deep = new TrustReason("delivery.missed", TrustState.LATE, ENDPOINT, null, SINCE, null, null,
            List.of(VITAL, METRIC, ENTITY, JOINED, "entity:credit", TABLE, ENDPOINT));

        TrustReason r = LuxVisibility.redact(deep, knowsAllBut(JOINED), WRITERS);

        assertThat(r.path()).containsExactly(VITAL, METRIC, ENTITY);
        assertThat(r.component()).isNull();
    }

    /** Its real id sorts between the two the caller may know: told, it sorts after them, its severity kept. */
    @Test
    void aHiddenReasonComesLastWithinItsSeverity() {
        List<TrustReason> reasons = List.of(missed("a"), missed("b"), missed("c"),
            new TrustReason("delivery.healthy", TrustState.ATTESTED, stream("d"), null, null, null, null, path("d")));

        AttestationPaths.Bounded told = LuxVisibility.bound(reasons, hiding("b"));

        assertThat(told.shown()).extracting(TrustReason::component).containsExactly(stream("a"), stream("c"), null);
        assertThat(told.shown()).extracting(TrustReason::state).containsOnly(TrustState.LATE);
        assertThat(told.shown().get(2).path()).containsExactly(VITAL, METRIC, ENTITY);
        assertThat(told.omitted()).isZero();
    }

    /** Ten the caller may know and one it may not: the same ten are shown whatever the hidden one is called. */
    @Test
    void theCapDoesNotDependOnHiddenNames() {
        List<TrustReason> known = new ArrayList<>();
        for (int i = 0; i < AttestationPaths.MAX_REASONS; i++) known.add(missed("m" + i));

        AttestationPaths.Bounded first = LuxVisibility.bound(with(known, missed("aaa")), hiding("aaa"));
        AttestationPaths.Bounded last = LuxVisibility.bound(with(known, missed("zzz")), hiding("zzz"));

        assertThat(first.shown()).isEqualTo(last.shown());
        assertThat(first.shown()).extracting(TrustReason::component).doesNotContainNull();
        assertThat(first.omitted()).isEqualTo(1).isEqualTo(last.omitted());
    }

    private static Predicate<String> knowsAllBut(String hidden) {
        return node -> !node.equals(hidden);
    }

    /** A caller who may not know connector {@code hidden}, nor the table only it writes. */
    private static UnaryOperator<TrustReason> hiding(String hidden) {
        return r -> LuxVisibility.redact(r, knowsAllBut(stream(hidden)),
            table -> List.of(stream(table.substring(table.lastIndexOf('_') + 1))));
    }

    /** Connector {@code c}'s delivery missed, beneath the table only it writes. */
    private static TrustReason missed(String c) {
        return new TrustReason("delivery.missed", TrustState.LATE, stream(c), null, SINCE, null, JUDGED, path(c));
    }

    private static List<String> path(String c) {
        return List.of(VITAL, METRIC, ENTITY, "table:connector.t_" + c, stream(c));
    }

    private static String stream(String c) {
        return "endpoint:" + c + "/default";
    }

    private static List<TrustReason> with(List<TrustReason> some, TrustReason one) {
        List<TrustReason> all = new ArrayList<>(some);
        all.add(one);
        return all;
    }
}
