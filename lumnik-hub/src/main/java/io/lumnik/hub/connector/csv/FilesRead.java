package io.lumnik.hub.connector.csv;

import io.lumnik.hub.connector.api.types.RunScope;
import io.lumnik.hub.connector.transport.FileDescriptor;

import java.time.Instant;
import java.util.Optional;

/**
 * When the newest file version a run read to its end was written (#2248): what a {@code csv-file} run attests of its
 * source. A new version holding only its header counts: it was observed, with no row. A file skipped as last read, or
 * one whose modification time is unknown, never reaches it. Held by the run's scope, which both readers share.
 */
final class FilesRead implements AutoCloseable {

    private record Key() {}

    private Instant newest;

    static FilesRead of(RunScope scope) {
        return scope.resource(new Key(), FilesRead::new);
    }

    /** {@code file} as stated before it was read: bytes appended during the read are not claimed. */
    void readToItsEnd(FileDescriptor file) {
        if (file == null || file.lastModified() == null) return;
        if (newest == null || file.lastModified().isAfter(newest)) newest = file.lastModified();
    }

    static Optional<Instant> newest(RunScope scope) {
        return Optional.ofNullable(of(scope).newest);
    }

    @Override
    public void close() {
        // holds no resource; the run scope only keeps AutoCloseables
    }
}
