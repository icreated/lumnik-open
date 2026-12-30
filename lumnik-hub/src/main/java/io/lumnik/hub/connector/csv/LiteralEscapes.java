package io.lumnik.hub.connector.csv;

import io.lumnik.hub.connector.exceptions.ConfigValidationException;
import org.apache.commons.csv.CSVFormat;

import java.io.FilterReader;
import java.io.IOException;
import java.io.Reader;

/**
 * Keeps {@code parser.escape} to what it declares (#2835): the character that escapes a quote, or itself. Commons CSV also
 * reads a letter after it, {@code n t r b f}, as a line feed, a tab…, and takes it off before a delimiter or a line end:
 * {@code C:\new\} came out cut in two lines, and joined to the next value. So the parser's escape is another one, {@link #OURS},
 * which this reader writes only where the file's escapes a quote or itself, over both characters of a doubled one: an escape
 * that is one of those letters is then never read as a line feed. It is put back in the values ({@link #restored}). One
 * character for one, so every position the parser gives is still the file's.
 *
 * <p>Any character may be in a file, Unicode's reserved ones too. What none holds once decoded is half a surrogate pair, so
 * {@link #OURS} is a first half with no second. The file's own pairs that begin with it, the last private characters, have it
 * moved to {@link #MOVED}, a second half with no first.
 */
final class LiteralEscapes extends FilterReader {

  private static final char OURS = '\uDBFF';
  private static final char MOVED = '\uDC00';
  private static final char QUOTE = CSVFormat.DEFAULT.getQuoteCharacter();

  private final char escape;
  /** What was read of the file and not handed over yet: {@code raw[from, to)}. */
  private final char[] raw = new char[8192];
  private int from;
  private int to;
  private boolean ended;
  /** The character before was an escape, and this one is what it escapes. */
  private boolean escaped;

  private LiteralEscapes(Reader in, char escape) {
    super(in);
    this.escape = escape;
  }

  /**
   * The escape to give a parser that reads {@link #over}; null when there is none.
   *
   * @throws ConfigValidationException when it is the delimiter, which the parser, given another one, no longer sees
   */
  static Character forParser(Character escape, char delimiter) {
    if (escape == null) return null;
    if (escape == delimiter) throw new ConfigValidationException("csv: parser.escape is the delimiter — use another character");
    return OURS;
  }

  /** {@code in}, for a parser whose escape is {@link #forParser}; itself when there is none. */
  static Reader over(Reader in, Character escape) {
    return escape == null ? in : new LiteralEscapes(in, escape);
  }

  /** {@code value} with the file's own escape. */
  static String restored(String value, Character escape) {
    if (escape == null || value == null || value.indexOf(OURS) < 0 && value.indexOf(MOVED) < 0) return value;
    StringBuilder own = new StringBuilder(value.length());
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (c == OURS) own.append(escape.charValue());
      else if (Character.isHighSurrogate(c) && i + 1 < value.length()) own.append(c).append(value.charAt(++i));   // a pair of the file
      else if (c == MOVED && i + 1 < value.length()) own.append(OURS).append(value.charAt(++i));
      else own.append(c);
    }
    return own.toString();
  }

  @Override
  public int read() throws IOException {
    char[] one = new char[1];
    return read(one, 0, 1) < 0 ? -1 : one[0];
  }

  @Override
  public int read(char[] buffer, int at, int length) throws IOException {
    int n = 0;
    while (n < length) {
      if (from == to) {
        // what is ready goes first: a failure of the source ahead must not lose the characters before it
        if (n > 0 || !fill()) break;
      }
      char c = raw[from];
      if (c == escape && !escaped) {
        if (from + 1 == to && !ended) {
          if (n > 0) break;
          fill();   // the character after an escape says what the escape is
        }
        escaped = from + 1 < to && (raw[from + 1] == QUOTE || raw[from + 1] == escape);
        buffer[at + n++] = escaped ? OURS : c;
      } else {
        buffer[at + n++] = c == escape ? OURS : c == OURS ? MOVED : c;   // an escape that is escaped, a pair of the file
        escaped = false;
      }
      from++;
    }
    return n == 0 && length > 0 ? -1 : n;
  }

  /** Reads more of the file behind what is left; false when there is nothing left at all. */
  private boolean fill() throws IOException {
    int left = to - from;
    System.arraycopy(raw, from, raw, 0, left);
    from = 0;
    to = left;
    int n = ended ? -1 : in.read(raw, to, raw.length - to);
    if (n < 0) ended = true;
    else to += n;
    return to > from;
  }
}
