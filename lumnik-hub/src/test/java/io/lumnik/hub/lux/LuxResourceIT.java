package io.lumnik.hub.lux;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.auth.NoBypassOidcProfile;
import io.lumnik.hub.connector.api.types.RunStatus;
import io.lumnik.hub.lux.LuxChain.Chain;
import io.lumnik.hub.metric.MetricCompiler;
import io.lumnik.hub.testsupport.YamlBody;
import io.quarkus.agroal.DataSource;
import io.quarkus.arc.ClientProxy;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.jboss.logmanager.ExtLogRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.StreamSupport;

import static io.lumnik.hub.lux.LuxContract.answer;
import static io.lumnik.hub.lux.LuxContract.rule;
import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;

/**
 * #2336: {@code GET /api/platform/lux}, Lux's answer — the business verdict and the trust verdict of each vital, side
 * by side, never flattened, with the attestation path of every doubt, narrowed to what the caller may know. Each chain
 * is built as an integrator builds it ({@link LuxChain}); every answer is checked against the contract's schema
 * ({@link LuxContract}).
 */
@QuarkusTest
@TestProfile(NoBypassOidcProfile.class)
class LuxResourceIT {

    private static final Function<RequestSpecification, RequestSpecification> AS =
        r -> r.auth().oauth2(NoBypassOidcProfile.token(Set.of("lm_integrator", "lm_admin"), null, 1L));
    private static final String SCOPE_REFUSAL = "{\"error\":\"scope not granted\"}";
    private static final ZoneId PARIS = ZoneId.of("Europe/Paris");
    private static final LocalDate MONDAY = LocalDate.of(2026, 11, 30);
    private static final String LUX = "/api/platform/lux";

    @Inject LuxChain chains;
    @Inject LuxTrustReader trust;
    @Inject @DataSource("admin") AgroalDataSource admin;

    @TempDir Path dir;

    /** Every vital a test applied, dropped after it: registered before its apply. */
    private final List<String> vitals = new ArrayList<>();
    /** What a test made by hand beside its chains, undone after it: each statement registered before what it undoes. */
    private final List<String> undo = new ArrayList<>();

    @AfterEach
    void drop() {
        vitals.forEach(v -> execSql(admin, "DELETE FROM core.vital_manifest WHERE name = '" + v + "'"));
        undo.forEach(sql -> execSql(admin, sql));
        chains.dropAll();
    }

    /** The spec's scenario: day 1 the file comes, day 2 it does not, day 3 it comes late. */
    @Test
    void theMorningTheExportDidNotCome() {
        String by = LuxChain.inTwelveHours();
        Chain c = chains.csv(1L, name(), dir, by, "Europe/Paris", AS);
        vital(c, "overdue-share");

        // day 1: the export came before its deadline, nothing overdue
        chains.deliver(c, "code,status\nA1,open\nA2,open\n", Instant.now().minusSeconds(600));
        assertThat(chains.run(c)).isInstanceOf(RunStatus.Completed.class);
        chains.publish(c);

        JsonNode day1 = rule(integrator(1L), "overdue-share");
        assertThat(day1.path("id").asText()).isEqualTo("vital:overdue-share");
        assertThat(day1.path("metric").asText()).isEqualTo("metric:" + c.metric());
        assertThat(day1.at("/business/state").asText()).isEqualTo("healthy");
        assertThat(day1.at("/business/reason").asText()).isEqualTo("rule.healthy");
        assertThat(day1.at("/business/policy/name").asText()).isEqualTo("overdue-share");
        assertThat(day1.at("/business/policy/owner").asText()).isEqualTo("Credit management");
        assertThat(day1.at("/business/evaluatedOn/generation").isIntegralNumber()).isTrue();
        assertThat(day1.at("/trust/state").asText()).isEqualTo("attested");
        assertThat(day1.at("/trust/attestedUntil").asText()).isNotEmpty();
        assertThat(day1.at("/trust/reasons")).isEmpty();
        assertThat(day1.at("/trust/omitted").asInt()).isZero();
        assertConfirmed(day1, "healthy", true);

        // day 2: no file — the connector looked after Tuesday's deadline and found Monday's
        chains.judgedLastOnMonday(c.endpoint(), deadline(MONDAY, by).toString(), true);
        chains.sweep(Instant.now());

        JsonNode day2 = rule(integrator(1L), "overdue-share");
        assertThat(day2.at("/trust/state").asText()).isEqualTo("late");
        assertThat(day2.at("/trust/reasons")).hasSize(1);
        JsonNode missed = day2.at("/trust/reasons/0");
        assertThat(missed.path("code").asText()).isEqualTo("delivery.missed");
        assertThat(missed.path("component").asText()).isEqualTo(endpoint(c));
        assertThat(Instant.parse(missed.path("since").asText())).isEqualTo(deadline(MONDAY.plusDays(1), by));
        assertThat(missed.path("zone").asText()).isEqualTo("Europe/Paris");
        assertThat(missed.path("judgedAt").asText()).isNotEmpty();
        assertThat(texts(missed.path("path"))).containsExactly("vital:overdue-share", "metric:" + c.metric(),
            "entity:" + c.entity(), "table:connector." + c.table(), endpoint(c));
        assertThat(day2.at("/business/state").asText()).as("yesterday's result").isEqualTo("healthy");
        assertConfirmed(day2, "healthy", false);

        // day 3: the late file closes the streak; the result does not hold it yet
        chains.deliver(c, "code,status\nA1,open\nA2,open\nA3,open\n", Instant.now().minusSeconds(60));
        assertThat(chains.run(c)).isInstanceOf(RunStatus.Completed.class);

        JsonNode behind = rule(integrator(1L), "overdue-share");
        assertThat(behind.at("/trust/state").asText()).isEqualTo("unknown");
        assertThat(behind.at("/trust/reasons")).hasSize(1);
        assertThat(behind.at("/trust/reasons/0/code").asText()).isEqualTo("result.behind");
        assertThat(behind.at("/trust/reasons/0/component").asText()).isEqualTo("table:connector." + c.table());
        assertConfirmed(behind, "healthy", false);

        chains.publish(c);

        JsonNode confirmed = rule(integrator(1L), "overdue-share");
        assertThat(confirmed.at("/trust/state").asText()).isEqualTo("attested");
        assertConfirmed(confirmed, "healthy", true);
    }

