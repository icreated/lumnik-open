package io.lumnik.hub.connector.csv;

import io.lumnik.hub.connector.api.types.ConnectorCursor;
import io.lumnik.hub.connector.api.types.ReadResult;
import io.lumnik.hub.connector.csv.FileSourceCursorReaderChunkingTest.FakeSource;
import io.lumnik.hub.connector.exceptions.AuthoredRunFailure;
import io.lumnik.hub.connector.runtime.OwnedRunScope;
import io.lumnik.hub.connector.transport.FileDescriptor;
import io.lumnik.hub.connector.transport.FileSource;
import io.lumnik.hub.connector.transport.FileSourceRegistry;
import io.lumnik.hub.connector.transport.SeekableSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.SocketTimeoutException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * #2680: a remote read that fails is said in the hub's words, never a library's message — the run stored the CSV
 * library's or the transport's text after "remote read failed for …: ".
 */
class FileSourceCursorReaderFailureTest {

    private static final String PATH = "/in/open-items.csv";
    private static final Instant T = Instant.parse("2026-12-01T06:00:00Z");

    private final OwnedRunScope scope = new OwnedRunScope("failure");

    @AfterEach
    void close() {
        scope.close();
    }

    private static FileSourceCursorReader reader(FileSource source) {
        return new FileSourceCursorReader(Map.of("transport", Map.of("kind", "sftp", "path", PATH), "parser", Map.of("has_header", true)),
            CsvFileConnectorType.buildParserOverrides(Map.of("has_header", true)), new FileSourceRegistry() {
                @Override public FileSource build(Map<String, Object> transportCfg) { return source; }
            }, new FolderFilesInMemory());
    }

    @Test
    void aQuoteLeftOpenInTheHeaderIsSaidInTheHubsWords() {
        FakeSource source = new FakeSource();
        source.put(PATH, "\"id,name\n1,a\n", T);

        assertThatThrownBy(() -> reader(source).read(500, ConnectorCursor.empty(), ReaderTestContexts.of(scope)))
            .isInstanceOf(AuthoredRunFailure.class)
            .hasMessage("csv-file: " + PATH + ": a quoted value in its header row does not close where expected");
    }

    /** A source whose stream fails with {@code failure} once {@code after} of its bytes were read. */
    static class Dropping extends FakeSource {
        IOException failure;
        int after;

        @Override public InputStream open(FileDescriptor file) {
            return drop(super.open(file));
        }

        InputStream drop(InputStream bytes) {
            if (failure == null) return bytes;
            return new InputStream() {
                int read;

                @Override public int read() throws IOException {
                    if (read++ >= after) throw failure;
                    return bytes.read();
                }
            };
        }
    }

    @Test
    void aTransportThatDropsDuringTheDownloadIsSaidByItsKindNeverItsText() {
        Dropping source = new Dropping();
        source.put(PATH, "id\n1\n", T);
        source.failure = new IOException("sftp-server: Connection reset by peer at 10.0.0.5:22");

        assertThatThrownBy(() -> reader(source).read(500, ConnectorCursor.empty(), ReaderTestContexts.of(scope)))
            .isInstanceOf(AuthoredRunFailure.class)
            .hasMessage("remote read failed for " + PATH + ": the transfer failed");
    }

    @Test
    void aTransportThatTimesOutSaysSo() {
        Dropping source = new Dropping();
        source.put(PATH, "id\n1\n", T);
        source.failure = new SocketTimeoutException("Read timed out");

        assertThatThrownBy(() -> reader(source).read(500, ConnectorCursor.empty(), ReaderTestContexts.of(scope)))
            .hasMessage("remote read failed for " + PATH + ": the transfer timed out");
    }

    /** A resumed window parses the transport's stream itself: a drop there is the transport's too, not the CSV's. */
    @Test
    void aTransportThatDropsOnAResumedWindowIsTheTransportsNotTheCsvs() {
        Dropping source = new Dropping();
        source.put(PATH, "id\n1\n2\n3\n", T);
        var first = (ReadResult.HasMore<Map<String, Object>>) reader(source).read(1, ConnectorCursor.empty(), ReaderTestContexts.of(scope));
        source.failure = new IOException("sftp-server: Connection reset by peer at 10.0.0.5:22");

        assertThatThrownBy(() -> reader(source).read(1, first.nextCursor(), ReaderTestContexts.of(scope)))
            .isInstanceOf(AuthoredRunFailure.class)
            .hasMessage("remote read failed for " + PATH + ": the transfer failed");
    }

