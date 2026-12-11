package io.lumnik.hub.process;

import com.fasterxml.jackson.databind.JsonNode;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.process.MetricProcessFit.Fits;
import io.lumnik.hub.process.MetricWatchFixture.Decision;
import io.lumnik.hub.process.ProcessManifestStore.Watching;
import io.lumnik.hub.process.watch.WatchTransition.Action;
import io.lumnik.hub.process.watch.WatchTransition.Row;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static io.lumnik.hub.process.MetricWatchFixture.PROCESS;
import static io.lumnik.hub.process.MetricWatchFixture.TABLE;
import static io.lumnik.hub.process.MetricWatchFixture.metric;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.is;

/**
 * #2301 PR 2: a table of bands on a Process watching a real materialised metric ({@link MetricWatchFixture}): each
 * group's rise decides once, as the band it reaches; a descent decides under {@code descent: decide} only, with the
 * band left and, into no band, each band's membership. The metric's group is {@code code}, its figures {@code ca}
 * and {@code taux_marge}. RlsEnforcedProfile, an existing profile: the build runs as the hub's.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class MetricBandProcessIT {

    static final String NAME = PROCESS + "-bands";

    @Inject MetricWatchFixture f;
    @Inject ProcessManifestStore store;
    @Inject MetricProcessFit fit;
    @Inject MetricWatchEvaluator evaluator;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    @BeforeEach
    void aMetricOfTwoFigures() throws Exception {
        f.setUp();
        f.applyMetric(metric("ca: { sum: stock, unit: EUR }\n    taux_marge: { avg: qty, unit: \"%\" }"));
    }

    @AfterEach
    void clean() {
        f.clean();
    }

    /** Two bands, highest first, and the default; {@code descent} as given. */
    static String table(String descent, String palier2, String palier2Message, String none) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Process
            metadata:
              name: %s
            spec:
              scope: supply
              on: { event: metric.published, metric: watch2212 }
              bands:
                - name: %s
                  when: [ "ca>=1000", "taux_marge>=30" ]
                  message: "%s"
                - name: palier-1
                  when: [ "ca>=500" ]
                  message: "{code} au palier 1"
              default: { name: %s, message: "{code} sort des paliers" }
              descent: %s
              emit: { type: decision.bands }
            """.formatted(NAME, palier2, palier2Message, none, descent);
    }

    static String table(String descent) {
        return table(descent, "palier-2", "{code} au palier 2, CA {ca}", "hors-palier");
    }

    /** The door's baseline: the Process declared (or declared again) as {@code yaml}, then reset. */
    boolean apply(String yaml) {
        store.upsert(1, new ProcessManifestParser().parse(yaml), yaml, null);
        UUID id = f.id(1, NAME);
        return Jdbc.transaction(adminDs, "MetricBandProcessIT.apply", c -> {
            Watching w = store.findWatching(c, 1, id).orElseThrow();
            return evaluator.reset(c, 1, w, (Fits) fit.check(c, 1, w.process()), null);
        });
    }

    /** The tenant's rows replaced by {@code code=ca/marge} triples, then one generation. */
    long publish(String... groups) {
        f.sql("DELETE FROM connector." + TABLE + " WHERE tenant_id = 1");
        for (String group : groups) {
            String[] kv = group.split("[=/]");
            f.sql("INSERT INTO connector." + TABLE + " (tenant_id, code, stock, qty) VALUES (1, '" + kv[0] + "', "
                + kv[1] + ", " + kv[2] + ")");
        }
        return f.build(1);
    }

    Action evaluate() {
        return f.evaluate(1, NAME);
    }

    JsonNode band(Decision d) {
        return d.payload().path("band");
    }

    @Test
    void aGroupRisingTwoBandsDecidesOnceAsTheHigher() {
        long g1 = publish("A=100/10", "B=100/10");
        assertThat(apply(table("silent"))).isTrue();
        assertThat(f.decisions(1, NAME)).as("the baseline").isEmpty();

        long g2 = publish("A=2000/40", "B=100/10");
        assertThat(evaluate()).isEqualTo(Action.COMPARE);
        assertThat(f.decisions(1, NAME)).singleElement().satisfies(d -> {
            assertThat(d.dedupKey()).contains(":metric-gen:" + g2 + ":");
            assertThat(d.payload().path("message").asText()).isEqualTo("A au palier 2, CA 2000");
            JsonNode band = band(d);
            assertThat(band.path("name").asText()).isEqualTo("palier-2");
            assertThat(band.path("from").asText()).isEqualTo("hors-palier");
            assertThat(band.path("move").asText()).isEqualTo("rise");
            assertThat(band.path("lines").findValuesAsText("line")).containsExactly("ca>=1000", "taux_marge>=30");
            assertThat(band.path("lines").findValuesAsText("holds")).containsExactly("true", "true");
            assertThat(band.has("left")).isFalse();
            JsonNode ev = d.payload().path("evidence");
            assertThat(ev.path("condition").toString()).isEqualTo("[\"ca>=1000\",\"taux_marge>=30\"]");
            assertThat(ev.path("values").findValuesAsText("column")).containsExactly("ca", "taux_marge");
            assertThat(ev.has("margin")).as("two lines: no margin").isFalse();
            assertThat(ev.path("entered_since").path("last_outside_generation").asLong()).isEqualTo(g1);
        });
        assertThat(f.rows(1, NAME).values()).singleElement()
            .isEqualTo(new Row(Row.State.INSIDE, g1, "palier-2"));

        publish("A=2000/40", "B=100/10");
        evaluate();
        assertThat(f.decisions(1, NAME)).as("still in palier-2: once").hasSize(1);
    }

    @Test
    void aSilentDescentThenARiseDecidesAgain() {
        publish("A=2000/40");
        apply(table("silent"));
        publish("A=600/10");
        evaluate();
        assertThat(f.decisions(1, NAME)).as("a silent descent").isEmpty();
        assertThat(f.rows(1, NAME).values()).singleElement().extracting(Row::band).isEqualTo("palier-1");

        publish("A=2000/40");
        evaluate();
        assertThat(f.decisions(1, NAME)).singleElement().satisfies(d -> {
            assertThat(band(d).path("name").asText()).isEqualTo("palier-2");
            assertThat(band(d).path("from").asText()).isEqualTo("palier-1");
            assertThat(band(d).path("move").asText()).isEqualTo("rise");
            JsonNode ev = d.payload().path("evidence");
            assertThat(ev.has("entered_since")).as("a move between bands keeps no generation").isFalse();
            assertThat(ev.path("condition").toString()).isEqualTo("[\"ca>=1000\",\"taux_marge>=30\"]");
        });
    }

    @Test
    void aDecidedDescentIntoNoBandCarriesMembership() {
        publish("A=2000/40");
        apply(table("decide"));
        publish("A=100/40");
        evaluate();
        assertThat(f.decisions(1, NAME)).singleElement().satisfies(d -> {
            assertThat(d.payload().path("message").asText()).isEqualTo("A sort des paliers");
            JsonNode band = band(d);
            assertThat(band.path("name").asText()).isEqualTo("hors-palier");
            assertThat(band.path("from").asText()).isEqualTo("palier-2");
            assertThat(band.path("move").asText()).isEqualTo("descent");
            assertThat(band.path("lines").isArray() && band.path("lines").isEmpty()).isTrue();
            assertThat(band.path("left").findValuesAsText("line")).containsExactly("ca>=1000", "taux_marge>=30");
            assertThat(band.path("left").findValuesAsText("holds")).containsExactly("false", "true");
            assertThat(band.path("membership").toString()).isEqualTo("[{\"band\":\"palier-2\",\"state\":\"OUTSIDE\"},"
                + "{\"band\":\"palier-1\",\"state\":\"OUTSIDE\"}]");
            JsonNode ev = d.payload().path("evidence");
            assertThat(ev.has("condition")).isFalse();
            assertThat(ev.has("margin")).isFalse();
            assertThat(ev.has("entered_since")).isFalse();
            assertThat(ev.path("values").findValuesAsText("column")).containsExactly("ca", "taux_marge");
        });
        assertThat(f.rows(1, NAME)).as("no band: no row").isEmpty();
    }

    @Test
    void aDecidedDescentIntoABandCarriesLeftAndReached() {
        publish("A=2000/40");
        apply(table("decide"));
        publish("A=1200/10");
        evaluate();
        assertThat(f.decisions(1, NAME)).singleElement().satisfies(d -> {
            assertThat(d.payload().path("message").asText()).isEqualTo("A au palier 1");
            JsonNode band = band(d);
            assertThat(band.path("name").asText()).isEqualTo("palier-1");
            assertThat(band.path("from").asText()).isEqualTo("palier-2");
            assertThat(band.path("move").asText()).isEqualTo("descent");
            assertThat(band.path("lines").findValuesAsText("line")).containsExactly("ca>=500");
            assertThat(band.path("left").findValuesAsText("holds")).containsExactly("true", "false");
            assertThat(band.has("membership")).isFalse();
            assertThat(d.payload().path("evidence").path("values").findValuesAsText("column"))
                .containsExactly("ca", "taux_marge");
        });
        assertThat(f.rows(1, NAME).values()).singleElement().extracting(Row::band).isEqualTo("palier-1");
    }

    @Test
    void aRenamedDefaultIsASilentBaseline() {
        publish("A=100/10");
        apply(table("silent"));
        publish("A=100/10");
        assertThat(apply(table("silent", "palier-2", "{code} au palier 2, CA {ca}", "sans-palier"))).isTrue();
        assertThat(f.watch(1, NAME).baselineCause()).isEqualTo("the bands changed");
        assertThat(f.decisions(1, NAME)).isEmpty();

        publish("A=2000/40");
        evaluate();
        assertThat(f.decisions(1, NAME)).singleElement()
            .satisfies(d -> assertThat(band(d).path("from").asText()).isEqualTo("sans-palier"));
    }

    /** Review Focus 4: words are not a band's identity: the watch is kept, and the next decision speaks them. */
    @Test
    void aMessageOnlyReapplyKeepsTheWatch() {
        long g1 = publish("A=100/10");
        apply(table("silent"));
        assertThat(apply(table("silent", "palier-2", "{code} monte au palier 2", "hors-palier"))).isFalse();
        assertThat(f.watch(1, NAME).baselineGeneration()).isEqualTo(g1);

        publish("A=2000/40");
        evaluate();
        assertThat(f.decisions(1, NAME)).singleElement()
            .satisfies(d -> assertThat(d.payload().path("message").asText()).isEqualTo("A monte au palier 2"));
    }

    /** Review Focus 4: a renamed band is another state: a silent baseline, its groups adopting it. */
    @Test
    void aRenamedBandIsASilentBaseline() {
        publish("A=2000/40");
        apply(table("silent"));
        publish("A=2000/40");
        assertThat(apply(table("silent", "palier-haut", "{code} au palier haut", "hors-palier"))).isTrue();
        assertThat(f.watch(1, NAME).baselineCause()).isEqualTo("the bands changed");
        assertThat(f.decisions(1, NAME)).isEmpty();
        assertThat(f.rows(1, NAME).values()).singleElement().extracting(Row::band).isEqualTo("palier-haut");
    }

    @Test
    void theInboxReturnsTheBand() {
        publish("A=100/10");
        apply(table("silent"));
        publish("A=2000/40");
        evaluate();
        long id = f.scalar("SELECT id FROM core.event_outbox WHERE tenant_id = 1 AND source = 'process:" + NAME + "'");
        given().headers(TestIdentity.tenantAndUser(1)).when().get("/api/inbox/" + id)
            .then().statusCode(200)
            .body("band.name", is("palier-2"))
            .body("band.from", is("hors-palier"))
            .body("band.move", is("rise"))
            .body("band.lines[0].line", is("ca>=1000"));
    }
}
