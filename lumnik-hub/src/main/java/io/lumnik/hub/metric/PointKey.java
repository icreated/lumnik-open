package io.lumnik.hub.metric;

import io.lumnik.hub.sql.JoinKeys;
import io.lumnik.hub.view.ColumnKind;

import java.util.List;

/**
 * #2288: a materialised metric's point key, as an Entity joining the metric meets it. Each part is put in a canonical
 * text by its kind — a number or a text normalised as {@link JoinKeys#normalised} compares them, a date as
 * {@code YYYY-MM-DD}, a date and time as its instant in UTC — and the parts are digested together: the point side at
 * build time ({@code core.metric_point.join_key}), the Entity side in its view, so a row looks its point up by index.
 * Both sides give the same text only for parts of the same {@link Kind}: an Entity's apply refuses any other pairing.
 */
public final class PointKey {

    /** The family a number is read as ({@link #family}): a row carries it as a BigDecimal. */
    public static final String NUMERIC = "numeric";

    private PointKey() {
    }

    /** What a key part is, as a join meets it. */
    public enum Kind {
        /** A number or a text: compared by its normalised text. */
        VALUE("a number or a text"),
        DATE("a date"),
        /** A date and time, met as its instant. */
        INSTANT("a date and time");

        private final String said;

        Kind(String said) {
            this.said = said;
        }

        /** How a refusal names it. */
        public String said() {
            return said;
        }
    }

    /**
     * The type an Entity reads a joined metric's column as, from its {@code format_type} ({@link ColumnKind}'s
     * families): a number as {@code numeric}, a date as {@code date}, an instant as {@code timestamp} or
     * {@code timestamptz}, anything else as text. A column the writer widens ({@code integer} to {@code numeric}) keeps
     * its family. Null for null.
     */
    public static String family(String formatType) {
        if (formatType == null) return null;
        ColumnKind kind = ColumnKind.ofType(formatType);
        if (kind.number()) return NUMERIC;
        if (kind == ColumnKind.DATE) return "date";
        if (kind == ColumnKind.DATETIME)
            return formatType.contains("with time zone") || formatType.startsWith("timestamptz") ? "timestamptz" : "timestamp";
        return "text";
    }

    /** The kind of a type ({@code format_type} or a family); a null type is a text. */
    public static Kind kind(String type) {
        String family = family(type);
        if ("date".equals(family)) return Kind.DATE;
        if ("timestamp".equals(family) || "timestamptz".equals(family)) return Kind.INSTANT;
        return Kind.VALUE;
    }

    /** The canonical text of {@code expr}, a key part typed {@code type}; null for null. */
    public static String canonical(String expr, String type) {
        return switch (kind(type)) {
            case VALUE -> JoinKeys.normalised(expr);
            case DATE -> "to_char(" + expr + ", 'YYYY-MM-DD')";
            // a naive date and time is read as UTC, as JoinKeys reads it
            case INSTANT -> "to_char(" + ("timestamptz".equals(family(type)) ? expr + " AT TIME ZONE 'UTC'" : expr)
                + ", 'YYYY-MM-DD\"T\"HH24:MI:SS.US')";
        };
    }

    /**
     * The sha256 of the canonical parts, in the metric's {@code by} order (an index key of a fixed size, whatever the
     * dimension's length; never md5, which a FIPS build refuses and whose collisions can be made); null when a part is
     * null: it meets nothing.
     */
    public static String digest(List<String> canonicalParts) {
        String anyNull = String.join(" OR ", canonicalParts.stream().map(p -> p + " IS NULL").toList());
        return "(CASE WHEN " + anyNull + " THEN NULL ELSE sha256(convert_to(jsonb_build_array("
            + String.join(", ", canonicalParts) + ")::text, 'UTF8')) END)";
    }
}
