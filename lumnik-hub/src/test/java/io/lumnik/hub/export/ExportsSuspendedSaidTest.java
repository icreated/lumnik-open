package io.lumnik.hub.export;

import io.lumnik.hub.export.ExportUnitFit.Suspended;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2485: what an apply — an Entity's, a metric's (#2516) — says of the Exports it suspended: its tenant's, named when the
 * caller holds their scope, counted once in structure when it does not; another tenant's never (its own trail records
 * them).
 */
class ExportsSuspendedSaidTest {

    private static final String CAUSE = "the unit of weight changed, from kg to t";
    private static final List<Suspended> SUSPENDED = List.of(
        new Suspended(1L, "eu-weights", "sales", CAUSE),
        new Suspended(1L, "eu-ledger", "finance", CAUSE),
        new Suspended(1L, "eu-audit", "audit", CAUSE),
        new Suspended(2L, "theirs", "sales", CAUSE));

    @Test
    void theCallersHeldScopesAreNamedTheOthersCountedAnotherTenantsNever() {
        assertThat(ExportUnitFit.said(SUSPENDED, 1L, Set.of("sales"))).containsExactly(
            "export 'eu-weights' is suspended: " + CAUSE + " — apply it again once its receiver expects the new unit",
            "2 exports in a scope you do not hold are suspended too: a unit it delivers changed — an integrator holding "
                + "its scope applies it again once its receiver expects the new unit");
        assertThat(ExportUnitFit.said(SUSPENDED, 1L, Set.of("sales", "finance")).getLast())
            .startsWith("1 export in a scope you do not hold is suspended too");
        assertThat(ExportUnitFit.said(SUSPENDED, 1L, null)).as("unscoped: every one named").hasSize(3);
        assertThat(ExportUnitFit.said(SUSPENDED, 3L, null)).as("another tenant's: never").isEmpty();
    }
}