    /** Seekable: the checkpointed window, read straight from its anchor through {@code openAt}, which drops. */
    static final class DroppingSeekable extends Dropping implements SeekableSource {
        @Override public InputStream openAt(FileDescriptor file, long byteOffset) {
            byte[] c = content.get(file.path());
            int off = (int) Math.min(byteOffset, c.length);
            return drop(new ByteArrayInputStream(c, off, c.length - off));
        }

        /** Clean, on purpose: a drop that landed in the resume would fall back here and read whole — the test fails loud. */
        @Override public InputStream open(FileDescriptor file) {
            return new ByteArrayInputStream(content.get(file.path()));
        }
    }

    /**
     * #2682: Commons CSV wraps a transport's drop in an UncheckedIOException, which the reader took for a quote that
     * broke the file — a dead letter blaming it (none in the skipped prefix), the file "read to its end", archived on the
     * next read with the rest unread; on the window's boundary, "more, no checkpoint", every window left re-streamed from
     * byte 0. It is the transport's: the read fails, the cursor stays for the next run. After the header "id" and the
     * committed row "1": streamed, inside row 1 (the fallback's skipped prefix) and inside the window's row "2";
     * checkpointed, inside the resume's own skip of those 5 bytes (which fell back to a re-stream with no checkpoint),
     * inside the window's row, and on the one-record look-ahead past it.
     */
    @ParameterizedTest(name = "seekable={0}, drop after {1} bytes")
    @CsvSource({"false, 4", "false, 6", "true, 3", "true, 6", "true, 7"})
    void aTransportThatDropsInsideAResumedWindowFailsTheReadNeverEndsTheFile(boolean seekable, int after) {
        Dropping source = seekable ? new DroppingSeekable() : new Dropping();
        source.put(PATH, "id\n1\n2\n3\n", T);
        var first = (ReadResult.HasMore<Map<String, Object>>) reader(source).read(1, ConnectorCursor.empty(), ReaderTestContexts.of(scope));
        source.failure = new IOException("sftp-server: Connection reset by peer at 10.0.0.5:22");
        source.after = after;

        var reader = reader(source);
        assertThatThrownBy(() -> reader.read(1, first.nextCursor(), ReaderTestContexts.of(scope)))
            .isInstanceOf(AuthoredRunFailure.class)
            .hasMessage("remote read failed for " + PATH + ": the transfer failed");
        assertThat(reader.drainMalformed()).as("no dead letter blames the file").isEmpty();
    }

    /**
     * On a streamed window, a drop on the look-ahead past a full window keeps the window: its rows are whole, and the
     * next window reopens the file (#2682 review) — the run goes on, where failing it would discard a complete chunk.
     */
    @Test
    void aTransportThatDropsOnTheStreamedLookAheadKeepsTheWholeWindow() {
        Dropping source = new Dropping();
        source.put(PATH, "id\n1\n2\n3\n", T);
        var first = (ReadResult.HasMore<Map<String, Object>>) reader(source).read(1, ConnectorCursor.empty(), ReaderTestContexts.of(scope));
        source.failure = new IOException("sftp-server: Connection reset by peer at 10.0.0.5:22");
        source.after = "id\n1\n2\n".length();   // the window's row "2" whole, the drop on the record past it

        var reader = reader(source);
        var second = reader.read(1, first.nextCursor(), ReaderTestContexts.of(scope));

        assertThat(second).isInstanceOf(ReadResult.HasMore.class);
        assertThat(((ReadResult.HasMore<Map<String, Object>>) second).records()).hasSize(1);
        assertThat(reader.drainMalformed()).isEmpty();
    }

    /** The local copy's own failures (a full disk) are told apart from the transport's, and its bulk writes stay bulk. */
    @Test
    void theLocalCopyMarksItsOwnFailuresAndWritesInBulk() throws Exception {
        List<Integer> writes = new ArrayList<>();
        OutputStream disk = new OutputStream() {
            @Override public void write(int b) { writes.add(1); }
            @Override public void write(byte[] b, int off, int len) throws IOException {
                writes.add(len);
                if (writes.size() > 1) throw new IOException("No space left on device");
            }
        };
        OutputStream copy = LocalCopyFailure.marking(disk);

        copy.write(new byte[8192], 0, 8192);
        assertThat(writes).as("one bulk write, not 8192 single bytes").containsExactly(8192);
        assertThatThrownBy(() -> copy.write(new byte[16], 0, 16)).isInstanceOf(LocalCopyFailure.class);
    }
}
