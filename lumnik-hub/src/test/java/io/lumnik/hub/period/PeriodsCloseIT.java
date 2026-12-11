package io.lumnik.hub.period;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.scalar;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.startsWith;

import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.auth.NoBypassOidcProfile;
import io.lumnik.hub.period.CloseSnapshot.Source;
import io.lumnik.hub.period.CloseSnapshot.Tier;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #2302: closing a period over the door — an integrator holding the tiers' scope closes it; the close names who closed
 * it and is audited. A caller without the role, without the scope, or correcting another scope's close it does not
 * hold is refused as every door refuses them.
 */
@QuarkusTest
@TestProfile(NoBypassOidcProfile.class)
class PeriodsCloseIT {

    private static final String BODY = """
        {"name": "pc-q3", "tiers": [{"name": "gold", "process": "pc-gold"}, {"name": "silver", "process": "pc-silver"}],
         "default": "standard"}""";

    @Inject PeriodSourceFixture source;
    @Inject CloseSnapshotStore store;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    @BeforeEach
    void seed() throws Exception {
        source.seed();
    }

    @AfterEach
    void clean() {
        execSql(adminDs, "DELETE FROM core.audit_outbox WHERE entity_type = 'period'");
        source.clean();
    }

    private static RequestSpecification as(String... roles) {
        return given().auth().oauth2(NoBypassOidcProfile.token(Set.of(roles), null, PeriodSourceFixture.T))
            .contentType(ContentType.JSON);
    }

    @Test
    void anIntegratorHoldingTheScopeClosesItAndItIsAudited() {
        source.owes("C-1", "1500");
        source.owes("C-2", "500");
        source.publish();

        as("lm_integrator", "lm_user", "scope:credit").body(BODY).post("/api/periods").then().statusCode(201)
            .body("name", equalTo("pc-q3"))
            .body("closedBy", equalTo(1))
            .body("subjects", hasSize(4))
            .body("tiers[0].process", equalTo("pc-gold"));
        assertThat(scalar(adminDs, "SELECT count(*) FROM core.audit_outbox WHERE entity_type = 'period' "
            + "AND entity_key = 'pc-q3' AND operation = 'close' AND actor_id = 1")).isEqualTo(1);
        as("lm_user", "scope:credit").get("/api/periods/pc-q3").then().statusCode(200).body("subjectCount", equalTo(4));
    }

    @Test
    void closingNeedsTheIntegratorRole() {
        as("lm_user", "scope:credit").body(BODY).post("/api/periods").then().statusCode(403);
    }

    /** A bound caller without the tiers' scope learns nothing of their Processes: « no process », as if absent. */
    @Test
    void aBoundCallerWithoutTheTiersScopeIsToldNoProcess() {
        source.owes("C-1", "1500");
        source.publish();
        as("lm_integrator", "lm_user", "scope:desk").body(BODY).post("/api/periods").then().statusCode(404)
            .body("error", equalTo("no process pc-gold"));
        assertThat(store.find(PeriodSourceFixture.T, "pc-q3")).isEmpty();
    }

    /** Another scope's close is not shown to exist: correcting it, without its scope, is « no period ». */
    @Test
    void correctingAnotherScopesCloseOneDoesNotHoldIsNotFound() {
        source.owes("C-1", "1500");
        source.publish();
        store.insert(PeriodSourceFixture.T, new CloseSnapshot("pc-stock", "stock", new Source("entity", "x"),
            List.of(new Tier("a", "p", 1L)), "standard", List.of(), List.of(), Instant.now(), null, null, null, 0,
            List.of()));
        as("lm_integrator", "lm_user", "scope:credit").body(BODY.replace("\"default\": \"standard\"",
            "\"default\": \"standard\", \"replaces\": \"pc-stock\"")).post("/api/periods").then().statusCode(404)
            .body("error", equalTo("no period pc-stock"));
    }

    /** A correction naming another scope's close that was already replaced: still « no period », its successor unsaid. */
    @Test
    void anotherScopesReplacedCloseIsNotFoundEither() {
        source.owes("C-1", "1500");
        source.publish();
        CloseSnapshot stock = new CloseSnapshot("pc-stock", "stock", new Source("entity", "x"),
            List.of(new Tier("a", "p", 1L)), "standard", List.of(), List.of(), Instant.now(), null, null, null, 0,
            List.of());
        store.insert(PeriodSourceFixture.T, stock);
        store.insert(PeriodSourceFixture.T, new CloseSnapshot("pc-stock-v2", "stock", stock.source(), stock.tiers(),
            "standard", List.of(), List.of(), Instant.now(), null, "pc-stock", null, 0, List.of()));
        as("lm_integrator", "lm_user", "scope:credit").body(BODY.replace("\"default\": \"standard\"",
            "\"default\": \"standard\", \"replaces\": \"pc-stock\"")).post("/api/periods").then().statusCode(404)
            .body("error", equalTo("no period pc-stock"));
    }

