package io.lumnik.hub.period;

import io.lumnik.hub.process.ProcessRuleEvaluator.Verdict;
import java.util.List;
import java.util.Map;

/**
 * A subject's tier at a close (#2302), from its membership in each tier: each tier's condition evaluated on the row the
 * close captured, never a Process's remembered state. Pure.
 */
public final class TierResolution {

    /** A subject against one tier's condition, at the cut. */
    public enum Membership { INSIDE, OUTSIDE, UNKNOWN }

    private TierResolution() {}

    /** The Processes' three-valued verdict, as a close says it. */
    public static Membership of(Verdict verdict) {
        return switch (verdict) {
            case TRUE -> Membership.INSIDE;
            case FALSE -> Membership.OUTSIDE;
            case UNKNOWN -> Membership.UNKNOWN;
        };
    }

    /**
     * The tier, {@code tiers} in priority order: the first {@code INSIDE}; null — unresolved — when an {@code UNKNOWN}
     * comes before any, for missing data never becomes a tier; {@code defaultTier} only when every tier is
     * {@code OUTSIDE}.
     */
    public static String resolve(List<String> tiers, Map<String, Membership> membership, String defaultTier) {
        for (String tier : tiers)
            if (membership.get(tier) == null) throw new IllegalArgumentException("no membership for tier " + tier);
        for (String tier : tiers) {
            switch (membership.get(tier)) {
                case INSIDE -> { return tier; }
                case UNKNOWN -> { return null; }
                case OUTSIDE -> { }
            }
        }
        return defaultTier;
    }
}
