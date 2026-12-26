package io.lumnik.hub.process;

import static io.lumnik.hub.process.ProcessConsumerBatchTest.rowChanged;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Answers.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.connector.mapping.writer.DynamicTableRegistry;
import io.lumnik.hub.event.EventDeadLetters;
import java.sql.SQLException;
import java.util.List;
import org.junit.jupiter.api.Test;
import java.util.Set;

/**
 * #2633: the replay of what an Entity look-up left unresolved. The table's own process is a {@code process:own} on
 * {@code connector.t_orders}; a read of its row goes to the admin pool, which each test sets.
 */
class ProcessConsumerReplayTest {

    private final ProcessConsumer consumer = new ProcessConsumer();

    ProcessConsumerReplayTest() {
        consumer.store = new ProcessManifestStore() {
            @Override public List<StoredProcess> findEnabledFor(long tenantId, String table) {
                return List.of(new StoredProcess("own", null, table, List.of(), "decision.own", "m", List.of(), null, true, null, 0));
            }
            @Override public Set<String> outOfScope(long tenantId) { return Set.of(); }
        };
        consumer.tables = new DynamicTableRegistry() {
            @Override public String rowHashColumn(Long tenantId, String fqn) { return "_row_hash"; }
        };
    }

    private void entityTargets(boolean readable) {
        consumer.entityTargets = new EntityProcessTargets() {
            @Override public List<Target> observing(long tenantId, String sourceTable) { return read(); }
            @Override public List<Target> joining(long tenantId, String lookupTable) { return read(); }

            private List<Target> read() {
                if (!readable) throw new IllegalStateException("the Entity targets cannot be read");
                return List.of();
            }
        };
    }

    /** The look-up answers now, and no Entity listens: nothing is left to redo, and the table's own is not asked again. */
    @Test
    void an_entities_letter_closes_when_the_look_up_answers_that_none_listens() throws SQLException {
        entityTargets(true);
        consumer.adminDs = mock(AgroalDataSource.class);
        when(consumer.adminDs.getConnection()).thenThrow(new SQLException("the table's own process was evaluated"));

        assertThatCode(() -> consumer.replay(rowChanged(7, 1, "connector.t_orders"), ProcessConsumer.ENTITIES_TARGET))
            .doesNotThrowAnyException();
    }

    /** A process of the table's own needs no Entity: its letter replays while the Entity look-up still fails. */
    @Test
    void a_process_of_the_tables_own_replays_while_the_entity_look_up_fails() {
        entityTargets(false);
        consumer.adminDs = mock(AgroalDataSource.class, RETURNS_DEEP_STUBS);   // its row is gone: nothing to decide

        assertThatCode(() -> consumer.replay(rowChanged(7, 1, "connector.t_orders"), ProcessConsumer.TARGET_PREFIX + "own"))
            .doesNotThrowAnyException();
    }

    /** A replay of the whole event does what resolves before what does not comes out, and keeps the letter open for it. */
    @Test
    void a_whole_event_replay_evaluates_the_tables_own_before_the_failed_look_up_comes_out() throws SQLException {
        entityTargets(false);
        consumer.adminDs = mock(AgroalDataSource.class, RETURNS_DEEP_STUBS);

        assertThatThrownBy(() -> consumer.replay(rowChanged(7, 1, "connector.t_orders"), EventDeadLetters.WHOLE_EVENT))
            .hasMessage("the Entity targets cannot be read");
        verify(consumer.adminDs).getConnection();   // the table's own process read its row
    }
}
