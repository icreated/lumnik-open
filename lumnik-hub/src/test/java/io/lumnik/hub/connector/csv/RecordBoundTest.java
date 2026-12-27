package io.lumnik.hub.connector.csv;

import io.lumnik.hub.connector.api.types.ConnectorCursor;
import io.lumnik.hub.connector.api.types.MalformedRecord;
import io.lumnik.hub.connector.api.types.ReadResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.SequenceInputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** #2740: one quote opened and never closed made the rest of a file one value, held whole, and emptied the hub's heap. */
class RecordBoundTest {

  private static final String LONG_AT_3 = "the row that starts at line 3 is longer than 16 million characters, the most the hub reads";
  /** A row the format allows and the hub does not hold, between two ordinary ones. */
  private static final String WELL_CLOSED = "id,note\n1,ok\n2,\"" + "x".repeat(17 * 1024 * 1024) + "\"\n3,after\n";

  private final List<Map<String, Object>> rows = new ArrayList<>();
  private final List<MalformedRecord> refused = new ArrayList<>();

  /** {@code head}, then {@code lines} rows, never held whole; {@code read} counts the bytes asked for. */
  private static Reader endless(String head, int lines, AtomicLong read) {
    byte[] line = ("7," + "x".repeat(97) + "\n").getBytes(StandardCharsets.UTF_8);
    InputStream rest = new InputStream() {
      private long at;

      @Override public int read() {
        return at < (long) lines * line.length ? line[(int) (at++ % line.length)] : -1;
      }

      @Override public int read(byte[] b, int off, int len) {
        int n = 0;
        for (int c; n < len && (c = read()) >= 0; n++) b[off + n] = (byte) c;
        read.addAndGet(n);
        return n == 0 ? -1 : n;
      }
    };
    return new InputStreamReader(new SequenceInputStream(
        new ByteArrayInputStream(head.getBytes(StandardCharsets.UTF_8)), rest), StandardCharsets.UTF_8);
  }

  /** The rows before are handed over; then the read fails, for the file was not read to its end. */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aRowTooLongFailsTheReadOnceTheRowsBeforeItAreRead(boolean neverClosed) throws Exception {
    AtomicLong read = new AtomicLong();
    Supplier<Reader> file = () -> neverClosed ? endless("id,note\n1,ok\n2,\"never closed\n", 3_000_000, read) : new StringReader(WELL_CLOSED);
    var reader = new CsvFileReader();
    var window = reader.readWindow(file.get(), "big.csv", CsvFileReader.Config.defaults(), 0, 100, rows::add, refused::add);

    assertThat(rows).containsExactly(Map.of("id", "1", "note", "ok"));
    assertThat(window.fileExhausted()).as("what follows was not read").isFalse();
    assertThatThrownBy(() -> reader.readWindow(file.get(), "big.csv", CsvFileReader.Config.defaults(), window.consumed(), 100, rows::add, refused::add))
        .isInstanceOf(CsvRowTooLongException.class).hasMessageStartingWith("csv-file: big.csv: " + LONG_AT_3);
    assertThat(rows).hasSize(1);
    assertThat(refused).as("no dead letter stands for the rest of a file").isEmpty();
    assertThat(read.get()).as("of 300 MB, twice").isLessThan(40L * 1024 * 1024);
  }

  /** A read of the whole file (a one-shot) hands its rows on one by one: it fails at once. */
  @Test
  void aWholeReadFailsAtTheRowTooLong() {
    assertThatThrownBy(() -> new CsvFileReader().readWindow(new StringReader(WELL_CLOSED), "big.csv", CsvFileReader.Config.defaults(), 0,
        Integer.MAX_VALUE, rows::add, refused::add)).isInstanceOf(CsvRowTooLongException.class).hasMessageContaining(LONG_AT_3);
  }

  /** Two local files in one chunk: the rows of the first land, whatever the second is, and none is written twice. */
  @Test
  void theRowsOfTheFileBeforeAreNotLostWithIt(@TempDir Path tmp) throws Exception {
    Files.writeString(tmp.resolve("a.csv"), "id,note\n7,first\n");
    Files.writeString(tmp.resolve("b.csv"), "id,note\nshort\n2,\"" + "x".repeat(17 * 1024 * 1024) + "\"\n3,after\n");
    var reader = GlobReaders.of(tmp + "/*.csv", CsvFileConnectorType.buildParserOverrides(Map.of("has_header", true)));
    var read = (ReadResult.HasMore<Map<String, Object>>) reader.read(500, ConnectorCursor.empty(), ReaderTestContexts.newRun());
    assertThat(read.records()).extracting(row -> row.get("id")).containsExactly("7");
    assertThat(reader.drainMalformed()).as("the short row is read again with its file").isEmpty();
    assertThatThrownBy(() -> reader.read(500, read.nextCursor(), ReaderTestContexts.newRun()))
        .isInstanceOf(CsvRowTooLongException.class).hasMessageContaining("b.csv: " + LONG_AT_3);
  }

