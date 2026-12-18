package io.lumnik.hub.entity;

/**
 * #2540: a source's {@code units} that does not convert into its column's unit, judged at apply in the Entity's owner's
 * units — the catalogue's and those its kind: Units names. A {@code 400}, as when the parse judged it alone.
 */
public class SourceUnitRefusedException extends IllegalArgumentException {

  SourceUnitRefusedException(String message) {
    super(message);
  }
}
