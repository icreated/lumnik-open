package io.lumnik.hub.event;

import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.connector.exceptions.AuthoredRunFailure;
import io.lumnik.hub.connector.exceptions.TransientFailureException;
import io.lumnik.hub.process.EntityProcessTargets;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * #2627: a gate that could not read the subscriptions does not answer "no subscriber". It fails the write, in the hub's
 * own words, as a failure the next run outlives: a row never lands without its event.
 */
class RowEventGateUnreadTest {

    private static final String TABLE = "connector.t_orders";

    @Test
    void a_pool_run_dry_fails_the_write_in_words() throws Exception {
        AgroalDataSource dry = mock(AgroalDataSource.class);
        when(dry.getConnection()).thenThrow(new SQLException("Sorry, acquisition timeout!"));

        assertThatThrownBy(() -> gate(dry, mock(EntityProcessTargets.class)).emission(1L, TABLE))
            .isInstanceOf(TransientFailureException.class)
            .isInstanceOf(AuthoredRunFailure.class)
            .hasMessage("the event subscriptions of connector.t_orders could not be read (no database connection was"
                + " available): no row of this batch was written to it, so none lands without its event")
            .hasRootCauseMessage("Sorry, acquisition timeout!");
    }

    @Test
    void a_refused_statement_names_its_sqlstate() throws Exception {
        AgroalDataSource ds = mock(AgroalDataSource.class);
        Connection c = mock(Connection.class);
        when(ds.getConnection()).thenReturn(c);
        when(c.prepareStatement(anyString())).thenThrow(new SQLException("canceling statement due to statement timeout",
            "57014"));

        assertThatThrownBy(() -> gate(ds, mock(EntityProcessTargets.class)).emission(1L, TABLE))
            .hasMessageContaining("(a database statement failed (SQLSTATE 57014))")
            .hasMessageNotContaining("canceling");
    }

    @Test
    void a_process_lookup_that_fails_is_not_a_no_either() throws Exception {
        AgroalDataSource ds = mock(AgroalDataSource.class);
        Connection c = mock(Connection.class);
        PreparedStatement ps = mock(PreparedStatement.class);
        when(ds.getConnection()).thenReturn(c);
        when(c.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(mock(ResultSet.class));   // no workflow, webhook, rule or process
        EntityProcessTargets targets = mock(EntityProcessTargets.class);
        when(targets.keyColumns(1L, TABLE, List.of())).thenThrow(new IllegalStateException("registry reload failed"));

        assertThatThrownBy(() -> gate(ds, targets).emission(1L, TABLE))
            .hasMessage("the event subscriptions of connector.t_orders could not be read (an internal step failed):"
                + " no row of this batch was written to it, so none lands without its event");
    }

    private static RowEventGate gate(AgroalDataSource ds, EntityProcessTargets targets) {
        RowEventGate gate = new RowEventGate();
        gate.adminDs = ds;
        gate.entityTargets = targets;
        return gate;
    }
}