    /** #2695: the same morning, told to the business user of the scope: codes and dates, and no technical name. */
    @Test
    void theBusinessUserReadsTheMissedMorningWithoutATechnicalName() {
        Chain c = missedOnTuesday();
        vital(c, c.name());

        Response read = boundUser(c.scope()).get("/api/lux?scope=" + c.scope());
        read.then().statusCode(200);
        JsonNode vital = read.as(JsonNode.class).at("/vitals/0");
        JsonNode integrators = rule(integrator(1L), c.name());

        assertThat(read.as(JsonNode.class).path("vitals")).hasSize(1);
        assertThat(vital.path("name").asText()).isEqualTo(c.name());
        assertThat(vital.path("business").asText()).isEqualTo(integrators.at("/business/state").asText());
        assertThat(vital.path("trust").asText()).isEqualTo("late");
        assertThat(vital.path("confirmed").asBoolean()).isFalse();
        assertThat(vital.path("dataAsOf")).isEqualTo(integrators.at("/trust/attestedUntil"));
        assertThat(vital.path("owner").asText()).isEqualTo("Credit management");
        assertThat(vital.at("/doubts/0/code").asText()).isEqualTo("delivery.missed");
        assertThat(vital.at("/doubts/0/since")).isEqualTo(integrators.at("/trust/reasons/0/since"));
        assertThat(vital.at("/doubts/0/zone").asText()).isEqualTo("Europe/Paris");
        assertThat(read.asString()).doesNotContain("endpoint:", "table:", "entity:", "generation", "path", c.table());
    }

    /** An app shows its scope's rules only, whatever else the caller holds; a scope not held is refused. */
    @Test
    void theBusinessDoorKeepsToTheScopeAsked() {
        Chain mine = missedOnTuesday();
        Chain other = missedOnTuesday();
        vital(mine, mine.name());
        vital(other, other.name());

        assertThat(businessNames(boundUser(mine.scope(), other.scope()), "?scope=" + mine.scope()))
            .containsExactly(mine.name());
        assertThat(businessNames(boundUser(mine.scope()), "")).containsExactly(mine.name());
        assertThat(businessNames(user(), "")).contains(mine.name(), other.name());
        for (String door : List.of("/api/lux", "/api/vitals")) {
            boundUser(mine.scope()).get(door + "?scope=" + other.scope()).then().statusCode(403)
                .body(equalTo(SCOPE_REFUSAL));
            for (String bad : List.of("?scope=", "?scope=%20", "?scope=%20a%20", "?scope=A", "?scope=a&scope=b"))
                user().get(door + bad).then().statusCode(400);
        }
        assertThat(boundUser(mine.scope(), other.scope()).get("/api/vitals?scope=" + mine.scope()).then()
            .statusCode(200).extract().jsonPath().getList("name")).containsExactly(mine.name());
    }

    private static List<String> businessNames(RequestSpecification caller, String query) {
        return caller.get("/api/lux" + query).then().statusCode(200).extract().jsonPath().getList("vitals.name");
    }

    /** The schema bites: a late answer, a cut one and an empty one hold; an answer bent out of the contract does not. */
    @Test
    void everyAnswerMatchesTheSchema() {
        Chain c = missedOnTuesday();
        vital(c, c.name());

        JsonNode full = answer(integrator(1L), LUX + "/" + c.name());
        answer(bound(c.scope()), LUX + "/" + c.name());
        answer(integrator(2L), LUX);

        assertThat(LuxContract.refusals(bent(full, "/rules/0/business", "state", "fine"))).isNotEmpty();
        assertThat(LuxContract.refusals(bent(full, "", "lux", "2"))).isNotEmpty();
        assertThat(LuxContract.refusals(bent(full, "/rules/0/trust/reasons/0", "code", "Delivery missed"))).isNotEmpty();
        assertThat(LuxContract.refusals(bent(full, "/rules/0/trust/reasons/0", "since", "2026-12-01 07:00")))
            .isNotEmpty();
        assertThat(LuxContract.refusals(without(full, "/rules/0/trust", "attestedUntil"))).isNotEmpty();
        assertThat(LuxContract.refusals(without(full, "/summary/trust", "failed"))).isNotEmpty();
        ObjectNode fromTheMetric = (ObjectNode) full.deepCopy();
        ((ArrayNode) fromTheMetric.at("/rules/0/trust/reasons/0/path")).remove(0);
        assertThat(LuxContract.refusals(fromTheMetric)).as("every path starts at the vital").isNotEmpty();
        ObjectNode unknownConfirmed = (ObjectNode) full.deepCopy();
        ((ObjectNode) unknownConfirmed.at("/rules/0/business")).put("state", "unknown");
        ((ObjectNode) unknownConfirmed.at("/rules/0")).put("confirmed", true);
        assertThat(LuxContract.refusals(unknownConfirmed)).as("an unknown verdict is never confirmed").isNotEmpty();
        assertThat(LuxContract.refusals(without(full, "/rules/0", "confirmed"))).as("a rule says confirmed")
            .isNotEmpty();
        assertThat(full.at("/rules/0/trust/state").asText()).isEqualTo("late");
        ObjectNode lateConfirmed = (ObjectNode) full.deepCopy();
        ((ObjectNode) lateConfirmed.at("/rules/0")).put("confirmed", true);
        assertThat(LuxContract.refusals(lateConfirmed)).as("only attested trust confirms").isNotEmpty();
        ObjectNode unknownField = (ObjectNode) full.deepCopy();
        ((ObjectNode) unknownField.at("/rules/0/trust")).put("later", 1);
        assertThat(LuxContract.refusals(unknownField)).as("a reader accepts fields it does not know").isEmpty();
    }

