package io.lumnik.hub.connector.csv;

import io.lumnik.common.error.Throwables;
import io.lumnik.hub.connector.exceptions.ConfigValidationException;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;

import io.lumnik.hub.connector.api.types.MalformedRecord;

import java.io.IOException;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Reads CSV rows from a file as {@code Map<String, Object>} (column name → cell value).
 *
 * <p>Auto-detection (encoding, delimiter) is Task 18.
 * For Task 17, defaults are UTF-8 + comma + has-header + BOM strip.
 */
public class CsvFileReader {

  /**
   * Parse-work counter: CSV records tokenized by this reader instance, across all calls —
   * including the skipped prefix of a resumed window and the one-record peek at a window
   * boundary. Test-visible instrumentation for the lot-5b O(R) proof (every row tokenized
   * at most twice per run: once delivered + at most one peeked re-read); no production logic
   * reads it.
   */
  private long rowsTokenized;

  /** Characters of the rows delivered by this instance, across all calls: what the windows of one chunk weigh together. */
  private long charsDelivered;

  private final Supplier<RequiredColumns> required;

  public CsvFileReader() {
    this(() -> RequiredColumns.NONE);
  }

  /** @param required what each file's header must hold, asked only when a header is read: most windows resume past it */
  CsvFileReader(Supplier<RequiredColumns> required) {
    this.required = required;
  }

  /** Whether the rows delivered since {@code from}, an earlier {@link #charsDelivered}, make a full chunk by their weight. */
  boolean heavySince(long from) {
    return charsDelivered - from > WINDOW_CHARS;
  }

  long charsDelivered() {
    return charsDelivered;
  }

  /** Records tokenized by this instance so far (delivered + skipped + peeked). */
  public long rowsTokenized() {
    return rowsTokenized;
  }

  public record Config(
      Charset encoding,
      char delimiter,
      boolean hasHeader,
      boolean bomStrip,
      List<String> nullValues,
      List<String> columns,         // required when hasHeader == false; ignored otherwise
      boolean skipLeadingShortRows, // #1863: skip the too-short lines BEFORE the first full-width one
      Character escape              // #1877: the character that escapes a quote inside a quoted value; null = RFC 4180 doubling
  ) {
    /**
     * Every config but the one of a first read of a headerless file has no preamble to skip, so
     * {@code skipLeadingShortRows} is off unless said: a window resumed from a checkpoint is mid-table by construction.
     */
    public Config(Charset encoding, char delimiter, boolean hasHeader, boolean bomStrip,
                  List<String> nullValues, List<String> columns) {
      this(encoding, delimiter, hasHeader, bomStrip, nullValues, columns, false);
    }

    /** No escape character unless said: the file doubles its quotes (RFC 4180). */
    public Config(Charset encoding, char delimiter, boolean hasHeader, boolean bomStrip,
                  List<String> nullValues, List<String> columns, boolean skipLeadingShortRows) {
      this(encoding, delimiter, hasHeader, bomStrip, nullValues, columns, skipLeadingShortRows, null);
    }

    /**
     * The delimiter of {@code parser.lines: true} (#1415): ASCII's own unit separator — a marker, never a split: a
     * line that holds it is joined back whole ({@code lineRow}). Line mode rides on the delimiter
     * because every resume path already carries the delimiter — the remote cursor persists it — so the mode
     * reaches them with no new field and no new cursor format. The validator reserves this character.
     */
    public static final char LINES = '\u001F';

    /** One line = one row: no field splitting, and no quote character a line could open and never close. */
    public boolean lines() {
      return delimiter == LINES;
    }

    public static Config defaults() {
      return new Config(StandardCharsets.UTF_8, ',', true, true,
          List.of("", "NULL", "null", "#N/A"), null);
    }
  }

  public static Config autoDetect(Path file) {
    return autoDetect(file, EncodingDetector.detect(file));
  }

  /** The detection of a file whose encoding is already chosen: ICU runs once for the file, not once per ask. */
  public static Config autoDetect(Path file, Charset enc) {
    char delim = DelimiterDetector.detect(file, enc);
    return new Config(enc, delim, true, true,
        List.of("", "NULL", "null", "#N/A"), null);
  }

  /** Outcome of a bounded read: events consumed past the skip point, and whether the file ended. */
  public record Window(long consumed, boolean fileExhausted) {}