    @Test
    void aNameTakenOrAStateNotReadyIsAConflict() {
        as("lm_integrator", "lm_user").body(BODY).post("/api/periods").then().statusCode(409)
            .body("error", equalTo("not ready: metric pc_echu has no result yet"));
        source.owes("C-1", "1500");
        source.publish();
        as("lm_integrator", "lm_user").body(BODY).post("/api/periods").then().statusCode(201);
        as("lm_integrator", "lm_user").body(BODY).post("/api/periods").then().statusCode(409)
            .body("error", equalTo("period pc-q3 exists"));
    }

    // ── #2301: a band table's bands as the tiers ──────────────────────────────────────────────────

    private static final String BY_TABLE = "{\"name\": \"pc-q3\", \"process\": \"pc-table\"}";

    private static CloseSnapshot.Subject subject(CloseSnapshot close, String commande) {
        return close.subjects().stream().filter(s -> commande.equals(s.subject().get("commande"))).findFirst()
            .orElseThrow();
    }

    /**
     * The tiers are the table's bands, in order, each naming the Process with its revision; the default is the table's.
     * O-1 owes 1500 (palier-2), O-2 500 (palier-1), O-3 50 (hors-palier), O-4 a balance unknown (unresolved).
     */
    @Test
    void closesByATablesBands() {
        source.bandTable();
        source.owes("C-1", "1500");
        source.owes("C-2", "500");
        source.owes("C-3", "50");
        source.owes("C-4", "NULL");
        source.publish();
        long revision = scalar(adminDs, "SELECT revision FROM core.process_manifest WHERE name = 'pc-table' "
            + "AND tenant_id = " + PeriodSourceFixture.T);

        as("lm_integrator", "lm_user", "scope:credit").body(BY_TABLE).post("/api/periods").then().statusCode(201)
            .body("tiers", hasSize(2)).body("defaultTier", equalTo("hors-palier"));

        CloseSnapshot read = store.find(PeriodSourceFixture.T, "pc-q3").orElseThrow();
        assertThat(read.tiers()).containsExactly(new Tier("palier-2", "pc-table", revision),
            new Tier("palier-1", "pc-table", revision));
        assertThat(read.defaultTier()).isEqualTo("hors-palier");
        assertThat(read.source()).isEqualTo(new Source("entity", "pccommande"));
        assertThat(subject(read, "O-1").tier()).isEqualTo("palier-2");
        assertThat(subject(read, "O-2").tier()).isEqualTo("palier-1");
        assertThat(subject(read, "O-2").membership()).containsOnly(entry("palier-2", "OUTSIDE"),
            entry("palier-1", "INSIDE"));
        assertThat(subject(read, "O-3").tier()).isEqualTo("hors-palier");
        assertThat(subject(read, "O-3").membership()).containsOnly(entry("palier-2", "OUTSIDE"),
            entry("palier-1", "OUTSIDE"));
        assertThat(subject(read, "O-4").tier()).as("unresolved").isNull();
        // what every band and the default read, message and fields: each line, then each message, then the fields
        assertThat(subject(read, "O-1").values()).extracting(v -> v.get("column"))
            .containsExactly("echu", "echeance", "client");
    }

    /**
     * A table on a metric: each group is resolved to its band at the cut. C-1 owes 1500 (gold), C-2 500 (silver), C-3
     * 50 (standard), C-4 a balance unknown (unresolved). A band's message shows {@code {_disputed}}: the close cites it.
     */
    @Test
    void aCloseByProcessReadsATableOnAMetric() {
        source.metricBandTable();
        source.owes("C-1", "1500");
        source.owes("C-2", "500");
        source.owes("C-3", "50");
        source.owes("C-4", "NULL");
        source.publish();

        as("lm_integrator", "lm_user", "scope:credit").body("{\"name\": \"pc-q3\", \"process\": \"pc-m-table\"}")
            .post("/api/periods").then().statusCode(201).body("defaultTier", equalTo("standard"));

        CloseSnapshot read = store.find(PeriodSourceFixture.T, "pc-q3").orElseThrow();
        assertThat(read.tiers()).extracting(Tier::name).containsExactly("gold", "silver");
        assertThat(byClient(read, "C-1").tier()).isEqualTo("gold");
        assertThat(byClient(read, "C-2").tier()).isEqualTo("silver");
        assertThat(byClient(read, "C-3").tier()).isEqualTo("standard");
        assertThat(byClient(read, "C-4").tier()).as("unresolved").isNull();
        assertThat(byClient(read, "C-1").values()).extracting(v -> v.get("column")).contains("echu", "_disputed");
    }

