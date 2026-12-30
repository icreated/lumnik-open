package io.lumnik.hub.entity.resolution;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.testsupport.LockWaits;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static io.lumnik.hub.testsupport.TestThreads.OWN;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2836: two passes decide the two halves of one customer at the same instant. Neither saw the other's row, and each
 * made an entity of its own: the customer cut in two, both rows {@code resolved}, nothing to review.
 *
 * <p>The instant is held: the crosswalk is locked against writes, reads go on. The first decision reads its candidates,
 * finds none, and stops at its write; the second must wait for it, and not read before it has decided.
 */
@QuarkusTest
class ResolutionRaceIT {

    private static final List<EntityManifest.CascadeRule> BY_EMAIL = List.of(
        new EntityManifest.CascadeRule("email", new EntityManifest.Exact(List.of("email"), List.of("lower")), null));

    @Inject CascadeResolver resolver;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    private final long tenant = System.nanoTime() % 1_000_000_000L + 2_000_000_000L;
    private final String entity = "race" + tenant;

    @Test
    void two_halves_of_a_customer_decided_at_once_are_one_entity() throws Exception {
        List<CompletableFuture<ResolutionResult>> both = Jdbc.transaction(adminDs, "ResolutionRaceIT.held", held -> {
            Jdbc.update(held, "ResolutionRaceIT.held", "LOCK TABLE core.entity_identity IN SHARE MODE", ps -> { });
            var erp = deciding(tenant, entity, "t_erp", "C-1", "Lea@example.com");
            LockWaits.awaitBlockedBy(adminDs, held);
            var crm = deciding(tenant, entity, "t_crm", "9001", "lea@example.com");
            LockWaits.awaitAdvisoryWaiters(adminDs, CascadeResolver.decisionLock(tenant, entity), 1);
            return List.of(erp, crm);
        });

        ResolutionResult erp = both.get(0).get(20, TimeUnit.SECONDS);
        ResolutionResult crm = both.get(1).get(20, TimeUnit.SECONDS);
        assertThat(List.of(erp, crm)).extracting(ResolutionResult::state).containsOnly(EntityResolutionState.RESOLVED);
        assertThat(crm.entityId()).isEqualTo(erp.entityId());
    }

    /** Another entity, or another tenant, decides on its own: its rows are never this one's candidates. */
    @Test
    void two_entities_do_not_wait_for_each_other() {
        Jdbc.transaction(adminDs, "ResolutionRaceIT.other", held -> {
            Jdbc.advisoryXactLock(held, "ResolutionRaceIT", CascadeResolver.decisionLock(tenant, entity));

            assertThat(deciding(tenant, entity + "b", "t_erp", "C-1", "lea@example.com").get(20, TimeUnit.SECONDS).state())
                .isEqualTo(EntityResolutionState.RESOLVED);
            assertThat(deciding(tenant + 1, entity, "t_erp", "C-1", "lea@example.com").get(20, TimeUnit.SECONDS).state())
                .isEqualTo(EntityResolutionState.RESOLVED);
        });
    }

    private CompletableFuture<ResolutionResult> deciding(long tenant, String entity, String source, String sourceId, String email) {
        return CompletableFuture.supplyAsync(() -> resolver.resolve(tenant, entity, source, sourceId, BY_EMAIL,
            Map.of("email", email), null), OWN);
    }
}
