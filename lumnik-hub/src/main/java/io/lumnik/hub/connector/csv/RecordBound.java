package io.lumnik.hub.connector.csv;

import java.io.FilterReader;
import java.io.IOException;
import java.io.Reader;

/**
 * Stops the reading of one record past {@link #MOST} characters (#2740): one quote opened and never closed made the rest
 * of the file one value, held whole, and a 300 MB file emptied the hub's heap.
 */
final class RecordBound extends FilterReader {

  /** The parser reads a little ahead of the record it gives, which counts for the next one: well under this. */
  static final int MOST = 16 * 1024 * 1024;

  static final class TooLong extends IOException {
    TooLong() {
      super("a record is longer than the hub reads");
    }
  }

  private long read;

  RecordBound(Reader in) {
    super(in);
  }

  /** The record before is whole: how many characters were read for it. */
  long nextRecord() {
    long record = read;
    read = 0;
    return record;
  }

  @Override
  public int read() throws IOException {
    int c = in.read();
    if (c >= 0) count(1);
    return c;
  }

  @Override
  public int read(char[] buffer, int from, int length) throws IOException {
    int n = in.read(buffer, from, length);
    if (n > 0) count(n);
    return n;
  }

  private void count(int n) throws TooLong {
    read += n;
    if (read > MOST) throw new TooLong();
  }
}
