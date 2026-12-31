package io.lumnik.hub.source.csv;

import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.connector.transport.sftp.SftpTestImage;
import io.lumnik.hub.testsupport.TestSecrets;
import io.lumnik.hub.testsupport.TestServers;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.scalar;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/**
 * #2853: what the one-shot door answers when its source fails, in the sentence a run stores for the same failure: 400 when
 * the command is to correct, 502 when the source failed. Each was a bare 500 whose body named nothing, and a source with no
 * file was told as a load done.
 */
@QuarkusTest
class RemoteIngestAnswersIT {

    private static final String PASS = "lumipass";

    static GenericContainer<?> sftp;
    static String fingerprint;

    @Inject TestSecrets secrets;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    private final String name = "ria_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);

    @BeforeAll
    static void start() throws Exception {
        sftp = SftpTestImage.container("lumi:" + PASS + ":1001::in");
        sftp.start();
        fingerprint = SftpTestImage.hostKeyFingerprint(sftp);
        sftp.execInContainer("sh", "-c", "cd /home/lumi/in && printf 'a,b\\n1,x\\n' > ok.csv && cp ok.csv no.csv && chmod 000 no.csv "
            + "&& chown lumi ok.csv no.csv");
    }

    @AfterAll
    static void stop() {
        if (sftp != null) sftp.stop();
    }

    @BeforeEach
    void hold() {
        secrets.put(1L, "RIA_PW", PASS, List.of("system"));
        secrets.put(1L, "RIA_WRONG", "not-it", List.of("system"));
        secrets.put(1L, "RIA_NOT_A_KEY", "SENTINEL-7f3", List.of("system"));
    }

    @Test
    void a_file_that_is_there_is_loaded() {
        String connector = ingest(sftp("localhost", sftp.getMappedPort(22), "/in/ok.csv", pinned("password_env", "RIA_PW")))
            .statusCode(200).body("rowsWritten", equalTo(1)).extract().path("connectorId");
        delete(connector);
    }

    /** A load refused for its header before this left the names on its endpoint: the corrected file loads under the same name. */
    @Test
    void a_corrected_header_loads_where_a_refused_one_was_stored() {
        String connector = door().multiPart("file", "h.csv", "b\nx\n".getBytes(StandardCharsets.UTF_8), "text/csv")
            .post("/api/platform/sources/csv/ingest").then().statusCode(200).extract().path("connectorId");
        execSql(adminDs, "UPDATE connector.connector_endpoint SET config = jsonb_set(config, '{target,promote}', "
            + "(config #> '{target,promote}') || '[{\"name\":\"ctid\",\"path\":\"$[''ctid'']\",\"type\":\"bigint\"}]'::jsonb) "
            + "WHERE connector_id = '" + connector + "'");

        door().multiPart("file", "h.csv", "c_id,b\n1,y\n".getBytes(StandardCharsets.UTF_8), "text/csv")
            .post("/api/platform/sources/csv/ingest").then().statusCode(200).body("rowsWritten", equalTo(1));
        delete(connector);
    }

    private static void delete(String connector) {
        given().headers(TestIdentity.tenantAndUser(1)).delete("/api/platform/connectors/" + connector).then().statusCode(204);
    }

    @Test
    void no_file_is_a_refusal_not_a_load_done() {
        refused(sftp("localhost", sftp.getMappedPort(22), "/in/missing.csv", pinned("password_env", "RIA_PW")), 400,
            "no file matches /in/missing.csv: nothing was ingested");
    }

    @Test
    void without_a_fingerprint_the_answer_gives_the_one_to_paste() {
        refused(sftp("localhost", sftp.getMappedPort(22), "/in/ok.csv", ",\"password_env\":\"RIA_PW\""), 400,
            "host_key_fingerprint: \"" + fingerprint + "\"");
    }

