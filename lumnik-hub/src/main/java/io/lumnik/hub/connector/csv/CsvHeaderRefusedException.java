package io.lumnik.hub.connector.csv;

import io.lumnik.hub.connector.exceptions.AuthoredRunFailure;
import io.lumnik.hub.connector.exceptions.ConfigValidationException;

/**
 * A CSV file whose header row cannot be read, or lacks a column that is read (#2721), said by the file's name and what is wrong with its header — never
 * Commons CSV's text, which quotes the header's names (the first data row, when {@code has_header} is set on a file
 * without one). The same sentence on a local and a remote file (#2683). Authored: the run stores it as written; the
 * parser's failure stays its cause, for the log.
 */
public class CsvHeaderRefusedException extends ConfigValidationException implements AuthoredRunFailure {

    private final String why;

    /** {@code why}: the hub's own words; {@code cause}: the parser's failure, null when the header was read. */
    CsvHeaderRefusedException(String fileLabel, String why, Exception cause) {
        super("csv-file: " + fileLabel + ": " + why, cause);
        this.why = why;
    }

    /** What is wrong with the header, without the file's name: a one-shot's is the hub's own temporary copy. */
    public String why() {
        return why;
    }
}
