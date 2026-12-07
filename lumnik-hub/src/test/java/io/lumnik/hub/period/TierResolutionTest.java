package io.lumnik.hub.period;

import io.lumnik.hub.period.TierResolution.Membership;
import io.lumnik.hub.process.ProcessRuleEvaluator.Verdict;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static io.lumnik.hub.period.TierResolution.Membership.INSIDE;
import static io.lumnik.hub.period.TierResolution.Membership.OUTSIDE;
import static io.lumnik.hub.period.TierResolution.Membership.UNKNOWN;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * #2302: a subject's tier at the close, from its membership in each tier evaluated at the cut. Priority order, the
 * first INSIDE wins; an UNKNOWN before any INSIDE leaves it unresolved — missing data never becomes a tier; the
 * default only when every tier is OUTSIDE.
 */
class TierResolutionTest {

    private static final List<String> TIERS = List.of("gold", "silver");

    private static String resolve(Membership gold, Membership silver) {
        Map<String, Membership> m = new LinkedHashMap<>();
        m.put("gold", gold);
        m.put("silver", silver);
        return TierResolution.resolve(TIERS, m, "standard");
    }

    @Test
    void theFirstInsideWins() {
        assertThat(resolve(INSIDE, INSIDE)).isEqualTo("gold");
        assertThat(resolve(OUTSIDE, INSIDE)).isEqualTo("silver");
        assertThat(resolve(INSIDE, UNKNOWN)).as("an UNKNOWN after the INSIDE changes nothing").isEqualTo("gold");
    }

    @Test
    void anUnknownBeforeAnyInsideLeavesTheTierUnresolved() {
        assertThat(resolve(UNKNOWN, INSIDE)).isNull();
        assertThat(resolve(OUTSIDE, UNKNOWN)).isNull();
        assertThat(resolve(UNKNOWN, OUTSIDE)).isNull();
    }

    @Test
    void theDefaultOnlyWhenEveryTierIsOutside() {
        assertThat(resolve(OUTSIDE, OUTSIDE)).isEqualTo("standard");
    }

    @Test
    void aMembershipMissingATierIsRefused() {
        assertThatThrownBy(() -> TierResolution.resolve(TIERS, Map.of("gold", OUTSIDE), "standard"))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("silver");
    }

    @Test
    void aVerdictReadsAsAMembership() {
        assertThat(TierResolution.of(Verdict.TRUE)).isEqualTo(INSIDE);
        assertThat(TierResolution.of(Verdict.FALSE)).isEqualTo(OUTSIDE);
        assertThat(TierResolution.of(Verdict.UNKNOWN)).isEqualTo(UNKNOWN);
    }
}
