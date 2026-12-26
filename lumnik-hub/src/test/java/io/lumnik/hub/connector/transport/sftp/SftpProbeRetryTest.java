package io.lumnik.hub.connector.transport.sftp;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.output.OutputFrame;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** #2585: the SFTP container's readiness takes a failed session as "not ready yet", within a deadline and 3 attempts. */
class SftpProbeRetryTest {

    @AfterEach
    void clearTheInterrupt() {
        Thread.interrupted();
    }

    @Test
    void aProbeThatFailsThenAnswersIsReady() throws Exception {
        AtomicInteger calls = new AtomicInteger();

        String got = SftpTestImage.probed(Duration.ofSeconds(5), 3, Duration.ofMillis(1), left -> {
            if (calls.incrementAndGet() < 3) throw new IOException("Session is being closed");
            return "SHA256:x";
        });

        assertThat(got).isEqualTo("SHA256:x");
        assertThat(calls).hasValue(3);
    }

    @Test
    void aProbeThatNeverAnswersStopsAtItsAttempts() {
        AtomicInteger calls = new AtomicInteger();

        assertThatThrownBy(() -> SftpTestImage.probed(Duration.ofSeconds(5), 3, Duration.ofMillis(1), left -> {
            calls.incrementAndGet();
            throw new IOException("Failed to get operation result within specified timeout");
        }))
            .isInstanceOf(SftpTestImage.ProbeFailed.class)
            .hasMessageStartingWith("3 attempts")
            .hasCauseInstanceOf(IOException.class);
        assertThat(calls).hasValue(3);
    }

    /** Each attempt is given the time left: a later one that uses it all ends the probe at the deadline, not past it. */
    @Test
    void eachAttemptIsGivenTheTimeLeftSoNoneOutlivesTheDeadline() {
        List<Duration> given = new ArrayList<>();

        assertThatThrownBy(() -> SftpTestImage.probed(Duration.ofMillis(300), 3, Duration.ofMillis(10), left -> {
            given.add(left);
            if (given.size() == 2) Thread.sleep(left);
            throw new SocketTimeoutException("connect timed out");
        }))
            .isInstanceOf(SftpTestImage.ProbeFailed.class)
            .hasMessageStartingWith("2 attempts");
        assertThat(given).hasSize(2);
        assertThat(given.get(1)).as("the second attempt starts after a 10 ms pause").isLessThanOrEqualTo(Duration.ofMillis(290));
    }

    /** An answer that comes after the deadline is not taken: the container was not ready in time. */
    @Test
    void anAnswerAfterTheDeadlineIsNotTaken() {
        assertThatThrownBy(() -> SftpTestImage.probed(Duration.ofMillis(100), 3, Duration.ofMillis(10), left -> {
            Thread.sleep(left.plusMillis(20));
            return "SHA256:x";
        }))
            .isInstanceOf(SftpTestImage.ProbeFailed.class)
            .hasMessageStartingWith("1 attempts")
            .hasCauseInstanceOf(TimeoutException.class);
    }

    /** No attempt starts once the deadline has passed, as after a pause that overran it: none is given no time. */
    @Test
    void noAttemptStartsOnceTheDeadlineHasPassed() {
        AtomicInteger calls = new AtomicInteger();

        assertThatThrownBy(() -> SftpTestImage.probed(Duration.ZERO, 3, Duration.ofMillis(1), left -> {
            calls.incrementAndGet();
            return "SHA256:x";
        }))
            .isInstanceOf(SftpTestImage.ProbeFailed.class)
            .hasMessageStartingWith("0 attempts");
        assertThat(calls).hasValue(0);
    }

    /** A failure says the container's log as received, its last characters, without asking Docker again. */
    @Test
    void theLogAsReceivedKeepsItsLastCharacters() {
        var log = new SftpTestImage.RecentLog();

        log.accept(new OutputFrame(OutputFrame.OutputType.STDOUT, "x".repeat(10_000).getBytes(StandardCharsets.UTF_8)));
        log.accept(new OutputFrame(OutputFrame.OutputType.STDERR, "Server listening on 0.0.0.0\n".getBytes(StandardCharsets.UTF_8)));

        assertThat(log.toString()).hasSize(8_000).endsWith("Server listening on 0.0.0.0\n");
    }

    /** A socket timeout is an InterruptedIOException, and only one more failure: the next attempt may answer. */
    @Test
    void aSocketTimeoutIsAFailureNotAnInterrupt() throws Exception {
        AtomicInteger calls = new AtomicInteger();

        String got = SftpTestImage.probed(Duration.ofSeconds(5), 3, Duration.ofMillis(1), left -> {
            if (calls.incrementAndGet() == 1) throw new SocketTimeoutException("connect timed out");
            return "SHA256:x";
        });

        assertThat(got).isEqualTo("SHA256:x");
        assertThat(calls).hasValue(2);
    }

    @Test
    void anInterruptEndsTheProbe() {
        AtomicInteger calls = new AtomicInteger();

        assertThatThrownBy(() -> SftpTestImage.probed(Duration.ofSeconds(5), 3, Duration.ofMillis(1), left -> {
            calls.incrementAndGet();
            throw new InterruptedException();
        })).isInstanceOf(InterruptedException.class);
        assertThat(calls).hasValue(1);
        assertThat(Thread.currentThread().isInterrupted()).as("the interrupt is kept").isTrue();
    }
}
