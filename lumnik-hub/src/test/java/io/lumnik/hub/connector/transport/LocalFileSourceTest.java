package io.lumnik.hub.connector.transport;

import io.lumnik.hub.connector.exceptions.ConfigValidationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

class LocalFileSourceTest {

    @TempDir
    Path dir;

    @Test
    void list_returns_files_matching_glob_filter_by_mtime() throws Exception {
        Path f1 = Files.write(dir.resolve("a.csv"), "x".getBytes());
        Path f2 = Files.write(dir.resolve("b.csv"), "y".getBytes());
        Files.write(dir.resolve("c.tmp"), "z".getBytes());
        Files.setLastModifiedTime(f1, FileTime.from(Instant.parse("2026-01-01T00:00:00Z")));
        Files.setLastModifiedTime(f2, FileTime.from(Instant.parse("2026-03-01T00:00:00Z")));

        var source = new LocalFileSource(LocalRoot.at(dir), dir.toString() + "/*.csv");
        List<FileDescriptor> all = source.listSince(Instant.EPOCH).collect(Collectors.toList());
        assertEquals(2, all.size(), "should exclude .tmp");
        assertEquals("a.csv", all.get(0).name(), "should be sorted by mtime ASC");
        assertEquals("b.csv", all.get(1).name());

        List<FileDescriptor> since = source.listSince(Instant.parse("2026-02-01T00:00:00Z")).collect(Collectors.toList());
        assertEquals(1, since.size());
        assertEquals("b.csv", since.get(0).name());
    }

    @Test
    void stat_returns_exactly_what_the_listing_returns_for_that_path() throws Exception {
        Files.write(dir.resolve("a.csv"), "x".getBytes());
        Files.write(dir.resolve("b.csv"), "y".getBytes());
        Files.write(dir.resolve("empty.csv"), new byte[0]);
        Files.write(dir.resolve("note.txt"), "z".getBytes());
        Files.createDirectories(dir.resolve("sub"));
        Files.write(dir.resolve("sub/deep.csv"), "d".getBytes());
        Files.createDirectories(dir.resolve("dir.csv"));

        List<String> probes = new ArrayList<>();
        for (String name : List.of("a.csv", "b.csv", "empty.csv", "note.txt", "sub/deep.csv", "dir.csv",
                "missing.csv", "sub", "./a.csv")) {
            probes.add(dir.toString() + "/" + name);
        }
        probes.add("a.csv");

        for (String glob : List.of(dir + "/*.csv", dir + "/a.csv")) {
            var source = new LocalFileSource(LocalRoot.at(dir), glob);
            Map<String, FileDescriptor> listed = source.listSince(Instant.EPOCH)
                .collect(Collectors.toMap(FileDescriptor::path, d -> d));
            assertFalse(listed.isEmpty(), glob);
            for (String path : probes) {
                assertEquals(Optional.ofNullable(listed.get(path)), source.stat(path), glob + " → " + path);
            }
        }
    }

