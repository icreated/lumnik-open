package io.lumnik.hub.connector.csv;

import io.lumnik.hub.connector.api.types.RunScope;
import io.lumnik.hub.connector.mapping.spec.SourceFile;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * The file the chunk in hand was read from (#2856), said by a drop folder's reader and asked by its writer: which row of a
 * key is current is told by the file, whatever the order they are read in. A chunk holds the rows of one file.
 */
final class ReadingFile implements AutoCloseable {

    private record Key() {}

    private String path;
    private Instant modified;
    private boolean resumed;
    private UUID lot;
    /** The files whose date is another at their end than on their first rows, with the last one: a log written meanwhile. */
    private Map<String, Instant> redated = new HashMap<>();

    static ReadingFile of(RunScope scope) {
        return scope.resource(new Key(), ReadingFile::new);
    }

    /**
     * The next rows are of the file at {@code path}, as the source names it, never the hub's own path of a local file (#2656).
     * One date for all its rows: the one of this run's first chunk of it, whatever is written in it meanwhile.
     */
    void at(String path, Instant modified, boolean fromItsStart) {
        if (!fromItsStart && path.equals(this.path)) return;
        this.path = path;
        this.modified = modified;
        resumed = !fromItsStart;
    }

    /** The file is read to its end, as {@code modified}; the first rows of one another run began may say another date. */
    void ended(Instant modified) {
        if (resumed || !modified.equals(this.modified)) redated.put(path, modified);
    }

    /** {@link SourceFile#lot}, asked once. */
    UUID lot(Supplier<UUID> ask) {
        if (lot == null) lot = ask.get();
        return lot;
    }

    boolean read() {
        return path != null;
    }

    /** The file of the chunk to write, with the dates to correct: said once, they go with that write. */
    SourceFile file() {
        return new SourceFile(modified, path, lot, redated());
    }

    /** Those no write took along: a file whose last rows were all set aside. */
    Map<String, Instant> redated() {
        Map<String, Instant> said = redated;
        redated = new HashMap<>();
        return said;
    }

    @Override
    public void close() {
        // holds no resource; the run scope only keeps AutoCloseables
    }
}