  /**
   * Reads the whole file, isolating malformed rows instead of aborting. Thin wrapper over
   * {@link #readWindow} with no skip and no row limit.
   *
   * <p>Recoverable per-row failures (e.g. wrong column count → {@code IllegalArgumentException}
   * at {@code rec.get(...)}) are sent to {@code malformed} with the partial cell values, and
   * parsing continues. A tokenizer desync (unterminated quote → {@code UncheckedIOException} at
   * iterator advance) is sent to {@code malformed} with {@code rawValues == null} and stops this
   * file — the rest of the stream is suspect. A remote transport that dropped is not a desync: it is
   * thrown, the read fails ({@code TransportReadFailure}, #2682). Nor is a row longer than the hub holds
   * ({@link CsvRowTooLongException}, #2740).
   */
  public void readAll(Path file, Config cfg,
                      Consumer<Map<String, Object>> rows,
                      Consumer<MalformedRecord> malformed) throws Exception {
    readWindow(file, cfg, 0L, Integer.MAX_VALUE, rows, malformed);
  }

  /**
   * Streams events from {@code file}, dropping the first {@code skip} events (already consumed on a
   * resume) and stopping once {@code maxGood} good rows have been delivered — so only {@code maxGood}
   * rows are ever held downstream and the unread tail is never parsed or materialized. Good rows go
   * to {@code rows}, isolated malformed rows to {@code malformed}; a tokenizer desync is file-fatal
   * (one entry, then stop); a remote transport that dropped fails the read ({@code TransportReadFailure},
   * #2682). Returns the events consumed past {@code skip} and whether the file was
   * exhausted (EOF or desync). The skip prefix is still parsed each call — the connector re-opens the
   * file per chunk — but it is never retained.
   */
  public Window readWindow(Path file, Config cfg, long skip, int maxGood,
                           Consumer<Map<String, Object>> rows,
                           Consumer<MalformedRecord> malformed) throws Exception {
    Config effective = cfg == null ? autoDetect(file) : cfg;
    return readWindow(decoding(file, effective.encoding()), String.valueOf(file.getFileName()),
        effective, skip, maxGood, rows, malformed);
  }

  /**
   * Stream twin of {@link #readWindow(Path, Config, long, int, Consumer, Consumer)} for sources
   * that are not local paths (the remote transports, lot-5b B2): identical skip/maxGood/malformed
   * semantics — literally the same {@link #scan} engine — over a caller-opened {@link Reader},
   * which is consumed and closed by this call. {@code cfg} is required (no auto-detect: there is
   * no Path, only a stream) and {@code fileLabel} names the SOURCE file in malformed records, so
   * DLQ entries point at the remote path, never at an ephemeral local copy.
   */
  public Window readWindow(Reader rdr, String fileLabel, Config cfg, long skip, int maxGood,
                           Consumer<Map<String, Object>> rows,
                           Consumer<MalformedRecord> malformed) throws Exception {
    Objects.requireNonNull(cfg, "cfg (no auto-detect here: there is no Path, only a stream)");
    try (rdr) {
      Scan s = scan(rdr, fileLabel, cfg, skip, maxGood, rows, malformed, null, 0L, 0L);
      return new Window(s.consumed(), s.exhausted());
    }
  }

  /**
   * Outcome of a checkpoint-capable window (lot-5b fast path): the plain {@link Window} fields,
   * plus — when the window ended on a full chunk with more records ahead — the
   * {@linkplain CheckpointingReader.Checkpoint checkpoint} of the PEEKED next record (in the
   * coordinates of the reader this window ran on: an anchor-relative position for a resumed
   * reader; the caller adds its base anchor for an absolute one), and the stripped header names
   * (from the stream on a first window, echoing the configured columns on a resumed one).
   * {@code nextCheckpoint} is {@code null} when the file is exhausted, when the peek hit a
   * tokenizer desync (the next — fallback — window isolates it, exactly as today), or when the
   * charset turned out uncheckpointable: the caller then writes a legacy cursor.
   */
  public record CheckpointedWindow(long consumed, boolean fileExhausted,
                                   CheckpointingReader.Checkpoint nextCheckpoint,
                                   long nextLineBase, List<String> headers) {}