    @Test
    void an_exact_path_is_read_without_listing_its_folder() throws Exception {
        // #2358: an exact path in a folder of 246,000 entries stat'ed every entry, 7 s quiet and 30 s under load. A
        // folder that may be entered but not listed (-wx) tells whether the source lists it.
        Path folder = Files.createDirectories(dir.resolve("unlistable"));
        Path file = Files.write(folder.resolve("a.csv"), "x".getBytes());
        Files.setLastModifiedTime(file, FileTime.from(Instant.parse("2026-02-01T00:00:00Z")));
        Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("-wx------"));
        try {
            assumeFalse(Files.isReadable(folder), "permissions are not enforced (root): the folder could be listed");
            var source = new LocalFileSource(LocalRoot.at(dir), file.toString());
            assertEquals(List.of(file.toString()),
                source.listSince(Instant.EPOCH).map(FileDescriptor::path).toList());
            assertEquals(List.of(), source.listSince(Instant.parse("2026-03-01T00:00:00Z")).toList(),
                "the cursor still filters");
            assertEquals(List.of(), new LocalFileSource(LocalRoot.at(dir), folder.resolve("b.csv").toString())
                .listSince(Instant.EPOCH).toList(), "a missing file is no file");
        } finally {
            Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwx------"));
        }
    }

    @Test
    void an_exact_path_in_a_folder_that_cannot_be_entered_fails_as_its_listing_would() throws Exception {
        // A broken mount is not "no new file": reading the one file never hides that its folder is closed.
        Path folder = Files.createDirectories(dir.resolve("closed"));
        Path file = Files.write(folder.resolve("a.csv"), "x".getBytes());
        Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rw-------"));
        try {
            assumeFalse(Files.isExecutable(folder), "permissions are not enforced (root): the folder could be entered");
            var source = new LocalFileSource(LocalRoot.at(dir), file.toString());
            RuntimeException e = assertThrows(RuntimeException.class, () -> source.listSince(Instant.EPOCH));
            assertEquals("LocalFileSource.list failed for " + folder, e.getMessage());
        } finally {
            Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwx------"));
        }
    }

    @Test
    void open_returns_streaming_inputstream() throws Exception {
        Files.write(dir.resolve("data.csv"), "hello,world".getBytes());
        var source = new LocalFileSource(LocalRoot.at(dir), dir.toString() + "/*.csv");
        var desc = source.listSince(Instant.EPOCH).findFirst().orElseThrow();
        try (InputStream in = source.open(desc)) {
            assertEquals("hello,world", new String(in.readAllBytes()));
        }
    }

    @Test
    void markProcessed_delete_removes_file() throws Exception {
        Path f = Files.write(dir.resolve("doomed.csv"), "x".getBytes());
        var source = new LocalFileSource(LocalRoot.at(dir), dir.toString() + "/*.csv");
        var desc = source.listSince(Instant.EPOCH).findFirst().orElseThrow();
        source.markProcessed(desc, AfterProcessAction.DELETE, Map.of());
        assertFalse(Files.exists(f));
    }

    @Test
    void markProcessed_leave_is_noop() throws Exception {
        Path f = Files.write(dir.resolve("kept.csv"), "x".getBytes());
        var source = new LocalFileSource(LocalRoot.at(dir), dir.toString() + "/*.csv");
        var desc = source.listSince(Instant.EPOCH).findFirst().orElseThrow();
        source.markProcessed(desc, AfterProcessAction.LEAVE, Map.of());
        assertTrue(Files.exists(f));
    }

    @Test
    void openAt_starts_stream_exactly_at_the_requested_byte_offset() throws Exception {
        String content = "0123456789ABCDEFGHIJ"; // 20 bytes, ASCII so byte offset == char offset
        Files.write(dir.resolve("seek.csv"), content.getBytes());
        var source = new LocalFileSource(LocalRoot.at(dir), dir.toString() + "/*.csv");
        var desc = source.listSince(Instant.EPOCH).findFirst().orElseThrow();

        try (InputStream in = source.openAt(desc, 10)) {
            assertEquals("ABCDEFGHIJ", new String(in.readAllBytes()),
                "stream must start at byte 10, not byte 0 skipped-and-discarded");
        }
    }

    @Test
    void openAt_zero_offset_yields_the_whole_file() throws Exception {
        Files.write(dir.resolve("zero.csv"), "hello,world".getBytes());
        var source = new LocalFileSource(LocalRoot.at(dir), dir.toString() + "/*.csv");
        var desc = source.listSince(Instant.EPOCH).findFirst().orElseThrow();

        try (InputStream in = source.openAt(desc, 0)) {
            assertEquals("hello,world", new String(in.readAllBytes()));
        }
    }

    @Test
    void openAt_offset_at_eof_yields_an_empty_stream() throws Exception {
        Files.write(dir.resolve("eof.csv"), "hello".getBytes());
        var source = new LocalFileSource(LocalRoot.at(dir), dir.toString() + "/*.csv");
        var desc = source.listSince(Instant.EPOCH).findFirst().orElseThrow();

        try (InputStream in = source.openAt(desc, 5)) {
            assertEquals(-1, in.read(), "offset at EOF must be honoured as an empty stream, not an error");
        }
    }

    @Test
    void openAt_negative_offset_throws_rather_than_silently_starting_at_zero() throws Exception {
        Files.write(dir.resolve("neg.csv"), "hello".getBytes());
        var source = new LocalFileSource(LocalRoot.at(dir), dir.toString() + "/*.csv");
        var desc = source.listSince(Instant.EPOCH).findFirst().orElseThrow();

        assertThrows(IllegalArgumentException.class, () -> source.openAt(desc, -1));
    }

    // ── #2001: confined to lumnik.csv.local-root ──────────────────────────────────────────────────

    @Test
    void a_folder_outside_the_root_is_refused_when_the_source_is_built() throws Exception {
        Path drop = Files.createDirectories(dir.resolve("drop"));
        assertThrows(ConfigValidationException.class, () -> new LocalFileSource(LocalRoot.at(drop), "/etc/hostname"));
        assertThrows(ConfigValidationException.class, () -> new LocalFileSource(LocalRoot.at(drop), "/etc/*.conf"));
        assertThrows(ConfigValidationException.class,
            () -> new LocalFileSource(LocalRoot.at(drop), drop + "/../*.csv"));
        assertThrows(ConfigValidationException.class,
            () -> new LocalFileSource(LocalRoot.of(Optional.empty()), drop + "/*.csv"), "unset: the local transport is off");
    }

    @Test
    void a_file_symlinked_out_of_the_root_is_not_listed_nor_statted() throws Exception {
        Path drop = Files.createDirectories(dir.resolve("drop"));
        Path secret = Files.write(Files.createDirectories(dir.resolve("outside")).resolve("secret.csv"), "s".getBytes());
        Files.createSymbolicLink(drop.resolve("link.csv"), secret);
        Files.write(drop.resolve("own.csv"), "x".getBytes());

        var source = new LocalFileSource(LocalRoot.at(drop), drop + "/*.csv");
        assertEquals(List.of("own.csv"), source.listSince(Instant.EPOCH).map(FileDescriptor::name).toList());
        assertTrue(source.stat(drop.resolve("link.csv").toString()).isEmpty());
    }

    @Test
    void markProcessed_move_refuses_an_archive_outside_the_root() throws Exception {
        Path drop = Files.createDirectories(dir.resolve("drop"));
        Path f = Files.write(drop.resolve("a.csv"), "x".getBytes());
        var source = new LocalFileSource(LocalRoot.at(drop), drop + "/*.csv");
        FileDescriptor d = source.listSince(Instant.EPOCH).findFirst().orElseThrow();

        assertThrows(ConfigValidationException.class, () -> source.markProcessed(d, AfterProcessAction.MOVE,
            Map.of("archive_path", dir.resolve("elsewhere").toString())));
        assertTrue(Files.exists(f), "the file stays where it was");

        source.markProcessed(d, AfterProcessAction.MOVE, Map.of("archive_path", drop.resolve("archive").toString()));
        assertFalse(Files.exists(f));
    }
}
