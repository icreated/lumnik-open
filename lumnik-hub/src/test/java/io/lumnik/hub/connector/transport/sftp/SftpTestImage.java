package io.lumnik.hub.connector.transport.sftp;

import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.output.OutputFrame;
import org.testcontainers.containers.wait.strategy.AbstractWaitStrategy;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.containers.wait.strategy.WaitAllStrategy;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * The SFTP test image, pinned by digest and named once for every SFTP IT.
 *
 * <p>{@code atmoz/sftp} has no living version tag: {@code alpine-3.4}..{@code alpine-3.7} are all
 * from 2017-2018 on long-EOL Alpine, {@code latest} has been frozen since 2024, and the maintained
 * {@code :alpine} carries no version at all — it is rebuilt against the current Alpine every few
 * weeks. The house convention is a version tag; here upstream offers none, so the digest is what
 * serves its intent: a gate that does not move on its own.
 *
 * <p>It matters more than a pin usually would because the SFTP ITs wait on an upstream log line,
 * {@code Server listening on 0.0.0.0}. A silent rebuild changing sshd's log format would turn all
 * four of them red — at 60 s each — in a tree nobody touched.
 *
 * <p>To bump it: take the digest {@code :alpine} currently resolves to, confirm it is pullable
 * <em>by reference</em> (remove the local tag first, or the cache answers for the registry), and
 * change the one line below.
 */
public final class SftpTestImage {

    public static final DockerImageName PINNED = DockerImageName.parse(
        "atmoz/sftp@sha256:dfa61ea26a339a46bda98accfa31f24d912b19812517ecaf3be49e6a15422b24");

    /**
     * A started-ready container of the pinned image: {@code commandLine} is atmoz/sftp's own
     * ({@code user:password:uid:gid:dir}). It waits for sshd to LISTEN, not merely for the published port to accept: the
     * docker-proxy binds that port at container start while the entrypoint is still generating host keys, and a
     * connection landing in that window is accepted and then dropped. The log line is the one this class's javadoc warns
     * about, so it lives here once. Then it waits for a session that succeeds ({@link SshReady}, #2585). The port is
     * published on the loopback, not on every address: a local process holding 127.0.0.1:P answers a connection meant
     * for *:P (#2651).
     */
    public static GenericContainer<?> container(String commandLine) {
        RecentLog log = new RecentLog();
        return new GenericContainer<>(PINNED)
            .withCommand(commandLine)
            .withExposedPorts(22)
            .withCreateContainerCmdModifier(cmd -> cmd.getHostConfig().withPortBindings(
                new PortBinding(Ports.Binding.bindIp("127.0.0.1"), ExposedPort.tcp(22))))
            .withLogConsumer(log)
            .waitingFor(new WaitAllStrategy(WaitAllStrategy.Mode.WITH_INDIVIDUAL_TIMEOUTS_ONLY)
                .withStrategy(Wait.forLogMessage(".*Server listening on 0\\.0\\.0\\.0.*", 1))
                .withStrategy(new SshReady(commandLine, log)));
    }

    /**
     * The container's output as it arrives, its last {@value #KEPT} characters: what a failure says of sshd's log,
     * read without asking Docker again, which may be what is slow.
     */
    static final class RecentLog implements Consumer<OutputFrame> {
        private final StringBuilder text = new StringBuilder();

        @Override
        public synchronized void accept(OutputFrame frame) {
            text.append(frame.getUtf8String());
            if (text.length() > KEPT) text.delete(0, text.length() - KEPT);
        }

        @Override
        public synchronized String toString() {
            return text.toString();
        }
    }

    /** The host key each container presented when {@link SshReady} saw it ready, by container id. */
    private static final Map<String, PublicKey> HOST_KEYS = new ConcurrentHashMap<>();

    /**
     * Ready when an SSH session succeeds: authenticated with the command line's first password, else up to the end of
     * the key exchange (a key-only user). A fresh container has closed its first session mid-authentication and timed
     * a connect out with sshd logging no connection, each green when run again (#2585): a failed attempt is "not ready
     * yet", until the strategy's startup timeout. It assumes a local Docker (the port is published on the loopback) and
     * a password written in clear on the command line, as every SFTP IT writes it.
     */
    private static final class SshReady extends AbstractWaitStrategy {
        private static final Duration PAUSE = Duration.ofSeconds(1);
        private static final int ATTEMPTS = 3;
        private final String user;
        private final String password;
        private final RecentLog log;

        SshReady(String commandLine, RecentLog log) {
            String[] first = commandLine.split(":", 3);
            this.user = first[0];
            this.password = first.length > 1 ? first[1] : "";
            this.log = log;
        }

