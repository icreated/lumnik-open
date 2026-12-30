package io.lumnik.hub.connector.csv;

import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Function;
import java.util.stream.IntStream;

/**
 * The delimiter of a file that declares none. Each candidate splits the start of the file as the reader would, quotes
 * included, and the widths of the records say which one it is (#2699): counting characters took the commas inside the
 * values of a {@code ;} file for its delimiter.
 *
 * <p>The comma is judged last: it is also a decimal mark and a word of any text, where the others are hardly ever
 * anything but a delimiter. In doubt, the choice is the one whose rows the reader refuses by name, never the one that
 * lands them in the wrong columns.
 */
public final class DelimiterDetector {
  private DelimiterDetector() {}

  /** In order of preference, when nothing in the file tells two apart. */
  private static final char[] CANDIDATES = { ';', '\t', '|', ',' };

  private static final int SAMPLE_CHARS = 8192;

  /**
   * One candidate, and how many values it gives each record of the sample, up to the first it cannot read.
   *
   * @param strayQuotes the values left with a quote another candidate would have opened or closed there
   * @param stopped     a quote it finds misplaced ended the reading
   */
  private record Split(char delimiter, List<Integer> widths, int strayQuotes, boolean stopped) {
    int first() {
      return widths.isEmpty() ? 0 : widths.getFirst();
    }

    /** The records under the first one. */
    List<Integer> below() {
      return widths.subList(Math.min(1, widths.size()), widths.size());
    }

    /** It splits the header, and most of the rows below. */
    boolean splitsTheTable() {
      return first() > 1 && !(stopped && widths.size() == 1)
          && 2 * below().stream().filter(w -> w > 1).count() >= below().size();
    }

    /** It gives most records the header's width, and most of them strictly more values than {@code other} does. */
    boolean outdoes(Split other) {
      int both = Math.min(widths.size(), other.widths.size());
      long wider = IntStream.range(0, both).filter(i -> widths.get(i) > other.widths.get(i)).count();
      return first() > other.first() && 2 * wider > both && mostly(widths, first());
    }
  }

  /** The delimiter of a file whose first line is its header. */
  public static char detect(Path file, Charset encoding) {
    return detect(file, encoding, null, null);
  }

  /**
   * @param columns the columns declared for a file without a header; null when its first line is the header
   * @param escape  the character that escapes a quote in a value, or null
   */
  static char detect(Path file, Charset encoding, List<String> columns, Character escape) {
    String sample = sample(file, encoding);
    List<Split> splits = splits(sample, escape);
    return columns == null || columns.isEmpty() ? underAHeader(splits, sample) : withoutHeader(splits, columns.size());
  }

  private static char underAHeader(List<Split> splits, String sample) {
    List<Split> tables = splits.stream().filter(Split::splitsTheTable).toList();
    int fewest = tables.stream().mapToInt(Split::strayQuotes).min().orElse(0);
    Split best = null;
    for (Split s : tables) {   // the comma last: it must do better, where the others only wider
      if (s.strayQuotes() > fewest) continue;
      if (best == null || (s.delimiter() == ',' ? s.outdoes(best) : s.first() > best.first())) best = s;
    }
    if (best != null) return best.delimiter();
    // Its rows say nothing: the header alone does, then a header whose quotes this delimiter cannot read, for the reader
    // to refuse it.
    for (Split s : splits) if (s.first() > 1) return s.delimiter();
    String header = sample.lines().filter(l -> !l.isEmpty()).findFirst().orElse("");
    for (Split s : splits) if (s.widths().isEmpty() && header.indexOf(s.delimiter()) >= 0) return s.delimiter();
    return oneColumn(splits, Split::below);
  }

