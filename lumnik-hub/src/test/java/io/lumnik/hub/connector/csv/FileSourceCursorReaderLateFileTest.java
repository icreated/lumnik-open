package io.lumnik.hub.connector.csv;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lumnik.hub.connector.api.types.ConnectorCursor;
import io.lumnik.hub.connector.api.types.ReadResult;
import io.lumnik.hub.connector.csv.FileSourceCursorReaderArchiveTest.FakeSource;
import io.lumnik.hub.connector.runtime.OwnedRunScope;
import io.lumnik.hub.connector.transport.FileDescriptor;
import io.lumnik.hub.connector.transport.FileSource;
import io.lumnik.hub.connector.transport.FileSourceRegistry;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2861: a file of a remote folder dated before the last one read is read all the same, once, and a file that could not be
 * archived is tried again by every run, not the newest one alone.
 */
class FileSourceCursorReaderLateFileTest {

    private static final Instant MONDAY = Instant.parse("2026-07-20T10:00:00Z");

    private final FakeSource source = new FakeSource();
    private final FileSourceRegistry registry = new FileSourceRegistry() {
        @Override public FileSource build(Map<String, Object> transportCfg) { return source; }
    };
    private final FolderFilesInMemory files = new FolderFilesInMemory();
    private String afterProcess = "leave";
    private int chunk = 500;
    private ConnectorCursor cursor = ConnectorCursor.empty();
    private Set<String> notArchived;

    @Test
    void a_file_older_than_the_last_one_read_is_read_once() {
        put("monday", 0);
        assertThat(run()).containsExactly("/in/monday.csv");

        put("sunday", -1);
        assertThat(run()).containsExactly("/in/sunday.csv");
        assertThat(run()).isEmpty();

        put("tuesday", 1);
        assertThat(run()).as("the late file moved no mark back").containsExactly("/in/tuesday.csv");
        assertThat(run()).isEmpty();
    }

    @Test
    void a_late_file_replaced_by_another_of_an_older_date_is_read_again() {
        put("monday", 0);
        put("sunday", -1);
        run();
        source.files.removeIf(f -> f.path().equals("/in/sunday.csv"));
        put("sunday", -2);

        assertThat(run()).containsExactly("/in/sunday.csv");
    }

    /** A late file larger than a chunk: its next window goes on from its place, whatever its date. */
    @Test
    void a_late_file_of_several_chunks_is_read_to_its_end() {
        put("monday", 0);
        run();
        chunk = 1;
        source.content = "id,name\n1,a\n2,b\n3,c\n";
        put("sunday", -1);

        assertThat(run()).containsOnly("/in/sunday.csv").hasSizeGreaterThanOrEqualTo(3);
        assertThat(run()).isEmpty();
    }

    @Test
    void a_late_file_is_archived_under_its_own_date() {
        afterProcess = "delete";
        put("monday", 0);
        run();
        put("sunday", -1);

        run();

        assertThat(source.marked).containsExactly("/in/monday.csv", "/in/sunday.csv");
        assertThat(source.files).isEmpty();
    }

    @Test
    void every_file_that_could_not_be_archived_is_tried_again_and_said_again() {
        afterProcess = "delete";
        put("a", 0);
        put("b", 1);
        source.fail = true;
        run();
        assertThat(notArchived).containsExactlyInAnyOrder("/in/a.csv", "/in/b.csv");
        source.marked.clear();
        run();
        assertThat(notArchived).as("the next run still says both").containsExactlyInAnyOrder("/in/a.csv", "/in/b.csv");
        assertThat(source.marked).as("each tried once by a run").containsExactlyInAnyOrder("/in/a.csv", "/in/b.csv");

        source.fail = false;
        assertThat(run()).isEmpty();

        assertThat(source.files).isEmpty();
        assertThat(notArchived).isEmpty();
    }

    /** An archive folder the user may not write in refuses every file for one cause: five tries, and all of them said. */
    @Test
    void after_five_refusals_in_a_row_the_rest_wait_for_the_next_run() {
        afterProcess = "delete";
        for (int i = 0; i < 8; i++) put("f" + i, i);
        source.fail = true;

        run();

        assertThat(source.marked).hasSize(5);
        assertThat(notArchived).hasSize(8);
        source.fail = false;
        run();
        assertThat(source.files).isEmpty();
    }