        @Override
        protected void waitUntilReady() {
            String host = waitStrategyTarget.getHost();
            int port = waitStrategyTarget.getMappedPort(22);
            try {
                HOST_KEYS.put(waitStrategyTarget.getContainerId(), probed(startupTimeout, ATTEMPTS, PAUSE,
                    left -> SftpTestHelper.presentedKey(host, port, user, password, left)));
            } catch (ProbeFailed e) {
                // the probe's failure stays the cause; what is gathered beside it is bounded, in size and in time
                throw new IllegalStateException("the SFTP probe of " + host + ":" + port + " failed (" + e.getMessage()
                    + "); listening on it:\n" + listening(port) + "\nthe server's log, as received:\n" + log, e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while the SFTP container got ready", e);
            }
        }
    }

    /** The host key {@code sftp} presented when it got ready ({@link SshReady}): no second session for it. */
    public static PublicKey hostKey(GenericContainer<?> sftp) {
        PublicKey seen = HOST_KEYS.get(sftp.getContainerId());
        if (seen == null) throw new IllegalStateException("not a started container of SftpTestImage.container");
        return seen;
    }

    /** {@link #hostKey}'s fingerprint, the form a transport block pins. */
    public static String hostKeyFingerprint(GenericContainer<?> sftp) {
        return HostKeyFingerprint.of(hostKey(sftp));
    }

    /** How much of the container's log and of lsof's answer a failure carries: their last characters. */
    private static final int KEPT = 8_000;

    /**
     * Who listens on {@code port}, by lsof, when it can be run, within 5 s: what sshd's log cannot say when it saw
     * nothing.
     */
    private static String listening(int port) {
        try {
            Process lsof = new ProcessBuilder("lsof", "-nP", "-iTCP:" + port, "-sTCP:LISTEN").redirectErrorStream(true).start();
            if (!lsof.waitFor(5, TimeUnit.SECONDS)) {
                lsof.destroyForcibly();
                return "(lsof did not answer)";
            }
            String out = new String(lsof.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            return out.isBlank() ? "(nothing lsof can see)" : out.length() <= KEPT ? out : "…" + out.substring(out.length() - KEPT);
        } catch (IOException e) {
            return "(lsof could not be run: " + e.getMessage() + ")";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "(interrupted)";
        }
    }

    /** One attempt of a probe, given the time it has left before the deadline. */
    @FunctionalInterface
    interface Attempt<T> {
        T within(Duration left) throws Exception;
    }

    /**
     * {@code attempt}'s first answer before {@code deadline}, at most {@code attempts} of them, each given the time
     * left: none starts once the deadline has passed (a pause that overran it under load), and an answer that comes
     * after it is not taken. The pause after a failure doubles from {@code pause} up to eight times it: fewer failed
     * attempts, since sshd's per-source penalties count each one and every test connection comes from the same Docker
     * gateway. When none answered in time, a {@link ProbeFailed} that counts them, its cause the last failure. An
     * interrupt ends it; a socket timeout, an InterruptedIOException too, is one more failure.
     */
    static <T> T probed(Duration deadline, int attempts, Duration pause, Attempt<T> attempt)
            throws InterruptedException, ProbeFailed {
        long start = System.nanoTime();
        long end = start + deadline.toNanos();
        Duration wait = pause;
        Exception last = null;
        int made = 0;
        while (made < attempts) {
            long left = end - System.nanoTime();
            if (left <= 0) break;
            made++;
            try {
                T answer = attempt.within(Duration.ofNanos(left));
                if (System.nanoTime() - end <= 0) return answer;
                last = new TimeoutException("the attempt answered after the deadline");
                break;
            } catch (Exception e) {
                if (interrupted(e)) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedException("interrupted while probing: " + e);
                }
                last = e;
            }
            if (made >= attempts || System.nanoTime() + wait.toNanos() - end >= 0) break;
            Thread.sleep(wait);
            wait = wait.multipliedBy(2).compareTo(pause.multipliedBy(8)) > 0 ? pause.multipliedBy(8) : wait.multipliedBy(2);
        }
        throw new ProbeFailed(made + " attempts over " + Duration.ofNanos(System.nanoTime() - start).toSeconds() + " s", last);
    }

    private static boolean interrupted(Exception e) {
        return e instanceof InterruptedException
            || (e instanceof InterruptedIOException && !(e instanceof SocketTimeoutException))
            || Thread.currentThread().isInterrupted();
    }

    /** Every attempt of a probe failed until its deadline. */
    static final class ProbeFailed extends Exception {
        ProbeFailed(String message, Throwable last) {
            super(message, last);
        }
    }

    private SftpTestImage() {
    }
}
