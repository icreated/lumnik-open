package io.lumnik.hub.connector.csv;

import io.lumnik.hub.connector.api.types.ConnectorContext;
import io.lumnik.hub.connector.api.types.ConnectorCursor;
import io.lumnik.hub.connector.api.types.ReadResult;
import io.lumnik.hub.connector.runtime.OwnedRunScope;
import io.lumnik.hub.connector.exceptions.ConnectorException;
import io.lumnik.hub.connector.mapping.SourceColumns;
import io.lumnik.hub.connector.transport.AfterProcessAction;
import io.lumnik.hub.connector.transport.FileDescriptor;
import io.lumnik.hub.connector.transport.FileSource;
import io.lumnik.hub.connector.transport.FileSourceRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** #2270 code review: one remote file declared a snapshot, read by the remote reader. */
class FileSourceCursorReaderSnapshotTest {

    private static final String PATH = "/export/open-items.csv";
    private static final Instant T1 = Instant.parse("2026-11-02T06:00:00Z");
    private static final Instant T2 = Instant.parse("2026-11-03T06:00:00Z");

    private final List<OwnedRunScope> scopes = new ArrayList<>();

    @AfterEach
    void closeScopes() {
        scopes.forEach(OwnedRunScope::close);
    }

    private OwnedRunScope run() {
        OwnedRunScope scope = new OwnedRunScope("snapshot-" + scopes.size());
        scopes.add(scope);
        return scope;
    }

    /** One file whose content and version the test sets; {@code statAfterOpen} answers a stat once it is opened. */
    static final class Source implements FileSource {
        FileDescriptor listed;
        String content;
        FileDescriptor statAfterOpen;
        boolean opened;
        final List<String> marked = new ArrayList<>();