  /**
   * The checkpoint-capable twin of {@link #readWindow}: identical skip/maxGood/malformed
   * semantics (same loop — literally, see {@link #scan}), but reading through a
   * {@link CheckpointingReader} so the window can name a resumable position for its end.
   *
   * <p>The reader is consumed and closed by this call. It may be freshly opened at byte 0
   * (first window: {@code cfg} does header inference as configured) or produced by
   * {@link CheckpointingReader#resume} (resumed window: {@code cfg} must carry
   * {@code hasHeader=false} + the cursor's captured {@code columns}, since the header line is
   * behind the anchor). Char positions self-adjust: a resumed reader already counts the skipped
   * delta as delivered, so the parser's record positions are rebased on
   * {@link CheckpointingReader#charsDelivered()} at entry.
   */
  public CheckpointedWindow readWindowCheckpointed(CheckpointingReader rdr, String fileLabel,
                                                   Config cfg, long skip, int maxGood, long lineBase,
                                                   Consumer<Map<String, Object>> rows,
                                                   Consumer<MalformedRecord> malformed) throws Exception {
    Objects.requireNonNull(cfg, "cfg (no auto-detect here: there is no Path, only a stream)");
    try (rdr) {
      Scan s = scan(rdr, fileLabel, cfg, skip, maxGood, rows, malformed, rdr,
          rdr.charsDelivered(), lineBase);
      return new CheckpointedWindow(s.consumed(), s.exhausted(), s.next(), s.nextLineBase(), s.headers());
    }
  }

  /** The most characters one window delivers (#2740): 500 rows of a few million each would empty the heap as one does. */
  private static final long WINDOW_CHARS = 2L * RecordBound.MOST;

  static final String TOO_LONG = "is longer than " + RecordBound.MOST / (1024 * 1024)
      + " million characters, the most the hub reads: most often a quote is opened there and never closed";

  private record Scan(long consumed, boolean exhausted,
                      CheckpointingReader.Checkpoint next, long nextLineBase,
                      List<String> headers) {}