    /** The run died after b: a late file it had not seen is read by the next, and b is not lost to its watermark. */
    @Test
    void a_run_cut_short_keeps_what_the_ones_before_had_read() {
        put("monday", 0);
        run();
        put("wednesday", 2);
        put("thursday", 3);
        ConnectorCursor before = cursor;
        try (OwnedRunScope scope = new OwnedRunScope("cut")) {   // one chunk, then nothing
            cursor = ((ReadResult.HasMore<Map<String, Object>>) reader().read(chunk, before, ReaderTestContexts.of(scope))).nextCursor();
        }
        put("sunday", -1);

        assertThat(run()).containsExactlyInAnyOrder("/in/sunday.csv", "/in/thursday.csv");
        assertThat(run()).isEmpty();
    }

    /** The position of a hub before this: what the folder holds counts as read, and nothing older is read over its rows. */
    @Test
    void a_position_from_before_reads_what_comes_after_it_only() throws Exception {
        put("friday", -3);
        put("monday", 0);
        cursor = new ConnectorCursor(new ObjectMapper().readTree("{\"watermark\":\"" + MONDAY
            + "\",\"lastBatch\":[{\"path\":\"/in/monday.csv\",\"size\":12}]}"), Instant.now());
        assertThat(run()).isEmpty();

        put("sunday", -1);
        assertThat(run()).as("older than the rows that say no file").isEmpty();
        put("thursday", 3);
        assertThat(run()).containsExactly("/in/thursday.csv");
        put("tuesday", 1);
        assertThat(run()).as("late, and newer than those rows").containsExactly("/in/tuesday.csv");
        assertThat(run()).isEmpty();
    }

    /** Archived, then sent again as it was by a nightly rsync -t: it has been read. */
    @Test
    void an_archived_file_put_back_as_it_was_is_not_read_again() {
        afterProcess = "delete";
        put("sunday", -1);
        put("monday", 0);
        run();
        assertThat(source.files).isEmpty();
        put("sunday", -1);
        put("monday", 0);

        assertThat(run()).isEmpty();
    }

    /** Five files nobody can archive do not keep the others waiting: the least recently tried come first. */
    @Test
    void the_files_that_were_not_tried_come_first_in_the_next_run() {
        afterProcess = "delete";
        for (int i = 0; i < 8; i++) put("f" + i, i);
        source.fail = true;
        run();
        source.marked.clear();
        run();

        assertThat(source.marked).startsWith("/in/f5.csv", "/in/f6.csv", "/in/f7.csv");
    }

    /** The position is reset: the folder is read again, whole. */
    @Test
    void a_reset_position_reads_everything_again() {
        put("sunday", -1);
        put("monday", 0);
        run();
        cursor = ConnectorCursor.empty();
        files.forget();

        assertThat(run()).containsExactly("/in/sunday.csv", "/in/monday.csv");
    }

    @Test
    void a_run_that_found_nothing_new_stores_no_position() {
        put("monday", 0);
        run();
        ConnectorCursor stored = cursor;

        run();

        assertThat(cursor).isSameAs(stored);
    }

    private void put(String name, int day) {
        source.files.add(new FileDescriptor("/in/" + name + ".csv", 12, MONDAY.plusSeconds(day * 86_400L), null));
        source.files.sort((a, b) -> a.lastModified().compareTo(b.lastModified()));
    }

    private FileSourceCursorReader reader() {
        return new FileSourceCursorReader(Map.of("transport", Map.of("kind", "sftp"), "after_process", afterProcess),
            CsvFileConnectorType.buildParserOverrides(Map.of("has_header", true)), registry, files);
    }

    /** One run, a fresh reader per chunk as the engine's: the file of each chunk that gave rows. */
    private List<String> run() {
        List<String> read = new ArrayList<>();
        try (OwnedRunScope scope = new OwnedRunScope("test")) {
            while (true) {
                ReadResult<Map<String, Object>> result = reader().read(chunk, cursor, ReaderTestContexts.of(scope));
                if (result instanceof ReadResult.EndOfStream<Map<String, Object>> end) {
                    if (!end.finalCursor().isEmpty()) cursor = end.finalCursor();
                    notArchived = Set.copyOf(scope.resource(new FileSourceCursorReader.NotArchivedKey(),
                        FileSourceCursorReader.NotArchived::new).paths);
                    return read;
                }
                var more = (ReadResult.HasMore<Map<String, Object>>) result;
                if (!more.records().isEmpty()) read.add(ReadingFile.of(scope).file().path());
                cursor = more.nextCursor();
            }
        }
    }
}
