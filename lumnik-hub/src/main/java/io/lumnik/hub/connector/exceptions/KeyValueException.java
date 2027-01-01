package io.lumnik.hub.connector.exceptions;

import java.util.Collection;

/**
 * A row of the source holds a key value no run can go on from (#2722): none at all, which a view does not rule out, or a
 * watermark of {@code infinity}, which nothing comes after. Read once, such a row became the position, and every later
 * run read nothing. The run fails instead, whoever sees the row first: the measure of its target or the read. So does one
 * whose key is of a type the hub cannot ask from again (#2877).
 */
public class KeyValueException extends ConfigValidationException {

    private KeyValueException(String message) {
        super(message);
    }

    public static KeyValueException missing(String table, Collection<String> pkColumns) {
        return new KeyValueException("pk_columns (" + String.join(", ", pkColumns) + ") is NULL in at least one row of "
            + table + ": a row without its key cannot be kept or refreshed — leave such rows out of the view, or declare "
            + "columns that always hold a value");
    }

    public static KeyValueException notPageable(String table, String column, String why) {
        return new KeyValueException("column " + column + " of " + table + " cannot be the key or the watermark: " + why);
    }

    public static KeyValueException infiniteWatermark(String table, String column) {
        return new KeyValueException("watermark_column " + column + " is infinity in at least one row of " + table
            + ": no later change comes after it, so the next runs would read nothing — declare a column that says when "
            + "the row changed, or use mode: full");
    }
}
