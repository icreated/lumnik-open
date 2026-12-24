package io.lumnik.hub.testsupport;

import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/**
 * Where a test's concurrent work runs (#2610): a platform thread of its own per task, as JDK 21 ran
 * {@code CompletableFuture.supplyAsync(task)}. JDK 25 runs that call on the common pool, one worker on a 2-vCPU host: a
 * task blocked there on a lock keeps the rival a race test starts next from ever running. {@code
 * scripts/check-async-executor.py} holds every async call to naming its executor.
 */
public final class TestThreads {

    /** One daemon platform thread per task: a task still blocked when its test ends keeps no JVM alive. */
    public static final Executor OWN =
        Executors.newThreadPerTaskExecutor(Thread.ofPlatform().daemon().name("test-own-", 0).factory());

    private TestThreads() {}
}
