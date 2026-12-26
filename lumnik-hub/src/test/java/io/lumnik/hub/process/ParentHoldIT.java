package io.lumnik.hub.process;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.ask.SchemaCardStore;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.RegisteredTables;
import io.lumnik.hub.testsupport.TestTables;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;

/**
 * #2425: one fault, one obligation. Site S2's gateway stops: every detector of the site falls silent at once. The site
 * decides; its zones, whose Process is held by the site's, stay silent while the site is dark. Once it is heard again, a
 * zone still not attested decides at its next pass; one that came back does not. A zone of another site is not held.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class ParentHoldIT {

    private static final String SITE = """
        kind: Entity
        name: PhSite
        match: [site]
        scopes: [ph]
        sources:
          - table: t_ph_sites
            map: { site: site, newest_heartbeat: newest_heartbeat, dark_minutes: dark_minutes }
        """;

    private static final String ZONE = """
        kind: Entity
        name: PhZone
        match: [zone]
        scopes: [ph]
        sources:
          - table: t_ph_zones
            map: { zone: zone, site: site, oldest_heartbeat: oldest_heartbeat, heartbeat_minutes: heartbeat_minutes,
                   detectors_heard: detectors_heard }
        """;

    private static final String SITE_DARK = """
        apiVersion: apps.lumnik.io/v1
        kind: Process
        metadata: { name: ph-site-dark }
        spec:
          scope: ph
          on: { event: data.row.changed, table: connector.v_phsite }
          when: [ "newest_heartbeat<now-{dark_minutes}m" ]
          emit: { type: decision.ph-site-dark, key: site, message: "Site {site}: no detector heard" }
        """;

    private static final String ZONE_NOT_ATTESTED = """
        apiVersion: apps.lumnik.io/v1
        kind: Process
        metadata: { name: ph-zone }
        spec:
          scope: ph
          on: { event: data.row.changed, table: connector.v_phzone }
          held_by: { process: ph-site-dark, key: site }
          when: [ "oldest_heartbeat<now-{heartbeat_minutes}m" ]
          emit: { type: decision.ph-zone, key: zone, message: "Zone {zone}: coverage not attested" }
        """;

    /** A zone none of whose detectors is heard: its lines read no clock. */
    private static final String COUNT = ZONE_NOT_ATTESTED.replace("ph-zone", "ph-zone-count")
        .replace("[ \"oldest_heartbeat<now-{heartbeat_minutes}m\" ]", "[ \"detectors_heard<1\" ]");

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject SchemaCardStore cards;
    @Inject RowBaseline baseline;
    @Inject ProcessClockSweep sweep;

    private Instant now = Instant.parse("2026-12-12T06:00:00Z");

    private void exec(String sql) {
        execSql(adminDs, sql);
    }

    @BeforeEach
    void seed() {
        QuarkusMock.installMockForType(new ProcessClock() {
            @Override
            public Instant now() {
                return now;
            }
        }, ProcessClock.class);
        clean();
        table("t_ph_sites", "site text, newest_heartbeat timestamptz, dark_minutes numeric");
        table("t_ph_zones", "zone text, site text, oldest_heartbeat timestamptz, heartbeat_minutes numeric, "
            + "detectors_heard numeric DEFAULT 3");
        exec("INSERT INTO connector.t_ph_sites (tenant_id, _row_hash, site, newest_heartbeat, dark_minutes) VALUES "
            + "(1, 's1', 'S1', '2026-12-12T05:58:00Z', 600), (1, 's2', 'S2', '2026-12-12T05:55:00Z', 60)");
        exec("INSERT INTO connector.t_ph_zones (tenant_id, _row_hash, zone, site, oldest_heartbeat, heartbeat_minutes) "
            + "VALUES (1, 'z11', 'Z-11', 'S1', '2026-12-12T05:50:00Z', 60), "
            + "(1, 'z21', 'Z-21', 'S2', '2026-12-12T05:55:00Z', 60), (1, 'z22', 'Z-22', 'S2', '2026-12-12T05:55:00Z', 60)");
        apply(SITE);
        apply(ZONE);
        cards.save(1L, "registry", new SchemaCard("ph", List.of(
            new SchemaCard.Table("connector.v_phsite", "PhSite", List.of(new SchemaCard.Column("site", "text", "site"),
                new SchemaCard.Column("newest_heartbeat", "timestamptz", "n"),
                new SchemaCard.Column("dark_minutes", "numeric", "d"))),
            new SchemaCard.Table("connector.v_phzone", "PhZone", List.of(new SchemaCard.Column("zone", "text", "zone"),
                new SchemaCard.Column("site", "text", "site"), new SchemaCard.Column("oldest_heartbeat", "timestamptz", "o"),
                new SchemaCard.Column("heartbeat_minutes", "numeric", "h"),
                new SchemaCard.Column("detectors_heard", "numeric", "n"))))));
        cards.save(1L, "registry", new SchemaCard("other", List.of(
            new SchemaCard.Table("connector.v_phsite", "PhSite", List.of(new SchemaCard.Column("site", "text", "site"),
                new SchemaCard.Column("newest_heartbeat", "timestamptz", "n"),
                new SchemaCard.Column("dark_minutes", "numeric", "d"))))));
    }

    @AfterEach
    void clean() {
        exec("DELETE FROM core.process_manifest WHERE name LIKE 'ph-%'");
        exec("DELETE FROM core.event_outbox WHERE event_type LIKE 'decision.ph-%'");
        exec("DELETE FROM connector.entity_manifest WHERE name IN ('phsite', 'phzone')");   // shared
        for (String v : List.of("phsite", "phzone")) exec("DROP VIEW IF EXISTS connector.v_" + v);
        exec("DELETE FROM connector.dynamic_table WHERE table_name IN ('t_ph_sites', 't_ph_zones')");
        TestTables.dropHeld(adminDs, "connector", "t_ph_sites", "t_ph_zones");
    }

    /** A dynamic table as a connector makes it: its id, its hash, RLS, registered. */
    private void table(String table, String columns) {
        exec("CREATE TABLE connector." + table + " (id bigserial PRIMARY KEY, tenant_id bigint NOT NULL, _row_hash text, "
            + columns + ")");
        exec("ALTER TABLE connector." + table + " ENABLE ROW LEVEL SECURITY");
        exec("CREATE POLICY tenant_isolation ON connector." + table
            + " USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint)");
        exec("GRANT SELECT ON connector." + table + " TO lumnik_app, lumnik_readonly");
        RegisteredTables.register(adminDs, 1L, table);
    }

    private void apply(String yaml) {
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(DeploymentTenancy.HUBADMIN_TENANT))
            .contentType("application/yaml").body(yaml).post("/api/entities/apply").then().log().ifValidationFails()
            .statusCode(200);
    }

    private ValidatableResponse applyProcess(String yaml) {
        return given().config(YamlBody.CONFIG).header("X-Tenant-Id", "1").contentType("application/yaml").body(yaml)
            .post("/api/processes/apply").then().log().ifValidationFails();
    }

    private UUID id(String name) {
        return Jdbc.queryOne(adminDs, "ParentHoldIT.id", "SELECT id FROM core.process_manifest WHERE tenant_id = 1 AND "
            + "name = ?", ps -> ps.setString(1, name), rs -> rs.getObject(1, UUID.class)).orElseThrow();
    }

    /** At {@code hhmm}, the clock passes: the zone's Process first — the site's has not decided yet — then the site's. */
    private void passes(String hhmm) {
        passes(hhmm, "ph-zone");
    }

    private void passes(String hhmm, String zone) {
        now = Instant.parse("2026-12-12T" + hhmm + ":00Z");
        for (String p : List.of(zone, "ph-site-dark")) {
            sweep.sweepFor(id(p));
            baseline.runFor(id(p));
        }
    }

    private List<String> decided() {
        return Jdbc.query(adminDs, "ParentHoldIT.decided", "SELECT entity_key FROM core.event_outbox WHERE tenant_id = 1 AND "
            + "event_type LIKE 'decision.ph-%' ORDER BY id", ps -> {}, rs -> rs.getString(1));
    }

    @Test
    void aDarkSiteHoldsItsZonesAndAZoneStillSilentDecidesOnceItIsHeard() {
        applyProcess(SITE_DARK).statusCode(200);
        applyProcess(ZONE_NOT_ATTESTED).statusCode(200);
        baseline.runFor(id("ph-site-dark"));
        baseline.runFor(id("ph-zone"));   // 06:00: everything heard

        passes("07:30");
        assertThat(decided()).as("one fault, one obligation: S2, not its zones; Z-11, whose site is heard")
            .containsExactlyInAnyOrder("S2", "Z-11");

        // S2's gateway is back at 07:39: Z-22's detectors are heard again, Z-21's oldest one still is not
        exec("UPDATE connector.t_ph_sites SET newest_heartbeat = '2026-12-12T07:39:00Z', _row_hash = 's2b' WHERE site = 'S2'");
        exec("UPDATE connector.t_ph_zones SET oldest_heartbeat = '2026-12-12T07:39:00Z', _row_hash = 'z22b' WHERE zone = 'Z-22'");
        passes("07:40");
        assertThat(decided()).as("the site heard again: the zone still not attested decides at its next pass")
            .containsExactlyInAnyOrder("S2", "Z-11", "Z-21");
    }

    /**
     * The review of #2425: a child whose lines read no clock, held while its row entered, decides once the parent has
     * left — its row unchanged: a Process held by another is judged again at each pass of the clock.
     */
    @Test
    void aChildThatReadsNoClockDecidesOnceItsParentLeaves() {
        applyProcess(SITE_DARK).statusCode(200);
        applyProcess(COUNT).statusCode(200);
        baseline.runFor(id("ph-site-dark"));
        baseline.runFor(id("ph-zone-count"));   // 06:00: every zone hears its 3 detectors

        exec("UPDATE connector.t_ph_zones SET detectors_heard = 0, _row_hash = 'z21c' WHERE zone = 'Z-21'");
        passes("07:30", "ph-zone-count");
        assertThat(decided()).as("S2 dark: Z-21 held").containsExactly("S2");

        exec("UPDATE connector.t_ph_sites SET newest_heartbeat = '2026-12-12T07:39:00Z', _row_hash = 's2b' WHERE site = 'S2'");
        passes("07:40", "ph-zone-count");
        assertThat(decided()).as("Z-21's row unchanged since: the clock's pass judges it again").containsExactly("S2", "Z-21");
    }

    /**
     * The review of #2452: a parent applied again under another scope, after its child, is no parent of the child's
     * scope any more — it holds nothing, and what it judges is never seen from the child's scope.
     */
    /** #2729: the parent's Entity left the scope: what it says of a site is not known there, and the zones decide. */
    @Test
    void aParentWhoseEntityLeftTheScopeHoldsNothing() {
        applyProcess(SITE_DARK).statusCode(200);
        applyProcess(ZONE_NOT_ATTESTED).statusCode(200);
        execSql(adminDs, "UPDATE connector.entity_manifest SET scopes = '{other}' WHERE lower(name) = 'phsite'");
        baseline.runFor(id("ph-site-dark"));
        baseline.runFor(id("ph-zone"));

        passes("07:30");
        assertThat(decided()).as("no site is said dark, and its zones are not held")
            .containsExactlyInAnyOrder("Z-11", "Z-21", "Z-22");
    }

    @Test
    void aParentMovedToAnotherScopeHoldsNothing() {
        applyProcess(SITE_DARK).statusCode(200);
        applyProcess(ZONE_NOT_ATTESTED).statusCode(200);
        // the Entity is in both scopes: a Process decides only where its table is (#2729)
        execSql(adminDs, "UPDATE connector.entity_manifest SET scopes = '{ph,other}' WHERE lower(name) = 'phsite'");
        applyProcess(SITE_DARK.replace("scope: ph", "scope: other")).statusCode(200);   // the same name, scope other
        baseline.runFor(id("ph-site-dark"));
        baseline.runFor(id("ph-zone"));

        passes("07:30");
        assertThat(decided()).as("S2 dark in another scope: its zones are not held")
            .containsExactlyInAnyOrder("S2", "Z-11", "Z-21", "Z-22");
    }

    /** The review of #2425: a parent that cannot be read holds nothing — the child decides, never a failed batch. */
    @Test
    void aParentThatCannotBeReadHoldsNothing() {
        applyProcess(SITE_DARK).statusCode(200);
        applyProcess(ZONE_NOT_ATTESTED).statusCode(200);
        baseline.runFor(id("ph-site-dark"));
        baseline.runFor(id("ph-zone"));
        exec("DROP VIEW connector.v_phsite");   // the site Entity gone since the apply
        now = Instant.parse("2026-12-12T07:30:00Z");
        sweep.sweepFor(id("ph-zone"));
        baseline.runFor(id("ph-zone"));
        assertThat(decided()).containsExactlyInAnyOrder("Z-11", "Z-21", "Z-22");
    }

    @Test
    void aParentIsRefusedByNameOfWhatItMisses() {
        applyProcess(ZONE_NOT_ATTESTED).statusCode(400)
            .body("error", equalTo("spec.held_by.process: no Process ph-site-dark in the 'ph' scope — apply the parent "
                + "first"));
        applyProcess(SITE_DARK).statusCode(200);
        applyProcess(ZONE_NOT_ATTESTED.replace("key: site", "key: sector")).statusCode(400)
            .body("error", equalTo("spec.held_by.key names sector — not a column of connector.v_phzone"));
        applyProcess(ZONE_NOT_ATTESTED).statusCode(200);
        // the site held by its zones: each would wait on the other
        applyProcess(SITE_DARK.replace("  when:", "  held_by: { process: ph-zone, key: site }\n  when:")).statusCode(400)
            .body("error", equalTo("spec.held_by.process: held by ph-zone → ph-site-dark: Processes holding one another "
                + "would all stay silent"));
        List<String> none = new ArrayList<>(decided());
        assertThat(none).isEmpty();
        // a parent of another scope is no parent here, and the refusal says no more than of one that does not exist
        given().config(YamlBody.CONFIG).header("X-Tenant-Id", "1").contentType("application/yaml")
            .body(SITE_DARK.replace("ph-site-dark", "ph-other-dark").replace("scope: ph", "scope: other"))
            .post("/api/processes/apply").then().statusCode(200);
        applyProcess(ZONE_NOT_ATTESTED.replace("process: ph-site-dark", "process: ph-other-dark")).statusCode(400)
            .body("error", equalTo("spec.held_by.process: no Process ph-other-dark in the 'ph' scope — apply the parent "
                + "first"));
    }
}
