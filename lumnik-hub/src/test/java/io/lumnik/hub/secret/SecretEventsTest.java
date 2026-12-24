package io.lumnik.hub.secret;

import io.lumnik.common.tenant.Caller;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.UserTransaction;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
class SecretEventsTest {

    private static final Caller TENANT = new Caller(1L, null, Set.of());

    @Inject SecretEvents events;
    @Inject EntityManager em;
    @Inject UserTransaction utx;

    @Test
    void emitCreated_writes_outbox_row() throws Exception {
        TENANT.call(() -> {
            String testName = "TEST_EMIT_KEY_" + System.nanoTime();

            utx.begin();
            em.createNativeQuery("SET LOCAL app.current_tenant = 1").executeUpdate();
            events.emitCreated(1L, testName, null);
            utx.commit();

            @SuppressWarnings("unchecked")
            Number count = (Number) em.createNativeQuery(
                "SELECT count(*) FROM core.event_outbox " +
                "WHERE event_type = 'platform.secret.created' AND payload::text LIKE '%" + testName + "%'"
            ).getSingleResult();
            assertTrue(count.longValue() >= 1,
                "expected at least 1 outbox row with topic 'platform.secret.created' for key " + testName);
            return null;
        });
    }

    @Test
    void emitDeleted_writes_outbox_row() throws Exception {
        TENANT.call(() -> {
            String testName = "TEST_DEL_KEY_" + System.nanoTime();

            utx.begin();
            em.createNativeQuery("SET LOCAL app.current_tenant = 1").executeUpdate();
            events.emitDeleted(1L, testName, 42L);
            utx.commit();

            @SuppressWarnings("unchecked")
            Number count = (Number) em.createNativeQuery(
                "SELECT count(*) FROM core.event_outbox " +
                "WHERE event_type = 'platform.secret.deleted' AND payload::text LIKE '%" + testName + "%'"
            ).getSingleResult();
            assertTrue(count.longValue() >= 1,
                "expected at least 1 outbox row with topic 'platform.secret.deleted' for key " + testName);
            return null;
        });
    }
}
