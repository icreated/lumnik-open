package io.lumnik.hub.process.watch;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.scalar;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.testsupport.MetricBuilds;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.time.LocalDate;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #2304: the period anchors of the available generation, as a Process watching its metric reads them — each entry's
 * {@code <entry>_current_start}, from the first point of the one statement that streams the points, every point of a
 * generation being cut at one coverage. The points are written by hand, as the build writes them: a date is its ISO
 * text in {@code measures}.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class PublishedPointsIT {

    private static final String METRIC = "v127_anchors_it";
    private static final LocalDate OCTOBER = LocalDate.parse("2026-10-01");
    private static final LocalDate NOVEMBER = LocalDate.parse("2026-11-01");

    @Inject @DataSource("admin") AgroalDataSource adminDs;

    @BeforeEach
    void aMetric() {
        clean();
        execSql(adminDs, "INSERT INTO core.metric_manifest (name, yaml_text, entity, scope) VALUES ('" + METRIC
            + "', 'x', 'sales', 'desk')");
    }

    @AfterEach
    void clean() {
        execSql(adminDs, "DELETE FROM core.metric_manifest WHERE name = '" + METRIC + "'");   // cascades
    }

    /** The tenant's available generation: current, at version 1. */
    private long generation(long tenant) {
        return scalar(adminDs, "INSERT INTO core.metric_generation (tenant_id, metric, metric_id, "
            + "definition_version, request_seq, watermark, computed_at, points, current) VALUES (" + tenant + ", '"
            + METRIC + "', " + MetricBuilds.idOf(METRIC) + ", 1, 1, '{}', now(), 0, true) RETURNING id");
    }

    private void point(long tenant, long generation, String article, String measures) {
        execSql(adminDs, "INSERT INTO core.metric_point (generation_id, tenant_id, group_key, measures, disputed) "
            + "VALUES (" + generation + ", " + tenant + ", '{\"article\": \"" + article + "\"}', '" + measures
            + "', 0)");
    }

    /** {@code body} on what {@code tenant} reads, in one transaction, as the evaluator holds it. */
    private void open(long tenant, Consumer<PublishedPoints> body) {
        Jdbc.transaction(adminDs, "PublishedPointsIT.open", c -> {
            try (PublishedPoints points = PublishedPoints.open(c, tenant, METRIC, 1)) {
                body.accept(points);
            }
        });
    }

    @Test
    void eachEntryReadsItsAnchorFromOnePoint() {
        long g = generation(1);
        for (String article : List.of("A", "B"))
            point(1, g, article, "{\"mois_current_start\": \"2026-11-01\", \"mois_days\": 0, "
                + "\"trimestre_current_start\": \"2026-10-01\", \"trimestre_days\": 31}");
        open(1, points -> {
            assertThat(points.anchors(List.of("trimestre", "mois")))
                .containsExactly(entry("trimestre", OCTOBER), entry("mois", NOVEMBER));
            assertThat(points.anchors(List.of())).as("a Process that reads no period").isEmpty();
            // read beside the points, never in their place
            points.next();
            points.next();
            assertThat(points.hasNext()).isFalse();
        });
    }

    @Test
    void noPointNoAnchor() {
        generation(1);   // a generation without a group
        point(2, generation(2), "A", "{\"trimestre_current_start\": \"2026-10-01\"}");
        open(1, points -> assertThat(points.anchors(List.of("trimestre")))
            .as("unknown, never another tenant's").containsExactly(entry("trimestre", null)));
    }

    @Test
    void aNullBoundNoAnchor() {
        point(1, generation(1), "A", "{\"mois_current_start\": \"2026-11-01\", \"trimestre_current_start\": null}");
        open(1, points -> assertThat(points.anchors(List.of("trimestre", "mois"))).as("no coverage for trimestre")
            .containsExactly(entry("trimestre", null), entry("mois", NOVEMBER)));
    }

    /**
     * A publish that promotes another generation deletes this one, its points with it: the anchors are still those of
     * the points being evaluated. Read by another statement, they would be unknown here, and a new period compared as
     * the old one.
     */
    @Test
    void aPublishMeanwhileTakesNoAnchorAway() {
        long g = generation(1);
        point(1, g, "A", "{\"trimestre_current_start\": \"2026-10-01\"}");
        point(1, g, "B", "{\"trimestre_current_start\": \"2026-10-01\"}");
        open(1, points -> {
            execSql(adminDs, "DELETE FROM core.metric_generation WHERE id = " + g);   // on its own connection
            assertThat(scalar(adminDs, "SELECT count(*) FROM core.metric_point WHERE generation_id = " + g)).isZero();
            assertThat(points.anchors(List.of("trimestre"))).containsExactly(entry("trimestre", OCTOBER));
        });
    }
}
