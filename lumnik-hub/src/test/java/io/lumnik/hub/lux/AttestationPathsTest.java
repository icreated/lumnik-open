package io.lumnik.hub.lux;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class AttestationPathsTest {

    private static TrustReason reason(String code, TrustState state, String component) {
        return new TrustReason(code, state, component, null, null, null, null, List.of());
    }

    @Test
    void keepsTenWorstFirst() {
        List<TrustReason> all = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            all.add(reason("delivery.suspended", TrustState.UNWATCHED, "endpoint:c/u" + i));
        }
        all.add(reason("delivery.missed", TrustState.LATE, "endpoint:c/b"));
        all.add(reason("delivery.missed", TrustState.LATE, "endpoint:c/a"));
        all.add(reason("delivery.missed", TrustState.LATE, null));
        all.add(reason("run.failed", TrustState.FAILED, "endpoint:c/z"));
        for (int i = 0; i < 4; i++) {
            all.add(reason("attestation.none", TrustState.UNKNOWN, "endpoint:c/k" + i));
        }

        AttestationPaths.Bounded bounded = AttestationPaths.bound(all);

        assertThat(AttestationPaths.MAX_REASONS).isEqualTo(10);
        assertThat(bounded.shown()).hasSize(10);
        assertThat(bounded.omitted()).isEqualTo(2);
        assertThat(bounded.shown()).extracting(TrustReason::component).startsWith(
                "endpoint:c/z", "endpoint:c/a", "endpoint:c/b", null);
        assertThat(bounded.shown()).extracting(r -> r.state().severity()).isSortedAccordingTo(
                (a, b) -> Integer.compare(b, a));
    }

    @Test
    void leavesOutTheHealthy() {
        List<TrustReason> all = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            all.add(reason("delivery.healthy", TrustState.ATTESTED, "endpoint:c/h" + i));
        }
        all.add(reason("delivery.missed", TrustState.LATE, "endpoint:c/a"));

        AttestationPaths.Bounded bounded = AttestationPaths.bound(all);

        assertThat(bounded.shown()).extracting(TrustReason::code).containsExactly("delivery.missed");
        assertThat(bounded.omitted()).isZero();
    }
}
