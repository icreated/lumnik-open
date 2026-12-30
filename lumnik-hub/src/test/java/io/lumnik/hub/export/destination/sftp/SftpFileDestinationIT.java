package io.lumnik.hub.export.destination.sftp;

import io.lumnik.hub.audit.AuditRecorder;
import io.lumnik.hub.connector.exceptions.ConnectorException;
import io.lumnik.hub.connector.secret.SecretRefs;
import io.lumnik.hub.connector.transport.sftp.SftpAuthMethod;
import io.lumnik.hub.connector.transport.sftp.SftpConnectionFactory;
import io.lumnik.hub.connector.transport.sftp.SftpHostKeyRefusedException;
import io.lumnik.hub.connector.transport.sftp.SftpTestHelper;
import io.lumnik.hub.connector.transport.sftp.SftpTestImage;
import io.lumnik.hub.export.destination.FileDestinationCollisionException;
import io.lumnik.hub.export.destination.FileDestinationException;
import io.lumnik.hub.export.destination.FileDestinationException.Fault;
import io.lumnik.hub.export.destination.PublishedArtifact;
import io.lumnik.hub.testsupport.TestOutbound;
import io.lumnik.hub.testsupport.TestServers;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.containers.GenericContainer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

class SftpFileDestinationIT {

    static GenericContainer<?> sftp;
    static int port;
    static String fingerprint;
    static final String USER = "lumi";
    static final String PASS = "lumipass";

    @BeforeAll
    static void startSftp() throws Exception {
        sftp = SftpTestImage.container(USER + ":" + PASS + ":1001::out");
        sftp.start();
        port = sftp.getMappedPort(22);
        fingerprint = SftpTestImage.hostKeyFingerprint(sftp);
    }

    @AfterAll
    static void stopSftp() {
        if (sftp != null) sftp.stop();
    }

    static SftpFileDestinationFactory factory() {
        return new SftpFileDestinationFactory(SecretRefs.of(name -> PASS), TestOutbound.ADDRESSES);
    }

    static Map<String, Object> cfg(String path) {
        return Map.of(
            "host", "localhost",
            "port", port,
            "user", USER,
            "password_env", "SFTP_DEST_PASS",
            "path", path,
            "host_key_fingerprint", fingerprint);
    }

    static SftpTestHelper helper() throws Exception {
        return new SftpTestHelper("localhost", port, USER, PASS);
    }

    /** The common shape every commit/abort/collision test checks: no orphaned .part artifact. */
    static void assertNoLeftoverPartFiles(SftpTestHelper helper, String dir) throws Exception {
        assertThat(helper.list(dir)).noneMatch(name -> name.endsWith(".part"));
    }

    @Test
    void commit_publishes_the_complete_artifact_exactly_once() throws Exception {
        try (var destination = (SftpFileDestination) factory().build(cfg("/out/report.csv"))) {
            OutputStream out = destination.open();
            out.write("a,b\n1,2\n".getBytes(StandardCharsets.UTF_8));
            PublishedArtifact receipt = destination.commit();

            assertThat(receipt).isEqualTo(new PublishedArtifact("sftp", "/out/report.csv", null, null));

            try (var helper = helper()) {
                assertThat(helper.get("/out/report.csv")).isEqualTo("a,b\n1,2\n");
                assertNoLeftoverPartFiles(helper, "/out");
            }
        }
    }

    @Test
    void a_second_open_fails_without_touching_the_first_stream() throws Exception {
        try (var destination = (SftpFileDestination) factory().build(cfg("/out/double-open.csv"))) {
            OutputStream out = destination.open();

            assertThatThrownBy(destination::open).isInstanceOf(IllegalStateException.class);

            out.write("still alive".getBytes(StandardCharsets.UTF_8)); // proves the first stream wasn't touched

            destination.abort();
        }
    }