  /**
   * The single window engine both paths share, so their skip/maxGood/malformed semantics cannot
   * drift. {@code ckpt} is {@code null} on the plain path; when present it is the SAME object as
   * {@code rdr}, and {@code charBase} is its chars-delivered count at entry (0 for a fresh
   * stream, the skipped delta for a resumed one) — parser record positions are relative to where
   * parsing started, reader checkpoints to the reader's own stream.
   */
  private Scan scan(Reader rdr, String fileLabel, Config effective, long skip, int maxGood,
                    Consumer<Map<String, Object>> rows, Consumer<MalformedRecord> malformed,
                    CheckpointingReader ckpt, long charBase, long lineBase) throws Exception {
    long seen = 0;       // events read from the stream start (good + malformed)
    long consumed = 0;   // events delivered or isolated past `skip` (this window)
    int good = 0;        // good rows delivered this window
    long delivered = 0;  // characters of the rows past `skip`
    // #1863: false while the table has not begun, and only a read from the top can be in that state — a resumed
    // window's config does not ask (skipLeadingShortRows is off), so it starts mid-table.
    boolean preamble = effective.skipLeadingShortRows();
    CSVFormat format = buildFormat(effective);   // a format the parser refuses is the configuration's, never the header's
    CSVParser opened;
    RecordBound bound = new RecordBound(rdr);
    try {
      opened = format.parse(LiteralEscapes.over(bound, effective.escape()));
    } catch (CheckpointingReader.UndecodableByteException headerBytes) {
      // The first record, header included, holds a byte the encoding does not map: nothing was read.
      if (seen >= skip) {
        malformed.accept(new MalformedRecord(fileLabel, lineBase + 1, null, undecodableSentence(headerBytes, lineBase + 1)));
        consumed++;
      }
      return new Scan(consumed, true, null, 0L, List.of());
    } catch (TransportReadFailure dropped) {
      throw dropped;   // the transport's, never the header's (#2682)
    } catch (RecordBound.TooLong headerRow) {
      throw new CsvHeaderRefusedException(fileLabel, "its header row " + TOO_LONG, headerRow);
    } catch (IOException unread) {
      if (!quoteLeftOpen(unread)) throw unread;   // a disk, a mount, a copy: the reader's to say, never the header's
      throw new CsvHeaderRefusedException(fileLabel, headerRefusal(unread, effective), unread);
    } catch (IllegalArgumentException refused) {
      if (!nameMissing(refused)) throw refused;   // not a refusal this reader knows: a defect, as any other
      throw new CsvHeaderRefusedException(fileLabel, headerRefusal(refused, effective), refused);
    }
    try (CSVParser parser = opened) {
      Set<String> nullSet = new HashSet<>(effective.nullValues());
      Map<String, String> originalToStripped = strippedHeaders(fileLabel, parser.getHeaderNames(), effective);
      int declaredColumns = originalToStripped.size();
      List<String> headers = List.copyOf(originalToStripped.values());
      // at the file's start only: a window that reads up to its place again has rows of it in the table already
      if (skip == 0 && effective.hasHeader() && !headers.isEmpty()) required.get().check(fileLabel, headers);   // an empty file has none
      Iterator<CSVRecord> it = parser.iterator();
      while (good < maxGood) {
        CSVRecord rec;
        long startsAt = lineBase + parser.getCurrentLineNumber() + 1;
        long weighed = bound.nextRecord();
        if (seen > skip) {
          delivered += weighed;
          charsDelivered += weighed;
        }
        // rows this long make a full window by their weight; a whole read hands its rows on one by one
        boolean heavy = delivered > WINDOW_CHARS;
        // never without a row: a reader that gives none has read its source to the end
        if (heavy && good > 0 && maxGood != Integer.MAX_VALUE) break;
        try {
          if (!it.hasNext()) return new Scan(consumed, true, null, 0L, headers);   // EOF
          rec = it.next();
          rowsTokenized++;
        } catch (UncheckedIOException tokenizerDesync) {
          // Commons CSV wraps a tokenizer/IO failure (e.g. unterminated quote) as an
          // UncheckedIOException — the stream is desynced, so this file is fatal. Narrowed to the
          // I/O wrapper on purpose: any OTHER RuntimeException (e.g. an NPE) is a real defect and
          // must propagate to fail the run loudly, not masquerade as a "malformed source" entry.
          // A remote transport that dropped is not the file's (#2682): where a desync's "read to its
          // end" would archive the file with the rest of it unread, the read fails and the cursor stays.
          TransportReadFailure.rethrowIfDropped(tokenizerDesync);
          if (tokenizerDesync.getCause() instanceof RecordBound.TooLong tooLong) {
            // Not a desync either: rows may follow, and the file is not read to its end. Those before it are handed
            // over first; the next window meets it again and fails. The line is the one it starts on.
            if (good > 0 && maxGood != Integer.MAX_VALUE) return new Scan(consumed, false, null, 0L, headers);
            throw new CsvRowTooLongException(fileLabel, startsAt, tooLong);
          }
          if (seen >= skip) {
            long line = lineBase + parser.getCurrentLineNumber();
            // A byte the encoding cannot decode sits in the record after the last one read (#1887): the parser's
            // line number is already that record's.
            malformed.accept(tokenizerDesync.getCause() instanceof CheckpointingReader.UndecodableByteException bytes
                ? new MalformedRecord(fileLabel, line, null, undecodableSentence(bytes, line))
                : new MalformedRecord(fileLabel, line, null, desyncSentence(tokenizerDesync)));
            consumed++;
          }
          return new Scan(consumed, true, null, 0L, headers);
        }
        boolean leadingShort = preamble && rec.size() < declaredColumns;
        if (!leadingShort) preamble = false;   // the first full-width record: the table has begun
        if (seen++ < skip) {
          continue;   // already-consumed event on resume: counted, delivered to no one
        }
        if (leadingShort) {
          // The block before the table (#1863): read, counted, not an anomaly. The line it stood on is kept for the log.
          malformed.accept(new MalformedRecord(fileLabel, lineBase + parser.getCurrentLineNumber(),
              heavy ? null : values(rec, effective), "Leading short row skipped: " + rec.size() + " of " + declaredColumns + " values", true));
          consumed++;
          continue;
        }
        Map<String, Object> row;
        try {
          row = effective.lines()
              ? lineRow(rec, headers.get(0), nullSet, effective.bomStrip())
              : toRow(rec, originalToStripped, nullSet, effective);
        } catch (IllegalArgumentException badColumns) {
          // Column-count mismatch: isolate this row, keep going.
          malformed.accept(new MalformedRecord(
              fileLabel, lineBase + parser.getCurrentLineNumber(), heavy ? null : values(rec, effective), badColumns.getMessage()));   // too many to hold: said by their lines
          consumed++;
          continue;
        }
        rows.accept(row);
        consumed++;
        good++;
      }
      // The window is full; what the boundary means is its own question.
      bound.nextRecord();
      return boundary(it, parser, ckpt, charBase, lineBase, consumed, headers);
    }
  }

