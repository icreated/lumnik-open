package io.lumnik.hub.export;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.auth.NoBypassOidcProfile;
import io.lumnik.hub.export.run.ExportObligations;
import io.lumnik.hub.process.ProcessManifestParser;
import io.lumnik.hub.process.ProcessManifestStore;
import io.lumnik.hub.testsupport.YamlBody;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.hasKey;

/**
 * #2294: the apply door of an Export of a scope's open decisions — each listed Process must be of its scope, and a
 * caller bound to one scope never exports another's decisions. Real tokens: the scope roles need them.
 */
@QuarkusTest
@TestProfile(NoBypassOidcProfile.class)
class ExportDecisionsApplyIT {

    private static final String SALES = "dec2294-sales";
    private static final String OTHER = "dec2294-other";
    private static final String VIP = "dec2294-vip";
    private static final String DORMANT = "dec2294-dormant";
    private static final String ELSEWHERE = "dec2294-elsewhere";

    @Inject ProcessManifestStore processes;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    static String export(String name, String processList) {
        return export(name, SALES, processList);
    }

    static String export(String name, String scope, String processList) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Export
            metadata:
              name: %s
            spec:
              scope: %s
              source:
                decisions:
                  processes: [%s]
              format:
                kind: csv
              destination:
                kind: sftp
                host: sftp.supplier-a.example
                user: lumnik
                path: /inbound/decisions-${timestamp}.csv
                key_env: TEST_SFTP_KEY
                host_key_fingerprint: "SHA256:AAAA"
              mode: snapshot
              schedule: "0 6 * * *"
            """.formatted(name, scope, processList);
    }

    private static String process(String name, String scope) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Process
            metadata: { name: %s }
            spec:
              scope: %s
              on: { event: data.row.changed, table: connector.t_dec2294 }
              when: [ code=A ]
              emit: { type: decision.%s, message: "A" }
            """.formatted(name, scope, name);
    }

    @BeforeEach
    void seed() {
        for (String[] p : new String[][] {{VIP, SALES}, {DORMANT, SALES}, {ELSEWHERE, OTHER}}) {
            String yaml = process(p[0], p[1]);
            processes.upsert(1, new ProcessManifestParser().parse(yaml), yaml, null);
        }
    }

    @AfterEach
    void clean() {
        for (String p : List.of(VIP, DORMANT, ELSEWHERE)) processes.delete(1, p);
        Jdbc.update(adminDs, "ExportDecisionsApplyIT.clean",
            "DELETE FROM connector.export_manifest WHERE tenant_id = 1 AND name LIKE 'exp2294-%'", ps -> {});
        Jdbc.update(adminDs, "ExportDecisionsApplyIT.cleanDeliveries",
            "DELETE FROM connector.export_obligation WHERE tenant_id = 1 AND export_name LIKE 'exp2294-%'", ps -> {});
    }

    /** An integrator of tenant 1, bound to {@code scopes} (none: tenant-wide). */
    private static RequestSpecification as(String... scopes) {
        Set<String> roles = new HashSet<>(Set.of("lm_admin", "lm_integrator"));
        for (String s : scopes) roles.add("scope:" + s);
        return given().config(YamlBody.CONFIG)
            .header("Authorization", "Bearer " + NoBypassOidcProfile.token(roles, null, 1L));
    }

    static ValidatableResponse apply(String body, String... scopes) {
        return as(scopes).contentType("application/yaml").body(body).post("/api/exports/apply").then();
    }

    @Test
    void aListedProcessMustExistInTheExportsScope() {
        apply(export("exp2294-a", VIP + ", nope2294"))
            .statusCode(400)
            .body("error", equalTo("spec.source.decisions.processes: no process named 'nope2294'"));
        apply(export("exp2294-a", VIP + ", " + ELSEWHERE))
            .statusCode(400)
            .body("error", equalTo("spec.scope '" + SALES + "' is not the scope of process '" + ELSEWHERE + "'"));
        assertThat(stored("exp2294-a")).isNull();
    }

    @Test
    void aDecisionsExportApplies() {
        apply(export("exp2294-b", VIP + ", " + DORMANT))
            .statusCode(200)
            .body("name", equalTo("exp2294-b"))
            .body("scope", equalTo(SALES))
            .body("processes", contains(VIP, DORMANT))
            .body("$", not(hasKey("entity")))
            .body("$", not(hasKey("metric")));
        assertThat(stored("exp2294-b")).containsExactly(VIP, DORMANT);
        assertThat(Jdbc.queryOne(adminDs, "ExportDecisionsApplyIT.schedule",
            "SELECT schedule FROM connector.export_manifest WHERE tenant_id = 1 AND name = ?",
            ps -> ps.setString(1, "exp2294-b"), rs -> rs.getString(1))).contains("0 6 * * *");
    }

    @Test
    void aCallerBoundToAnotherScopeCannotExportThisScopesDecisions() {
        apply(export("exp2294-c", VIP), OTHER)
            .statusCode(403)
            .body("error", equalTo("scope not granted"));
        assertThat(stored("exp2294-c")).isNull();
    }

    @Test
    void aBoundCallerCannotMoveADecisionsExportIntoAnotherScope() {
        apply(export("exp2294-d", OTHER, ELSEWHERE), OTHER).statusCode(200);

        // bound to the old scope only: the new one is not granted
        apply(export("exp2294-d", SALES, VIP), OTHER)
            .statusCode(403)
            .body("error", equalTo("scope not granted"));
        // bound to the new scope only: the Export's present scope is not granted
        apply(export("exp2294-d", SALES, VIP), SALES)
            .statusCode(403)
            .body("error", equalTo("scope not granted"));
        assertThat(stored("exp2294-d")).containsExactly(ELSEWHERE);
    }

    /**
     * An Export re-applied as decisions leaves a delivery its metric reserved waiting: it fails at its turn, and the
     * apply counts it, as an entity Export's apply does.
     */
    @Test
    void aReApplyAsDecisionsSaysWhatItLeavesWaiting() {
        apply(export("exp2294-e", VIP)).statusCode(200).body("$", not(hasKey("failing")));
        Jdbc.transaction(adminDs, "ExportDecisionsApplyIT.reserve", c -> {
            ExportObligations.reserveMetric(c, 1L, "exp2294-e", ExportManifestStore.idOf(c, 1L, "exp2294-e").orElseThrow(),
                "coverage", SALES, null, 0).orElseThrow();
        });

        apply(export("exp2294-e", VIP))
            .statusCode(200)
            .body("failing", equalTo(1))
            .body("$", not(hasKey("waiting")));
    }

    private List<String> stored(String name) {
        return Jdbc.queryOne(adminDs, "ExportDecisionsApplyIT.stored",
                "SELECT source_decisions FROM connector.export_manifest WHERE tenant_id = 1 AND name = ?",
                ps -> ps.setString(1, name),
                rs -> Arrays.asList((String[]) rs.getArray(1).getArray()))
            .orElse(null);
    }
}
