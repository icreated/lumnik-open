package io.lumnik.hub.entity;

/**
 * #2410: a source's {@code latest_by} names a column that does not order as time does — neither a date, a timestamp
 * nor a number. Refused at apply.
 */
public class LatestByUnorderedException extends RuntimeException {

  public LatestByUnorderedException(String table, String column) {
    super("source '" + table + "' keeps its latest row by '" + column + "', which is neither a date, a timestamp nor a "
        + "number: latest_by orders as time does — type it at the door (parse-date, parse-number)");
  }
}
