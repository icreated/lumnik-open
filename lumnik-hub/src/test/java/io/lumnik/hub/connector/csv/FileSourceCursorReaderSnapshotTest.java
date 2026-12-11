package io.lumnik.hub.connector.csv;

import io.lumnik.hub.connector.api.types.ConnectorContext;
import io.lumnik.hub.connector.api.types.ConnectorCursor;
import io.lumnik.hub.connector.api.types.ReadResult;
import io.lumnik.hub.connector.runtime.OwnedRunScope;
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
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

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
            registry);
    }

    private static CsvFullRefresh.Pass pass(OwnedRunScope scope) {
        return scope.resource(new CsvFullRefresh.PassKey(), () -> new CsvFullRefresh.Pass(false, null));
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
        assertThat(pass.fromStart).isTrue();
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
        assertThat(pass(again).fromStart).isTrue();
    }
}
