package io.lumnik.hub.entity;

/**
 * #2436: a source's {@code previous} that cannot be counted — a duration read from a column that holds no number, or
 * counted back from a {@code latest_by} that is not a time. Refused at the apply; the door answers 400.
 */
public class PreviousReadingRefusedException extends RuntimeException {

  public PreviousReadingRefusedException(String message) {
    super(message);
  }
}