        @Override public Stream<FileDescriptor> listSince(Instant cursor) {
            return listed == null || listed.size() <= 0 || listed.lastModified().isBefore(cursor)
                ? Stream.empty() : Stream.of(listed);
        }
        @Override public Optional<FileDescriptor> stat(String path) {
            FileDescriptor now = opened && statAfterOpen != null ? statAfterOpen : listed;
            return Optional.ofNullable(now != null && now.size() > 0 ? now : null);   // a drop folder skips empty files
        }
        @Override public Optional<FileDescriptor> statExact(String path) {
            return Optional.ofNullable(opened && statAfterOpen != null ? statAfterOpen : listed);
        }
        @Override public InputStream open(FileDescriptor file) {
            opened = true;
            return new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8));
        }
        @Override public void markProcessed(FileDescriptor file, AfterProcessAction action, Map<String, Object> cfg) {
            marked.add(file.path());
        }
    }

    private final Source source = new Source();
    private final FileSourceRegistry registry = new FileSourceRegistry() {
        @Override public FileSource build(Map<String, Object> transportCfg) { return source; }
    };

    private FileSourceCursorReader reader(String afterProcess) {
        Map<String, Object> config = Map.of(
            "transport", Map.of("kind", "sftp", "path", PATH),
            "after_process", afterProcess,
            "refresh", Map.of("snapshot", true),
            "parser", Map.of("has_header", true));
        return new FileSourceCursorReader(config, CsvFileConnectorType.buildParserOverrides(Map.of("has_header", true)),
            registry, new FolderFilesInMemory());
    }

    private static CsvFullRefresh.Pass pass(OwnedRunScope scope) {
        return scope.resource(new CsvFullRefresh.PassKey(), () -> new CsvFullRefresh.Pass(null));
    }

    /** The position a read hands on: mid-file, or — a snapshot read to its end ends the run (#2275) — its final one. */
    private static ConnectorCursor next(ReadResult<Map<String, Object>> r) {
        return r instanceof ReadResult.EndOfStream<Map<String, Object>> end ? end.finalCursor()
            : ((ReadResult.HasMore<Map<String, Object>>) r).nextCursor();
    }

    @Test
    void a_snapshot_is_never_moved_away_whatever_after_process_says() {
        // A connector stored through the flat door skips the manifest validator: the reader itself leaves the file.
        source.listed = new FileDescriptor(PATH, 12, T1, null);
        source.content = "id,name\n1,a\n";
        ConnectorContext ctx = ReaderTestContexts.of(run());
        ConnectorCursor c1 = next(reader("delete").read(500, ConnectorCursor.empty(), ctx));
        reader("delete").read(500, c1, ctx);

        assertThat(source.marked).isEmpty();
    }

    @Test
    void the_version_last_read_found_again_is_counted_unchanged() {
        // #2360: the server still holds the version the last run read — the run says it found it, not "no file"
        source.listed = new FileDescriptor(PATH, 12, T1, null);
        source.content = "id,name\n1,a\n";
        OwnedRunScope first = run();
        ConnectorCursor read = next(reader("none").read(500, ConnectorCursor.empty(), ReaderTestContexts.of(first)));
        OwnedRunScope again = run();

        ReadResult<Map<String, Object>> r = reader("none").read(500, read, ReaderTestContexts.of(again));

        assertThat(r).isInstanceOf(ReadResult.EndOfStream.class);
        // the run that read it counts nothing: endOfStream skips the sweep of an unchanged run, never of a reading one
        assertThat(CsvFileConnectorType.Unchanged.of(first).files).isZero();
        assertThat(CsvFileConnectorType.Unchanged.of(again).files).isEqualTo(1);
    }

    @Test
    void a_snapshot_overwritten_with_zero_bytes_is_read_not_taken_for_no_file() {
        // #2275 review: an sftp listing skips an empty file; a snapshot is asked by its name, so an empty export is a
        // delivered (and refused) snapshot, never "no file came".
        source.listed = new FileDescriptor(PATH, 0, T2, null);
        source.content = "";
        OwnedRunScope scope = run();

        reader("none").read(500, ConnectorCursor.empty(), ReaderTestContexts.of(scope));

        CsvFullRefresh.Pass pass = pass(scope);
        assertThat(pass.read()).isTrue();
        assertThat(pass.events).isZero();
    }

    @Test
    void a_snapshot_rewritten_while_it_was_downloaded_taints_the_pass() {
        source.listed = new FileDescriptor(PATH, 12, T1, null);
        source.content = "id,name\n1,a\n";
        source.statAfterOpen = new FileDescriptor(PATH, 40, T2, null);   // the ERP rewrote it mid-download
        OwnedRunScope scope = run();

        reader("none").read(500, ConnectorCursor.empty(), ReaderTestContexts.of(scope));

        assertThat(pass(scope).changed).isTrue();
    }

    @Test
    void a_snapshot_rewritten_after_a_failed_run_is_read_again_from_its_first_row() {
        // A run that failed mid-file left an in-progress cursor on version 1; the next export overwrote the file.
        source.listed = new FileDescriptor(PATH, 18, T1, null);
        source.content = "id,name\n1,a\n2,b\n";
        ConnectorCursor midFile = next(reader("none").read(1, ConnectorCursor.empty(), ReaderTestContexts.of(run())));

        source.listed = new FileDescriptor(PATH, 24, T2, null);
        source.content = "id,name\n7,x\n8,y\n9,z\n";
        source.opened = false;
        OwnedRunScope again = run();
        ReadResult<Map<String, Object>> r = reader("none").read(1, midFile, ReaderTestContexts.of(again));

        assertThat(((ReadResult.HasMore<Map<String, Object>>) r).records()).extracting(row -> row.get("id"))
            .containsExactly("7");
    }

    @Test
    void a_snapshot_another_run_left_half_read_is_read_again_from_its_first_row() {
        // #2716: the same version, resumed, would publish its tail beside the rows the table holds.
        source.listed = new FileDescriptor(PATH, 18, T1, null);
        source.content = "id,name\n1,a\n2,b\n";
        ConnectorCursor midFile = next(reader("none").read(1, ConnectorCursor.empty(), ReaderTestContexts.of(run())));

        ConnectorContext again = ReaderTestContexts.of(run());
        ReadResult<Map<String, Object>> first = reader("none").read(1, midFile, again);
        ReadResult<Map<String, Object>> second = reader("none").read(1, next(first), again);

        assertThat(ReaderTestContexts.rowsOf(first)).extracting(row -> row.get("id")).containsExactly("1");
        assertThat(next(first).value()).isNotEqualTo(midFile.value());
        assertThat(ReaderTestContexts.rowsOf(second)).extracting(row -> row.get("id")).containsExactly("2");
    }

    /** A position a run stored after its second chunk of five rows, one row a chunk: the run stopped there. */
    private ConnectorCursor stoppedAtTheSecondChunk() {
        source.listed = new FileDescriptor(PATH, 28, T2, null);
        source.content = "id,name\n1,a\n2,b\n3,c\n4,d\n5,e\n";
        ConnectorContext stopped = ReaderTestContexts.of(run());
        ConnectorCursor first = next(reader("none").read(1, ConnectorCursor.empty(), stopped));
        ConnectorCursor second = next(reader("none").read(1, first, stopped));
        source.opened = false;
        return second;
    }

    @Test
    void a_snapshot_gone_after_a_stopped_run_is_refused_never_an_empty_success() {
        // #2756 review: read as "no file", the run was Completed though the interrupted snapshot was never read again.
        ConnectorCursor midFile = stoppedAtTheSecondChunk();
        source.listed = null;

        assertThatThrownBy(() -> reader("none").read(1, midFile, ReaderTestContexts.of(run())))
            .isInstanceOf(ConnectorException.class)
            .hasMessageContaining(PATH).hasMessageContaining("is gone").hasMessageContaining("reset-cursor");
    }

    @Test
    void a_snapshot_back_after_a_refusal_is_read_from_its_first_row() {
        ConnectorCursor midFile = stoppedAtTheSecondChunk();
        FileDescriptor file = source.listed;
        source.listed = null;
        assertThatThrownBy(() -> reader("none").read(1, midFile, ReaderTestContexts.of(run())));
        source.listed = file;

        ReadResult<Map<String, Object>> read = reader("none").read(1, midFile, ReaderTestContexts.of(run()));

        assertThat(ReaderTestContexts.rowsOf(read)).extracting(row -> row.get("id")).containsExactly("1");
    }

    /** #2892: a guard refused the version read whole; the file is read from its first row, and waited for when it is gone. */
    @Test
    void a_refused_snapshot_is_read_whole_again_and_refused_when_it_is_gone() {
        source.listed = new FileDescriptor(PATH, 18, T1, null);
        source.content = "id,name\n1,a\n2,b\n";
        assertThat(readToTheEnd(CsvFullRefresh.REFUSED)).containsExactly("1", "2");

        source.listed = null;
        assertThatThrownBy(() -> reader("none").read(1, CsvFullRefresh.REFUSED, ReaderTestContexts.of(run())))
            .isInstanceOf(ConnectorException.class)
            .hasMessageContaining(PATH + " is gone, and the last run did not publish it").hasMessageContaining("reset-cursor");
    }

    /** Every row a run reads from {@code from}, one row a chunk, to the end of the file. */
    private List<Object> readToTheEnd(ConnectorCursor from) {
        ConnectorContext run = ReaderTestContexts.of(run());
        List<Object> ids = new ArrayList<>();
        ConnectorCursor at = from;
        while (true) {
            ReadResult<Map<String, Object>> read = reader("none").read(1, at, run);
            ReaderTestContexts.rowsOf(read).forEach(row -> ids.add(row.get("id")));
            if (!(read instanceof ReadResult.HasMore<Map<String, Object>> more)) return ids;
            at = more.nextCursor();
        }
    }

    /** The position of a run that read version T2 whole, one row. */
    private ConnectorCursor readWhole() {
        source.listed = new FileDescriptor(PATH, 12, T2, null);
        source.content = "id,name\n1,a\n";
        return next(reader("none").read(500, ConnectorCursor.empty(), ReaderTestContexts.of(run())));
    }

    /** An export put back with its own date, older than the last one read whole. */
    private void putBackAnOlderOne() {
        source.listed = new FileDescriptor(PATH, 20, T1, null);
        source.content = "id,name\n7,x\n8,y\n9,z\n";
        source.opened = false;
    }

    /** #2756 review: the first chunk passed the watermark, the second was told the file had disappeared. */
    @Test
    void an_older_snapshot_is_read_to_its_end_after_a_stopped_run() {
        ConnectorCursor whole = readWhole();
        source.listed = new FileDescriptor(PATH, 18, T2.plusSeconds(60), null);
        source.content = "id,name\n1,a\n2,b\n";
        source.opened = false;
        ConnectorCursor midFile = next(reader("none").read(1, whole, ReaderTestContexts.of(run())));
        putBackAnOlderOne();

        assertThat(readToTheEnd(midFile)).containsExactly("7", "8", "9");
    }

    /** With no run stopped either: a snapshot is the file as it stands, its date orders nothing. */
    @Test
    void an_older_snapshot_put_back_is_a_version_like_any_other() {
        ConnectorCursor whole = readWhole();
        putBackAnOlderOne();

        assertThat(readToTheEnd(whole)).containsExactly("7", "8", "9");
    }

    /** #2721: a remote file's header is judged as a local one's: refused before any row is handed on. */
    @Test
    void a_file_whose_header_lacks_a_required_column_is_refused() {
        source.listed = new FileDescriptor(PATH, 20, T1, null);
        source.content = "invoice,days_late\nF1,3\n";
        Map<String, Object> config = Map.of("transport", Map.of("kind", "sftp", "path", PATH));
        var reader = new FileSourceCursorReader(config, CsvFileConnectorType.buildParserOverrides(Map.of()), registry, new FolderFilesInMemory(),
            () -> new RequiredColumns(new SourceColumns(Set.of("days_overdue"), List.of(), Set.of(), Set.of(), false), Set.of(),
                Set.of()));

        assertThatThrownBy(() -> reader.read(10, ConnectorCursor.empty(), ReaderTestContexts.newRun()))
            .isInstanceOf(CsvHeaderRefusedException.class).hasMessageContaining(PATH).hasMessageContaining("'days_overdue'");
        assertThat(source.marked).as("the file stays where it is").isEmpty();
    }
}
