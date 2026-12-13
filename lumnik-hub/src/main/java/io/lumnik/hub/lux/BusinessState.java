package io.lumnik.hub.lux;

import java.util.Locale;

/** What a vital's value says about the business (#2336). Its word on the wire is the lowercase name. */
public enum BusinessState {
    HEALTHY, WATCH, CRITICAL, UNKNOWN;

    public String wire() {
        return name().toLowerCase(Locale.ROOT);
    }
}