  /**
   * What the end of a full window MEANS. Peeking one record ahead is what lets a file that ends
   * exactly on the boundary be reported as exhausted now, sparing the next chunk a full re-open and
   * skip just to hit EOF. Four outcomes live here and none of them belongs in the row loop: clean
   * EOF, a tokenizer desync just past the boundary, a resumable checkpoint, and a charset that
   * cannot be checkpointed (rows already delivered are fine; only the cursor stays legacy-shaped).
   */
  private Scan boundary(Iterator<CSVRecord> it, CSVParser parser, CheckpointingReader ckpt,
                        long charBase, long lineBase, long consumed, List<String> headers) throws TransportReadFailure {
    // Chunk is full. Peek one record ahead so a file that ends exactly on this boundary is
    // reported as exhausted now — sparing the next chunk a full re-open + skip just to hit EOF.
    if (ckpt == null) {
      boolean more;
      try {
        more = it.hasNext();
        if (more) rowsTokenized++;   // the peek parses one record ahead
      } catch (UncheckedIOException desyncAhead) {
        // a tokenizer desync, or a transport that dropped, sits just past the boundary: the window's rows are whole, and
        // the next window reopens the file — it isolates the desync, or meets the transport again
        more = true;
      }
      return new Scan(consumed, !more, null, 0L, headers);
    }
    // Checkpoint path: the peeked record's start IS the resumable position (design finding 4 —
    // no extra parse work: hasNext() already tokenized it; next() surfaces the cached record).
    // Line accounting for file-absolute DLQ lines: capture the physical lines consumed BEFORE
    // the peek — the resumed window's parser restarts its line counter at the anchor, and adds
    // this base back. (An ignored empty line sitting exactly on the window boundary shifts the
    // base by its count — an accepted corner: the affected value is a diagnostic line number,
    // never a row.)
    long boundaryLine = lineBase + parser.getCurrentLineNumber();
    CSVRecord peeked;
    try {
      if (!it.hasNext()) return new Scan(consumed, true, null, 0L, headers);
      peeked = it.next();
      rowsTokenized++;
    } catch (UncheckedIOException desyncAhead) {
      // A dropped transport keeps the anchor this window resumed from: "more, no checkpoint" would send
      // every window left of the file back to byte 0 (#2682).
      TransportReadFailure.rethrowIfDropped(desyncAhead);
      // Desync just past the boundary: report "more" with no checkpoint — the caller writes a
      // legacy cursor and the next (fallback) window isolates it, exactly as the plain path.
      return new Scan(consumed, false, null, 0L, headers);
    }
    CheckpointingReader.Checkpoint cp;
    try {
      cp = ckpt.checkpoint(charBase + peeked.getCharacterPosition());
    } catch (CheckpointingReader.UncheckpointableCharsetException offAllowlist) {
      cp = null;   // rows already delivered are fine; only the cursor stays legacy-shaped
    }
    return new Scan(consumed, false, cp, boundaryLine, headers);
  }

  /**
   * Legacy 3-arg overload — preserves the <em>abort on the first malformed row</em> contract for the
   * direct ingest path ({@code CsvIngestService}) and other callers that must fail rather than
   * isolate. It delegates to the isolating overload with a malformed sink that re-throws, so the
   * first malformed row stops the read.
   *
   * <p>The thrown exception is a uniform {@link IllegalStateException} (carrying {@code file:line} and
   * the underlying message), not the original Apache Commons CSV exception type. Callers here treat
   * any throwable from the read as a hard failure (they catch {@code Exception} and re-wrap), so the
   * exact type is immaterial — only the abort contract matters.
   */
  public void readAll(Path file, Config cfg, Consumer<Map<String, Object>> consumer) throws Exception {
    readAll(file, cfg, consumer, m -> {
      throw new IllegalStateException("malformed CSV row at " + m.file() + ":" + m.line()
          + " — " + m.message());
    });
  }

