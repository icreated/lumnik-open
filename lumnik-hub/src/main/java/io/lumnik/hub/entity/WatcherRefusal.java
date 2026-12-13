package io.lumnik.hub.entity;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.function.UnaryOperator;

/**
 * The sentence an Entity apply is refused with when it would leave Processes or Workflows of the caller's tenant on its
 * view unfit (#2304, #2316, #2412): each kind's head and the ones named, with its gesture, then once who may apply for
 * those the caller does not see. One rule for every such refusal.
 */
public final class WatcherRefusal {

    private WatcherRefusal() {
    }

    /**
     * One kind of unfit watcher: its head, the ones the caller sees ({@code named}), whether one it does not see is
     * unfit, and its gesture, said of {@code "it"} for one named, {@code "each"} for several.
     */
    public record Kind(String head, List<String> named, boolean unseen, UnaryOperator<String> gesture) {}

    /**
     * The refusal of {@code kinds}, in order; empty when none is unfit. {@code who}: who may apply, said once for those
     * unseen — after the named ones, or after the head of the first unseen kind when none is named.
     */
    public static Optional<String> of(String who, Kind... kinds) {
        List<String> said = new ArrayList<>();
        boolean unseen = false;
        for (Kind kind : kinds) {
            unseen |= kind.unseen();
            if (!kind.named().isEmpty())
                said.add(kind.head() + ": " + String.join("; ", kind.named())
                    + kind.gesture().apply(kind.named().size() == 1 ? "it" : "each"));
        }
        if (said.isEmpty())
            return Arrays.stream(kinds).filter(Kind::unseen).findFirst().map(kind -> kind.head() + "; it " + who);
        return Optional.of(String.join("; ", said) + (unseen ? "; the entity " + who : ""));
    }
}
