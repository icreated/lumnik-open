package io.lumnik.hub.process;

/**
 * What a Process on a periods column does when its period rolls (#2304): {@code rearm}, a new period starts every
 * subject outside, or {@code continue}, the state crosses the period. No default: a Process that reads a period says it.
 */
public enum Roll {
    REARM("rearm"), CONTINUE("continue");

    private final String stored;

    Roll(String stored) {
        this.stored = stored;
    }

    /** The word the manifest writes. */
    public String stored() {
        return stored;
    }

    /** The roll {@code raw} names, exactly; null when the manifest declares none. */
    public static Roll parse(String raw, String path) {
        if (raw == null) return null;
        for (Roll roll : values())
            if (roll.stored.equals(raw)) return roll;
        throw new IllegalArgumentException(path + " must be rearm or continue");
    }
}
