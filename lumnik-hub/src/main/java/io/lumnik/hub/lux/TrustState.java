package io.lumnik.hub.lux;

import java.util.Locale;

/** How far a vital's number can be trusted (#2336), best first; the severity grows with the doubt. */
public enum TrustState {
    ATTESTED, UNWATCHED, UNKNOWN, LATE, FAILED;

    public int severity() {
        return ordinal();
    }

    public String wire() {
        return name().toLowerCase(Locale.ROOT);
    }
}
