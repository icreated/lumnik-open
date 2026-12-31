package io.lumnik.hub.connector.csv;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.transport.FileDescriptor;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static org.assertj.core.api.Assertions.assertThat;

/** #2861: the files a folder was read of, as the database keeps them. */
@QuarkusTest
class FolderFilesIT {

    private static final Instant MONDAY = Instant.parse("2026-07-20T10:00:00.123Z");

    @Inject @DataSource("admin") AgroalDataSource adminDs;

    private final UUID connector = UUID.randomUUID();
    private final UUID endpoint = UUID.randomUUID();

    @BeforeEach
    void endpoint() {
        execSql(adminDs, "INSERT INTO connector.connector (id, tenant_id, name, type_id, config) VALUES ('" + connector + "', 1, 'files-" + connector
            + "', 'csv-file', '{}')");
        execSql(adminDs, "INSERT INTO connector.connector_endpoint (id, tenant_id, connector_id, name, method, path, config, enabled) VALUES ('" + endpoint
            + "', 1, '" + connector + "', 'default', 'GET', '/in', '{}', true)");
    }

    @AfterEach
    void clean() {
        execSql(adminDs, "DELETE FROM connector.connector WHERE id = '" + connector + "'");
    }

    @Test
    void the_least_recently_tried_come_first_and_a_version_comes_back_as_it_was() {
        FolderFiles files = at("{\"path\":\"aa\"}");
        FileDescriptor a = file("/in/a.csv", "\"e1\""), b = file("/in/b.csv", null), c = file("/in/c.csv", null);
        files.read(a, true);
        files.read(b, true);
        files.read(c, false);
        files.tried(a, false);

        assertThat(files.all()).containsExactly(new FolderFiles.Read(b, true), new FolderFiles.Read(a, true), new FolderFiles.Read(c, false));
        files.tried(b, true);
        assertThat(files.all()).filteredOn(FolderFiles.Read::toArchive).extracting(r -> r.file().path()).containsExactly("/in/a.csv");
    }

    /** A manifest applied with a wrong path, then the right one again: the files read at the right one are still known. */
    @Test
    void the_files_of_another_place_are_not_read_here_and_wait_for_their_own() {
        at("{\"path\":\"aa\"}").read(file("/in/a.csv", null), false);

        assertThat(at("{\"path\":\"bb\"}").all()).isEmpty();
        assertThat(at("{\"path\":\"aa\"}").all()).hasSize(1);
        assertThat(at("{\"path\":\"aa\",\"table\":\"cc\"}").all()).as("a part only one names cannot tell").hasSize(1);

        FolderFiles.forget(adminDs, endpoint);
        assertThat(at("{\"path\":\"aa\"}").all()).isEmpty();
    }

    /**
     * #2944 review: one endpoint, two buckets in turn, each with a file of the same path. Neither takes the other's row: back at
     * the first, its file is known at the version read there, and still to archive.
     */
    @Test
    void two_places_with_a_file_of_one_path_keep_each_its_own() {
        FolderFiles first = at("{\"bucket\":\"aa\"}"), second = at("{\"bucket\":\"bb\"}");
        FileDescriptor here = file("in/a.csv", "\"v1\""), there = file("in/a.csv", "\"v2\"");
        first.read(here, true);
        first.tried(here, false);
        second.read(there, true);
        second.tried(there, true);

        assertThat(at("{\"bucket\":\"aa\"}").all()).containsExactly(new FolderFiles.Read(here, true));
        assertThat(at("{\"bucket\":\"bb\"}").all()).containsExactly(new FolderFiles.Read(there, false));

        FileDescriptor changed = file("in/a.csv", "\"v3\"");
        first.read(changed, false);
        assertThat(first.all()).as("one row a path at a place").containsExactly(new FolderFiles.Read(changed, false));
        assertThat(second.all()).containsExactly(new FolderFiles.Read(there, false));
    }

    /** A release that names one part more finds the row it stored before, and does not keep two. */
    @Test
    void a_place_named_with_one_part_more_is_the_same() {
        at("{\"bucket\":\"aa\"}").read(file("in/a.csv", "\"v1\""), true);
        FolderFiles now = at("{\"bucket\":\"aa\",\"region\":\"cc\"}");
        now.tried(file("in/a.csv", "\"v1\""), true);
        now.read(file("in/a.csv", "\"v2\""), false);

        assertThat(now.all()).containsExactly(new FolderFiles.Read(file("in/a.csv", "\"v2\""), false));
        assertThat(at("{\"bucket\":\"aa\"}").all()).hasSize(1);
    }

    @Test
    void they_go_with_their_endpoint() {
        at("{}").read(file("/in/a.csv", null), false);
        execSql(adminDs, "DELETE FROM connector.connector_endpoint WHERE id = '" + endpoint + "'");

        assertThat(Jdbc.query(adminDs, "FolderFilesIT", "SELECT 1 FROM connector.folder_file WHERE endpoint_id = ?",
            ps -> ps.setObject(1, endpoint), rs -> 1)).isEqualTo(List.of());
    }

    private FolderFiles at(String place) {
        return FolderFiles.of(adminDs, 1L, endpoint, () -> json(place));
    }

    private static JsonNode json(String text) {
        try {
            return new ObjectMapper().readTree(text);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static FileDescriptor file(String path, String etag) {
        return new FileDescriptor(path, 12, MONDAY, etag);
    }
}