  @Test
  void aLongFileOfOrdinaryRowsIsReadWhole(@TempDir Path tmp) throws Exception {
    new CsvFileReader().readWindow(endless("id,note\n", 250_000, new AtomicLong()), "long.csv",
        CsvFileReader.Config.defaults(), 0, Integer.MAX_VALUE, rows::add, refused::add);
    assertThat(rows).hasSize(250_000);
    assertThat(refused).isEmpty();
  }

  @Test
  void aHeaderThatNeverEndsIsRefusedAsAHeader() {
    assertThatThrownBy(() -> new CsvFileReader().readWindow(endless("id,\"note\n", 3_000_000, new AtomicLong()), "big.csv",
        CsvFileReader.Config.defaults(), 0, 100, rows::add, refused::add))
        .isInstanceOf(CsvHeaderRefusedException.class).hasMessageContaining("its header row is longer than 16 million characters");
  }

  /** A value of a few million characters is a value. */
  @Test
  void aLongValueIsRead(@TempDir Path tmp) throws Exception {
    Path file = Files.writeString(tmp.resolve("f.csv"), "id,note\n1,\"" + "é\n".repeat(4_000_000) + "\"\n2,b\n");
    new CsvFileReader().readAll(file, CsvFileReader.Config.defaults(), rows::add, refused::add);
    assertThat(refused).isEmpty();
    assertThat(rows).extracting(r -> String.valueOf(r.get("note")).length()).containsExactly(8_000_000, 1);
  }

  /** Rows of a few million characters: the window ends by what they weigh, and the next one goes on where it stopped. */
  @Test
  void aWindowEndsByTheWeightOfItsRows(@TempDir Path tmp) throws Exception {
    StringBuilder text = new StringBuilder("id,note\n");
    for (int i = 0; i < 6; i++) text.append(i).append(',').append("x".repeat(9_000_000)).append('\n');
    Path file = Files.writeString(tmp.resolve("f.csv"), text);
    var reader = new CsvFileReader();
    long read = 0;
    List<Integer> windows = new ArrayList<>();
    CsvFileReader.Window window;
    do {
      int before = rows.size();
      window = reader.readWindow(file, CsvFileReader.Config.defaults(), read, 500, rows::add, refused::add);
      read += window.consumed();
      windows.add(rows.size() - before);
    } while (!window.fileExhausted());
    assertThat(refused).isEmpty();
    assertThat(rows).extracting(r -> r.get("id")).containsExactly("0", "1", "2", "3", "4", "5");
    assertThat(windows).containsExactly(4, 2);
  }

  /** Rows the reader refuses weigh too, but a window never ends without a row: that would read as the file's end. */
  @Test
  void refusedRowsAloneDoNotEndTheWindow(@TempDir Path tmp) throws Exception {
    StringBuilder text = new StringBuilder("id,note\n");
    for (int i = 0; i < 6; i++) text.append(i).append(',').append("x".repeat(9_000_000)).append(",one too many\n");
    Path file = Files.writeString(tmp.resolve("f.csv"), text.append("7,ok\n"));
    var window = new CsvFileReader().readWindow(file, CsvFileReader.Config.defaults(), 0, 1, rows::add, refused::add);
    assertThat(rows).containsExactly(Map.of("id", "7", "note", "ok"));
    assertThat(refused).hasSize(6).allSatisfy(m -> assertThat(m.line()).isPositive());
    assertThat(refused.getLast().rawValues()).as("said by its line, its values not held").isNull();
    assertThat(window.consumed()).isEqualTo(7);
  }

  /** The bound is met past the end of a full window: the next one says it. */
  @Test
  void theNextWindowSaysWhatThisOneMetPastItsEnd() throws Exception {
    var reader = new CsvFileReader();
    var window = reader.readWindow(new StringReader(WELL_CLOSED), "big.csv", CsvFileReader.Config.defaults(), 0, 1, rows::add, refused::add);
    assertThat(window.fileExhausted()).isFalse();
    assertThatThrownBy(() -> reader.readWindow(new StringReader(WELL_CLOSED), "big.csv", CsvFileReader.Config.defaults(), window.consumed(), 1,
        rows::add, refused::add)).isInstanceOf(CsvRowTooLongException.class);
  }
}
