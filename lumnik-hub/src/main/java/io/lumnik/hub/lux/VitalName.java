package io.lumnik.hub.lux;

import io.lumnik.hub.metric.MetricManifestParser;

import java.util.regex.Pattern;

/**
 * A vital's name (#2336): the one rule its manifest's {@code metadata.name} and the doors' {@code {name}} share, so a
 * name the apply stores is always one the read doors accept.
 */
public final class VitalName {

    private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9-]{0,62}");

    private VitalName() {}

    /**
     * {@code value}, a lower-case slug of at most 63 characters, not blank, not padded; else refused naming
     * {@code field}, never quoting the value.
     */
    public static String check(String value, String field) {
        MetricManifestParser.identifier(value, field);
        if (!NAME.matcher(value).matches())
            throw new IllegalArgumentException(field + " must be lower-case letters, digits and -, "
                + "start with a letter, at most 63 characters");
        return value;
    }
}
