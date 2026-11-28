package io.lumnik.hub.source.csv;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.tenant.TenantContext;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.api.sources.CsvIngestForm;
import io.lumnik.hub.ask.SchemaCardStore;
import io.lumnik.hub.connector.mapping.writer.HybridJsonbSpec;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2164: a one-shot ingest is an import, and no run. Its rows name no run: a run id made up for the write would read
 * as the provenance of a run that never existed, and be counted under a run no ending drains. A workflow that checks
 * after each import checks after it too: no run's ending is made up for it, and the event says
 * {@code "run_id": null}. Only the imported table is checked, and a re-import that brings nothing new says nothing.
 */
@QuarkusTest
class CsvOneShotImportIT {

    private static final String SCOPE = "oswf2164";

    @Inject CsvIngestService service;
    @Inject SchemaCardStore cards;
    @Inject ObjectMapper json;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    @Test
    void a_one_shot_ingest_invents_no_run() throws Exception {
        String name = "oswf_" + System.nanoTime();

        ingest(name, "code,amount\nA1,10.5\nB2,20\n");

        assertThat(Jdbc.queryOne(adminDs, "provenance", "SELECT count(*), count(" + HybridJsonbSpec.RUN_COLUMN
            + ") FROM ext." + name, ps -> {}, rs -> rs.getLong(1) + " rows, " + rs.getLong(2) + " with a run"))
            .contains("2 rows, 0 with a run");
    }

    @Test
    void a_one_shot_import_raises_the_check_once_with_no_run() throws Exception {
        String name = "oswf_" + System.nanoTime();
        String workflow = "wf-oswf-" + name.substring("oswf_".length());
        ingest(name, "code,status\nA1,SAISIE\n");
        TenantContext.runAsSystem(() -> cards.save(1L, "registry", new SchemaCard(SCOPE, List.of())));
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(1))
            .contentType("application/yaml").body("""
                apiVersion: apps.lumnik.io/v1
                kind: Workflow
                metadata: { name: %s }
                spec:
                  scope: %s
                  provenance: declared
                  on: { table: ext.%s, column: status }
                  check: { trigger: ingestion }
                  states:
                    - { code: SAISIE, initial: true }
                    - { code: LIVREE, terminal: true }
                  transitions:
                    - { from: [SAISIE], to: LIVREE }
                """.formatted(workflow, SCOPE, name))
            .post("/api/workflows/apply").then().log().ifValidationFails().statusCode(200);

        ingest(name, "code,status\nA1,SAISIE\nB2,Bizarre\n");

        List<JsonNode> events = events(workflow);
        assertThat(events).hasSize(1);
        assertThat(events.get(0).at("/values/0/value").asText()).isEqualTo("Bizarre");
        assertThat(events.get(0).has("run_id")).as("said, not left out").isTrue();
        assertThat(events.get(0).get("run_id").isNull()).as("an import is no run").isTrue();

        ingest(name, "code,status\nA1,SAISIE\nB2,Bizarre\n");
        assertThat(events(workflow)).as("a value already said is not news").hasSize(1);
    }

    private void ingest(String name, String csv) throws Exception {
        Path f = Files.createTempFile("oswf_", ".csv");
        Files.writeString(f, csv, StandardCharsets.UTF_8);
        f.toFile().deleteOnExit();
        CsvIngestForm form = new CsvIngestForm();
        form.file = f.toFile();
        form.name = name;
        form.scope = SCOPE;
        QuarkusTransaction.requiringNew().call(() -> TenantContext.callAsSystem(() -> service.execute(form, 1L)));
    }

    private List<JsonNode> events(String workflow) {
        return Jdbc.query(adminDs, "events", "SELECT payload::text FROM core.event_outbox WHERE tenant_id = 1 "
            + "AND event_type = ? ORDER BY id", ps -> ps.setString(1, "workflow.undeclared." + workflow), rs -> {
                try {
                    return json.readTree(rs.getString(1));
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
    }
}
