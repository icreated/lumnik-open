package io.lumnik.hub.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import io.agroal.api.AgroalDataSource;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.ask.SchemaCardStore;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.MetricBuilds;
import io.lumnik.hub.testsupport.TestTables;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;

/** #2747: a NUL in any text of any manifest is the caller's to correct, on every apply door: 400, with the line and the field. */
@QuarkusTest
class NulInManifestsIT {

    private static final long TENANT = 7347;

    /** A manifest each kind's door takes, with a text wherever one is free. */
    enum Kind {
        ENTITY("/api/entities/apply", """
            kind: Entity
            name: NulOrder
            scopes: [nul]
            match: [code]
            sources:
              - table: t_nul_orders
                map: { code: code, status: status, amount: amount, at: at }
            """),
        METRIC("/api/metrics/apply", """
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata: { name: nul_open }
            spec:
              scope: nul
              title: Open orders
              description: What is left to deliver
              source: { entity: NulOrder }
              where: [ "status~open" ]
              materialize: true
              measures:
                open_amount: { sum: amount, unit: EUR }
            """),
        PROCESS("/api/processes/apply", """
            apiVersion: apps.lumnik.io/v1
            kind: Process
            metadata: { name: nul-dispute }
            spec:
              scope: nul
              on: { event: data.row.changed, table: connector.v_nulorder }
              when: [ "status=late" ]
              emit: { type: decision.nul-dispute, message: "Order {code} is late", key: code, fields: [status] }
            """),
        WORKFLOW("/api/workflows/apply", """
            apiVersion: apps.lumnik.io/v1
            kind: Workflow
            metadata: { name: nul-life }
            spec:
              scope: nul
              provenance: declared
              on: { table: connector.v_nulorder, column: status, key: code, order: at }
              dormancy: { after: 30d, fields: [amount] }
              due: { column: at, states: [A] }
              states:
                - { code: A, label: Draft, aliases: [draft], initial: true }
                - { code: B, label: Done, terminal: true }
              transitions:
                - { from: [A], to: B }
            """),
        VIEW("/api/views/apply", """
            apiVersion: apps.lumnik.io/v1
            kind: View
            metadata: { name: nul-orders }
            spec: { scope: nul, table: connector.v_nulorder, title: Orders, columns: [code, status, amount] }
            """),
        APP("/api/apps/apply", """
            apiVersion: apps.lumnik.io/v1
            kind: App
            metadata: { name: nul-desk }
            spec:
              title: Desk
              scope: nul
              icon: generic
              theme: { accentColor: "#4fd1a5", backgroundColor: "#f4f1ea" }
              tabs: [fiches]
            """),
        EXPORT("/api/exports/apply", """
            apiVersion: apps.lumnik.io/v1
            kind: Export
            metadata: { name: nul-out }
            spec:
              scope: nul
              source: { entity: NulOrder }
              columns: [code, status]
              order: [code]
              format: { kind: csv }
              mode: snapshot
              destination:
                kind: sftp
                host: 127.0.0.1
                port: 2288
                user: desk
                path: /out/orders.csv
                password_env: NUL_SFTP
                host_key_fingerprint: "SHA256:FINGERPRINT_READ_AT_REPLAY"
            """),
        VITAL("/api/vitals/apply", """
            apiVersion: apps.lumnik.io/v1
            kind: Vital
            metadata: { name: nul-vital }
            spec: { metric: nul_open, measure: open_amount, owner: Desk, above: { watch: 5, critical: 10 } }
            """),
        SEARCH_INDEX("/api/search-indexes/apply", """
            apiVersion: search.lumnik.io/v1
            kind: SearchIndex
            metadata: { name: nul-search }
            spec: { entity: NulOrder, language: french, fields: [ { name: code, match: exact }, { name: status, facet: true } ] }
            """),
        UNITS("/api/units/apply", """
            apiVersion: apps.lumnik.io/v1
            kind: Units
            metadata: { name: nul-units }
            spec: { display: { locale: en-US, system: us, length: mi } }
            """),
        CONNECTOR("/api/platform/connectors/apply", """
            apiVersion: connectors.lumnik.io/v1
            kind: Connector
            metadata: { name: nul-rest, connector_type: rest-generic, scopes: [nul] }
            spec:
              base_url: "https://erp.example"
              endpoints:
                - id: orders
                  method: GET
                  path: /orders
                  pagination: { kind: none, response_path: $.orders }
                  target: { table: ext.nul_orders, unique_key: $.id }
            """);

        final String door, yaml;