    /**
     * A run ends while an answer reads — committed on another connection between the digest's counts and the streams'
     * facts — and closes the missed streak. The answer reads one snapshot: the run still running, the delivery still
     * missed; never a healthy delivery over a result that does not hold the run's rows, which would read confirmed.
     */
    @Test
    void aRunEndingDuringAReadIsReadInOneSnapshot() {
        Chain c = missedOnTuesday();
        vital(c, c.name());
        UUID run = running(c);
        LuxTrustReader reader = ClientProxy.unwrap(trust);
        reader.betweenReads = () -> {
            execSql(admin, "UPDATE connector.connector_run SET status = 'Completed', ended_at = now(), "
                + "source_coverage_at = now() WHERE id = '" + run + "'");
            execSql(admin, "UPDATE connector.delivery_observation SET state = 'HEALTHY', streak_since = NULL, "
                + "streak_floor = NULL, decision_key = NULL, last_judged = now() WHERE endpoint_id = '" + c.endpoint()
                + "'");
        };
        JsonNode during;
        try {
            during = rule(integrator(1L), c.name());
        } finally {
            reader.betweenReads = () -> {};
        }

        assertThat(during.at("/trust/state").asText()).as(during.toString()).isEqualTo("late");
        assertThat(codes(during)).containsExactly("delivery.missed");
        assertConfirmed(during, "critical", false);
        // the run has ended: the next answer reads it whole — the delivery healthy, the result behind its rows
        assertThat(codes(rule(integrator(1L), c.name()))).containsExactly("result.behind");
    }

    /** A deadline passed and not judged: where {@code DeliveryJudgment.bringUpToDate} would replay, save and publish. */
    @Test
    void aReadWritesNothing() {
        Chain c = chains.csv(1L, name(), dir, "07:00", null, AS);
        chains.publish(c);
        chains.judgedLastOnMonday(c.endpoint(), "2026-11-30T07:00:00Z", true);
        vital(c, c.name());
        List<String> before = snapshot(c);

        JsonNode first = rule(integrator(1L), c.name());
        answer(integrator(1L), LUX);

        assertThat(first.at("/trust/reasons/0/code").asText()).isEqualTo("delivery.unchecked");
        assertThat(snapshot(c)).isEqualTo(before);
    }

    /** Each business unknown keeps its reason, and the trust beneath is still read and shown. */
    @Test
    void businessUnknowns() {
        Chain c = chains.csv(1L, name(), dir, LuxChain.inTwelveHours(), null, AS);
        chains.deliver(c, "code,status\nA1,open\nA2,open\n", Instant.now().minusSeconds(60));
        assertThat(chains.run(c)).isInstanceOf(RunStatus.Completed.class);
        vital(c, c.name());

        JsonNode none = rule(integrator(1L), c.name());
        assertUnknown(none, "result.none");
        assertThat(none.at("/business").has("evaluatedOn")).as("no result was read").isFalse();
        assertThat(none.at("/trust/state").asText()).isEqualTo("unknown");
        assertThat(codes(none)).containsExactly("attestation.none");
        assertThat(none.at("/trust/attestedUntil").isNull()).isTrue();

        // a measure with no value: overdue over a count of no line
        metric(c, "", "{ count: rows, where: [status=closed] }");
        chains.publish(c);
        JsonNode empty = rule(integrator(1L), c.name());
        assertUnknown(empty, "value.unknown");
        assertThat(empty.at("/business/evaluatedOn/generation").isIntegralNumber()).isTrue();
        assertThat(empty.at("/trust/state").asText()).isEqualTo("attested");
        assertConfirmed(empty, "unknown", false);

        // the read itself fails: its view gone under it; its WARN, written on a worker thread, names the tenant
        execSql(admin, "DROP VIEW " + MetricCompiler.viewName(c.metric()));
        JsonNode[] answered = new JsonNode[1];
        List<Warned> warned = warned(() -> answered[0] = rule(integrator(1L), c.name()));
        JsonNode failed = answered[0];
        assertThat(warned).anySatisfy(w -> {
            assertThat(w.message()).contains("evaluation.error on metric:" + c.metric() + ": the business read failed");
            assertThat(w.tenant()).isEqualTo("1");
        });
        assertUnknown(failed, "evaluation.error");
        assertThat(failed.at("/business").has("evaluatedOn")).isFalse();
        assertThat(codes(failed)).as("the trust, read on its own").containsExactly("attestation.none");

        // the metric no longer fits: grouped
        metric(c, "  by: [code]\n", "{ count: rows }");
        JsonNode grouped = rule(integrator(1L), c.name());
        assertUnknown(grouped, "policy.invalid");
        assertThat(grouped.at("/business").has("evaluatedOn")).isFalse();
        assertThat(grouped.at("/trust/state").asText()).isEqualTo("unknown");
        assertThat(codes(grouped)).containsExactly("attestation.none");

        // the metric is gone
        AS.apply(given()).delete("/api/metrics/" + c.metric()).then().statusCode(204);
        JsonNode gone = rule(integrator(1L), c.name());
        assertUnknown(gone, "policy.invalid");
        assertThat(gone.at("/trust/state").asText()).isEqualTo("unknown");
        assertThat(gone.at("/trust/reasons/0/code").asText()).isEqualTo("attestation.none");
        assertThat(texts(gone.at("/trust/reasons/0/path"))).containsExactly("vital:" + c.name(), "metric:" + c.metric());
    }

