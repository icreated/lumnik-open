package io.lumnik.hub.security;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** #2732: refusals never fill the disk, and what is left out is counted. */
class RefusalLogTest {

    private static final Instant T0 = Instant.parse("2026-12-26T10:00:00Z");

    private final List<String> lines = new ArrayList<>();
    private final RefusalLog log = new RefusalLog(3, lines::add);

    @Test
    void past_its_lines_of_a_minute_a_kind_is_counted_and_said_at_its_next_line() {
        for (int i = 0; i < 10; i++) log.write("401", T0.plusSeconds(i), "anonymous " + i);
        assertThat(lines).containsExactly("anonymous 0", "anonymous 1", "anonymous 2");

        log.write("401", T0.plus(Duration.ofMinutes(5)), "later");

        assertThat(lines).endsWith("401: 7 more refusals since 2026-12-26T10:00:00Z were not written", "later");
    }

    /** A flood without a token does not hide the caller who has one and tries the doors. */
    @Test
    void a_flood_of_one_kind_leaves_the_other_its_lines() {
        for (int i = 0; i < 100; i++) log.write("401", T0, "anonymous");

        log.write("403", T0, "a role missing");

        assertThat(lines).endsWith("a role missing");
    }
}
