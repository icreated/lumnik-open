package io.lumnik.hub.metric;

import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.process.MetricProcessFit;
import io.lumnik.hub.process.MetricProcessFit.Fits;
import io.lumnik.hub.process.ProcessManifestParser;
import io.lumnik.hub.process.ProcessManifestStore;
import io.lumnik.hub.process.MetricWatchEvaluator;
import io.lumnik.hub.process.ProcessManifestStore.Watching;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2333, spec « Acceptance »: off-season, a later build moves only the coverage it was cut at, so a Process watching
 * the class opens no new decision. Here in the metric package, where the series' coverage is stamped by a run.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class MetricSeasonWatchIT extends MetricOverTimeITSupport {

    static final String PROCESS = "season2333-enters-z";
    static final String SEASON = """
        materialize: true
        by: [article]
        measures:
          quantite: { sum: quantite, unit: u }
        over_time:
          xyz: { preset: xyz, of: quantite, period: { week: ordered_on }, horizon: 26, season: { from: 3, to: 8 } }""";

    @Inject ProcessManifestStore store;
    @Inject MetricProcessFit fit;
    @Inject MetricWatchEvaluator evaluator;

    @AfterEach
    void cleanProcess() {
        sql("DELETE FROM core.process_manifest WHERE name = '" + PROCESS + "'");   // cascades to its watch
        sql("DELETE FROM core.event_outbox WHERE source = 'process:" + PROCESS + "'");
    }

    @Test
    void aClassThatHoldsOffSeasonOpensNoDecision() {
        // 9 and 11 in turn over the 26 weeks of the season (Monday 03-02 to 08-24): X at the season's end and, off
        // season, in December. Without its season, December's series would be June–November, half of it zeros: Z
        List<String> rows = new ArrayList<>();
        LocalDate monday = LocalDate.parse("2026-03-02");
        for (int w = 0; w < 26; w++)
            rows.add("'P" + w + "', 'STEADY', '" + monday.plusWeeks(w).plusDays(2) + "', " + (w % 2 == 0 ? 9 : 11));
        rows(rows.toArray(String[]::new));
        applied(metric(SEASON));
        UUID writer = writer("c2248_season", TABLE);

        run(writer, null, "Completed", Instant.parse("2026-09-02T10:00:00Z"));
        build();
        UUID process = declared();
        assertThat(xyz()).isEqualTo("X");
        assertThat(decisions()).as("the baseline").isZero();

        run(writer, null, "Completed", Instant.parse("2026-12-02T10:00:00Z"));
        build();
        evaluator.evaluate(TENANT, process);
        assertThat(decisions()).as("the class held: nothing entered Z").isZero();
        assertThat(xyz()).isEqualTo("X");
    }

    @Test
    void theSameClassWithoutItsSeasonEntersZAndDecides() {
        // the twin of the test above, so its silence is the season's: without it, December's series is June–November,
        // 13 weeks of sales and 13 empty ones, a cv from 1, and the article enters Z
        List<String> rows = new ArrayList<>();
        LocalDate monday = LocalDate.parse("2026-03-02");
        for (int w = 0; w < 26; w++)
            rows.add("'P" + w + "', 'STEADY', '" + monday.plusWeeks(w).plusDays(2) + "', " + (w % 2 == 0 ? 9 : 11));
        rows(rows.toArray(String[]::new));
        applied(metric(SEASON.replace(", season: { from: 3, to: 8 }", "")));
        UUID writer = writer("c2248_season", TABLE);

        run(writer, null, "Completed", Instant.parse("2026-09-02T10:00:00Z"));
        build();
        UUID process = declared();
        assertThat(xyz()).isEqualTo("X");

        run(writer, null, "Completed", Instant.parse("2026-12-02T10:00:00Z"));
        build();
        evaluator.evaluate(TENANT, process);
        assertThat(decisions()).as("STEADY entered Z").isEqualTo(1);
        assertThat(xyz()).isEqualTo("Z");
    }

    /** A Process deciding when an article enters Z, declared and reset to its baseline as the apply door does. */
    UUID declared() {
        String yaml = """
            apiVersion: apps.lumnik.io/v1
            kind: Process
            metadata:
              name: %s
            spec:
              scope: desk
              on: { event: metric.published, metric: %s }
              when: [ "xyz=Z" ]
              emit: { type: decision.season2333, message: "{article}: {xyz}" }
            """.formatted(PROCESS, METRIC);
        store.upsert(TENANT, new ProcessManifestParser().parse(yaml), yaml, null);
        return Jdbc.transaction(adminDs, "MetricSeasonWatchIT.reset", c -> {
            UUID id = store.idOf(c, TENANT, PROCESS);
            Watching w = store.findWatching(c, TENANT, id).orElseThrow();
            evaluator.reset(c, TENANT, w, (Fits) fit.check(c, TENANT, w.process()), null);
            return id;
        });
    }

    /** STEADY's class in the published view. */
    String xyz() {
        return admin("SELECT coalesce(xyz, '-') FROM " + MetricCompiler.viewName(METRIC) + " WHERE article = 'STEADY'")
            .getFirst().getFirst();
    }

    long decisions() {
        return Long.parseLong(admin("SELECT count(*) FROM core.event_outbox WHERE source = 'process:" + PROCESS + "'")
            .getFirst().getFirst());
    }
}