    /**
     * #2483 review: a vital without spec.unit wrote its thresholds in the unit its measure held then. The metric applied
     * again in another unit, its thresholds would change meaning in silence: the rule no longer fits until the vital is
     * applied again, read in the new unit.
     */
    @Test
    void aVitalWhoseMeasureMovedToAnotherUnitNoLongerFitsUntilAppliedAgain() {
        Chain c = chains.csv(1L, name(), dir, null, null, AS);
        chains.publish(c);
        vital(c, c.name());
        assertThat(Jdbc.queryOne(admin, "LuxResourceIT.measureUnit", "SELECT measure_unit FROM core.vital_manifest "
            + "WHERE name = ?", ps -> ps.setString(1, c.name()), rs -> rs.getString(1))).contains("ratio");

        metric(c, "", "{ count: rows }", "%");
        assertUnknown(rule(integrator(1L), c.name()), "policy.invalid");

        vital(c, c.name());   // applied again: its thresholds read in %
        assertThat(rule(integrator(1L), c.name()).at("/business/reason").asText()).isNotEqualTo("policy.invalid");
    }

    /**
     * The metric turns invalid — its Entity applied again without the column it reads — and its views are dropped: the
     * rule no longer fits it, said without a read, so without a WARN on every poll. A vital is refused over it.
     */
    @Test
    void anInvalidMetricIsPolicyInvalidAndRefusedAtApply() {
        Chain c = chains.csv(1L, name(), dir, null, null, AS);
        chains.publish(c);
        vital(c, c.name());
        AS.apply(given().config(YamlBody.CONFIG)).contentType("application/yaml").body("""
            kind: Entity
            name: %s
            scopes: [%s]
            match: [code]
            sources:
              - table: %s
                map: { code: code }
            """.formatted(c.entity(), c.scope(), c.table())).post("/api/entities/apply").then().statusCode(200);
        assertThat(Jdbc.queryOne(admin, "LuxResourceIT.status", "SELECT status FROM core.metric_manifest WHERE name = ?",
            ps -> ps.setString(1, c.metric()), rs -> rs.getString(1))).contains("invalid");

        JsonNode[] answered = new JsonNode[1];
        List<Warned> warned = warned(() -> answered[0] = rule(integrator(1L), c.name()));

        assertUnknown(answered[0], "policy.invalid");
        assertThat(answered[0].at("/business").has("evaluatedOn")).isFalse();
        assertThat(warned).isEmpty();
        String refused = AS.apply(given().config(YamlBody.CONFIG)).contentType("application/yaml").body("""
            apiVersion: apps.lumnik.io/v1
            kind: Vital
            metadata:
              name: %s
            spec:
              metric: %s
              measure: share
              above: { watch: 0.05, critical: 0.10 }
            """.formatted(c.name(), c.metric())).post("/api/vitals/apply").then().statusCode(400)
            .extract().path("error");
        assertThat(refused).isEqualTo("spec.metric: the metric is invalid");
    }

    /**
     * A digest the hub cannot read: the trust says so, on the metric, and keeps what it judged beneath — a missed
     * delivery stays late. The business verdict still stands.
     */
    @Test
    void anUnreadableDigestIsAnEvaluationError() {
        Chain c = missedOnTuesday();
        vital(c, c.name());
        execSql(admin, "UPDATE core.metric_generation SET mutations = '[]'::jsonb WHERE tenant_id = 1 AND metric = '"
            + c.metric() + "' AND current");

        JsonNode r = rule(integrator(1L), c.name());

        assertThat(r.at("/business/state").asText()).isEqualTo("critical");
        assertThat(r.at("/trust/state").asText()).isEqualTo("late");
        assertThat(codes(r)).containsExactly("delivery.missed", "evaluation.error");
        assertThat(r.at("/trust/reasons/0/component").asText()).isEqualTo(endpoint(c));
        assertThat(r.at("/trust/reasons/1/component").asText()).isEqualTo("metric:" + c.metric());
        assertThat(texts(r.at("/trust/reasons/1/path"))).containsExactly("vital:" + c.name(), "metric:" + c.metric());
        assertThat(r.toString()).doesNotContain("JSON");
        assertConfirmed(r, "critical", false);
    }

    @Test
    void aBoundIntegratorSeesItsScopesOnly() {
        Chain credit = chains.csv(1L, name(), dir, null, null, AS);
        Chain stock = chains.csv(1L, name(), dir, null, null, AS);
        vital(credit, credit.name());
        vital(stock, stock.name());

        JsonNode bound = answer(bound(credit.scope()), LUX);

        assertThat(ids(bound)).containsExactly("vital:" + credit.name());
        assertThat(bound.at("/summary/business/unknown").asInt()).isEqualTo(1);
        rule(bound(credit.scope()), credit.name());
        bound(credit.scope()).get(LUX + "/" + stock.name()).then().statusCode(403).body(equalTo(SCOPE_REFUSAL));
        assertThat(ids(answer(integrator(1L), LUX))).contains("vital:" + credit.name(), "vital:" + stock.name());
    }

