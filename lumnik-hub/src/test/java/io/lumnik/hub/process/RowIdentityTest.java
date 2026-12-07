package io.lumnik.hub.process;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import java.sql.Connection;
import org.junit.jupiter.api.Test;

/** #2292: an Entity view's identity is its match key, known without asking anything. */
class RowIdentityTest {

    @Test
    void anEntityViewAsksNothing() throws Exception {
        Connection c = mock(Connection.class);
        assertThat(RowIdentity.of(c, 1, "connector.v_anything", true)).isEqualTo(RowIdentity.ENTITY_KEY);
        verifyNoInteractions(c);
    }
}