  private CSVFormat buildFormat(Config effective) {
    if (effective.hasHeader() && !effective.lines()) {
      return CSVFormat.Builder.create(CSVFormat.DEFAULT)
          .setDelimiter(effective.delimiter())
          .setEscape(LiteralEscapes.forParser(effective.escape(), effective.delimiter()))
          .setHeader()
          .setSkipHeaderRecord(true)
          .setIgnoreEmptyLines(true)
          .build();
    }
    if (effective.columns() == null || effective.columns().isEmpty()) {
      throw new ConfigValidationException(
          "csv: has-header=false requires an explicit 'columns' list "
          + "(headerless files have no column names to infer)");
    }
    return CSVFormat.Builder.create(CSVFormat.DEFAULT)
        .setDelimiter(effective.delimiter())
        .setQuote(effective.lines() ? null : CSVFormat.DEFAULT.getQuoteCharacter())
        .setEscape(LiteralEscapes.forParser(effective.escape(), effective.delimiter()))
        .setHeader(effective.columns().toArray(new String[0]))
        .setSkipHeaderRecord(false)
        .setIgnoreEmptyLines(true)
        .build();
  }

  /**
   * Map each header key to its BOM-stripped, trimmed form, parsed once and reused per row. The
   * trim is unconditional: a legacy export may pad its header line to a display width (#1853).
   *
   * <p>A name given twice is refused (#2713): a row is a map, so one of the two columns would be lost, and a window
   * resumed past the header would count the values of a full row as one too many. The columns are said by their places: a
   * name is a value of the first row when {@code has_header} is set on a file without one. Two cases are two names, as in
   * the table.
   */
  private static Map<String, String> strippedHeaders(String fileLabel, List<String> names, Config effective) {
    Map<String, String> originalToStripped = new LinkedHashMap<>();
    Map<String, Integer> places = new HashMap<>();
    for (int i = 0; i < names.size(); i++) {
      String name = stripBom(names.get(i), effective.bomStrip());
      if (effective.hasHeader()) name = LiteralEscapes.restored(name, effective.escape());   // parser.columns never were in the file
      name = name.strip();
      Integer first = places.putIfAbsent(name, i);
      if (first != null) {
        throw new CsvHeaderRefusedException(fileLabel, (effective.hasHeader() ? "its header row" : "parser.columns")
            + " gives columns " + (first + 1) + " and " + (i + 1) + " the same name, and one of them would be lost: rename one",
            null);
      }
      originalToStripped.put(names.get(i), name);
    }
    return originalToStripped;
  }

  /**
   * The row, against the schema DECLARED for it — a header line, or the {@code columns} a
   * headerless connector configures. Both paths land here, so this method says "declared" rather
   * than "header" throughout, exactly as its refusal does when the operator reads it in the DLQ.
   *
   * <p>Both column-count directions end as an {@link IllegalArgumentException} the caller isolates
   * into the DLQ — too FEW comes from Commons CSV itself (a declared index past the record's
   * values), too MANY is refused here.
   *
   * <p>The extra-values guard is not decoration: without it this loop walks the DECLARED keys and
   * never looks at what follows, so a third value on a two-column row was dropped without a trace
   * — a row the run counted as written, with nothing in the DLQ to say a field had gone missing.
   */
  private Map<String, Object> toRow(CSVRecord rec, Map<String, String> originalToStripped,
                                    Set<String> nullSet, Config cfg) {
    int declaredColumns = originalToStripped.size();
    if (rec.size() > declaredColumns) {
      // "are declared", not "the header declares": a headerless file declares its columns in the
      // config, and this sentence is what the operator reads in `lm dlq get`.
      throw new IllegalArgumentException("Record has " + rec.size()
          + " values but only " + columns(declaredColumns));
    }
    Map<String, Object> row = new LinkedHashMap<>(originalToStripped.size());
    for (var entry : originalToStripped.entrySet()) {
      String cell;
      try {
        cell = rec.get(entry.getKey());
      } catch (IllegalArgumentException tooFew) {
        // Commons CSV's own text names its record class; the operator reads the shape instead.
        throw new IllegalArgumentException("Record has " + (rec.size() == 1 ? "1 value" : rec.size() + " values")
            + " but " + columns(declaredColumns), tooFew);
      }
      String v = LiteralEscapes.restored(stripBom(cell, cfg.bomStrip()), cfg.escape());
      row.put(entry.getValue(), nullSet.contains(v) ? null : v);
    }
    return row;
  }

