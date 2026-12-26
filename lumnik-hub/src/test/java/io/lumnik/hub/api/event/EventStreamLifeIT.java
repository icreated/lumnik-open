package io.lumnik.hub.api.event;

import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.auth.NoBypassOidcProfile;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2736: an open stream is one long request, judged once: it ends with its token, so an archived integrator does not go on
 * reading. The next one is judged again, and carries on where the last ended.
 */
@QuarkusTest
@TestProfile(NoBypassOidcProfile.class)
class EventStreamLifeIT {

    @TestHTTPResource("/api/platform/events/stream")
    URL streamUrl;

    @Inject
    @DataSource("admin")
    AgroalDataSource adminDs;

    @AfterEach
    void clean() {
        execSql(adminDs, "DELETE FROM core.event_outbox WHERE event_type LIKE '%2736.%'");
    }

    private void event(long tenant, String type) {
        execSql(adminDs, "INSERT INTO core.event_outbox (tenant_id, event_type, source, payload, occurred_at) VALUES ("
            + tenant + ", 'life2736." + type + "', 'system', '{}', now())");
    }

    /** The lines of one stream, read to its end, by a token that lives {@code life}. */
    private List<String> stream(Duration life, String lastEventId) throws Exception {
        String token = NoBypassOidcProfile.token(Set.of("lm_integrator"), null, 1L, life);
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(streamUrl + "?topic=life2736.*"))
            .timeout(Duration.ofSeconds(20)).header("Authorization", "Bearer " + token);
        if (lastEventId != null) request.header("Last-Event-ID", lastEventId);
        HttpResponse<String> response = HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        return response.body().lines().toList();
    }

    private static String lastId(List<String> lines) {
        return lines.stream().filter(l -> l.startsWith("id:")).reduce((_, last) -> last).orElseThrow().substring(3).strip();
    }

    @Test
    void the_stream_ends_with_its_token() throws Exception {
        Instant start = Instant.now();

        stream(Duration.ofSeconds(4), null);

        assertThat(Duration.between(start, Instant.now())).isBetween(Duration.ofSeconds(2), Duration.ofSeconds(8));
    }

    /** An event of the gap is not lost, even when the first stream showed none. */
    @Test
    void the_next_stream_carries_on_where_the_last_ended() throws Exception {
        String at = lastId(stream(Duration.ofSeconds(3), null));
        event(1, "gap");
        event(2, "other-tenant");

        List<String> second = stream(Duration.ofSeconds(4), at);
        assertThat(second).anyMatch(l -> l.contains("life2736.gap")).noneMatch(l -> l.contains("other-tenant"));

        assertThat(stream(Duration.ofSeconds(4), lastId(second))).as("shown once").noneMatch(l -> l.contains("life2736.gap"));
    }

    /** Events the topic leaves out move the position too: the next stream does not read them all again. */
    @Test
    void the_position_moves_past_the_events_the_topic_leaves_out() throws Exception {
        String from = lastId(stream(Duration.ofSeconds(3), null));
        execSql(adminDs, "INSERT INTO core.event_outbox (tenant_id, event_type, source, payload, occurred_at) VALUES "
            + "(1, 'left2736.out', 'system', '{}', now())");

        List<String> lines = stream(Duration.ofSeconds(4), from);

        assertThat(lines).noneMatch(l -> l.startsWith("data:"));
        assertThat(lastId(lines)).isNotEqualTo(from);
    }

    /** #2769 review: no line passes what `lm` reads, a payload that would is said by its size, and the next event comes. */
    @Test
    void a_payload_past_the_limit_is_left_out_and_the_event_after_it_arrives() throws Exception {
        String from = lastId(stream(Duration.ofSeconds(3), null));
        for (String text : List.of("repeat('x', 3000000)", "repeat('\"', " + (EventStreamResource.PAYLOAD / 2 - 100) + ")"))
            execSql(adminDs, "INSERT INTO core.event_outbox (tenant_id, event_type, source, payload, occurred_at) VALUES "
                + "(1, 'life2736.big', 'system', jsonb_build_object('t', " + text + "), now())");
        event(1, "after");

        List<String> data = stream(Duration.ofSeconds(5), from).stream().filter(l -> l.startsWith("data:")).toList();

        assertThat(data).hasSize(3).allSatisfy(l ->
            assertThat(l.getBytes(StandardCharsets.UTF_8).length).isLessThan(1024 * 1024));
        assertThat(data.get(0)).contains("\"payload\":\"{}\"").contains("\"payloadOmitted\":3000009");
        assertThat(data.get(1)).as("every quote escaped twice, and within it").doesNotContain("payloadOmitted")
            .hasSizeGreaterThan(900_000);
        assertThat(data.get(2)).contains("life2736.after").doesNotContain("payloadOmitted");
    }

    /** The last is one another cluster gave, whose dump was restored here: nothing would ever come after it. */
    @Test
    void a_position_that_is_none_starts_from_now() throws Exception {
        event(1, "before");
        Thread.sleep(1_100);

        for (String none : List.of("x", "1", "-1-2", "99999999999999999999-1", " ", "900000000000000000-1"))
            assertThat(stream(Duration.ofSeconds(3), none)).as(none).noneMatch(l -> l.contains("life2736.before"));
    }
}
