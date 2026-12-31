package io.lumnik.hub.connector.csv;

import io.lumnik.hub.connector.api.types.RunScope;
import io.lumnik.hub.connector.transport.FileDescriptor;

import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** What one run knows of a remote folder (#2861): {@link FolderFiles} read once, then kept with what the run reads. */
final class FolderRead implements AutoCloseable {

    private record Key() {}

    private final FolderFiles files;
    private final Map<String, FileDescriptor> read = new HashMap<>();
    /** Still to archive, and not tried by this run, by path. */
    final Map<String, FileDescriptor> toArchive = new LinkedHashMap<>();
    /** How many files in a row could not be archived. */
    int archiveFailures;
    /** No file older than it is read: see {@link FileSourceCursorReader}'s position. */
    final Instant floor;

    static FolderRead of(RunScope scope, FolderFiles files, Instant floor) {
        return scope.resource(new Key(), () -> new FolderRead(files, floor));
    }

    private FolderRead(FolderFiles files, Instant floor) {
        this.files = files;
        this.floor = floor;
        for (FolderFiles.Read f : files.all()) {
            read.put(f.file().path(), f.file());
            if (f.toArchive()) toArchive.put(f.file().path(), f.file());
        }
    }

    /** {@code committed}: the last files whose rows the position says are in the table, recorded once. */
    void committed(List<FileDescriptor> committed, boolean archives) {
        for (FileDescriptor file : committed) {
            if (hasRead(file)) continue;
            files.read(file, archives);
            read.put(file.path(), file);
            if (archives) toArchive.put(file.path(), file);
        }
    }

    boolean hasRead(FileDescriptor file) {
        FileDescriptor known = read.get(file.path());
        return known != null && known.sameVersion(file);
    }

    /** Whether a file older than the last one read has still to be. */
    boolean unread(FileDescriptor file) {
        return !file.lastModified().isBefore(floor) && !hasRead(file);
    }

    void tried(FileDescriptor file, boolean done) {
        toArchive.remove(file.path());
        files.tried(file, done);
    }

    @Override
    public void close() {
        // holds no resource; the run scope only keeps AutoCloseables
    }
}
