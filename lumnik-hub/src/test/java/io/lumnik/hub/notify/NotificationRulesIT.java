package io.lumnik.hub.notify;

import io.agroal.api.AgroalDataSource;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Connection;
import java.sql.Statement;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;

/**
 * The email-rule surface (chantier C3): notification_rule existed since V24 with no write
 * path — EmailConsumer swept an eternally-empty table. Tenant-implicit path (the
 * InboxResource pattern), lm_admin; the resource filters by tenant explicitly.
 */
@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class NotificationRulesIT {

    private static final String TENANT = "7001";
    private static Long createdId;

    @Inject
    @DataSource("admin")
    AgroalDataSource adminDs;

    /** Two row-event-emitting tables for this tenant: a DynamicTableWriter target and a hybrid one. */
    @BeforeEach
    void seedATableThatEmits() {
        exec("DELETE FROM core.notification_rule WHERE tenant_id = 7001 AND recipient = 'a@b.c'");
        exec("DELETE FROM connector.dynamic_table WHERE tenant_id = 7001 "
            + "AND mapping_id IN ('notif-demo', 'hybrid:ext.notif_hybrid')");
        exec("INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, schema_inferred) "
            + "VALUES (7001, 'notif-demo', 'connector', 't_notif_demo', '{}'::jsonb)");
        exec("INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, schema_inferred) "
            + "VALUES (7001, 'hybrid:ext.notif_hybrid', 'ext', 'notif_hybrid', '{}'::jsonb)");
    }

    private void exec(String sql) {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
            st.execute(sql);
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    private static RequestSpecification asAdmin(String tenant) {
        return given().header("X-Tenant-ID", tenant).header("X-User-ID", "1")
                      .header("Content-Type", "application/json");
    }

    @Test @Order(1)
    void create_rule_is_201() {
        createdId = ((Number) asAdmin(TENANT)
            .body("{\"eventPattern\":\"decision.*\",\"recipient\":\"adv@client.example\"}")
            .post("/api/notifications")
        .then()
            .statusCode(201)
            .body("eventPattern", equalTo("decision.*"))
            .body("recipient", equalTo("adv@client.example"))
            .body("template", equalTo("event-notification"))
            .body("enabled", is(true))
            .extract().path("id")).longValue();
    }

    @Test @Order(2)
    void unsafe_template_name_is_refused() {
        asAdmin(TENANT)
            .body("{\"eventPattern\":\"decision.*\",\"recipient\":\"a@b.c\",\"template\":\"../../etc/passwd\"}")
            .post("/api/notifications")
        .then().statusCode(400)
            .body("error", containsString("template"));
    }

    @Test @Order(2)
    void a_template_the_hub_does_not_carry_is_refused_naming_the_ones_it_does() {
        // #1916: a typo was accepted, then every matching mail was given up at render.
        asAdmin(TENANT)
            .body("{\"eventPattern\":\"decision.*\",\"recipient\":\"a@b.c\",\"template\":\"decision-alrt\"}")
            .post("/api/notifications")
        .then().statusCode(400)
            .body("error", allOf(containsString("'decision-alrt'"),
                containsString("decision-alert"), containsString("event-notification")));
    }

    @Test @Order(2)
    void every_template_the_refusal_names_is_accepted() {
        // The refusal's list is a constant: this holds it to the templates the hub really carries.
        for (String name : EmailConsumer.SHIPPED_TEMPLATES) {
            asAdmin(TENANT)
                .body("{\"eventPattern\":\"decision.*\",\"recipient\":\"a@b.c\",\"template\":\"" + name + "\"}")
                .post("/api/notifications")
            .then().statusCode(201)
                .body("template", equalTo(name));
        }
    }

    @Test @Order(2)
    void a_star_anywhere_but_a_final_dot_star_is_refused_naming_the_accepted_forms() {
        asAdmin(TENANT)
            .body("{\"eventPattern\":\"decision.cold-room-*\",\"recipient\":\"a@b.c\"}")
            .post("/api/notifications")
        .then().statusCode(400)
            .body("error", allOf(containsString("'decision.cold-room-*'"),
                containsString("exact event type"), containsString("prefix.*")));
    }

    @ParameterizedTest @Order(2)
    @ValueSource(strings = {"a@b.c,d@e.f", "a@b.c;d@e.f", "a@b.c, d@e.f", "not an address", "nobody", "@b.c", "a@",
        "a@b@c", "<>", "a@b.c\\nBcc: d@e.f", "Adv\\nBcc: d@e.f <a@b.c>"})
    void a_recipient_that_is_not_one_address_is_refused_and_stores_nothing(String recipient) {
        // #2896: every mail of such a rule was given up on "unexpected failure", three attempts later.
        asAdmin(TENANT)
            .body("{\"eventPattern\":\"decision.*\",\"recipient\":\"" + recipient + "\"}")
            .post("/api/notifications")
        .then().statusCode(400)
            .body("error", allOf(startsWith("recipient"), containsString("one address"), not(containsString("d@e.f"))));
        asAdmin(TENANT).get("/api/notifications")
        .then().statusCode(200).body("findAll { it.recipient.contains('d@e.f') || it.recipient == 'nobody' }", empty());
    }

    @ParameterizedTest @Order(2)
    @ValueSource(strings = {"a@b.c", "  a@b.c  ", "adv@localhost", "ADV <a@b.c>"})
    void one_address_is_accepted_with_or_without_a_name(String recipient) {
        long id = ((Number) asAdmin(TENANT)
            .body("{\"eventPattern\":\"decision.*\",\"recipient\":\"" + recipient + "\"}")
            .post("/api/notifications")
        .then().statusCode(201)
            .body("recipient", equalTo(recipient.strip()))
            .body("$", not(hasKey("warnings")))
            .extract().path("id")).longValue();
        asAdmin(TENANT).delete("/api/notifications/" + id).then().statusCode(204);
    }

    @ParameterizedTest @Order(2)
    @ValueSource(strings = {"connector.run.fail", "conector.*", "workflow.entered", "notification.mail.given-up", "notification.*"})
    void a_rule_no_mail_can_come_of_is_stored_with_a_warning(String pattern) {
        // A warning, not a refusal: a hook may publish a type of its own. A mail given up is never told by mail.
        asAdmin(TENANT)
            .body("{\"eventPattern\":\"" + pattern + "\",\"recipient\":\"a@b.c\"}")
            .post("/api/notifications")
        .then().statusCode(201)
            .body("warnings", hasSize(1))
            .body("warnings[0]", containsString("'" + pattern + "'"));
        asAdmin(TENANT).get("/api/notifications")
        .then().statusCode(200).body("find { it.eventPattern == '" + pattern + "' }", not(hasKey("warnings")));
    }

    /** One event is never mailed; another one a pattern reaches, a hook's, is. */
    @ParameterizedTest @Order(2)
    @CsvSource({"notification.mail.given-up, no mail ever leaves for", "notification.*, never mailed: a webhook",
        "notification.mail.*, a hook of yours"})
    void theNewsOfAMailGivenUpIsNamedAsTheOneEventNeverMailed(String pattern, String said) {
        asAdmin(TENANT)
            .body("{\"eventPattern\":\"" + pattern + "\",\"recipient\":\"a@b.c\"}")
            .post("/api/notifications")
        .then().statusCode(201)
            .body("warnings[0]", allOf(containsString(said), containsString("notification.mail.given-up")));
    }

    @Test @Order(3)
    void list_is_tenant_bound() {
        asAdmin(TENANT).get("/api/notifications")
        .then().statusCode(200)
            .body("find { it.recipient == 'adv@client.example' }.eventPattern", equalTo("decision.*"));
        asAdmin("7002").get("/api/notifications")
        .then().statusCode(200)
            .body("find { it.recipient == 'adv@client.example' }", nullValue());
    }

    // ── entity_filter: a filter no event can carry is refused (#504) ────────────

    @Test @Order(3)
    void entity_filter_naming_a_table_that_emits_is_201() {
        asAdmin(TENANT)
            .body("{\"eventPattern\":\"data.row.changed\",\"recipient\":\"a@b.c\","
                + "\"entityFilter\":\"connector.t_notif_demo\"}")
            .post("/api/notifications")
        .then().statusCode(201)
            .body("entityFilter", equalTo("connector.t_notif_demo"));
    }

    @Test @Order(3)
    void entity_filter_naming_a_registered_hybrid_table_is_201() {
        asAdmin(TENANT)
            .body("{\"eventPattern\":\"data.row.changed\",\"recipient\":\"a@b.c\","
                + "\"entityFilter\":\"ext.notif_hybrid\"}")
            .post("/api/notifications")
        .then().statusCode(201)
            .body("entityFilter", equalTo("ext.notif_hybrid"));
    }

    @Test @Order(3)
    void entity_filter_no_event_can_carry_is_refused() {
        // The entity of a data.row.changed is the table FQN the row writers stage, so
        // `t_notif_demo` and `customers` match nothing — for ever, silently, and RowEventGate
        // consults the same column, so the event is never even staged.
        for (String filter : new String[] {"t_notif_demo", "connector.t_absent", "customers", "ext.absent"}) {
            asAdmin(TENANT)
                .body("{\"eventPattern\":\"data.row.changed\",\"recipient\":\"a@b.c\","
                    + "\"entityFilter\":\"" + filter + "\"}")
                .post("/api/notifications")
            .then().statusCode(400)
                .body("error", containsString(filter))
                // A hybrid table lives in the schema its target names, not only in ext (#1816).
                .body("error", containsString(
                    "a hybrid table, <schema>.<name>, usually ext.<name>"
                        + " (a REST endpoint's target or a one-shot ingest)"));
        }
    }

    @Test @Order(3)
    void entity_filter_on_another_event_family_is_left_alone() {
        // The entity of a decision.dormant.* is the workflow's watched table, which may be a fused
        // view — a family this door cannot judge, so it does not pretend to. Refusing here would
        // have been a false refusal of a legitimate subscription.
        asAdmin(TENANT)
            .body("{\"eventPattern\":\"decision.dormant.commandes\",\"recipient\":\"a@b.c\","
                + "\"entityFilter\":\"connector.v_commande\"}")
            .post("/api/notifications")
        .then().statusCode(201)
            .body("entityFilter", equalTo("connector.v_commande"));
    }

    @Test @Order(3)
    void a_misspelt_key_is_refused_by_name_and_stores_nothing() {
        // `entity_filter` for `entityFilter` used to be dropped: the rule was stored with no
        // filter and mailed every table's events, with a clean 201.
        asAdmin(TENANT)
            .body("{\"eventPattern\":\"data.row.changed\",\"recipient\":\"a@b.c\","
                + "\"entity_filter\":\"connector.t_notif_demo\"}")
            .post("/api/notifications")
        .then().statusCode(400)
            .contentType("application/json")
            .body("error", containsString("unknown key: entity_filter —"))
            .body("error", containsString("entityFilter"))
            .body("error", not(containsString("connector.t_notif_demo")));

        asAdmin(TENANT).get("/api/notifications")
        .then().statusCode(200)
            .body("find { it.recipient == 'a@b.c' }", nullValue());
    }

    @Test @Order(3)
    void without_a_tenant_a_malformed_body_is_still_401_not_400() {
        // The order is the assertion: an unauthenticated caller must not be able to tell a
        // malformed body from a well-formed one. Copilot caught this on #510 — the same rule the
        // schema-card door and both process write doors already follow.
        given().header("Content-Type", "application/json").body("{}")
            .post("/api/notifications")
        .then().statusCode(401);
    }

    @Test @Order(4)
    void delete_is_204_and_removes() {
        asAdmin(TENANT).delete("/api/notifications/" + createdId).then().statusCode(204);
        asAdmin(TENANT).get("/api/notifications")
        .then().body("find { it.recipient == 'adv@client.example' }", nullValue());
    }
}