    @Test
    void close_without_commit_behaves_like_abort() throws Exception {
        try (var destination = (SftpFileDestination) factory().build(cfg("/out/close-no-commit.csv"))) {
            OutputStream out = destination.open();
            out.write("never published".getBytes(StandardCharsets.UTF_8));
            destination.close();

            try (var helper = helper()) {
                assertThat(helper.exists("/out/close-no-commit.csv")).isFalse();
                assertNoLeftoverPartFiles(helper, "/out");
            }
        }
    }

    @Test
    void abort_is_idempotent() throws Exception {
        try (var destination = (SftpFileDestination) factory().build(cfg("/out/abort-twice.csv"))) {
            destination.open();
            destination.abort();
            destination.abort(); // must not throw

            // A no-op double-abort alone proves nothing (JUnit only fails on a thrown exception) — the
            // real assertion is that the destination genuinely stayed ABORTED, not just that calling
            // abort() twice happened not to blow up.
            assertThatThrownBy(destination::commit).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void abort_after_commit_throws_and_does_not_unpublish() throws Exception {
        try (var destination = (SftpFileDestination) factory().build(cfg("/out/abort-after-commit.csv"))) {
            OutputStream out = destination.open();
            out.write("published".getBytes(StandardCharsets.UTF_8));
            destination.commit();

            assertThatThrownBy(destination::abort).isInstanceOf(IllegalStateException.class);

            try (var helper = helper()) {
                assertThat(helper.get("/out/abort-after-commit.csv")).isEqualTo("published");
            }
        }
    }

    @Test
    void commit_after_abort_throws() throws Exception {
        try (var destination = (SftpFileDestination) factory().build(cfg("/out/commit-after-abort.csv"))) {
            destination.open();
            destination.abort();

            assertThatThrownBy(destination::commit).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void a_collision_refuses_without_touching_the_existing_file() throws Exception {
        try (var helper = helper()) {
            helper.put("/out/collide.csv", "original\n");
        }
        try (var destination = (SftpFileDestination) factory().build(cfg("/out/collide.csv"))) {
            OutputStream out = destination.open();
            out.write("new-content\n".getBytes(StandardCharsets.UTF_8));

            assertThatThrownBy(destination::commit)
                .isInstanceOf(FileDestinationCollisionException.class)
                .extracting(SftpFileDestinationIT::fault).isEqualTo(Fault.DOCUMENT);

            try (var helper = helper()) {
                assertThat(helper.get("/out/collide.csv")).isEqualTo("original\n");
                assertNoLeftoverPartFiles(helper, "/out");
            }
        }
    }

    /** #2843: after a run the hub lost, the file there is ours when its bytes are, and only then. */
    @Test
    void afterACollisionTheFileThereIsComparedByItsBytes() throws Exception {
        byte[] bytes = "content\n".getBytes(StandardCharsets.UTF_8);
        try (var helper = helper()) {
            helper.put("/out/same.csv", "content\n");
        }
        try (var destination = factory().buildAfterLost(cfg("/out/same.csv"))) {
            destination.open().write(bytes);
            assertThatThrownBy(destination::commit).isInstanceOf(FileDestinationCollisionException.class);

            assertThat(destination.existing(bytes.length, AuditRecorder.sha256("content\n")))
                .contains(new PublishedArtifact("sftp", "/out/same.csv", null, null));
            assertThat(destination.existing(bytes.length, AuditRecorder.sha256("CONTENT\n"))).as("other bytes").isEmpty();
            assertThat(destination.existing(bytes.length + 1, AuditRecorder.sha256("content\n"))).as("another size").isEmpty();
        }
    }

    /** Taken away between the collision and the reading: its name is free, so it is tried again, and then published. */
    @Test
    void aFileGoneSinceTheCollisionIsTriedAgain() throws Exception {
        try (var helper = helper()) {
            helper.put("/out/gone.csv", "somebody else's\n");
            try (var destination = factory().buildAfterLost(cfg("/out/gone.csv"))) {
                destination.open().write("ours\n".getBytes(StandardCharsets.UTF_8));
                assertThatThrownBy(destination::commit).isInstanceOf(FileDestinationCollisionException.class);
                helper.remove("/out/gone.csv");

                assertThatThrownBy(() -> destination.existing(5, AuditRecorder.sha256("ours\n")))
                    .isInstanceOf(FileDestinationException.class).isNotInstanceOf(FileDestinationCollisionException.class)
                    .hasMessageContaining("is gone")
                    .extracting(SftpFileDestinationIT::fault).isEqualTo(Fault.UNREACHABLE);
            }
            try (var again = factory().buildAfterLost(cfg("/out/gone.csv"))) {
                again.open().write("ours\n".getBytes(StandardCharsets.UTF_8));
                again.commit();
            }
            assertThat(helper.get("/out/gone.csv")).isEqualTo("ours\n");
        }
    }

    @Test
    void exactly_one_of_two_racing_destinations_publishes_the_same_final_name() throws Exception {
        String path = "/out/race.csv";
        try (var d1 = (SftpFileDestination) factory().build(cfg(path));
             var d2 = (SftpFileDestination) factory().build(cfg(path))) {
            OutputStream o1 = d1.open();
            OutputStream o2 = d2.open();
            o1.write("payload-1\n".getBytes(StandardCharsets.UTF_8));
            o2.write("payload-2\n".getBytes(StandardCharsets.UTF_8));

            var barrier = new CyclicBarrier(2);
            var results = new ConcurrentHashMap<String, Object>();
            Runnable commit1 = () -> {
                try { barrier.await(); d1.commit(); results.put("d1", "ok"); }
                catch (Throwable t) { results.put("d1", t); }
            };
            Runnable commit2 = () -> {
                try { barrier.await(); d2.commit(); results.put("d2", "ok"); }
                catch (Throwable t) { results.put("d2", t); }
            };
            Thread t1 = new Thread(commit1);
            Thread t2 = new Thread(commit2);
            t1.start(); t2.start();
            t1.join(); t2.join();

            long wins = Stream.of(results.get("d1"), results.get("d2"))
                .filter("ok"::equals).count();
            assertThat(wins).as("exactly one of the two racing commits publishes").isEqualTo(1);

            Object loserResult = "ok".equals(results.get("d1")) ? results.get("d2") : results.get("d1");
            assertThat(loserResult).isInstanceOf(FileDestinationCollisionException.class);

            try (var helper = helper()) {
                assertThat(helper.get(path)).matches("payload-[12]\\n");
                assertNoLeftoverPartFiles(helper, "/out");
            }
        }
    }

    @Test
    void a_rename_failure_that_is_not_a_collision_still_refuses_cleanly() throws Exception {
        try (var helper = helper()) {
            helper.put("/out/blocked/.keep", "x");
        }
        try (var destination = (SftpFileDestination) factory().build(cfg("/out/blocked"))) {
            OutputStream out = destination.open();
            out.write("x".getBytes(StandardCharsets.UTF_8));

            assertThatThrownBy(destination::commit)
                .isInstanceOf(FileDestinationException.class)
                .isNotInstanceOf(FileDestinationCollisionException.class);

            try (var helper = helper()) {
                assertThat(helper.list("/out")).contains("blocked");
                assertNoLeftoverPartFiles(helper, "/out");
            }
        }
    }

    /**
     * The wrong-fingerprint refusal doesn't care whether {@code strict_host_key} is present in the
     * config: the factory hardcodes {@code strictHostKey=true} regardless, so a config carrying an
     * explicit {@code strict_host_key: false} must refuse exactly as a config omitting it does —
     * proving the key is genuinely ignored, not merely defaulted.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void a_wrong_host_key_fingerprint_is_refused_before_any_write(boolean explicitStrictHostKeyFalse) {
        var cfg = new HashMap<>(cfg("/out/refused.csv"));
        cfg.put("host_key_fingerprint", "SHA256:PnqbSTfTnUIsj9hthQnLoFIT3BRkCbegRFVt/1XwEqg"); // a real, but wrong, fingerprint
        if (explicitStrictHostKeyFalse) {
            cfg.put("strict_host_key", false);
        }
        Throwable thrown = catchThrowable(() -> factory().build(cfg));

        // #2234: the destination classifies it — the configuration is refused, the queue is suspended — and the
        // reason a run stores says which key the server presented, and what to do (the reader's own refusal, the
        // cause, stays as it was)
        assertThat(thrown).isInstanceOf(FileDestinationException.class)
            .hasMessageContaining("host key").hasMessageContaining("SHA256:")
            .hasCauseInstanceOf(SftpHostKeyRefusedException.class);
        assertThat(fault(thrown)).isEqualTo(Fault.REFUSED);
        assertThat(thrown.getCause()).isInstanceOf(ConnectorException.class);
        // a run stores at most 200 characters of a reason: the gesture at its end must survive (played live, #2234)
        assertThat(thrown.getMessage()).endsWith("then apply the Export with it");
        assertThat(roomForTheServer(thrown)).isGreaterThanOrEqualTo(40);
    }

    @Test
    void a_closed_port_is_unreachable() throws Exception {
        var cfg = new HashMap<>(cfg("/out/x.csv"));
        cfg.put("port", TestServers.closedPort());

        Throwable thrown = catchThrowable(() -> factory().build(cfg));

        assertThat(thrown).isInstanceOf(FileDestinationException.class).hasMessageContaining("is unreachable");
        assertThat(fault(thrown)).isEqualTo(Fault.UNREACHABLE);
    }

    /** A server that hangs up before any key exchange: a network failure, never a refused configuration. */
    @Test
    void aServerThatHangsUpIsUnreachable() throws Exception {
        try (var socket = new ServerSocket(0, 0, InetAddress.getLoopbackAddress())) {
            Thread.startVirtualThread(() -> {
                try {
                    while (true) socket.accept().close();
                } catch (IOException closedWithTheTest) {
                    // the test is over
                }
            });
            var cfg = new HashMap<>(cfg("/out/x.csv"));
            cfg.put("port", socket.getLocalPort());

            Throwable thrown = catchThrowable(() -> factory().build(cfg));

            assertThat(thrown).isInstanceOf(FileDestinationException.class);
            assertThat(fault(thrown)).isEqualTo(Fault.UNREACHABLE);
        }
    }

    @Test
    void a_missing_directory_is_refused() throws Exception {
        try (var destination = (SftpFileDestination) factory().build(cfg("/out/missing-dir/x.csv"))) {
            Throwable thrown = catchThrowable(destination::open);

            assertThat(thrown).isInstanceOf(FileDestinationException.class);
            assertThat(fault(thrown)).isEqualTo(Fault.REFUSED);
        }
    }

    /** How long a {@code host:port} the reason can name and still fit the 200 characters a run stores whole. */
    static int roomForTheServer(Throwable thrown) {
        return 200 - (thrown.getMessage().length() - ("localhost:" + port).length());
    }

    /** A key_env whose secret is not a private key: the configuration's, never a network blip (#2234 code review). */
    @Test
    void an_unreadable_private_key_is_refused() {
        var cfg = new HashMap<>(cfg("/out/key.csv"));
        cfg.remove("password_env");
        cfg.put("key_env", "SFTP_DEST_KEY");
        var keyless = new SftpFileDestinationFactory(SecretRefs.of(name -> "not a private key"), TestOutbound.ADDRESSES);

        Throwable thrown = catchThrowable(() -> keyless.build(cfg));

        assertThat(thrown).isInstanceOf(FileDestinationException.class).hasMessageContaining("private key")
            .hasMessageNotContaining("lm export resume");
        assertThat(fault(thrown)).isEqualTo(Fault.REFUSED);
    }

    static Fault fault(Throwable thrown) {
        return ((FileDestinationException) thrown).fault();
    }

    @Test
    void an_auth_failure_does_not_leak_the_password_or_be_blamed_on_the_host_key() {
        var badFactory = new SftpFileDestinationFactory(SecretRefs.of(name -> "not-the-password"), TestOutbound.ADDRESSES);
        var cfg = cfg("/out/auth-fail.csv");

        Throwable thrown = catchThrowable(() -> badFactory.build(cfg));

        assertThat(thrown).as("build() must throw on a bad password").isNotNull();
        assertThat(thrown).isInstanceOf(FileDestinationException.class);
        assertThat(fault(thrown)).isEqualTo(Fault.REFUSED);
        // the reason serves every Export: a scheduled one has no queue to resume (final review, #2234)
        assertThat(thrown.getMessage()).endsWith("(lm secret set)").doesNotContain("lm export resume");
        assertThat(roomForTheServer(thrown)).isGreaterThanOrEqualTo(40);

        // hasMessageNotContaining only inspects getMessage() on the top-level exception; walk the
        // full cause chain so a leak buried in a wrapped cause isn't missed.
        for (Throwable t = thrown; t != null; t = t.getCause()) {
            if (t.getMessage() != null) {
                assertThat(t.getMessage()).doesNotContain(PASS, "not-the-password", "host key");
            }
        }
    }

    @Test
    void a_broken_connection_before_commit_throws_and_leaves_no_final_artifact() throws Exception {
        try (var helper = helper()) {
            helper.put("/out/disc/.keep", "x");
        }
        var connection = SftpConnectionFactory.connect(TestOutbound.ADDRESSES,
            "localhost", port, USER,
            new SftpAuthMethod.Password(PASS),
            true, fingerprint);
        try (var destination = new SftpFileDestination(connection, "/out/disc/disconnected.csv")) {
            OutputStream out = destination.open();
            out.write("partial".getBytes(StandardCharsets.UTF_8));
            connection.close(); // simulate a dropped connection between open() and commit()

            assertThatThrownBy(destination::commit)
                .isInstanceOf(FileDestinationException.class)
                .extracting(SftpFileDestinationIT::fault).isEqualTo(Fault.UNREACHABLE);

            try (var helper = helper()) {
                assertThat(helper.exists("/out/disc/disconnected.csv")).isFalse();
            }
        }
    }

    /** #2843: a connection that breaks says nothing of the file there: tried again, never a collision. */
    @Test
    void aBrokenConnectionDoesNotAnswerForTheFileThere() throws Exception {
        try (var helper = helper()) {
            helper.put("/out/unread.csv", "content\n");
        }
        var connection = SftpConnectionFactory.connect(TestOutbound.ADDRESSES, "localhost", port, USER,
            new SftpAuthMethod.Password(PASS), true, fingerprint);
        try (var destination = new SftpFileDestination(connection, "/out/unread.csv")) {
            connection.close();

            assertThatThrownBy(() -> destination.existing(8, AuditRecorder.sha256("content\n")))
                .isInstanceOf(FileDestinationException.class)
                .extracting(SftpFileDestinationIT::fault).isEqualTo(Fault.UNREACHABLE);
        }
    }

    @Test
    void close_releases_the_underlying_ssh_client() throws Exception {
        long before = liveSshdThreads();

        for (int i = 0; i < 5; i++) {
            try (var destination = (SftpFileDestination) factory().build(cfg("/out/release-" + i + ".csv"))) {
                OutputStream out = destination.open();
                out.write("x".getBytes(StandardCharsets.UTF_8));
                destination.commit();
            }
        }

        assertThat(liveSshdThreads())
            .as("five build+commit+close cycles must not accumulate SSH clients")
            .isLessThanOrEqualTo(before + 2);
    }

    private static long liveSshdThreads() {
        return Thread.getAllStackTraces().keySet().stream()
            .filter(t -> t.isAlive() && t.getName().contains("sshd-SshClient"))
            .count();
    }
}