    /** The source sits in a scope the caller does not hold: its lateness counts, nothing names it. */
    @Test
    void aHiddenSourceCountsButIsNotNamed() {
        Chain c = missedOnTuesday();
        vital(c, c.name());
        AS.apply(given()).contentType("application/json").body("[\"" + c.scope() + "\", \"" + c.scope() + "x\"]")
            .when().put("/api/platform/connectors/" + c.connector() + "/tags").then().statusCode(200);

        JsonNode r = rule(bound(c.scope()), c.name());

        assertThat(r.at("/trust/state").asText()).isEqualTo("late");
        assertThat(r.at("/trust/reasons")).hasSize(1);
        JsonNode missed = r.at("/trust/reasons/0");
        assertThat(missed.path("code").asText()).isEqualTo("delivery.missed");
        assertThat(Instant.parse(missed.path("since").asText())).isEqualTo(Instant.parse("2026-12-01T06:00:00Z"));
        assertThat(missed.has("component")).isFalse();
        assertThat(missed.has("zone")).isFalse();
        assertThat(missed.has("judgedAt")).isFalse();
        assertThat(texts(missed.path("path"))).containsExactly("vital:" + c.name(), "metric:" + c.metric(),
            "entity:" + c.entity());
        assertThat(r.toString()).doesNotContain("endpoint:", "table:", "connector:");
        // the unbound integrator holds every scope: the whole path
        JsonNode unbound = rule(integrator(1L), c.name());
        assertThat(unbound.at("/trust/reasons/0/component").asText()).isEqualTo(endpoint(c));
        assertThat(texts(unbound.at("/trust/reasons/0/path"))).containsExactly("vital:" + c.name(),
            "metric:" + c.metric(), "entity:" + c.entity(), "table:connector." + c.table(), endpoint(c));
        // a bound caller holding every tag of the connector is told as much: nothing over-hidden
        assertThat(rule(bound(c.scope(), c.scope() + "x"), c.name())).isEqualTo(unbound);
    }

    /** #2720: how many rows the Entity left out, for every reader of the metric; of which table, for who may know it. */
    @Test
    void whatTheEntityLeftOutNamesItsTableToWhoMayKnowIt() {
        Chain c = chains.csv(1L, name(), dir, null, null, AS);
        chains.deliver(c, "code,status\nA1,open\n,overdue\n", Instant.now().minusSeconds(60));
        assertThat(chains.run(c)).isInstanceOf(RunStatus.Completed.class);
        chains.publish(c);
        vital(c, c.name());
        AS.apply(given()).contentType("application/json").body("[\"" + c.scope() + "\", \"" + c.scope() + "x\"]")
            .when().put("/api/platform/connectors/" + c.connector() + "/tags").then().statusCode(200);

        String named = "[{\"table\":\"connector." + c.table() + "\",\"rows\":1,\"accepted\":false}]";
        String unnamed = "[{\"rows\":1,\"accepted\":false}]";
        assertThat(leftOut(reader(), c)).isEqualTo(named);
        assertThat(leftOut(reader(c.scope(), c.scope() + "x"), c)).isEqualTo(named);
        assertThat(leftOut(reader(c.scope()), c)).as("not every tag of its writer").isEqualTo(unnamed);
        assertThat(leftOut(boundUser(c.scope(), c.scope() + "x"), c)).as("no integrator").isEqualTo(unnamed);
        assertThat(rule(bound(c.scope()), c.name()).toString()).contains("content.rows-without-key")
            .doesNotContain("table:");
        assertThat(rule(bound(c.scope()), c.name()).at("/trust/reasons/0/count").asInt()).as("as the metric says it").isEqualTo(1);
    }

    /**
     * #2720: rows a source accepts lower nothing and stay told, beside the reasons and never among them: the figure is
     * confirmed, the count is there, and the table is named to who may know it.
     */
    @Test
    void acceptedRowsStayToldAndTheFigureIsConfirmed() {
        Chain c = chains.csv(1L, name(), dir, LuxChain.inTwelveHours(), null, AS);
        chains.deliver(c, "code,status\nA1,open\n,open\n", Instant.now().minusSeconds(60));
        assertThat(chains.run(c)).isInstanceOf(RunStatus.Completed.class);
        AS.apply(given().config(YamlBody.CONFIG)).contentType("application/yaml").body("""
            kind: Entity
            name: %s
            scopes: [%s]
            match: [code]
            sources:
              - table: %s
                map: { code: code, status: status }
                rows_without_key: accepted
            """.formatted(c.entity(), c.scope(), c.table())).post("/api/entities/apply").then().statusCode(200);
        chains.publish(c);
        vital(c, c.name());
        AS.apply(given()).contentType("application/json").body("[\"" + c.scope() + "\", \"" + c.scope() + "x\"]")
            .when().put("/api/platform/connectors/" + c.connector() + "/tags").then().statusCode(200);

        JsonNode r = rule(integrator(1L), c.name());
        assertThat(r.path("confirmed").asBoolean()).isTrue();
        assertThat(r.at("/trust/state").asText()).isEqualTo("attested");
        assertThat(r.at("/trust/reasons")).isEmpty();
        assertThat(r.at("/trust/accepted")).hasSize(1);
        JsonNode accepted = r.at("/trust/accepted/0");
        assertThat(accepted.path("code").asText()).isEqualTo("content.rows-without-key");
        assertThat(accepted.path("count").asInt()).isEqualTo(1);
        assertThat(accepted.path("component").asText()).isEqualTo("table:connector." + c.table());
        assertThat(texts(accepted.path("path"))).containsExactly("vital:" + c.name(), "metric:" + c.metric(),
            "entity:" + c.entity(), "table:connector." + c.table());

        assertThat(rule(bound(c.scope(), c.scope() + "x"), c.name()).at("/trust/accepted")).isEqualTo(r.at("/trust/accepted"));
        JsonNode hidden = rule(bound(c.scope()), c.name());
        assertThat(hidden.path("confirmed").asBoolean()).isTrue();
        assertThat(hidden.at("/trust/accepted/0/count").asInt()).isEqualTo(1);
        assertThat(hidden.toString()).as("not every tag of its writer").doesNotContain("table:");

        // the app's card: how many, of no named source, on a figure still confirmed
        Response app = boundUser(c.scope()).get("/api/lux?scope=" + c.scope());
        JsonNode card = app.then().statusCode(200).extract().as(JsonNode.class).at("/vitals/0");
        assertThat(card.path("confirmed").asBoolean()).isTrue();
        assertThat(card.path("doubts")).isEmpty();
        assertThat(card.path("accepted").toString()).isEqualTo("[{\"code\":\"content.rows-without-key\",\"count\":1}]");
        assertThat(app.asString()).doesNotContain("table:", "entity:", "path", c.table());
    }

