package io.lumnik.hub.connector.mapping.writer;

/**
 * The way a hub table takes a new shape: a new table (#1882, #2859). It is never retyped or rewritten in place, since
 * tenants share it. One recipe, said at the apply that needs it and by the run that fails without it.
 */
public final class TableAnew {

  private TableAnew() {}

  /**
   * The recipe for new types, where {@code goes} says whether the table goes with {@code connector} (see
   * {@link DynamicTableRegistry#goesWith}). One that stays keeps its types: deleting the connector would cost its rows and
   * change nothing, so it writes to another one, reached as {@code another} says. Who keeps the table is not said.
   */
  public static String retype(String connector, boolean goes, String another) {
    return goes ? "to retype it, " + recipe(connector)
        : "deleting the connector would leave this table with its types: give it a table of its own (" + another
            + "), run it, then point the entities at that table";
  }

  /** The recipe for {@code connector}'s table; {@code <connector>} where the name is not known. */
  public static String recipe(String connector) {
    return "delete the entities over this table, then `lm connector delete " + connector + " --force` (its rows go with it), "
        + "apply the connector again and run it";
  }
}
