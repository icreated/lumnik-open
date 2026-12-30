package io.lumnik.hub.connector.csv;

import io.lumnik.hub.connector.api.types.ConnectorContext;
import io.lumnik.hub.connector.api.types.ConnectorCursor;
import io.lumnik.hub.connector.api.types.MalformedRecord;
import io.lumnik.hub.connector.api.types.ReadResult;
import io.lumnik.hub.connector.api.types.RunScope;
import io.lumnik.hub.connector.exceptions.ConnectorException;
import io.lumnik.hub.connector.runtime.OwnedRunScope;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * #2829: a drop folder's file replaced while a run reads it. The run cannot go on at the same row number in another file:
 * the new file's first rows would never be read. A file that only grew goes on.
 */
class CsvReplacedWhileReadTest {

  private static final String A = "no,version\n1,A\n2,A\n3,A\n4,A\n5,A\n";
  private static final String B = A.replace("A\n", "B\n");

  @TempDir Path dir;
  private Path file;
  private OwnedRunScope scope;
  private ConnectorContext run;

  @BeforeEach
  void aFileOfFiveRows() throws IOException {
    file = Files.writeString(dir.resolve("orders.csv"), A);
    newRun();
  }

  @AfterEach
  void endOfTheRun() {
    scope.close();
  }

  private void newRun() {
    if (scope != null) scope.close();
    scope = new OwnedRunScope("test");
    run = ReaderTestContexts.of(scope);
  }

  private CsvFileConnectorType.CsvGlobCursorReader reader() {
    return GlobReaders.of(dir.resolve("*.csv").toString(),
        CsvFileConnectorType.buildParserOverrides(Map.of("encoding", "UTF-8")));
  }

