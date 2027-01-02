package io.lumnik.hub.connector.mapping.writer;

/**
 * A row its source names, whatever it holds (#2891): a Kafka message, by its topic, partition and offset. Any other row of a
 * table without a key is known by its content.
 */
public interface SourceIdentity {

  /** The row's {@code _row_hash}: the same each time the source gives this row. */
  String rowHash();

  /**
   * Whether this row may have been written when rows were known by their content: then it takes the row that holds its
   * content, when one is left, instead of landing beside it.
   */
  boolean mayBeHeldByContent();
}
