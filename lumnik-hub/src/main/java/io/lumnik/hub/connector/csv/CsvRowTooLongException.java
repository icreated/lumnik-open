package io.lumnik.hub.connector.csv;

import io.lumnik.hub.connector.exceptions.AuthoredRunFailure;
import io.lumnik.hub.connector.exceptions.ConnectorException;

/**
 * A row longer than the hub holds ({@link RecordBound}, #2740), whether a quote is never closed or the row is that long.
 * Nothing after it was read, so the read fails: said as a dead letter, the file would be done, archived or deleted with
 * rows of it nobody read. It names the file and the line, never the row's text.
 */
public class CsvRowTooLongException extends ConnectorException implements AuthoredRunFailure {

    private final String why;

    CsvRowTooLongException(String fileLabel, long line, Exception cause) {
        this(fileLabel, "the row that starts at line " + line + " " + CsvFileReader.TOO_LONG + ", or the row is that long. "
            + "Nothing after it was read", cause);
    }

    private CsvRowTooLongException(String fileLabel, String why, Exception cause) {
        super("csv-file: " + fileLabel + ": " + why, cause);
        this.why = why;
    }

    /** What is wrong, without the file's name: a one-shot's is the hub's own temporary copy. */
    public String why() {
        return why;
    }
}