  /** The gesture the page recommends: write under another name, then rename. */
  private void replaceBy(String content) {
    try {
      Path tmp = Files.writeString(dir.resolve("orders.tmp"), content);
      Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Size and date say nothing then: a copy can keep both. */
  private void replaceKeepingTheDate(String content) {
    try {
      FileTime date = Files.getLastModifiedTime(file);
      replaceBy(content);
      Files.setLastModifiedTime(file, date);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private ConnectorCursor firstTwoRows() {
    return ((ReadResult.HasMore<?>) reader().read(2, ConnectorCursor.empty(), run)).nextCursor();
  }

  private List<Object> rest(ConnectorCursor from) {
    List<Object> versions = new ArrayList<>();
    ConnectorCursor cursor = from;
    while (true) {
      ReadResult<Map<String, Object>> read = reader().read(2, cursor, run);
      ReaderTestContexts.rowsOf(read).forEach(row -> versions.add(row.get("no") + "" + row.get("version")));
      if (!(read instanceof ReadResult.HasMore<Map<String, Object>> more)) return versions;
      cursor = more.nextCursor();
    }
  }

  private void refusedThenReadWhole(ConnectorCursor midFile, String firstRow, int rows) {
    assertThatThrownBy(() -> reader().read(2, midFile, run))
        .isInstanceOf(ConnectorException.class)
        .hasMessageContaining("orders.csv was replaced while this run was reading it")
        .hasMessageContaining("The next run reads it from its first row");
    newRun();
    assertThat(rest(midFile)).hasSize(rows).startsWith(firstRow);
  }

  @Test
  void a_file_replaced_between_two_chunks_is_refused_and_the_next_run_reads_it_whole() {
    ConnectorCursor midFile = firstTwoRows();
    replaceBy(B);
    refusedThenReadWhole(midFile, "1B", 5);
  }

  @Test
  void a_replacement_that_kept_the_size_and_the_date_is_refused_too() {
    ConnectorCursor midFile = firstTwoRows();
    replaceKeepingTheDate(B);
    refusedThenReadWhole(midFile, "1B", 5);
  }

  /** Longer, and the same but for its first row: it did not simply grow. */
  @Test
  void a_file_rewritten_in_place_and_longer_is_not_one_that_grew() throws IOException {
    ConnectorCursor midFile = firstTwoRows();
    Files.writeString(file, A.replace("1,A", "1,B") + "6,A\n");
    refusedThenReadWhole(midFile, "1B", 6);
  }

  @Test
  void a_file_cut_shorter_is_refused() throws IOException {
    ConnectorCursor midFile = firstTwoRows();
    Files.writeString(file, "no,version\n1,A\n2,A\n");
    refusedThenReadWhole(midFile, "1A", 2);
  }

  @Test
  void a_file_that_only_grows_is_read_on() throws IOException {
    ConnectorCursor afterTwo = firstTwoRows();
    Files.writeString(file, "6,A\n", StandardOpenOption.APPEND);
    var second = (ReadResult.HasMore<Map<String, Object>>) reader().read(2, afterTwo, run);
    Files.writeString(file, "7,A\n", StandardOpenOption.APPEND);

    assertThat(second.records()).extracting(row -> row.get("no")).containsExactly("3", "4");
    assertThat(rest(second.nextCursor())).containsExactly("5A", "6A", "7A");
  }

  @Test
  void a_file_that_grew_then_was_replaced_is_refused() throws IOException {
    ConnectorCursor afterTwo = firstTwoRows();
    Files.writeString(file, "6,A\n", StandardOpenOption.APPEND);
    ConnectorCursor afterFour = ((ReadResult.HasMore<?>) reader().read(2, afterTwo, run)).nextCursor();
    replaceBy(B + "6,B\n7,B\n");
    refusedThenReadWhole(afterFour, "1B", 7);
  }

  @Test
  void a_new_date_on_the_same_bytes_changes_nothing() throws IOException {
    ConnectorCursor midFile = firstTwoRows();
    Files.setLastModifiedTime(file, FileTime.fromMillis(Files.getLastModifiedTime(file).toMillis() + 5_000));
    assertThat(rest(midFile)).containsExactly("3A", "4A", "5A");
  }

  /**
   * Replaced during the file's last window, after the look before it: no later window of this file would see it, and a
   * file sorting after it would take the position on. The rename lands once the file's content was asked for, before the
   * window opens it.
   */
  @Test
  void a_file_replaced_during_its_last_window_is_refused() throws IOException {
    Files.writeString(dir.resolve("orders2.csv"), A);
    AtomicBoolean producerWrites = new AtomicBoolean();
    ConnectorContext watched = ReaderTestContexts.of(new RunScope() {
      @Override
      public <T extends AutoCloseable> T resource(Object key, Supplier<T> factory) {
        T kept = scope.resource(key, factory);
        if (key instanceof CsvFileConnectorType.ContentKey && producerWrites.getAndSet(false)) replaceBy(B);
        return kept;
      }

      @Override
      public void invalidate(Object key) {
        scope.invalidate(key);
      }
    });
    ConnectorCursor midFile = ((ReadResult.HasMore<?>) reader().read(2, ConnectorCursor.empty(), watched)).nextCursor();
    producerWrites.set(true);

    assertThatThrownBy(() -> reader().read(50, midFile, watched)).hasMessageContaining("orders.csv was replaced while");
  }

  /**
   * Replaced during its only window, with another file sorting after it: the position goes on to that one, and no later run
   * comes back to the new content. The rename lands as the header is read, the old file open.
   */
  @Test
  void a_file_replaced_during_its_only_window_is_refused_and_the_next_run_reads_it() throws IOException {
    Files.writeString(dir.resolve("orders2.csv"), "no,version\n9,A\n");
    AtomicBoolean producerWrites = new AtomicBoolean(true);
    var during = replacing(producerWrites);

    assertThatThrownBy(() -> during.read(50, ConnectorCursor.empty(), run))
        .hasMessageContaining("orders.csv was replaced while this run was reading it");

    assertThat(producerWrites).as("the file was replaced while it was read").isFalse();
    newRun();
    assertThat(rest(ConnectorCursor.empty())).containsExactly("1B", "2B", "3B", "4B", "5B", "9A");
  }

  /**
   * Lines added once the reader met the end, before the look that follows: no later run comes back for them when another file
   * sorts after it. The window that met the end is read again and what it had read thrown away: its last line may have been
   * cut in its middle, a row the parser takes ({@code 3,A} of {@code 3,AB}) or one it refuses ({@code 3} of {@code 3,A}).
   * Exactly the file's rows, each once, whatever the chunk: 3 ends one on the line that was cut.
   */
  @ParameterizedTest
  @CsvSource({"'3,A', B", "3, ',A'"})
  void lines_added_after_the_end_was_met_are_read_once_and_whole(String cut, String rest) throws IOException {
    for (int chunkSize : new int[] {1, 2, 3, 50}) {
      for (boolean another : new boolean[] {true, false}) {
        newRun();
        Files.writeString(file, "no,version\n1,A\n2,A\n" + cut);
        Files.deleteIfExists(dir.resolve("orders2.csv"));
        if (another) Files.writeString(dir.resolve("orders2.csv"), "no,version\n9,A\n");
        AtomicInteger adds = new AtomicInteger(1);
        List<MalformedRecord> refused = new ArrayList<>();

        List<Object> landed = rows(chunkSize, () -> adding(rest + "\n4,A\n", adds), refused);

        List<Object> whole = new ArrayList<>(List.of("1A", "2A", (cut + rest).replace(",", ""), "4A"));
        if (another) whole.add("9A");
        assertThat(landed).as("chunks of %s, another file: %s", chunkSize, another).isEqualTo(whole);
        assertThat(refused).isEmpty();
      }
    }
  }

  /** The folder's last file may grow for ever, a log: the run stops following it, and the next one reads it again. */
  @Test
  void a_last_file_that_keeps_growing_is_left_to_the_next_run() {
    AtomicInteger adds = new AtomicInteger(100);
    ConnectorCursor finished = ((ReadResult.EndOfStream<?>) adding("6,A\n", adds).read(50, ConnectorCursor.empty(), run)).finalCursor();

    newRun();

    assertThat(rest(finished)).as("read again in full: it grew after the run had left it").hasSizeGreaterThan(5);
  }

  /** A producer that never stops adding would hold the run, and the files after it, for ever: it is told so. */
  @Test
  void a_file_that_keeps_growing_fails_the_run() throws IOException {
    Files.writeString(dir.resolve("orders2.csv"), "no,version\n9,A\n");
    AtomicInteger adds = new AtomicInteger(100);

    assertThatThrownBy(() -> rows(2, () -> adding("6,A\n", adds), new ArrayList<>())).isInstanceOf(ConnectorException.class)
        .hasMessageContaining("orders.csv was still being written");
  }

  /** Every row of one run, a fresh reader for each chunk, as the engine builds one. */
  private List<Object> rows(int chunkSize, Supplier<CsvFileConnectorType.CsvGlobCursorReader> readers,
                            List<MalformedRecord> refused) {
    List<Object> rows = new ArrayList<>();
    ConnectorCursor cursor = ConnectorCursor.empty();
    while (true) {
      var reader = readers.get();
      ReadResult<Map<String, Object>> read = reader.read(chunkSize, cursor, run);
      refused.addAll(reader.drainMalformed());
      ReaderTestContexts.rowsOf(read).forEach(row -> rows.add(row.get("no") + "" + row.get("version")));
      if (!(read instanceof ReadResult.HasMore<Map<String, Object>> more)) return rows;
      cursor = more.nextCursor();
    }
  }

  /** A reader that meets the end of orders.csv, then sees the producer add {@code lines} to it, {@code times} times. */
  private CsvFileConnectorType.CsvGlobCursorReader adding(String lines, AtomicInteger times) {
    return new CsvFileConnectorType.CsvGlobCursorReader(GlobReaders.ANYWHERE, dir.resolve("*.csv").toString(),
        CsvFileConnectorType.buildParserOverrides(Map.of("encoding", "UTF-8")), false, false) {
      @Override
      CsvFileConnectorType.CsvGlobCursorReader.WindowOutcome readOneWindow(Path read, long skip, int limit,
                                                                          List<Map<String, Object>> chunk, CsvCursor incoming) {
        var window = super.readOneWindow(read, skip, limit, chunk, incoming);
        if (window.exhausted() && read.endsWith("orders.csv") && times.getAndDecrement() > 0) {
          try {
            Files.writeString(file, lines, StandardOpenOption.APPEND);
          } catch (IOException e) {
            throw new UncheckedIOException(e);
          }
        }
        return window;
      }
    };
  }

  /** The same for a folder's last file: one rule, whatever sorts after it. */
  @Test
  void a_last_file_replaced_during_its_only_window_is_refused_and_the_next_run_reads_it() {
    var during = replacing(new AtomicBoolean(true));

    assertThatThrownBy(() -> during.read(50, ConnectorCursor.empty(), run)).hasMessageContaining("orders.csv was replaced");

    newRun();
    assertThat(rest(ConnectorCursor.empty())).containsExactly("1B", "2B", "3B", "4B", "5B");
  }

  /** A reader during whose first header the producer replaces the file, keeping its size and its date. */
  private CsvFileConnectorType.CsvGlobCursorReader replacing(AtomicBoolean producerWrites) {
    return new CsvFileConnectorType.CsvGlobCursorReader(GlobReaders.ANYWHERE, dir.resolve("*.csv").toString(),
        CsvFileConnectorType.buildParserOverrides(Map.of("encoding", "UTF-8")), false, false, () -> {
          if (producerWrites.getAndSet(false)) replaceKeepingTheDate(B);
          return RequiredColumns.NONE;
        });
  }

  /** Another run's position is judged on the content too, and starts over rather than fails: failing, it would for ever. */
  @Test
  void a_replacement_between_two_runs_that_kept_the_size_and_the_date_is_read_whole() {
    ConnectorCursor midFile = firstTwoRows();
    replaceKeepingTheDate(B);
    newRun();
    assertThat(rest(midFile)).containsExactly("1B", "2B", "3B", "4B", "5B");
  }
}
