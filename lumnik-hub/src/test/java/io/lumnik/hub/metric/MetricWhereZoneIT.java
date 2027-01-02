package io.lumnik.hub.metric;

import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.sql.TemporalText;
import io.lumnik.hub.testsupport.TenantReads;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2711: a date with no offset in a metric's {@code where}, or a measure's, is read in the entity's zone, as the month
 * it is grouped by is. A filter on August cut at midnight UTC and the month at midnight in Paris: August was 100 or 200.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class MetricWhereZoneIT extends MetricOverTimeITSupport {

    private int line;

    /** One sale of 100 at {@code instant}. */
    private void sale(String instant) {
        sql("INSERT INTO connector." + TABLE + " (tenant_id, line_no, article, ordered_on, ordered_at, quantite) VALUES ("
            + TENANT + ", 'Z" + (++line) + "', 'A', '" + instant.substring(0, 10) + "', '" + instant + "', 100)");
    }

    private void zone(String declared) {
        entity(SALES.replace("zone: Europe/Paris\n", declared));
    }

    /** The groups of a metric by month under {@code where}, each {@code month=sum}. */
    private String months(String... where) {
        applied(metric("""
            by: [{ month: ordered_at }]
            where: [%s]
            measures:
              total: { sum: quantite, unit: u }""".formatted(String.join(", ", where))));
        return groups("to_char(month, 'YYYY-MM') || '=' || total");
    }

    /** Read in a UTC session, as every reader of a metric does. */
    private String groups(String expression) {
        return Jdbc.transaction(adminDs, "MetricWhereZoneIT.groups", (Jdbc.TxFunction<String>) c -> {
            TemporalText.utcSession(c);
            TenantReads.name(c, 1);
            return Jdbc.queryOne(c, "groups", "SELECT coalesce(string_agg(x, ' ' ORDER BY x), '') FROM (SELECT " + expression
                + " AS x FROM " + MetricCompiler.viewName(METRIC) + ") g", _ -> {}, rs -> rs.getString(1)).orElseThrow();
        });
    }

    private String rules() {
        return admin("SELECT citation->>'rules' FROM core.metric_definition WHERE name = '" + METRIC + "' ORDER BY version DESC")
            .getFirst().getFirst();
    }

    @Test
    void aMonthOfTheFilterIsTheMonthOfTheGroup() {
        sale("2026-08-01T00:30:00+02:00");
        sale("2026-08-15T12:00:00+02:00");
        sale("2026-09-01T00:30:00+02:00");

        assertThat(months("ordered_at>=2026-08-01", "ordered_at<2026-09-01")).isEqualTo("2026-08=200");
        assertThat(rules()).as("what a watch compares two versions by").isEqualTo("[\"where-in-zone:Europe/Paris\"]");
    }

    /** 29 March 2026 has 23 hours in Paris, 25 October 25: each month starts at its own midnight. */
    @Test
    void bothClockChangesKeepTheMonthWhole() {
        sale("2026-03-01T00:00:00+01:00");
        sale("2026-03-31T23:59:59+02:00");
        sale("2026-04-01T00:00:00+02:00");
        sale("2026-10-01T00:00:00+02:00");
        sale("2026-10-31T23:59:59+01:00");
        sale("2026-11-01T00:00:00+01:00");

        assertThat(months("ordered_at>=2026-03-01", "ordered_at<2026-04-01")).isEqualTo("2026-03=200");
        assertThat(months("ordered_at>=2026-10-01", "ordered_at<2026-11-01")).isEqualTo("2026-10=200");
    }

    @Test
    void aZoneWestOfUtc() {
        zone("zone: America/New_York\n");
        sale("2026-07-31T23:30:00-04:00");
        sale("2026-08-01T00:00:00-04:00");
        sale("2026-08-31T23:30:00-04:00");

        assertThat(months("ordered_at>=2026-08-01", "ordered_at<2026-09-01")).isEqualTo("2026-08=200");
    }

    /** Midnight comes twice in Havana on 1 November 2026: the day starts at the first. */
    @Test
    void aDayWhoseMidnightComesTwiceStartsAtTheFirst() {
        zone("zone: America/Havana\n");
        sale("2026-11-01T00:30:00-04:00");
        sale("2026-11-01T00:30:00-05:00");
        sale("2026-10-31T23:30:00-04:00");

        assertThat(months("ordered_at>=2026-11-01")).isEqualTo("2026-11=200");
    }

    @Test
    void aTimeWithNoOffsetIsTheZonesAndOneWithAnOffsetItsOwn() {
        sale("2026-08-01T10:30:00+02:00");
        sale("2026-08-01T11:30:00+02:00");

        assertThat(months("ordered_at>=2026-08-01T11:00:00")).isEqualTo("2026-08=100");
        assertThat(months("ordered_at>=2026-08-01T10:00:00Z")).as("12:00 in Paris").isEmpty();
        assertThat(rules()).isNull();
        assertThat(months("ordered_at>=2026-08-01T11:00:00+02:00")).isEqualTo("2026-08=100");
        assertThat(months("ordered_at=2026-08-01T10:30:00")).isEqualTo("2026-08=100");
    }

    @Test
    void aDateColumnAndAnEntityWithoutAZoneReadAsBefore() {
        sale("2026-08-01T00:30:00+02:00");
        sale("2026-08-01T12:00:00+02:00");
        assertThat(months("ordered_on>=2026-08-01", "ordered_on<=2026-08-01")).isEqualTo("2026-08=200");
        assertThat(rules()).isNull();

        zone("");
        assertThat(months("ordered_at>=2026-08-01")).as("midnight UTC").isEqualTo("2026-08=100");
        assertThat(rules()).isNull();
    }

    /** A measure's own filter, and the same over a window. */
    @Test
    void aMeasuresOwnFilterReadsTheSameWay() {
        sale("2026-08-01T00:30:00+02:00");
        sale("2026-08-15T12:00:00+02:00");
        sale("2026-09-01T00:30:00+02:00");
        applied(metric("""
            by: [article]
            measures:
              aout: { sum: quantite, unit: u, where: ["ordered_at>=2026-08-01", "ordered_at<2026-09-01"] }"""));

        assertThat(groups("article || '=' || aout")).isEqualTo("A=200");
        assertThat(rules()).isEqualTo("[\"where-in-zone:Europe/Paris\"]");
    }

    /** A date meant as no bound: its midnight elsewhere is out of the years a date is written in, so it stays UTC's. */
    @Test
    void aDateAtTheEdgeOfTheCalendarStillCompiles() {
        zone("zone: America/New_York\n");
        sale("2026-08-15T12:00:00Z");
        assertThat(months("ordered_at<9999-12-31", "ordered_at>0001-01-01")).isEqualTo("2026-08=100");
        zone("zone: Europe/Paris\n");
        assertThat(months("ordered_at<=9999-12-31", "ordered_at>=0001-01-01", "ordered_at>1900-01-01"))
            .isEqualTo("2026-08=100");
    }
}
