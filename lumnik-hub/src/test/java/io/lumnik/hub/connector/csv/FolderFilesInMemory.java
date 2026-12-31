package io.lumnik.hub.connector.csv;

import io.lumnik.hub.connector.transport.FileDescriptor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** {@link FolderFiles} with no database: one endpoint's, kept from run to run. */
final class FolderFilesInMemory implements FolderFiles {

    /** Those never tried, then those tried, the last one last. */
    private final Map<String, Read> untried = new LinkedHashMap<>();
    private final Map<String, Read> tried = new LinkedHashMap<>();

    @Override
    public List<Read> all() {
        List<Read> rows = new ArrayList<>(untried.values());
        rows.addAll(tried.values());
        return rows;
    }

    @Override
    public void read(FileDescriptor file, boolean toArchive) {
        tried.remove(file.path());
        untried.put(file.path(), new Read(file, toArchive));
    }

    @Override
    public void tried(FileDescriptor file, boolean done) {
        untried.remove(file.path());
        tried.remove(file.path());
        tried.put(file.path(), new Read(file, !done));
    }

    /** What {@code lm endpoint reset-cursor} does. */
    void forget() {
        untried.clear();
        tried.clear();
    }
}
