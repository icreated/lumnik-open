package io.lumnik.hub.connector;

import java.util.regex.Pattern;

/** A source name pattern as integrators write it: literal text and two wildcards. */
public final class Globs {

    private Globs() {}

    /**
     * {@code *} any run of characters, {@code ?} one, every other character literal: {@code $} in an Oracle recycle-bin
     * name ({@code BIN$*}) is a dollar sign, and an sftp name with {@code ( ) + [ ] { } ^ $ |} or a backslash matches
     * itself (#2276).
     */
    public static Pattern toPattern(String glob) {
        StringBuilder regex = new StringBuilder("^");
        int literal = 0;   // where the literal run in progress starts: quoted whole, so a surrogate pair stays one
        for (int i = 0; i < glob.length(); i++) {
            char c = glob.charAt(i);
            if (c != '*' && c != '?') continue;
            if (i > literal) regex.append(Pattern.quote(glob.substring(literal, i)));
            regex.append(c == '*' ? ".*" : ".");
            literal = i + 1;
        }
        if (glob.length() > literal) regex.append(Pattern.quote(glob.substring(literal)));
        // DOTALL: a name may hold a line terminator, and * and ? match any character
        return Pattern.compile(regex.append('$').toString(), Pattern.DOTALL);
    }
}