        Kind(String door, String yaml) {
            this.door = door;
            this.yaml = yaml;
        }
    }

    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());
    private static final ObjectMapper JSON = new ObjectMapper();

    @Inject SchemaCardStore cards;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    private static Response apply(Kind kind, String manifest) {
        return given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(TENANT)).contentType("application/yaml")
            .body(manifest).post(kind.door);
    }

    /** The manifest itself is taken: each refusal below is the NUL's, not another's. */
    @ParameterizedTest
    @EnumSource
    void aNulInAnyTextIsRefusedAtItsField(Kind kind) throws Exception {
        apply(kind, kind.yaml).then().statusCode(200);

        SoftAssertions every = new SoftAssertions();
        for (String field : texts(kind)) {
            Response refused = apply(kind, withNul(kind, field));
            every.assertThat(refused.statusCode()).as(field).isEqualTo(400);
            every.assertThat(refused.asString()).as(field).contains("holds a NUL character");
            // a connector's name is looked up before its manifest is judged: the database's refusal names no field
            if (kind != Kind.CONNECTOR || !field.equals("/metadata/name"))
                every.assertThat(refused.asString()).as(field).contains(yamlPath(field));
        }
        every.assertAll();
    }

    /** In a key, whose text is not repeated; and written as it is, which YAML itself refuses. */
    @ParameterizedTest
    @EnumSource
    void aNulInAKeyOrWrittenAsItIsIsRefused(Kind kind) {
        apply(kind, kind.yaml + "\"odd\\0key\": x\n").then().statusCode(400).body(containsString(NUL)).body(not(containsString("odd")));
        apply(kind, kind.yaml + "# a\0b\n").then().statusCode(400).body(containsString("a character YAML does not allow"));
    }

    private static final String NUL = "this text holds a NUL character, which the hub cannot store";

    /** {@code /spec/states/0/code} as a refusal names it: {@code spec.states[0].code}. */
    private static String yamlPath(String pointer) {
        return pointer.substring(1).replaceAll("/(\\d+)", "[$1]").replace('/', '.');
    }

    /** The path of every text of the manifest. */
    private static List<String> texts(Kind kind) throws Exception {
        List<String> paths = new ArrayList<>();
        walk(YAML.readTree(kind.yaml), "", paths::add);
        return paths;
    }

    private static void walk(JsonNode node, String at, Consumer<String> text) {
        if (node.isTextual()) text.accept(at);
        else if (node instanceof ObjectNode o) o.fields().forEachRemaining(e -> walk(e.getValue(), at + "/" + e.getKey(), text));
        else if (node instanceof ArrayNode a) for (int i = 0; i < a.size(); i++) walk(a.get(i), at + "/" + i, text);
    }

    /** The manifest, a NUL ending the text at {@code path}: written as JSON, which YAML reads, the NUL escaped. */
    private static String withNul(Kind kind, String path) throws Exception {
        JsonNode manifest = YAML.readTree(kind.yaml);
        JsonNode parent = manifest.at(path.substring(0, path.lastIndexOf('/')));
        String last = path.substring(path.lastIndexOf('/') + 1), odd = manifest.at(path).asText() + "\0";
        if (parent instanceof ObjectNode o) o.put(last, odd);
        else ((ArrayNode) parent).set(Integer.parseInt(last), JSON.getNodeFactory().textNode(odd));
        return JSON.writeValueAsString(manifest);
    }

    @AfterEach
    void clean() {
        for (String of : List.of("core.process_manifest", "core.workflow_manifest", "connector.saved_view", "connector.app_registration",
            "connector.export_manifest", "core.vital_manifest", "core.search_index"))
            execSql(adminDs, "DELETE FROM " + of + " WHERE name LIKE 'nul-%'");
        MetricBuilds.drop(adminDs, "nul_open");
        execSql(adminDs, "DROP VIEW IF EXISTS connector.v_nulorder");
        execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name = 'nulorder'");
        execSql(adminDs, "DELETE FROM core.units_manifest WHERE name = 'nul-units'");
        execSql(adminDs, "DELETE FROM connector.connector WHERE tenant_id = " + TENANT + " AND name = 'nul-rest'");
        TestTables.dropHeld(adminDs, "connector", "t_nul_orders");
        execSql(adminDs, "DELETE FROM connector.dynamic_table WHERE table_name = 't_nul_orders'");
        cards.delete(TENANT, "nul");
    }

    @BeforeEach
    void source() throws Exception {
        EntitySourceTableFixture.create(adminDs, TENANT, "t_nul_orders", "v_nulorder", "code", "status", "amount numeric", "at timestamptz");
        apply(Kind.ENTITY, Kind.ENTITY.yaml).then().statusCode(200);
        cards.save(TENANT, "registry", new SchemaCard("nul", List.of(new SchemaCard.Table("connector.v_nulorder", "NulOrder",
            List.of(new SchemaCard.Column("code", "text", "Code"), new SchemaCard.Column("status", "text", "Status"),
                new SchemaCard.Column("amount", "numeric", "Amount"), new SchemaCard.Column("at", "timestamptz", "At"))))));
        apply(Kind.METRIC, Kind.METRIC.yaml).then().statusCode(200);
    }
}