    @Test
    void what_the_command_names_wrong_is_a_400_that_names_it() {
        int port = sftp.getMappedPort(22);
        refused(sftp("localhost", port, "/in/ok.csv", pinned("password_env", "RIA_NOPE")), 400, "no secret named RIA_NOPE");
        refused(sftp("localhost", port, "/in/ok.csv", pinned("key_env", "RIA_NOPE")), 400, "no secret named RIA_NOPE");
        String said = refused(sftp("localhost", port, "/in/ok.csv", pinned("key_env", "RIA_NOT_A_KEY")), 400,
            "the secret RIA_NOT_A_KEY holds no private key the hub can read");
        assertThat(said).doesNotContain("SENTINEL");
        refused("{\"kind\":\"s3\",\"bucket\":\"b\",\"endpoint\":\"http://127.0.0.1:9\",\"access_key_env\":\"RIA_NOPE\","
            + "\"secret_key_env\":\"RIA_PW\"}", 400, "no secret named RIA_NOPE");
        said = refused("{\"kind\":\"s3\",\"bucket\":\"b\",\"endpoint\":\"http://SENTINEL nio:9000\",\"access_key_env\":\"RIA_PW\","
            + "\"secret_key_env\":\"RIA_PW\"}", 400, "the S3 endpoint must be a valid URL");
        assertThat(said).doesNotContain("SENTINEL");
    }

    @Test
    void what_the_source_did_is_a_502_that_says_it() throws Exception {
        int port = sftp.getMappedPort(22);
        refused(sftp("no-such-host.invalid", 22, "/in/ok.csv", pinned("password_env", "RIA_PW")), 502, "host not resolved");
        refused(sftp("localhost", TestServers.closedPort(), "/in/ok.csv", pinned("password_env", "RIA_PW")), 502,
            "SFTP connect failed: connection failed");
        refused(sftp("localhost", port, "/in/ok.csv", pinned("password_env", "RIA_WRONG")), 502, "the server refused the credentials");
        refused(sftp("localhost", port, "/in/no.csv", pinned("password_env", "RIA_PW")), 502,
            "SFTP open failed for /in/no.csv: permission denied");
        refused(sftp("localhost", port, "/nodir/ok.csv", pinned("password_env", "RIA_PW")), 502,
            "SFTP list failed for /nodir: no such file or folder");
        refused("{\"kind\":\"s3\",\"bucket\":\"b\",\"endpoint\":\"http://127.0.0.1:" + TestServers.closedPort() + "\","
            + "\"access_key_env\":\"RIA_PW\",\"secret_key_env\":\"RIA_PW\"}", 502, "S3 failed: connection failed");
    }

    /** Two headers no table can take: refused by name before anything is stored, where the table's creation failed as a 500. */
    @Test
    void a_header_the_table_cannot_take_is_refused() {
        upload("ctid,b\n1,x\n", "the file has a column named 'ctid', a name PostgreSQL keeps for itself");
        String c = "c".repeat(63);
        upload(c + "1," + c + "2\n1,2\n", "two columns of the file begin with the same 63 bytes");
    }

    private void upload(String csv, String why) {
        door().multiPart("file", "h.csv", csv.getBytes(StandardCharsets.UTF_8), "text/csv")
            .post("/api/platform/sources/csv/ingest").then().statusCode(400).body("error", containsString(why));
        nothingIsStored();
    }

    private static String pinned(String auth, String secret) {
        return ",\"host_key_fingerprint\":\"" + fingerprint + "\",\"" + auth + "\":\"" + secret + "\"";
    }

    private static String sftp(String host, int port, String path, String more) {
        return "{\"kind\":\"sftp\",\"host\":\"" + host + "\",\"port\":" + port + ",\"user\":\"lumi\",\"path\":\"" + path + "\""
            + more + "}";
    }

    private String refused(String transport, int status, String why) {
        String said = ingest(transport).statusCode(status).body("error", containsString(why)).extract().path("error");
        nothingIsStored();
        return said;
    }

    private void nothingIsStored() {
        assertThat(scalar(adminDs, "SELECT count(*) FROM connector.connector WHERE name = '" + name + "'")).isZero();
        assertThat(scalar(adminDs, "SELECT count(*) FROM pg_class WHERE relname = '" + name + "'")).isZero();
    }

    private ValidatableResponse ingest(String transport) {
        return door().multiPart("transport", transport).post("/api/platform/sources/csv/ingest").then();
    }

    private RequestSpecification door() {
        return given().headers(TestIdentity.tenantAndUser(1)).multiPart("name", name).multiPart("scope", "system");
    }
}
