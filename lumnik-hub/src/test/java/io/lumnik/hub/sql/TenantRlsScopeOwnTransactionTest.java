package io.lumnik.hub.sql;

import org.junit.jupiter.api.Test;

import java.sql.Connection;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/** #1595: without the connection's own transaction, SET LOCAL would be discarded and RLS go unenforced. */
class TenantRlsScopeOwnTransactionTest {

    @Test
    void an_autocommit_connection_is_refused_before_any_statement() throws Exception {
        Connection c = mock(Connection.class);
        when(c.getAutoCommit()).thenReturn(true);
        assertThatThrownBy(() -> TenantRlsScope.applyToOwnTransaction(c, 7L))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("own transaction");
        verify(c).getAutoCommit();
        verifyNoMoreInteractions(c);
    }

    @Test
    void the_reader_pin_refuses_an_autocommit_connection_before_any_statement() throws Exception {
        Connection c = mock(Connection.class);
        when(c.getAutoCommit()).thenReturn(true);
        assertThatThrownBy(() -> TenantRlsScope.pinReaderSession(c))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("reader pins need a transaction: SET LOCAL would not hold");
        verify(c).getAutoCommit();
        verifyNoMoreInteractions(c);
    }

    /** #2562: the JTA path asks the transaction manager, which has none on this thread. */
    @Test
    void outside_a_transaction_applyTo_is_refused_before_any_statement() {
        Connection c = mock(Connection.class);
        assertThatThrownBy(() -> TenantRlsScope.applyTo(c, 7L))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("requires an active transaction");
        verifyNoMoreInteractions(c);
    }
}