  /** The record's values as the file holds them, for the dead letters. */
  private static List<String> values(CSVRecord rec, Config cfg) {
    return rec.stream().map(v -> LiteralEscapes.restored(v, cfg.escape())).toList();
  }

  /**
   * A reader that decodes the file with the encoding the read uses, saying where it cannot ({@link
   * CheckpointingReader.UndecodableByteException}) — and delivering the lines before that byte first.
   */
  static Reader decoding(Path file, Charset encoding) throws IOException {
    return new CheckpointingReader(Files.newInputStream(file), encoding);
  }

  /**
   * The sentence for a byte the encoding has no character for: the encoding, the byte, the line (the one the record
   * holding it starts on) and the gesture. The lines before it were read; nothing past it can be.
   */
  private static String undecodableSentence(CheckpointingReader.UndecodableByteException e, long line) {
    return e.charset().name() + " has no character for the byte " + e.hex() + " at line " + line
        + ": the file cannot be read past it. If " + e.charset().name()
        + " is not the file's encoding, declare the right one in parser.encoding";
  }

  private static String columns(int declared) {
    return declared == 1 ? "1 column is declared" : declared + " columns are declared";
  }

  /**
   * The reader's sentence for a stream it cannot read on: a quote that does not close where the
   * format expects is the usual cause; any other read failure gets the plain fact. Never the
   * library's exception text, which names its own classes.
   */
  private static String desyncSentence(UncheckedIOException desync) {
    return quoteLeftOpen(desync)
        ? "A quoted value does not close where expected: the file cannot be read past this line"
        : "The file cannot be read past this line";
  }

  /** Whether Commons CSV failed on a quote that does not close: its own text, read to sort the failure, never shown. */
  static boolean quoteLeftOpen(Throwable failure) {
    return Throwables.causeChain(failure).stream().anyMatch(t -> String.valueOf(t.getMessage()).contains("encapsulated token"));
  }

  /** {@link #quoteLeftOpen}, because the text ended before the quote closed. */
  static boolean endedInAQuote(Throwable failure) {
    return Throwables.causeChain(failure).stream().anyMatch(t -> String.valueOf(t.getMessage()).contains("EOF reached before encapsulated token"));
  }

  /** Whether Commons CSV refused a header with an empty name: its own text, read to sort the failure, never shown. */
  static boolean nameMissing(Throwable failure) {
    return Throwables.causeChain(failure).stream().anyMatch(t -> String.valueOf(t.getMessage()).startsWith("A header name is missing"));
  }

  /**
   * What is wrong with a header Commons CSV refused, in the hub's words (#2683): a quote left open, an empty name — in
   * the file's header row, or in {@code parser.columns} when the file has none — else a header row that cannot be read.
   */
  static String headerRefusal(Exception refused, Config effective) {
    if (quoteLeftOpen(refused)) return "a quoted value in its header row does not close where expected";
    if (nameMissing(refused)) return effective.hasHeader() ? "its header row has an empty column name" : "parser.columns names an empty column";
    return "its header row could not be read";
  }

  /**
   * Line mode's row: the whole line, whatever it holds. With no quote and no escape, Commons CSV's split on
   * {@link Config#LINES} is lossless, so a line that holds the unit separator is joined back exactly as written.
   */
  private static Map<String, Object> lineRow(CSVRecord rec, String column, Set<String> nullSet, boolean bomStrip) {
    String line = stripBom(String.join(String.valueOf(Config.LINES), rec.values()), bomStrip);
    Map<String, Object> row = new LinkedHashMap<>(1);
    row.put(column, nullSet.contains(line) ? null : line);
    return row;
  }

  /** Strip a leading UTF-8 BOM (U+FEFF) when {@code bomStrip} is enabled. */
  private static String stripBom(String s, boolean bomStrip) {
    if (bomStrip && s != null && !s.isEmpty() && s.charAt(0) == '\uFEFF') {
      return s.substring(1);
    }
    return s;
  }
}
