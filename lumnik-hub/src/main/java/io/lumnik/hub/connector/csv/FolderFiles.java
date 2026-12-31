package io.lumnik.hub.connector.csv;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lumnik.common.json.Mappers;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.runtime.CursorPlace;
import io.lumnik.hub.connector.transport.FileDescriptor;

import javax.sql.DataSource;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * The files of a remote folder an endpoint has read, and those of them still to archive (#2861; {@code
 * connector.folder_file}). The position's watermark alone took any file dated before it for read: one sent with its own date
 * ({@code scp -p}), or whose long upload ended after a newer one's, never was.
 */
public interface FolderFiles {

    ObjectMapper JSON = Mappers.reading().build();

    /** A file read, at the version that was read. */
    record Read(FileDescriptor file, boolean toArchive) {}

    /** Every file read, those to archive the least recently tried first. */
    List<Read> all();

    /** {@code file}'s rows are committed. */
    void read(FileDescriptor file, boolean toArchive);

    /** The archive step was tried on {@code file}: {@code done} when there is nothing more to do of it. */
    void tried(FileDescriptor file, boolean done);

    private static JsonNode parsed(String json) {
        try {
            return JSON.readTree(json);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("connector.folder_file: a place that is no JSON", e);
        }
    }

    /** The position of {@code endpoint} is reset: the folder is read again, whole. */
    static void forget(DataSource admin, UUID endpoint) {
        Jdbc.update(admin, "FolderFiles.forget", "DELETE FROM connector.folder_file WHERE endpoint_id = ?", ps -> ps.setObject(1, endpoint));
    }

    /** The files of {@code endpoint} at the place its run works, asked once the run is under way. Those of another
     * place are not read here, nor written: they wait for the endpoint to come back to it. */
    static FolderFiles of(DataSource admin, long tenant, UUID endpoint, Supplier<JsonNode> place) {
        return new FolderFiles() {
            /** Those of {@code path}, or every one when null, stored at the place the run works, with that place as it was stored. */
            private List<Map.Entry<String, Read>> here(String path) {
                JsonNode now = place.get();
                return Jdbc.query(admin, "FolderFiles.here", "SELECT path, size, modified, etag, to_archive, place::text FROM connector.folder_file "
                    + "WHERE endpoint_id = ? AND (?::text IS NULL OR path = ?) ORDER BY to_archive DESC, tried_at NULLS FIRST, modified", ps -> {
                        ps.setObject(1, endpoint);
                        ps.setString(2, path);
                        ps.setString(3, path);
                    }, rs -> Map.entry(rs.getString(6), new Read(new FileDescriptor(rs.getString(1), rs.getLong(2),
                        rs.getObject(3, OffsetDateTime.class).toInstant(), rs.getString(4)), rs.getBoolean(5)))).stream()
                    .filter(e -> CursorPlace.moved(parsed(e.getKey()), now).isEmpty()).toList();
            }

            @Override
            public List<Read> all() {
                return here(null).stream().map(Map.Entry::getValue).toList();
            }

            /** One run at a time reads an endpoint, so nobody writes the row between the two statements. */
            @Override
            public void read(FileDescriptor file, boolean toArchive) {
                // Stored under a part less, or more, than this release names, it is this file still. Read before the transaction,
                // which holds a connection of the same pool.
                List<Map.Entry<String, Read>> before = here(file.path());
                String at = place.get().toString();
                Jdbc.transaction(admin, "FolderFiles.read", (Jdbc.TxBody) c -> {
                    for (Map.Entry<String, Read> known : before) {
                        Jdbc.update(c, "FolderFiles.read forgets", "DELETE FROM connector.folder_file WHERE endpoint_id = ? AND path = ? "
                            + "AND place = ?::jsonb", ps -> {
                                ps.setObject(1, endpoint);
                                ps.setString(2, file.path());
                                ps.setString(3, known.getKey());
                            });
                    }
                    Jdbc.update(c, "FolderFiles.read", "INSERT INTO connector.folder_file (tenant_id, endpoint_id, path, modified, size, etag, "
                        + "to_archive, place) VALUES (?, ?, ?, ?, ?, ?, ?, ?::jsonb)", ps -> {
                            ps.setLong(1, tenant);
                            ps.setObject(2, endpoint);
                            ps.setString(3, file.path());
                            ps.setObject(4, file.lastModified().atOffset(ZoneOffset.UTC));
                            ps.setLong(5, file.size());
                            ps.setString(6, file.etag());
                            ps.setBoolean(7, toArchive);
                            ps.setString(8, at);
                        });
                });
            }

            @Override
            public void tried(FileDescriptor file, boolean done) {
                for (Map.Entry<String, Read> known : here(file.path())) {
                    Jdbc.update(admin, "FolderFiles.tried", "UPDATE connector.folder_file SET to_archive = ?, tried_at = now() "
                        + "WHERE endpoint_id = ? AND path = ? AND place = ?::jsonb", ps -> {
                            ps.setBoolean(1, !done);
                            ps.setObject(2, endpoint);
                            ps.setString(3, file.path());
                            ps.setString(4, known.getKey());
                        });
                }
            }
        };
    }
}
