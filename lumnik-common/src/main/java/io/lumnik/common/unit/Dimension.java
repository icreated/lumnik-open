package io.lumnik.common.unit;

/**
 * What a unit measures (#2474). Two units convert only within one dimension: a mass never becomes a volume, a ratio
 * (ppm) never a concentration (mg/L), whatever holds for water. Every dimension but {@link #CURRENCY} has one base
 * unit; two currencies never convert into each other: the hub reads the amount its source already converted (#2518).
 */
public enum Dimension {
    LENGTH, MASS, TEMPERATURE, VOLUME, AREA, PRESSURE, DURATION, FLOW, CONCENTRATION, SPEED, ENERGY, POWER, DATA,
    RATIO, COUNT, CURRENCY;

    /** The dimension in words, lower case: {@code a mass}, {@code a ratio}. */
    public String words() {
        return switch (this) {
            case LENGTH -> "a length";
            case MASS -> "a mass";
            case TEMPERATURE -> "a temperature";
            case VOLUME -> "a volume";
            case AREA -> "an area";
            case PRESSURE -> "a pressure";
            case DURATION -> "a duration";
            case FLOW -> "a flow";
            case CONCENTRATION -> "a concentration";
            case SPEED -> "a speed";
            case ENERGY -> "an energy";
            case POWER -> "a power";
            case DATA -> "a data size";
            case RATIO -> "a ratio";
            case COUNT -> "a count";
            case CURRENCY -> "a currency";
        };
    }
}
