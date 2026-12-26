package io.lumnik.hub.connector.rest;

import java.util.regex.Pattern;

/**
 * A single bounded, single-line excerpt of a body or an error string, where one is shown on request: a REST pre-flight's
 * sample, an export's failure. Collapses whitespace (so pretty-printed XML/JSON newlines don't bloat a line) and caps
 * the length. A run's failure message never carries a source's body (#2683).
 */
public final class Snippets {

    private static final int MAX = 200;
    private static final Pattern WS = Pattern.compile("\\s+");

    private Snippets() {}

    /** A trimmed, whitespace-collapsed excerpt capped at {@value #MAX} chars (then a {@code …}). */
    public static String bound(String s) {
        return bound(s, MAX);
    }

    /** {@link #bound(String)} capped at {@code max} chars instead. */
    public static String bound(String s, int max) {
        if (s == null) return "";
        // We emit at most max chars and whitespace-collapse only ever shrinks, so scanning far past max is wasted regex
        // work on a huge response body. Inspect a bounded head window instead — generous enough that normal inputs are
        // untouched.
        int window = max * 8;
        String head = s.length() > window ? s.substring(0, window) : s;
        String collapsed = WS.matcher(head.strip()).replaceAll(" ");
        return collapsed.length() <= max ? collapsed : collapsed.substring(0, max) + "…";
    }
}
