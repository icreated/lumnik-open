package io.lumnik.hub.lux;

import java.util.Comparator;
import java.util.List;

/**
 * A path lists at most {@link #MAX_REASONS} reasons, the worst first; the healthy are neither shown nor counted. The
 * order reads only what a reason says: its state, its component (none last), its path, its code, its column,
 * its {@code since}.
 * Given reasons already narrowed to what the caller may know ({@link LuxVisibility#bound}), neither the order nor the
 * cut can move with a name the caller is not told.
 */
public final class AttestationPaths {

    public static final int MAX_REASONS = 10;

    public record Bounded(List<TrustReason> shown, int omitted) {
    }

    /** Node by node, a path that is the other's prefix first. */
    private static final Comparator<List<String>> PATH = (a, b) -> {
        for (int i = 0; i < Math.min(a.size(), b.size()); i++) {
            int c = a.get(i).compareTo(b.get(i));
            if (c != 0) return c;
        }
        return Integer.compare(a.size(), b.size());
    };

    private static final Comparator<TrustReason> WORST_FIRST =
        Comparator.comparingInt((TrustReason r) -> r.state().severity()).reversed()
            .thenComparing(TrustReason::component, Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(TrustReason::path, PATH)
            .thenComparing(TrustReason::code)
            .thenComparing(TrustReason::column, Comparator.nullsFirst(Comparator.naturalOrder()))
            .thenComparing(TrustReason::since, Comparator.nullsLast(Comparator.naturalOrder()));

    private AttestationPaths() {
    }

    public static Bounded bound(List<TrustReason> reasons) {
        List<TrustReason> doubtful = reasons.stream()
                .filter(r -> r.state() != TrustState.ATTESTED)
                .sorted(WORST_FIRST)
                .toList();
        int shown = Math.min(MAX_REASONS, doubtful.size());
        return new Bounded(doubtful.subList(0, shown), doubtful.size() - shown);
    }
}
