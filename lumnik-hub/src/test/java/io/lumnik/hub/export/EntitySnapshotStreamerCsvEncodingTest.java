package io.lumnik.hub.export;

import io.lumnik.hub.export.ExportManifest.Format;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EntitySnapshotStreamerCsvEncodingTest {

    private static Format semicolon(boolean header) {
        return new Format("csv", ';', "UTF-8", header);
    }

    private static Iterator<String[]> rows(String[]... rows) {
        return Arrays.asList(rows).iterator();
    }

    /** Exact byte fixture, computed independently of this implementation. */
    @Test
    void exactBytesAndSha256ForNullAndEmptyString() throws IOException {
        EntitySnapshotStreamer streamer = new EntitySnapshotStreamer();
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        SnapshotStats stats = streamer.writeCsv(List.of("code", "name"),
            rows(new String[]{"1", null}, new String[]{"2", ""}), Format.DEFAULT, out);

        String expected = "\"code\",\"name\"\r\n\"1\",\r\n\"2\",\"\"\r\n";
        assertEquals(expected, out.toString(StandardCharsets.UTF_8));
        assertEquals(2, stats.rowCount());
        assertEquals(29, stats.byteCount());
        assertEquals("36d860710df168ea37959fb566c2b18ed4c1aca73ee37cbed068b6f756969079", stats.sha256Hex());
    }

    @Test
    void internalQuotesDelimitersAndNewlinesAreEscaped() throws IOException {
        EntitySnapshotStreamer streamer = new EntitySnapshotStreamer();
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        streamer.writeCsv(List.of("a", "b"),
            rows(new String[]{"x,y", "He said \"hi\"\nline2"}), Format.DEFAULT, out);

        String text = out.toString(StandardCharsets.UTF_8);
        assertTrue(text.contains("\"x,y\""), "embedded delimiter must be quoted: " + text);
        assertTrue(text.contains("\"He said \"\"hi\"\"\nline2\""), "internal quotes doubled: " + text);
    }

    @Test
    void headerIsAlwaysPresentAndQuoted() throws IOException {
        EntitySnapshotStreamer streamer = new EntitySnapshotStreamer();
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        streamer.writeCsv(List.of("code", "name"), rows(), Format.DEFAULT, out);

        assertEquals("\"code\",\"name\"\r\n", out.toString(StandardCharsets.UTF_8));
    }

    @Test
    void declaredDelimiterSeparatesHeaderAndRecords() throws IOException {
        EntitySnapshotStreamer streamer = new EntitySnapshotStreamer();
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        streamer.writeCsv(List.of("code", "name"), rows(new String[]{"1", "a;b"}), semicolon(true), out);

        assertEquals("\"code\";\"name\"\r\n\"1\";\"a;b\"\r\n", out.toString(StandardCharsets.UTF_8));
    }

    @Test
    void headerFalseWritesNoHeaderRecordAndCountsOnlyWhatWasWritten() throws IOException {
        EntitySnapshotStreamer streamer = new EntitySnapshotStreamer();
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        SnapshotStats stats = streamer.writeCsv(List.of("code", "name"),
            rows(new String[]{"1", "Ann"}), semicolon(false), out);

        assertEquals("\"1\";\"Ann\"\r\n", out.toString(StandardCharsets.UTF_8));
        assertEquals(1, stats.rowCount());
        assertEquals(out.size(), stats.byteCount());
    }

    @Test
    void defaultShapeIsTheCommaAndHeaderForm() {
        assertEquals(new Format("csv", ',', "UTF-8", true), Format.DEFAULT);
        assertFalse(Format.DEFAULT.bom(), "UTF-8 writes no BOM: every Export applied before keeps its bytes");
    }

    /**
     * #2379: {@code UTF-8-BOM} starts the file with EF BB BF, what Excel on Windows needs to read a double-clicked CSV
     * as UTF-8. The BOM is part of the file delivered: counted and digested with it.
     */
    @Test
    void aBomFileStartsWithItsThreeBytesCountedAndDigested() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        SnapshotStats stats = EntitySnapshotStreamer.writeCsv(List.of("code", "name"),
            rows(new String[]{"1", "Étanchéité"}), new Format("csv", ';', "UTF-8-BOM", true), out);

        byte[] csv = "\"code\";\"name\"\r\n\"1\";\"Étanchéité\"\r\n".getBytes(StandardCharsets.UTF_8);
        byte[] expected = new byte[csv.length + 3];
        expected[0] = (byte) 0xEF;
        expected[1] = (byte) 0xBB;
        expected[2] = (byte) 0xBF;
        System.arraycopy(csv, 0, expected, 3, csv.length);
        assertArrayEquals(expected, out.toByteArray());
        assertEquals(1, stats.rowCount());
        assertEquals(expected.length, stats.byteCount());
        assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(expected)), stats.sha256Hex());
    }

    /** The BOM is the declared encoding's: a file with no record at all holds it alone. */
    @Test
    void aBomFileWithNoRecordHoldsTheBomAlone() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        SnapshotStats stats = EntitySnapshotStreamer.writeCsv(List.of("code"), rows(),
            new Format("csv", ',', "UTF-8-BOM", false), out);

        assertArrayEquals(new byte[] {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF}, out.toByteArray());
        assertEquals(0, stats.rowCount());
        assertEquals(3, stats.byteCount());
    }

    /**
     * The FilterOutputStream double-count trap this class must avoid (design doc, "Streaming
     * mechanics"): a sink that records the length of every individual write() call. byteCount
     * must equal the sum of what the sink actually saw, not double it.
     */
    @Test
    void byteCountMatchesTheSinksOwnCumulativeWriteLengthNoDoubleCounting() throws IOException {
        EntitySnapshotStreamer streamer = new EntitySnapshotStreamer();
        long[] sinkTotal = {0};
        OutputStream tracking = new OutputStream() {
            @Override public void write(int b) { sinkTotal[0] += 1; }
            @Override public void write(byte[] b, int off, int len) { sinkTotal[0] += len; }
        };

        SnapshotStats stats = streamer.writeCsv(List.of("code", "name"),
            rows(new String[]{"1", "Ann"}, new String[]{"2", "Bob"}, new String[]{"3", "Cid"}),
            Format.DEFAULT, tracking);

        assertEquals(sinkTotal[0], stats.byteCount());
    }

    @Test
    void neverClosesTheGivenOutputStream() throws IOException {
        EntitySnapshotStreamer streamer = new EntitySnapshotStreamer();
        boolean[] closed = {false};
        OutputStream out = new ByteArrayOutputStream() {
            @Override public void close() { closed[0] = true; }
        };

        streamer.writeCsv(List.of("code"), rows(new String[]{"1"}), Format.DEFAULT, out);

        assertTrue(!closed[0], "writeCsv must never close the sink");
    }
}
