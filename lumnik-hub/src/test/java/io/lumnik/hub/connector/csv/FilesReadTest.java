package io.lumnik.hub.connector.csv;

import io.lumnik.hub.connector.api.types.ConnectorCursor;
import io.lumnik.hub.connector.api.types.ReadResult;
import io.lumnik.hub.connector.csv.FileSourceCursorReaderChunkingTest.FakeSource;
import io.lumnik.hub.connector.runtime.OwnedRunScope;
import io.lumnik.hub.connector.transport.FileSource;
import io.lumnik.hub.connector.transport.FileSourceRegistry;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2248: a remote csv run records the files it read to their end, by when each was written — what the run attests of
 * its source. A file the cursor already holds is not read, so it is not recorded; a file with only its header is.
 */
class FilesReadTest {

    private final FolderFilesInMemory files = new FolderFilesInMemory();

    private static final Instant T1 = Instant.parse("2026-11-29T23:00:00Z");
    private static final Instant T2 = Instant.parse("2026-11-30T23:00:00Z");

    @Test
    void aRemoteRunRecordsTheNewestFileItReadToItsEnd() {
        FakeSource source = new FakeSource();
        source.put("/in/orders-1.csv", "id,name\n1,a\n", T1);
        source.put("/in/orders-2.csv", "id,name\n", T2);

        Drained first = drain(source, ConnectorCursor.empty());
        assertThat(first.newest()).as("the header-only file is a delivery too").isEqualTo(T2);

        Drained second = drain(source, first.cursor());
        assertThat(second.newest()).as("nothing new to read").isNull();
    }

    private record Drained(ConnectorCursor cursor, Instant newest) {}

    /** One run: a fresh scope, a fresh reader per chunk as the engine builds them, until the stream ends. */
    private Drained drain(FakeSource source, ConnectorCursor from) {
        try (OwnedRunScope scope = new OwnedRunScope("test")) {
            ConnectorCursor cursor = from;
            while (true) {
                ReadResult<Map<String, Object>> res = reader(source).read(100, cursor, ReaderTestContexts.of(scope));
                if (res instanceof ReadResult.HasMore<Map<String, Object>> hm) {
                    cursor = hm.nextCursor();
                    continue;
                }
                return new Drained(cursor, FilesRead.newest(scope).orElse(null));
            }
        }
    }

    private FileSourceCursorReader reader(FakeSource source) {
        Map<String, Object> parser = Map.of("encoding", "UTF-8", "delimiter", ",", "has_header", true);
        return new FileSourceCursorReader(Map.of("transport", Map.of("kind", "sftp"), "after_process", "leave",
            "parser", parser), CsvFileConnectorType.buildParserOverrides(parser), new FileSourceRegistry() {
                @Override public FileSource build(Map<String, Object> transportCfg) { return source; }
            }, files);
    }
}