  /**
   * The candidate that gives the declared width to the most records, and to most of them from the first that has it: a
   * block may stand above the table. One record at the end of the sample is no table.
   */
  private static char withoutHeader(List<Split> splits, int declared) {
    if (declared == 1) return oneColumn(splits, Split::widths);
    Split best = null;
    long most = 0;
    for (Split s : splits) {
      int from = s.widths().indexOf(declared);
      if (from < 0) continue;
      List<Integer> table = s.widths().subList(from, s.widths().size());
      long asDeclared = table.stream().filter(w -> w == declared).count();
      if (asDeclared > most && mostly(table, declared) && (from == 0 || table.size() > 1)) {
        best = s;
        most = asDeclared;
      }
    }
    if (best != null) return best.delimiter();
    // No row is as declared: the delimiter that splits them, so each is refused for its width
    return splits.stream().max(Comparator.comparingLong(s -> s.widths().stream().filter(w -> w > 1).count()))
        .map(Split::delimiter).orElse(',');
  }

  /**
   * One column is expected of {@code rows}. Two of them or more, most split into one same width, are a table all the same
   * (a title above it, columns not declared): its own delimiter, so each is refused. Else the candidate that leaves the
   * most values whole, the comma when it does as well as another.
   */
  private static char oneColumn(List<Split> splits, Function<Split, List<Integer>> rows) {
    for (Split s : splits) {
      List<Integer> widths = rows.apply(s);
      if (widths.size() > 1 && widths.stream().filter(w -> w > 1).distinct().anyMatch(w -> mostly(widths, w))) {
        return s.delimiter();
      }
    }
    return splits.stream()
        .max(Comparator.comparingLong((Split s) -> s.widths().stream().filter(w -> w == 1).count())
            .thenComparing(s -> s.delimiter() == ','))
        .map(Split::delimiter).orElse(',');
  }

  private static boolean mostly(List<Integer> widths, int width) {
    return 2 * widths.stream().filter(w -> w == width).count() > widths.size();
  }

  private static List<Split> splits(String sample, Character escape) {
    List<Split> out = new ArrayList<>();
    for (char c : CANDIDATES) if (escape == null || escape != c) out.add(split(sample, c, escape));
    return out;
  }

  /** The last record of a cut sample is cut too, and does not count; a quote left open there says nothing either. */
  private static Split split(String sample, char delimiter, Character escape) {
    CSVFormat format = CSVFormat.Builder.create(CSVFormat.DEFAULT).setDelimiter(delimiter)
        .setEscape(LiteralEscapes.forParser(escape, delimiter)).build();
    boolean cut = sample.length() == SAMPLE_CHARS;
    List<Integer> widths = new ArrayList<>();
    int stray = 0;
    boolean stopped = false;
    try (CSVParser parser = CSVParser.parse(LiteralEscapes.over(new StringReader(sample), escape), format)) {
      for (CSVRecord r : parser) {
        widths.add(r.size());
        for (String value : r) if (holdsAnothersQuote(value)) stray++;
      }
      if (cut && widths.size() > 1) widths.removeLast();
    } catch (IOException | UncheckedIOException broken) {
      stopped = !(cut && CsvFileReader.endedInAQuote(broken));
    }
    return new Split(delimiter, widths, stray, stopped);
  }

  /** {@code 1,"Dupont}: a quote at the start, or beside another candidate, that this one left in the text. */
  private static boolean holdsAnothersQuote(String value) {
    if (value.startsWith("\"")) return true;
    for (char c : CANDIDATES) if (value.contains(c + "\"") || value.contains("\"" + c)) return true;
    return false;
  }

  /** The start of the file, its BOM left out: a quote right after it opens a value. Empty when it cannot be read. */
  private static String sample(Path file, Charset encoding) {
    // a byte the encoding cannot read is replaced: it is no reason to miss the delimiter
    try (Reader rdr = new InputStreamReader(Files.newInputStream(file), encoding)) {
      char[] buf = new char[SAMPLE_CHARS + 1];
      int n = 0;
      for (int read; n < buf.length && (read = rdr.read(buf, n, buf.length - n)) > 0; ) n += read;
      int from = n > 0 && buf[0] == '\uFEFF' ? 1 : 0;
      return new String(buf, from, Math.min(n - from, SAMPLE_CHARS));
    } catch (IOException e) {
      return "";
    }
  }
}
