package io.lumnik.hub.testsupport;

import io.lumnik.hub.entity.EntityViewCompiler.ConnectionWork;

import java.sql.Connection;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** A seam that stops its transaction once reached, until released; 30 seconds at most each way. */
public final class ConnectionGate implements ConnectionWork {
    private final CountDownLatch reached = new CountDownLatch(1);
    private final CountDownLatch released = new CountDownLatch(1);

    @Override
    public void run(Connection c) {
        reached.countDown();
        try {
            if (!released.await(30, TimeUnit.SECONDS)) throw new IllegalStateException("the gate was never released");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    public void awaitReached() throws InterruptedException {
        assertThat(reached.await(30, TimeUnit.SECONDS)).as("the seam was reached").isTrue();
    }

    public void release() {
        released.countDown();
    }
}