    private static CloseSnapshot.Subject byClient(CloseSnapshot close, String client) {
        return close.subjects().stream().filter(s -> client.equals(s.subject().get("client"))).findFirst()
            .orElseThrow();
    }

    /** A null in palier-2's line comes before palier-1's INSIDE: missing data never becomes a band. */
    @Test
    void aQuestionMarkAboveAnInIsUnresolved() {
        source.bandTable();
        source.owes("C-1", "1500");
        source.publish();
        execSql(adminDs, "UPDATE connector.t_pc_commandes SET echeance = NULL WHERE commande = 'O-1'");

        as("lm_integrator", "lm_user", "scope:credit").body(BY_TABLE).post("/api/periods").then().statusCode(201);

        CloseSnapshot.Subject o1 = subject(store.find(PeriodSourceFixture.T, "pc-q3").orElseThrow(), "O-1");
        assertThat(o1.membership()).containsOnly(entry("palier-2", "UNKNOWN"), entry("palier-1", "INSIDE"));
        assertThat(o1.tier()).isNull();
    }

    @Test
    void tiersNamingATableIs400() {
        source.bandTable();
        as("lm_integrator", "lm_user", "scope:credit").body("{\"name\": \"pc-q3\", \"tiers\": [{\"name\": \"gold\", "
            + "\"process\": \"pc-table\"}], \"default\": \"standard\"}").post("/api/periods").then().statusCode(400)
            .body("error", equalTo("process pc-table declares bands: close it with process"));
        assertThat(store.find(PeriodSourceFixture.T, "pc-q3")).isEmpty();
    }

    @Test
    void processNamingAWhenProcessIs400() {
        as("lm_integrator", "lm_user", "scope:credit").body("{\"name\": \"pc-q3\", \"process\": \"pc-gold\"}")
            .post("/api/periods").then().statusCode(400)
            .body("error", equalTo("process pc-gold declares when, not bands: name its tiers"));
    }

    /** A table of a scope the caller does not hold is « no process », before its shape is said. */
    @Test
    void processOfAnotherScopeIs404() {
        source.bandTable();
        as("lm_integrator", "lm_user", "scope:desk").body(BY_TABLE).post("/api/periods").then().statusCode(404)
            .body("error", equalTo("no process pc-table"));
        as("lm_integrator", "lm_user", "scope:desk").body("{\"name\": \"pc-q3\", \"process\": \"pc-gold\"}")
            .post("/api/periods").then().statusCode(404).body("error", equalTo("no process pc-gold"));
        as("lm_integrator", "lm_user", "scope:credit").body("{\"name\": \"pc-q3\", \"process\": \"nope\"}")
            .post("/api/periods").then().statusCode(404).body("error", equalTo("no process nope"));
        // a padded name is read as written, never trimmed into the table's
        as("lm_integrator", "lm_user", "scope:credit").body("{\"name\": \"pc-q3\", \"process\": \" pc-table \"}")
            .post("/api/periods").then().statusCode(404).body("error", equalTo("no process  pc-table "));
        as("lm_integrator", "lm_user", "scope:credit").body("{\"name\": \"pc-q3\", \"process\": \"  \"}")
            .post("/api/periods").then().statusCode(400).body("error", equalTo("process is required"));
    }

    @Test
    void aMalformedBodyNamesItsField() {
        as("lm_integrator", "lm_user").body("{\"name\": \"pc-q3\", \"tiers\": [], \"default\": \"standard\"}")
            .post("/api/periods").then().statusCode(400).body("error", startsWith("tiers"));
        as("lm_integrator", "lm_user").body("{\"name\": \"pc-q3\", \"tiers\": [{\"name\": \"gold\", \"process\": \"nope\"}], "
            + "\"default\": \"standard\"}").post("/api/periods").then().statusCode(404)
            .body("error", equalTo("no process nope"));
    }
}
