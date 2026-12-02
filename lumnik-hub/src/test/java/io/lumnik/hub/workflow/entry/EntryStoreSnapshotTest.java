package io.lumnik.hub.workflow.entry;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

/** #2232: whether a write is in an entry's baseline, read from the snapshot's text as pg_visible_in_snapshot does. */
class EntryStoreSnapshotTest {

    @ParameterizedTest(name = "{0} sees {1}: {2}")
    @CsvSource(delimiter = '|', value = {
        "10:20:|5|true",          // committed before every transaction the snapshot knew running
        "10:20:|15|true",         // between xmin and xmax, not in progress
        "10:20:12,14|12|false",   // in progress when the snapshot was taken
        "10:20:12,14|13|true",
        "10:20:|20|false",        // at or past xmax: started after the snapshot
        "10:20:|25|false"})
    void a_transaction_is_seen_as_postgres_sees_it(String snapshot, long xact, boolean seen) {
        assertThat(EntryStore.sees(snapshot, xact)).isEqualTo(seen);
    }
}