    /** #2720: a source that is another Entity's view is known by that Entity's scopes, by Lux and by the metric alike. */
    @Test
    void aViewLeftOutOfIsNamedAlikeByBothDoors() {
        Chain c = chains.csv(1L, name(), dir, null, null, AS);
        chains.deliver(c, "code,status\nA1,open\nA2,\n", Instant.now().minusSeconds(60));
        assertThat(chains.run(c)).isInstanceOf(RunStatus.Completed.class);
        String over = c.name() + "_over";
        undo.add("DELETE FROM connector.entity_manifest WHERE name = '" + over + "'");
        undo.add("DROP VIEW IF EXISTS connector.v_" + over);
        undo.add("DROP VIEW IF EXISTS connector.metric_" + over + ", core.metric_compute_" + over);
        undo.add("DELETE FROM core.metric_manifest WHERE name = '" + over + "'");
        Collections.reverse(undo);
        yaml("/api/entities/apply", """
            kind: Entity
            name: %s
            scopes: [%s]
            match: [status]
            sources:
              - table: v_%s
                map: { status: status, code: code }
            """.formatted(over, c.scope(), c.entity()));
        yaml("/api/metrics/apply", """
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata: { name: %s }
            spec:
              scope: %s
              title: Over
              source: { entity: %s }
              materialize: true
              measures:
                lines: { count: rows }
            """.formatted(over, c.scope(), over));
        chains.publish(new Chain(1L, c.name(), null, null, null, false, c.table(), over, over, c.scope()));
        vitals.add(c.name());
        yaml("/api/vitals/apply", """
            apiVersion: apps.lumnik.io/v1
            kind: Vital
            metadata: { name: %s }
            spec: { metric: %s, measure: lines, above: { watch: 10, critical: 20 } }
            """.formatted(c.name(), over));

        assertThat(rule(bound(c.scope()), c.name()).toString()).contains("\"component\":\"entity:" + c.entity() + "\"");
        assertThat(reader(c.scope()).get("/api/metrics/" + over).then().statusCode(200).extract().as(JsonNode.class)
            .at("/materialization/leftOut").toString())
            .isEqualTo("[{\"table\":\"connector.v_" + c.entity() + "\",\"rows\":1,\"accepted\":false}]");
    }

    private static void yaml(String door, String body) {
        AS.apply(given().config(YamlBody.CONFIG)).contentType("application/yaml").body(body).post(door).then()
            .log().ifValidationFails().statusCode(200);
    }

    /** An integrator who reads the business doors too. */
    private static RequestSpecification reader(String... scopes) {
        Set<String> roles = new HashSet<>(Set.of("lm_integrator", "lm_user"));
        for (String s : scopes) roles.add("scope:" + s);
        return given().auth().oauth2(NoBypassOidcProfile.token(roles, null, 1L));
    }

    private static String leftOut(RequestSpecification as, Chain c) {
        return as.get("/api/metrics/" + c.metric()).then().statusCode(200).extract().as(JsonNode.class)
            .at("/materialization/leftOut").toString();
    }

