package io.lumnik.hub.api.secret;

import io.lumnik.common.tenant.TenantContext;
import io.lumnik.hub.audit.AuditRecorder;
import io.lumnik.hub.secret.Secret;
import io.lumnik.hub.secret.SecretEvents;
import io.lumnik.hub.secret.SecretRepository;
import jakarta.persistence.EntityManager;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.Answer;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * F1 (row-count half). {@link SecretResource#update} checks the secret exists via
 * {@code findByName}, then — in the same request but a moment later — runs the native
 * {@code UPDATE ... WHERE ... AND deleted_at IS NULL}. In the window between those two
 * statements, a concurrent {@code DELETE /api/platform/secrets/{name}} can delete the same row:
 * the {@code UPDATE} then matches zero rows, but nothing downstream checked
 * that — {@code events.emitUpdated()} and
 * {@code recordAudit("UPDATE", ...)} all ran unconditionally, writing an audit row (and firing an
 * event) for a write that never touched a row.
 *
 * <p>This is a pure unit test — no Quarkus container, no database — driving
 * {@link SecretResource#update} directly with a mocked {@link EntityManager} whose native
 * {@code executeUpdate()} returns 0, exactly what the race produces. It reaches {@code repo} and
 * {@code em} directly (package-private fields, same package) rather than going through CDI.
 */
class SecretResourceUpdateRaceTest {

    @Test
    void update_does_not_emit_or_audit_when_zero_rows_are_affected() {
        // The race: another request deleted the row after findByName ran, so the UPDATE matches nothing.
        SecretResource resource = resource(0);

        Response response = TenantContext.callAs(1L,
            () -> resource.update("race-secret", new SecretUpdateRequest("new-value", null)));

        assertEquals(404, response.getStatus(),
            "zero rows changed means the secret was gone by the time the UPDATE ran — that must "
            + "surface as a 404, not a silent no-op 204");
        verifyNoInteractions(resource.events);
        verifyNoInteractions(resource.audit);
    }

    /** #2614: an update that changed its row is audited once its transaction has committed (#1193), never before. */
    @Test
    void an_update_that_changes_its_row_is_audited_after_its_commit() {
        SecretResource resource = resource(1);

        Response response = TenantContext.callAs(1L,
            () -> resource.update("race-secret", new SecretUpdateRequest("new-value", null)));

        assertEquals(204, response.getStatus());
        verify(resource.audit).recordAfterCommit(eq("Secret"), anyString(), eq("UPDATE"), anyMap());
        verifyNoMoreInteractions(resource.audit);
    }

    /** The resource over mocks, its secret found and its native UPDATE answering {@code rowsUpdated}. */
    private static SecretResource resource(int rowsUpdated) {
        SecretResource resource = new SecretResource();
        resource.repo = mock(SecretRepository.class);
        resource.em = mock(EntityManager.class);
        resource.events = mock(SecretEvents.class);
        resource.audit = mock(AuditRecorder.class);

        Secret existing = new Secret();
        existing.setId(UUID.randomUUID());
        existing.setName("race-secret");
        existing.setRotatedAt(Instant.now());
        when(resource.repo.findByName(1L, "race-secret")).thenReturn(Optional.of(existing));

        // The query of whatever type createNativeQuery declares (Query; StatementOrTypedQuery on Jakarta Persistence 4,
        // #2614): setParameter returns it, executeUpdate() answers rowsUpdated.
        when(resource.em.createNativeQuery(anyString())).thenAnswer(call -> mock(call.getMethod().getReturnType(),
            (Answer<?>) q -> q.getMethod().getName().equals("executeUpdate") ? rowsUpdated : RETURNS_SELF.answer(q)));
        return resource;
    }
}
