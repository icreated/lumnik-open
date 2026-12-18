package io.lumnik.hub.unit;

import java.util.Locale;

/**
 * The unit system a tenant chooses to read figures in (#2522): the unit of every dimension it does not name, once the
 * hub converts on read (#2523). Chosen or not: without one, every figure stays in the unit it is stored in.
 */
public enum UnitSystem {
    METRIC, US, UK;

    /** As a manifest writes it: lower case. */
    public String written() {
        return name().toLowerCase(Locale.ROOT);
    }
}