    /**
     * A connector's name may hold a {@code /}: a hidden connector {@code <c>/x} writes the table the held connector
     * {@code <c>} writes. Its stream is judged by the connector the reader found it by, never by its id cut at a
     * {@code /}, which would read the held {@code <c>} and name the hidden one.
     */
    @Test
    void aHiddenWriterWhoseNameHoldsASlashIsNotNamed() {
        Chain c = chains.csv(1L, name(), dir, null, null, AS);
        String hidden = c.name() + "/x";
        UUID writer = UUID.randomUUID();
        UUID endpoint = UUID.randomUUID();
        undo.add("DELETE FROM connector.connector WHERE id = '" + writer + "'");
        execSql(admin, "INSERT INTO connector.connector (id, tenant_id, name, type_id, config, enabled, tags, sync_mode, "
            + "skip_policy) VALUES ('" + writer + "', 1, '" + hidden + "', 'jdbc-generic', '{}'::jsonb, true, ARRAY['"
            + c.scope() + "x'], 'Incremental', '{\"type\":\"SkipUpTo\",\"maxSkips\":1}'::jsonb)");
        execSql(admin, "INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, "
            + "schema_inferred, connector_id) VALUES (1, 'lux:" + writer + "', 'connector', '" + c.table() + "', '{}', '"
            + writer + "')");
        execSql(admin, "INSERT INTO connector.connector_endpoint (id, connector_id, tenant_id, name, path, config) "
            + "VALUES ('" + endpoint + "', '" + writer + "', 1, 'default', '/default', '{}'::jsonb)");
        execSql(admin, "INSERT INTO connector.endpoint_table (tenant_id, endpoint_id, table_schema, table_name) "
            + "VALUES (1, '" + endpoint + "', 'connector', '" + c.table() + "')");
        execSql(admin, "INSERT INTO connector.connector_run (tenant_id, connector_id, endpoint_id, status, sync_mode, "
            + "triggered_by, started_at, ended_at, source_coverage_at) VALUES (1, '" + writer + "', '" + endpoint
            + "', 'Completed', 'Incremental', 'test', now() - interval '2 minutes', now() - interval '1 minute', "
            + "now() - interval '1 hour')");
        chains.publish(c);
        vital(c, c.name());

        JsonNode r = rule(bound(c.scope()), c.name());

        assertThat(codes(r)).containsExactly("expectation.none", "expectation.none");
        assertThat(r.at("/trust/reasons/0/component").asText()).isEqualTo(endpoint(c));
        JsonNode other = r.at("/trust/reasons/1");
        assertThat(other.has("component")).as(r.toString()).isFalse();
        assertThat(texts(other.path("path"))).containsExactly("vital:" + c.name(), "metric:" + c.metric(),
            "entity:" + c.entity(), "table:connector." + c.table());
        assertThat(r.toString()).doesNotContain(hidden);
        // the unbound integrator holds every scope: both named
        assertThat(rule(integrator(1L), c.name()).at("/trust/reasons").toString())
            .contains("\"endpoint:" + hidden + "/default\"");
    }

    @Test
    void noVitalAnswersAnEmptyContract() {
        JsonNode empty = answer(integrator(2L), LUX);

        assertThat(empty.path("lux").asText()).isEqualTo("1");
        assertThat(empty.path("observedAt").asText()).isNotEmpty();
        assertThat(empty.path("rules")).isEmpty();
        assertThat(texts(empty.at("/summary/business").fieldNames()))
            .containsExactly("healthy", "watch", "critical", "unknown");
        assertThat(texts(empty.at("/summary/trust").fieldNames()))
            .containsExactly("attested", "unwatched", "unknown", "late", "failed");
        empty.at("/summary/business").forEach(n -> assertThat(n.asInt()).isZero());
        empty.at("/summary/trust").forEach(n -> assertThat(n.asInt()).isZero());
    }

    @ParameterizedTest
    @ValueSource(strings = {"%20x", "X", "%20%20", "%20%20%20", "%20x%20"})
    void malformedNamesAreRefused(String name) {
        integrator(1L).get(LUX + "/" + name).then().statusCode(400);
    }

    /** The integrator door: an app user is refused, the list and one rule alike. */
    @Test
    void aLuxUserIsRefused() {
        user().get(LUX).then().statusCode(403);
        user().get(LUX + "/overdue-share").then().statusCode(403);
    }

    @Test
    void anAbsentVitalIsNotFound() {
        integrator(1L).get(LUX + "/" + name()).then().statusCode(404);
    }

    /** A chain whose delivery, expected at 07:00 in Paris, was missed on Tuesday 1 December: the spec's day 2. */
    private Chain missedOnTuesday() {
        Chain c = chains.csv(1L, name(), dir, "07:00", "Europe/Paris", AS);
        chains.publish(c);
        chains.judgedLastOnMonday(c.endpoint(), "2026-11-30T06:00:00Z", true);   // 07:00 in Paris
        chains.sweep(Instant.now());   // its one run looked after Tuesday's deadline, and found Sunday's file
        return c;
    }

    /** A run of the chain's endpoint still Running, which has mutated its table: its id. */
    private UUID running(Chain c) {
        UUID run = Jdbc.queryOne(admin, "LuxResourceIT.running", "INSERT INTO connector.connector_run (tenant_id, "
            + "connector_id, endpoint_id, status, sync_mode, triggered_by, started_at) VALUES (1, ?, ?, 'Running', "
            + "'Incremental', 'test', now()) RETURNING id", ps -> {
                ps.setObject(1, c.connector());
                ps.setObject(2, c.endpoint());
            }, rs -> rs.getObject(1, UUID.class)).orElseThrow();
        execSql(admin, "INSERT INTO connector.run_table_mutation (tenant_id, run_id, table_schema, table_name, "
            + "rows_written) VALUES (1, '" + run + "', 'connector', '" + c.table() + "', 1)");
        return run;
    }

    /** A vital over the chain's {@code share}: watch past 5 %, critical past 10 %. */
    private void vital(Chain c, String name) {
        vitals.add(name);
        AS.apply(given().config(YamlBody.CONFIG)).contentType("application/yaml").body("""
            apiVersion: apps.lumnik.io/v1
            kind: Vital
            metadata:
              name: %s
            spec:
              metric: %s
              measure: share
              owner: Credit management
              above: { watch: 0.05, critical: 0.10 }
            """.formatted(name, c.metric())).post("/api/vitals/apply").then().statusCode(200);
    }

    /** The chain's metric applied again, its {@code lines} as given, grouped by {@code by} (a spec line, or empty). */
    private void metric(Chain c, String by, String lines) {
        metric(c, by, lines, "ratio");
    }

