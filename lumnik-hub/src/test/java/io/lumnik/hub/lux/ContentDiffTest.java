package io.lumnik.hub.lux;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** #2336: which entries of a result's mutation digest the live one no longer has, compared as {@code jsonb} compares. */
class ContentDiffTest {

    private static final String DIGEST = "{\"connector.t_a\":3,\"connector.t_b\":0,\"joined\":{\"m\":72}}";

    @Test
    void equalDigestsMoveNothing() {
        assertThat(moved(DIGEST, DIGEST)).isEmpty();
        assertThat(moved(DIGEST, "{\"joined\":{\"m\":72},\"connector.t_b\":0,\"connector.t_a\":3}"))
            .as("in another order").isEmpty();
    }

    @Test
    void aCountThatMovedIsItsTable() {
        assertThat(moved("{\"connector.t_a\":3}", "{\"connector.t_a\":4}")).containsExactly("connector.t_a");
    }

    @Test
    void aJoinedResultThatMovedIsItsMetric() {
        assertThat(moved(DIGEST, DIGEST.replace("72", "73"))).containsExactly("joined:m");
    }

    @Test
    void anEntryOnlyOneSideHasIsListed() {
        assertThat(moved("{\"connector.t_a\":3}", "{\"connector.t_a\":3,\"connector.t_b\":0}"))
            .as("only in live").containsExactly("connector.t_b");
        assertThat(moved("{\"connector.t_a\":3,\"connector.t_b\":0}", "{\"connector.t_a\":3}"))
            .as("only in the result").containsExactly("connector.t_b");
        assertThat(moved("{\"connector.t_a\":3}", "{\"connector.t_a\":3,\"joined\":{\"m\":7}}"))
            .as("a metric joined since").containsExactly("joined:m");
    }

    @Test
    void tablesComeFirstThenJoinedMetricsEachInNameOrder() {
        assertThat(moved("{\"connector.t_b\":1,\"connector.t_a\":1,\"joined\":{\"y\":1,\"x\":1}}",
            "{\"connector.t_b\":2,\"connector.t_a\":2,\"joined\":{\"y\":2,\"x\":2}}"))
            .containsExactly("connector.t_a", "connector.t_b", "joined:x", "joined:y");
    }

    /** {@code jsonb} compares numbers by value: {@code 3} and {@code 3.0} are one count. */
    @Test
    void numbersCompareByValue() {
        assertThat(moved("{\"connector.t_a\":3}", "{\"connector.t_a\":3.0}")).isEmpty();
    }

    /** A joined metric read with no result is {@code null}: equal to none, moved once a result is read. */
    @Test
    void noResultReadIsAnEntryOfItsOwn() {
        assertThat(moved("{\"joined\":{\"m\":null}}", "{\"joined\":{\"m\":null}}")).isEmpty();
        assertThat(moved("{\"joined\":{\"m\":null}}", "{\"joined\":{\"m\":5}}")).containsExactly("joined:m");
    }

    /**
     * The {@code joined} entry itself, on one side only or not an object, moved when no metric of it names the
     * difference: empty exactly when the two are equal as {@code jsonb}.
     */
    @Test
    void aJoinedEntryOnOneSideOnlyOrNotAnObjectIsMoved() {
        assertThat(moved("{\"connector.t_a\":1,\"joined\":{}}", "{\"connector.t_a\":1}"))
            .containsExactly("joined");
        assertThat(moved("{\"connector.t_a\":1}", "{\"connector.t_a\":1,\"joined\":{}}"))
            .containsExactly("joined");
        assertThat(moved("{\"joined\":5}", "{\"joined\":6}")).containsExactly("joined");
        assertThat(moved("{\"joined\":5}", "{}")).containsExactly("joined");
        assertThat(moved("{\"joined\":null}", "{\"joined\":{}}")).containsExactly("joined");
        assertThat(moved("{\"joined\":5}", "{\"joined\":{\"m\":1}}")).as("a metric names it")
            .containsExactly("joined:m");
        assertThat(moved("{\"joined\":5}", "{\"joined\":5}")).as("equal as jsonb").isEmpty();
        assertThat(moved("{\"joined\":{\"m\":72}}", "{\"joined\":{\"m\":72.0}}"))
            .as("two objects, equal by value").isEmpty();
    }

    @Test
    void theJoinedResultsADigestNamesInNameOrder() {
        Map<String, Long> expected = new LinkedHashMap<>();
        expected.put("a", 72L);
        expected.put("b", null);
        assertThat(joined("{\"connector.t_a\":1,\"joined\":{\"b\":null,\"a\":72}}"))
            .containsExactlyEntriesOf(expected);
        assertThat(joined("{\"connector.t_a\":1}")).isEmpty();
    }

    /** A digest is a JSON object the hub wrote: anything else is refused, never compared as an empty one. */
    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "   ", " x ", "[1]", "3"})
    void whatIsNoDigestIsRefused(String notADigest) {
        assertThatThrownBy(() -> moved(notADigest, DIGEST)).isInstanceOf(IllegalStateException.class)
            .hasMessage("a mutation digest is not a JSON object");
        assertThatThrownBy(() -> moved(DIGEST, notADigest)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> joined(notADigest)).isInstanceOf(IllegalStateException.class);
    }

    /** What moved, flat: each table, then {@code joined:<metric>}, then {@code joined} for the entry itself. */
    private static List<String> moved(String recorded, String live) {
        ContentDiff.Moved m = ContentDiff.moved(ContentDiff.digest(recorded), ContentDiff.digest(live));
        List<String> named = new ArrayList<>(m.tables());
        m.joinedMetrics().forEach(metric -> named.add("joined:" + metric));
        if (m.joinedWhole()) named.add("joined");
        return named;
    }

    private static SortedMap<String, Long> joined(String digest) {
        return ContentDiff.joined(ContentDiff.digest(digest));
    }
}
