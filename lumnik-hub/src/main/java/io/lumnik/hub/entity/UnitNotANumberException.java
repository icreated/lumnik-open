package io.lumnik.hub.entity;

/**
 * A source declares the unit of a column it writes as anything but a number (#2480), or feeds a column another source
 * converts with one (#2488): only a number converts, the view holds a converted column as one, and the repair belongs
 * to the door. Raised inside the apply transaction, before the view is written, so nothing is stored.
 */
public class UnitNotANumberException extends RuntimeException {

  private UnitNotANumberException(String message) {
    super(message);
  }

  /** {@code table} declares the unit of {@code column}, which it writes from {@code physical}, not a number. */
  public static UnitNotANumberException declared(String table, String physical, String column) {
    return new UnitNotANumberException("source '" + table + "', units." + column + ": its column '" + physical
        + "' is not a number — only a number converts; parse it at the door (parse-number)");
  }

  /** {@code table} feeds {@code column}, which {@code converter} converts, from {@code physical}, not a number. */
  public static UnitNotANumberException fed(String table, String physical, String column, String converter) {
    return new UnitNotANumberException("source '" + table + "': its column '" + physical + "' feeds " + column
        + ", which source '" + converter + "' converts, and is not a number — a converted column is a number in every "
        + "source; parse it at the door (parse-number)");
  }
}