    /** {@link #metric(Chain, String, String)}, its {@code share} declared in {@code shareUnit}. */
    private void metric(Chain c, String by, String lines, String shareUnit) {
        AS.apply(given().config(YamlBody.CONFIG)).contentType("application/yaml").body("""
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: %s
            spec:
              scope: %s
              title: Overdue share
              source:
                entity: %s
              materialize: true
            %s  measures:
                lines: %s
                overdue: { count: rows, where: [status=overdue] }
                share: { formula: "overdue / lines", unit: "%s" }
            """.formatted(c.metric(), c.scope(), c.entity(), by, lines, shareUnit)).post("/api/metrics/apply")
            .then().statusCode(200);
    }

    private static RequestSpecification integrator(long tenant) {
        return given().auth().oauth2(NoBypassOidcProfile.token(Set.of("lm_integrator"), null, tenant));
    }

    private static RequestSpecification user() {
        return given().auth().oauth2(NoBypassOidcProfile.token(Set.of("lm_user"), null, 1L));
    }

    private static RequestSpecification bound(String... scopes) {
        return holding("lm_integrator", scopes);
    }

    private static RequestSpecification boundUser(String... scopes) {
        return holding("lm_user", scopes);
    }

    private static RequestSpecification holding(String role, String... scopes) {
        Set<String> roles = new HashSet<>(Set.of(role));
        for (String s : scopes) roles.add("scope:" + s);
        return given().auth().oauth2(NoBypassOidcProfile.token(roles, null, 1L));
    }

    /** The deadline {@code by} (HH:mm) in Paris on {@code day}. */
    private static Instant deadline(LocalDate day, String by) {
        return ZonedDateTime.of(day, LocalTime.parse(by), PARIS).toInstant();
    }

    /** #2428: the business word once, in {@code business}; {@code confirmed} beside it, no third verdict. */
    private static void assertConfirmed(JsonNode rule, String business, boolean confirmed) {
        assertThat(rule.at("/business/state").asText()).isEqualTo(business);
        assertThat(rule.path("confirmed").isBoolean()).isTrue();
        assertThat(rule.path("confirmed").asBoolean()).isEqualTo(confirmed);
        assertThat(rule.has("effective")).as("no fused verdict").isFalse();
    }

    private static void assertUnknown(JsonNode rule, String reason) {
        assertThat(rule.at("/business/reason").asText()).isEqualTo(reason);
        assertConfirmed(rule, "unknown", false);
    }

    private static List<String> codes(JsonNode rule) {
        return StreamSupport.stream(rule.at("/trust/reasons").spliterator(), false)
            .map(r -> r.path("code").asText()).toList();
    }

    /** A line {@link LuxService} wrote at WARN or above, and the tenant its MDC carried ({@code %X{tenantId}}). */
    private record Warned(String message, String tenant) {}

    /** Runs {@code action} with a probe on {@link LuxService}'s logger: what it warned, with each line's tenant. */
    private static List<Warned> warned(Runnable action) {
        List<Warned> lines = new CopyOnWriteArrayList<>();
        Logger log = Logger.getLogger(LuxService.class.getName());
        Handler probe = new Handler() {
            @Override public void publish(LogRecord r) {
                if (!(r instanceof ExtLogRecord ext)) {
                    throw new AssertionError("the probe needs jboss-logmanager records (MDC); got " + r.getClass());
                }
                if (r.getLevel().intValue() >= Level.WARNING.intValue()) {
                    lines.add(new Warned(ext.getFormattedMessage(), ext.getMdc("tenantId")));
                }
            }
            @Override public void flush() {}
            @Override public void close() {}
        };
        log.addHandler(probe);
        try {
            action.run();
        } finally {
            log.removeHandler(probe);
        }
        return List.copyOf(lines);
    }

    private static List<String> ids(JsonNode answer) {
        return StreamSupport.stream(answer.path("rules").spliterator(), false).map(r -> r.path("id").asText()).toList();
    }

    private static List<String> texts(JsonNode array) {
        return StreamSupport.stream(array.spliterator(), false).map(JsonNode::asText).toList();
    }

    private static List<String> texts(Iterator<String> names) {
        List<String> out = new ArrayList<>();
        names.forEachRemaining(out::add);
        return out;
    }

    /** {@code answer} with the field {@code field} of the object at {@code at} set to {@code value}. */
    private static JsonNode bent(JsonNode answer, String at, String field, String value) {
        ObjectNode copy = (ObjectNode) answer.deepCopy();
        ((ObjectNode) (at.isEmpty() ? copy : copy.at(at))).put(field, value);
        return copy;
    }

    private static JsonNode without(JsonNode answer, String at, String field) {
        ObjectNode copy = (ObjectNode) answer.deepCopy();
        ((ObjectNode) copy.at(at)).remove(field);
        return copy;
    }

    private static String endpoint(Chain c) {
        return "endpoint:" + c.name() + "/default";
    }

    private static String name() {
        return "lux" + Long.toString(System.nanoTime() & Long.MAX_VALUE, 36);
    }

    /** The rows a judgment or a build would write for this chain, each table's as text. */
    private List<String> snapshot(Chain c) {
        return List.of(
            rows("connector.delivery_observation x WHERE x.connector_id = '" + c.connector() + "'"),
            rows("core.event_outbox x WHERE x.tenant_id = 1 AND x.event_type = 'decision.freshness." + c.name() + "'"),
            rows("connector.connector_run x WHERE x.connector_id = '" + c.connector() + "'"),
            rows("core.metric_generation x WHERE x.metric = '" + c.metric() + "'"));
    }

    private String rows(String from) {
        return Jdbc.queryOne(admin, "LuxResourceIT.rows", "SELECT coalesce(string_agg(x::text, E'\\n' "
            + "ORDER BY x::text), '') FROM " + from, ps -> { }, rs -> rs.getString(1)).orElseThrow();
    }
}
