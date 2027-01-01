package io.lumnik.hub.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.entity.resolution.ResolutionSecretWitness;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/** #2884: the health answers while the database does not: the keys are then neither right nor wrong. */
class StoredKeysTest {

    @Test
    void aCheckThatCannotRunIsSaidNeverThrown() throws SQLException {
        StoredKeys keys = new StoredKeys();
        keys.admin = mock(AgroalDataSource.class);
        when(keys.admin.getConnection()).thenThrow(new SQLException("Acquisition timeout while waiting for new connection"));
        assertThat(keys.wrong()).isEmpty();
        assertThat(keys.wrong()).as("asked again within the minute").isEmpty();
        verify(keys.admin, times(1)).getConnection();
    }

    /** Many callers at once, while no verdict stands: one check, whose answer the others take. */
    @Test
    void callersAtOnceShareOneCheck() throws Exception {
        AtomicInteger checks = new AtomicInteger();
        StoredKeys keys = new StoredKeys() {
            @Override List<Unread> unread() {
                checks.incrementAndGet();
                LockSupport.parkNanos(Duration.ofMillis(200).toNanos());
                return List.of(new Unread("LUMNIK_SECRET_MASTER_KEY", 1, List.of("ERP_PW (tenant 1)")));
            }
        };
        keys.resolution = mock(ResolutionSecretWitness.class);
        List<Thread> callers = IntStream.range(0, 8).mapToObj(i -> Thread.ofVirtual().unstarted(keys::wrong)).toList();
        callers.forEach(Thread::start);
        for (Thread caller : callers) caller.join();
        assertThat(checks).hasValue(1);
        assertThat(keys.wrong()).contains(List.of("LUMNIK_SECRET_MASTER_KEY"));
    }

    /** A check that is not over says neither that the keys are right nor that they are wrong, and holds no health. */
    @Test
    void whileTheValuesAreReadTheKeysAreUnknown() {
        CountDownLatch read = new CountDownLatch(1);
        StoredKeys keys = new StoredKeys() {
            @Override List<Unread> unread() {
                try {
                    read.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return List.of();
            }
        };
        keys.resolution = mock(ResolutionSecretWitness.class);
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
            assertThat(keys.wrong()).as("still reading").isEmpty();
            read.countDown();
            while (keys.wrong().isEmpty()) LockSupport.parkNanos(Duration.ofMillis(10).toNanos());
            assertThat(keys.wrong()).as("all read").contains(List.of());
        });
    }

    /** #2960 review: a secret stored with another key after the first answer, by another hub or a restore of its table. */
    @Test
    void aValueStoredWithAnotherKeyAfterAnOkIsSaidWithinTheMinute() {
        AtomicReference<List<StoredKeys.Unread>> stored = new AtomicReference<>(List.of());
        AtomicInteger checks = new AtomicInteger();
        StoredKeys keys = keys(() -> {
            checks.incrementAndGet();
            return stored.get();
        });
        assertThat(keys.wrong()).contains(List.of());
        stored.set(List.of(new StoredKeys.Unread("LUMNIK_SECRET_MASTER_KEY", 2, List.of("ERP_PW (tenant 1)"))));
        after(keys, Duration.ofSeconds(50));
        assertThat(keys.wrong()).as("not read again on every question").contains(List.of());
        assertThat(checks).hasValue(1);
        after(keys, Duration.ofSeconds(61));
        assertThat(keys.wrong()).contains(List.of("LUMNIK_SECRET_MASTER_KEY"));
        stored.set(List.of());
        after(keys, Duration.ofSeconds(130));
        assertThat(keys.wrong()).as("entered again").contains(List.of());
    }

    /** Many values take longer to read than a caller waits: the last answer serves a little longer, an old one does not. */
    @Test
    void whileTheValuesAreReadAgainOnlyARecentAnswerServes() {
        AtomicReference<CountDownLatch> read = new AtomicReference<>(new CountDownLatch(0));
        StoredKeys keys = keys(() -> {
            try {
                read.get().await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return List.of();
        });
        assertThat(keys.wrong()).contains(List.of());
        read.set(new CountDownLatch(1));
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
            after(keys, Duration.ofSeconds(61));
            assertThat(keys.wrong()).as("a minute old, read again meanwhile").contains(List.of());
            after(keys, Duration.ofHours(3));
            assertThat(keys.wrong()).as("three hours old").isEmpty();
            read.get().countDown();
            while (keys.wrong().isEmpty()) LockSupport.parkNanos(Duration.ofMillis(10).toNanos());
        });
    }

    private static StoredKeys keys(Supplier<List<StoredKeys.Unread>> stored) {
        StoredKeys keys = new StoredKeys() {
            @Override List<Unread> unread() {
                return stored.get();
            }
        };
        keys.resolution = mock(ResolutionSecretWitness.class);
        keys.clock = InstantSource.fixed(START);
        return keys;
    }

    private static final Instant START = Instant.parse("2026-12-31T10:00:00Z");

    private static void after(StoredKeys keys, Duration elapsed) {
        keys.clock = InstantSource.fixed(START.plus(elapsed));
    }
}
