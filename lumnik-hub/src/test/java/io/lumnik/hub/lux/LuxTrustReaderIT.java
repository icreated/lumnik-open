package io.lumnik.hub.lux;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.api.types.RunStatus;
import io.lumnik.hub.lux.LuxChain.Chain;
import io.lumnik.hub.lux.LuxTrustReader.MetricTarget;
import io.lumnik.hub.lux.LuxTrustReader.TrustRead;
import io.lumnik.hub.metric.Availability;
import io.lumnik.hub.metric.MetricFreshness;
import io.lumnik.hub.metric.MetricMutations.Digest;
import io.lumnik.hub.metric.MetricReader;
import io.lumnik.hub.metric.MetricWatermark;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.sql.Connection;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.equalTo;

/**
 * #2336: the trust of a result, read from the streams beneath it — each one's delivery, last run and attestation — on
 * the caller's admin connection, writing nothing. Each case builds its chain as an integrator would ({@link LuxChain})
 * and reads the result the business verdict read ({@link MetricReader}).
 */
@QuarkusTest
class LuxTrustReaderIT {

    private static final Function<RequestSpecification, RequestSpecification> AS =
        r -> r.headers(TestIdentity.tenantAndUser(1));

    @Inject LuxChain chains;
    @Inject LuxTrustReader trust;
    @Inject MetricReader reader;
    @Inject @DataSource("admin") AgroalDataSource admin;

    @TempDir Path dir;

    /** What a test made beside its chains, undone after it: each statement registered before what it undoes. */
    private final List<String> undo = new ArrayList<>();

    @AfterEach
    void drop() {
        undo.forEach(sql -> execSql(admin, sql));
        chains.dropAll();
    }

    @Test
    void onTimeAndComputedIsAttested() {
        Chain c = chain(LuxChain.inTwelveHours(), null);
        chains.deliver(c, "code,status\nA1,open\nA2,open\n", Instant.now().minusSeconds(60));
        assertThat(chains.run(c)).isInstanceOf(RunStatus.Completed.class);
        chains.publish(c);
        MetricTarget t = target(c);

        TrustRead r = read(1L, t);

        assertThat(r.state()).isEqualTo(TrustState.ATTESTED);
        assertThat(codes(r)).containsExactly("delivery.healthy");
        assertThat(r.attestedUntil()).isNotNull().isEqualTo(t.asOf());
    }

    @Test
    void aMissedDeadlineIsLate() {
        Chain c = chain("07:00", "Europe/Paris");
        chains.publish(c);
        chains.judgedLastOnMonday(c.endpoint(), "2026-11-30T06:00:00Z", true);   // 07:00 in Paris
        chains.sweep(Instant.now());   // its one run looked after Tuesday's deadline, and found Sunday's file

        TrustRead r = read(1L, target(c));

        assertThat(r.state()).isEqualTo(TrustState.LATE);
        TrustReason missed = only(r, endpoint(c, "default"));
        assertThat(missed.code()).isEqualTo("delivery.missed");
        assertThat(missed.since()).isEqualTo(Instant.parse("2026-12-01T06:00:00Z"));
        assertThat(missed.zone()).isEqualTo("Europe/Paris");
        assertThat(missed.judgedAt()).isNotNull().isAfterOrEqualTo(missed.since());
        assertThat(missed.path()).containsExactly("metric:" + c.metric(), "entity:" + c.entity(),
            "table:connector." + c.table(), endpoint(c, "default"));
    }

    /** #2574: a pause and a resume do not deliver the file — the miss judged before them is still late. */
    @Test
    void aMissIsStillLateAfterAPauseAndAResume() {
        Chain c = chain("07:00", "Europe/Paris");
        chains.publish(c);
        chains.judgedLastOnMonday(c.endpoint(), "2026-11-30T06:00:00Z", true);
        chains.sweep(Instant.now());
        for (String door : List.of("pause", "resume")) {
            AS.apply(given()).when().post("/api/platform/connectors/" + c.connector() + "/" + door)
                .then().statusCode(200);
        }
        chains.sweep(Instant.now());

        TrustRead r = read(1L, target(c));

        assertThat(r.state()).isEqualTo(TrustState.LATE);
        TrustReason missed = only(r, endpoint(c, "default"));
        assertThat(missed.code()).isEqualTo("delivery.missed");
        assertThat(missed.since()).isEqualTo(Instant.parse("2026-12-01T06:00:00Z"));
    }

    @Test
    void aDisabledEndpointIsUnwatched() {
        Chain c = chain("07:00", null);
        chains.publish(c);
        AS.apply(given()).contentType("application/json").body("{\"enabled\": false}")
            .when().put("/api/platform/connectors/" + c.connector() + "/endpoints/" + c.endpoint())
            .then().statusCode(200);

        TrustRead r = read(1L, target(c));

        assertThat(r.state()).isEqualTo(TrustState.UNWATCHED);
        assertThat(codes(r)).containsExactly("delivery.suspended");
    }

    @Test
    void aDeadlineNotJudgedYetIsUnknown() {
        Chain c = chain("07:00", null);
        chains.publish(c);
        chains.judgedLastOnMonday(c.endpoint(), "2026-11-30T07:00:00Z", false);

        TrustRead r = read(1L, target(c));

        assertThat(r.state()).isEqualTo(TrustState.UNKNOWN);
        assertThat(codes(r)).containsExactly("delivery.unchecked");
        assertThat(only(r, endpoint(c, "default")).since()).isEqualTo(Instant.parse("2026-12-01T07:00:00Z"));
    }

    @Test
    void aFailedLastRunIsFailed() {
        Chain c = chain(LuxChain.inTwelveHours(), null);
        chains.publish(c);
        Instant started = Instant.now().truncatedTo(ChronoUnit.MICROS);   // after the chain's own run
        run(c.connector(), c.endpoint(), "Failed", started, null);

        TrustRead r = read(1L, target(c));

        assertThat(r.state()).isEqualTo(TrustState.FAILED);
        assertThat(codes(r)).containsExactly("run.failed", "delivery.healthy");
        assertThat(r.reasons().get(0).since()).as("when it ended").isEqualTo(started.plusSeconds(60));
    }

    /**
     * #2432: a last run that did not read everything, or is not sure it read it right, leaves the stream unknown —
     * never attested, so never confirmed — whatever the delivery says.
     */
    @Test
    void aPartialLastRunIsNeverAttested() {
        Chain c = chain(LuxChain.inTwelveHours(), null);
        chains.publish(c);
        assertThat(read(1L, target(c)).state()).as("before: the chain's own run attests").isEqualTo(TrustState.ATTESTED);
        Instant started = Instant.now().truncatedTo(ChronoUnit.MICROS);   // after the chain's own run
        run(c.connector(), c.endpoint(), "Partial", started, null);

        TrustRead r = read(1L, target(c));

        assertThat(r.state()).isEqualTo(TrustState.UNKNOWN);
        assertThat(codes(r)).containsExactly("run.partial", "delivery.healthy");
        assertThat(r.reasons().get(0).since()).as("when it ended").isEqualTo(started.plusSeconds(60));
    }

    /** #2432: a run cancelled while it read stopped before the end, as a Partial one may: unknown. */
    @Test
    void aCancelledLastRunThatRanIsNeverAttested() {
        Chain c = chain(LuxChain.inTwelveHours(), null);
        chains.publish(c);
        run(c.connector(), c.endpoint(), "Cancelled", Instant.now().truncatedTo(ChronoUnit.MICROS), null);

        TrustRead r = read(1L, target(c));

        assertThat(r.state()).isEqualTo(TrustState.UNKNOWN);
        assertThat(codes(r)).containsExactly("run.cancelled", "delivery.healthy");
    }

    /**
     * #2432 review: a run that never ran — a scheduler re-fire skipped while a run held the endpoint, a run ended in the
     * queue — is stored Cancelled, started later than the run it skipped. It says nothing of the source: it hides no
     * Partial, and no failure either.
     */
    @ParameterizedTest
    @CsvSource({"Partial, run.partial", "Failed, run.failed"})
    void aRunThatNeverRanHidesNothing(String status, String code) {
        Chain c = chain(LuxChain.inTwelveHours(), null);
        chains.publish(c);
        Instant started = Instant.now().truncatedTo(ChronoUnit.MICROS);
        run(c.connector(), c.endpoint(), status, started, null);
        neverRan(c.connector(), c.endpoint(), started.plusSeconds(30));   // skipped while it ran

        TrustRead r = read(1L, target(c));

        assertThat(codes(r)).containsExactly(code, "delivery.healthy");
    }

    @Test
    void aCompletedRunAfterAPartialOneAttestsAgain() {
        Chain c = chain(LuxChain.inTwelveHours(), null);
        chains.publish(c);
        Instant started = Instant.now().truncatedTo(ChronoUnit.MICROS);
        run(c.connector(), c.endpoint(), "Partial", started, null);
        run(c.connector(), c.endpoint(), "Completed", started.plusSeconds(120), null);

        TrustRead r = read(1L, target(c));

        assertThat(r.state()).isEqualTo(TrustState.ATTESTED);
        assertThat(codes(r)).containsExactly("delivery.healthy");
    }

    /**
     * #2441: a row a run of the stream lost waits in the dead letters until a person replays or discards it. A later
     * run that ends well does not bring it back: the stream stays unknown.
     */
    @Test
    void aRowLostByAnOlderRunKeepsTheStreamUnknown() {
        Chain c = chain(LuxChain.inTwelveHours(), null);
        chains.publish(c);
        Instant started = Instant.now().truncatedTo(ChronoUnit.MICROS);
        UUID lost = run(c.connector(), c.endpoint(), "Completed", started, null);
        deadLetter(c.connector(), c.endpoint(), lost, "MalformedSource");
        run(c.connector(), c.endpoint(), "Completed", started.plusSeconds(120), null);

        TrustRead r = read(1L, target(c));

        assertThat(r.state()).isEqualTo(TrustState.UNKNOWN);
        assertThat(codes(r)).containsExactly("content.rows-lost", "delivery.healthy");
        assertThat(r.reasons().get(0).path()).containsExactly("metric:" + c.metric(), "entity:" + c.entity(),
            "table:connector." + c.table(), endpoint(c, "default"));
    }

    /**
     * #2441: what lifts the debt is a person's act on the row, through its door — marked replayed by the run that
     * carried it again, or discarded — or its erasure; never a run.
     */
    @ParameterizedTest
    @ValueSource(strings = {"replayed", "discard", "erased"})
    void aRowAPersonResolvedIsNoDebt(String how) {
        Chain c = chain(LuxChain.inTwelveHours(), null);
        chains.publish(c);
        Instant started = Instant.now().truncatedTo(ChronoUnit.MICROS);
        UUID letter = deadLetter(c.connector(), c.endpoint(),
            run(c.connector(), c.endpoint(), "Completed", started, null), "MappingFailed");
        assertThat(read(1L, target(c)).state()).as("before: the row is lost").isEqualTo(TrustState.UNKNOWN);
        switch (how) {
            case "replayed" -> {
                UUID again = run(c.connector(), c.endpoint(), "Completed", started.plusSeconds(120), null);
                AS.apply(given()).when().post("/api/platform/dlq/" + letter + "/replayed?newRunId=" + again)
                    .then().statusCode(204);
            }
            case "discard" -> AS.apply(given()).when().post("/api/platform/dlq/" + letter + "/discard")
                .then().statusCode(204);
            default -> execSql(admin, "UPDATE connector.connector_dead_letter SET deleted_at = now() "
                + "WHERE id = '" + letter + "'");
        }

        TrustRead r = read(1L, target(c));

        assertThat(r.state()).isEqualTo(TrustState.ATTESTED);
        assertThat(codes(r)).containsExactly("delivery.healthy");
    }

    /** #2441: a row skipped on purpose — a declared policy, a duplicate — was never lost, even dead-lettered. */
    @ParameterizedTest
    @ValueSource(strings = {"PolicyExcluded", "Duplicate"})
    void aRowSkippedOnPurposeIsNoDebt(String reason) {
        Chain c = chain(LuxChain.inTwelveHours(), null);
        chains.publish(c);
        UUID run = run(c.connector(), c.endpoint(), "Completed", Instant.now().truncatedTo(ChronoUnit.MICROS), null);
        deadLetter(c.connector(), c.endpoint(), run, reason);

        TrustRead r = read(1L, target(c));

        assertThat(r.state()).isEqualTo(TrustState.ATTESTED);
        assertThat(codes(r)).containsExactly("delivery.healthy");
    }

    /** #2441: the debt is its stream's: a row another endpoint of the connector lost lowers that endpoint, named. */
    @Test
    void aRowLostByAnotherEndpointIsThatEndpoints() {
        Chain c = chain(LuxChain.inTwelveHours(), null);
        chains.publish(c);
        UUID other = endpointOf(c, "other");
        UUID run = run(c.connector(), other, "Completed", Instant.now().truncatedTo(ChronoUnit.MICROS), null);
        deadLetter(c.connector(), other, run, "MalformedSource");

        TrustRead r = read(1L, target(c));

        assertThat(on(r, endpoint(c, "other"))).contains("content.rows-lost");
        assertThat(on(r, endpoint(c, "default"))).containsExactly("delivery.healthy");
    }

    /** #2441: a writer whose runs carry no endpoint owes the rows its own runs lost, on its connector. */
    @Test
    void aRowLostByAWriterWithoutEndpointIsTheConnectors() {
        Chain c = chain(null, null);
        chains.publish(c);
        String name = c.name() + "w";
        UUID writer = writerWithoutEndpoint(c, name);
        UUID run = run(writer, null, "Completed", Instant.now(), Instant.now().minusSeconds(3600));
        deadLetter(writer, null, run, "WriteFailed");

        TrustRead r = read(1L, target(c));

        assertThat(on(r, "connector:" + name)).containsExactly("content.rows-lost", "expectation.none");
        assertThat(r.state()).isEqualTo(TrustState.UNKNOWN);
    }

    /**
     * #2441 review: a writer whose runs carry no endpoint is its own stream. A run of one of its endpoints — writing
     * another table — never read that stream again, so it replays none of its rows, one by one or all at once: the
     * stream stays unknown.
     */
    @Test
    void aRunOfAnEndpointNeverReplaysTheRowsOfItsWriterWithoutOne() {
        Chain c = chain(null, null);
        chains.publish(c);
        String name = c.name() + "w";
        UUID writer = writerWithoutEndpoint(c, name);
        Instant started = Instant.now().truncatedTo(ChronoUnit.MICROS);
        UUID letter = deadLetter(writer, null, run(writer, null, "Completed", started, started.minusSeconds(3600)),
            "WriteFailed");
        UUID elsewhere = UUID.randomUUID();   // an endpoint of the writer that never wrote this table
        execSql(admin, "INSERT INTO connector.connector_endpoint (id, connector_id, tenant_id, name, path, config) "
            + "VALUES ('" + elsewhere + "', '" + writer + "', 1, 'elsewhere', '/elsewhere', '{}'::jsonb)");
        UUID again = run(writer, elsewhere, "Completed", started.plusSeconds(120), null);

        AS.apply(given()).when().post("/api/platform/dlq/" + letter + "/replayed?newRunId=" + again)
            .then().statusCode(400);
        AS.apply(given()).when().post("/api/platform/dlq/replayed?connector=" + writer + "&newRunId=" + again)
            .then().statusCode(200).body("replayed", equalTo(0));

        TrustRead r = read(1L, target(c));
        assertThat(on(r, "connector:" + name)).contains("content.rows-lost");
        assertThat(r.state()).isEqualTo(TrustState.UNKNOWN);
    }

    /**
     * #2442: rows read under a guessed encoding stay in the stream until it is read again whole under a declared one: a
     * later run that read nothing — the file found unchanged — proves nothing.
     */
    @Test
    void rowsReadUnderAGuessedEncodingKeepTheStreamUnknown() {
        Chain c = chain(LuxChain.inTwelveHours(), null);
        chains.publish(c);
        Instant started = Instant.now().truncatedTo(ChronoUnit.MICROS);
        encoded(run(c.connector(), c.endpoint(), "Partial", started, null), "guessed");
        run(c.connector(), c.endpoint(), "Completed", started.plusSeconds(120), null);

        TrustRead r = read(1L, target(c));

        assertThat(r.state()).isEqualTo(TrustState.UNKNOWN);
        assertThat(codes(r)).containsExactly("content.encoding-unproven", "delivery.healthy");
    }

    /** #2442: the file read again whole under a declared encoding replaced what the guess read: the doubt is gone. */
    @Test
    void aWholeReadUnderADeclaredEncodingLiftsTheDoubt() {
        Chain c = chain(LuxChain.inTwelveHours(), null);
        chains.publish(c);
        Instant started = Instant.now().truncatedTo(ChronoUnit.MICROS);
        encoded(run(c.connector(), c.endpoint(), "Partial", started, null), "guessed");
        encoded(run(c.connector(), c.endpoint(), "Completed", started.plusSeconds(120), null), "declared");

        TrustRead r = read(1L, target(c));

        assertThat(r.state()).isEqualTo(TrustState.ATTESTED);
        assertThat(codes(r)).containsExactly("delivery.healthy");
    }

    /**
     * #2442, end to end: a DOS export read by the real run is guessed, the run Partial, and the stream stays unknown on
     * the next run, which finds the file unchanged and reads nothing.
     */
    @Test
    void aFileReadUnderAGuessedEncodingKeepsTheStreamUnknownWhenUnchanged() throws Exception {
        Chain c = chain(LuxChain.inTwelveHours(), null);
        chains.publish(c);
        Files.write(c.file(), "code,status\nA1,ouvert à régler\nA2,overdue\n".getBytes(Charset.forName("IBM850")));
        Files.setLastModifiedTime(c.file(), FileTime.from(Instant.now().minusSeconds(60)));
        assertThat(chains.run(c)).isInstanceOf(RunStatus.Partial.class);
        assertThat(chains.run(c)).as("the file unchanged").isInstanceOf(RunStatus.Completed.class);
        chains.publish(c);

        TrustRead r = read(1L, target(c));

        assertThat(codes(r)).containsExactly("content.encoding-unproven", "delivery.healthy");
    }

    /**
     * #2441, end to end: a line of the file the run could not read is dead-lettered on the run's own endpoint, and the
     * stream is unknown until a person discards it through the door.
     */
    @Test
    void aLineARunCouldNotReadLowersTheTrustUntilDiscarded() {
        Chain c = chain(LuxChain.inTwelveHours(), null);
        chains.publish(c);
        chains.deliver(c, "code,status\nA1,open\nA2,overdue\nA3\n", Instant.now().minusSeconds(60));
        assertThat(chains.run(c)).isInstanceOf(RunStatus.Completed.class);
        chains.publish(c);
        UUID letter = Jdbc.queryOne(admin, "LuxTrustReaderIT.letter", "SELECT id FROM connector.connector_dead_letter "
            + "WHERE connector_id = ? AND endpoint_id = ?", ps -> {
                ps.setObject(1, c.connector());
                ps.setObject(2, c.endpoint());
            }, rs -> rs.getObject(1, UUID.class))
            .orElseThrow(() -> new AssertionError("no dead letter on the run's endpoint"));

        assertThat(codes(read(1L, target(c)))).containsExactly("content.rows-lost", "delivery.healthy");

        AS.apply(given()).when().post("/api/platform/dlq/" + letter + "/discard").then().statusCode(204);
        TrustRead r = read(1L, target(c));
        assertThat(r.state()).isEqualTo(TrustState.ATTESTED);
        assertThat(codes(r)).containsExactly("delivery.healthy");
    }

    /**
     * #2470: values a run emptied stay missing until the source is read again whole or a person accepts them: a later
     * run that emptied nothing proves nothing.
     */
    @Test
    void cellsARunEmptiedKeepTheStreamUnknown() {
        Chain c = chain(LuxChain.inTwelveHours(), null);
        chains.publish(c);
        Instant started = Instant.now().truncatedTo(ChronoUnit.MICROS);
        celled(run(c.connector(), c.endpoint(), "Completed", started, null), "lost");
        run(c.connector(), c.endpoint(), "Completed", started.plusSeconds(120), null);

        TrustRead r = read(1L, target(c));

        assertThat(r.state()).isEqualTo(TrustState.UNKNOWN);
        assertThat(codes(r)).containsExactly("content.cells-lost", "delivery.healthy");
    }

    /** #2470: the file read again whole with no cell emptied replaced what was emptied: the stream owes nothing. */
    @Test
    void aWholeReadReplacesTheEmptiedCells() {
        Chain c = chain(LuxChain.inTwelveHours(), null);
        chains.publish(c);
        Instant started = Instant.now().truncatedTo(ChronoUnit.MICROS);
        UUID lost = celled(run(c.connector(), c.endpoint(), "Completed", started, null), "lost");
        celled(run(c.connector(), c.endpoint(), "Completed", started.plusSeconds(120), null), "whole");

        TrustRead r = read(1L, target(c));

        assertThat(r.state()).isEqualTo(TrustState.ATTESTED);
        assertThat(codes(r)).containsExactly("delivery.healthy");
        acceptLoss("/connector", c, 0);   // read again whole since: nothing left to accept
        assertThat(acceptedBy(lost)).isEqualTo("-");
    }

    /**
     * #2470, through the door: a person accepts the run's emptied values missing. The stream owes nothing, the run keeps
     * its cell errors and says who accepted; accepting it again accepts nothing.
     */
    @Test
    void aLossAcceptedThroughTheDoorLiftsTheDoubt() {
        Chain c = chain(LuxChain.inTwelveHours(), null);
        chains.publish(c);
        UUID lost = celled(run(c.connector(), c.endpoint(), "Completed", Instant.now().truncatedTo(ChronoUnit.MICROS),
            null), "lost");

        AS.apply(given()).when().post("/api/platform/runs/" + lost + "/accept-loss").then().statusCode(200)
            .body("accepted", equalTo(1));

        TrustRead r = read(1L, target(c));
        assertThat(r.state()).isEqualTo(TrustState.ATTESTED);
        assertThat(codes(r)).containsExactly("delivery.healthy");
        assertThat(acceptedBy(lost)).isEqualTo("1 1");
        AS.apply(given()).when().post("/api/platform/runs/" + lost + "/accept-loss").then().statusCode(200)
            .body("accepted", equalTo(0));
        AS.apply(given()).when().get("/api/platform/runs/" + lost).then().statusCode(200)
            .body("cellErrors", equalTo(1)).body("lossAcceptedBy", equalTo(1));
    }

    /**
     * #2470: an accepted run is passed over, never taken for a whole read — an older run no one accepted still owes its
     * values, until the stream's runs are accepted together.
     */
    @Test
    void anOlderLossNoOneAcceptedStillOwes() {
        Chain c = chain(LuxChain.inTwelveHours(), null);
        chains.publish(c);
        Instant started = Instant.now().truncatedTo(ChronoUnit.MICROS);
        celled(run(c.connector(), c.endpoint(), "Completed", started, null), "lost");
        UUID newer = celled(run(c.connector(), c.endpoint(), "Completed", started.plusSeconds(120), null), "lost");
        AS.apply(given()).when().post("/api/platform/runs/" + newer + "/accept-loss").then().statusCode(200)
            .body("accepted", equalTo(1));

        assertThat(codes(read(1L, target(c)))).containsExactly("content.cells-lost", "delivery.healthy");

        acceptLoss("/endpoint", c, 1);
        assertThat(codes(read(1L, target(c)))).containsExactly("delivery.healthy");
    }

    /**
     * #2470: a run still going is never accepted — its next chunk writes its row back whole, and may empty more cells
     * than a person accepted: refused by its id, passed over by its connector's.
     */
    @Test
    void aRunStillGoingIsNeverAccepted() {
        Chain c = chain(LuxChain.inTwelveHours(), null);
        chains.publish(c);
        UUID going = celled(run(c.connector(), c.endpoint(), "Running", Instant.now().truncatedTo(ChronoUnit.MICROS),
            null), "lost");

        AS.apply(given()).when().post("/api/platform/runs/" + going + "/accept-loss").then().statusCode(409);
        acceptLoss("/connector", c, 0);

        assertThat(acceptedBy(going)).isEqualTo("-");
    }

    /** #2470: an acceptance is always who and when, on a lost run: either half alone is refused by the database. */
    @ParameterizedTest
    @ValueSource(strings = {"loss_accepted_by = 1", "loss_accepted_at = now()"})
    void anAcceptanceIsAlwaysWhoAndWhen(String half) {
        Chain c = chain(LuxChain.inTwelveHours(), null);
        chains.publish(c);
        UUID lost = celled(run(c.connector(), c.endpoint(), "Completed", Instant.now().truncatedTo(ChronoUnit.MICROS),
            null), "lost");

        assertThatThrownBy(() -> Jdbc.update(admin, "LuxTrustReaderIT.half", "UPDATE connector.connector_run SET "
            + half + " WHERE id = ?", ps -> ps.setObject(1, lost)))
            .satisfies(e -> assertThat(Jdbc.sqlStateOf(e)).isEqualTo("23514"));
    }

    @Test
    void anAcceptanceNamesTheRunOrTheConnector() {
        AS.apply(given()).when().post("/api/platform/runs/accept-loss").then().statusCode(400);
        AS.apply(given()).when().post("/api/platform/runs/accept-loss?endpoint=" + UUID.randomUUID()).then()
            .statusCode(400);
        AS.apply(given()).when().post("/api/platform/runs/accept-loss?connector=" + UUID.randomUUID()).then()
            .statusCode(404);
        AS.apply(given()).when().post("/api/platform/runs/" + UUID.randomUUID() + "/accept-loss").then()
            .statusCode(404);
    }

    @Test
    void withoutExpectationItIsUnwatched() {
        Chain c = chain(null, null);
        chains.publish(c);

        TrustRead r = read(1L, target(c));

        assertThat(r.state()).isEqualTo(TrustState.UNWATCHED);
        assertThat(codes(r)).containsExactly("expectation.none");
    }

    @Test
    void anEndpointNeverAttestedIsUnknown() {
        Chain c = chain(null, null);
        chains.publish(c);
        endpointOf(c, "returns");

        TrustRead r = read(1L, target(c));

        assertThat(r.state()).isEqualTo(TrustState.UNKNOWN);
        TrustReason none = only(r, endpoint(c, "returns"));
        assertThat(none.code()).isEqualTo("attestation.none");
        assertThat(none.path()).containsExactly("metric:" + c.metric(), "entity:" + c.entity(),
            "table:connector." + c.table(), endpoint(c, "returns"));
        assertThat(only(r, endpoint(c, "default")).code()).isEqualTo("expectation.none");
    }

    @Test
    void aTableWithNoWriterIsUnknown() {
        Chain c = chains.unwritten(1L, name(), AS);
        chains.publish(c);

        TrustRead r = read(1L, target(c));

        assertThat(r.state()).isEqualTo(TrustState.UNKNOWN);
        TrustReason none = only(r, "table:connector." + c.table());
        assertThat(none.code()).isEqualTo("attestation.none");
        assertThat(none.path()).containsExactly("metric:" + c.metric(), "entity:" + c.entity(),
            "table:connector." + c.table());
    }

    @Test
    void aWriterWithoutEndpointIsTheConnector() {
        Chain c = chain(null, null);
        chains.publish(c);
        String name = c.name() + "w";
        UUID writer = writerWithoutEndpoint(c, name);
        run(writer, null, "Completed", Instant.now(), Instant.now().minusSeconds(3600));

        TrustRead r = read(1L, target(c));

        TrustReason itself = only(r, "connector:" + name);
        assertThat(itself.code()).isEqualTo("expectation.none");
        assertThat(itself.path()).containsExactly("metric:" + c.metric(), "entity:" + c.entity(),
            "table:connector." + c.table(), "connector:" + name);
    }

    /**
     * A file connector's endpoint from before V138, disabled: it counts for no table, so its connector stands for it, a
     * writer whose runs carry no endpoint. Its expectation is still judged — suspended — never hidden behind
     * {@code attestation.none}.
     */
    @Test
    void aWriterLevelStreamOfAFileConnectorIsJudgedByItsDeliveries() {
        Chain c = chain("07:00", null);
        chains.publish(c);
        AS.apply(given()).contentType("application/json").body("{\"enabled\": false}")
            .when().put("/api/platform/connectors/" + c.connector() + "/endpoints/" + c.endpoint())
            .then().statusCode(200);
        execSql(admin, "UPDATE connector.endpoint_table SET table_schema = NULL, table_name = NULL "
            + "WHERE endpoint_id = '" + c.endpoint() + "'");

        TrustRead r = read(1L, target(c));

        assertThat(r.state()).isEqualTo(TrustState.UNWATCHED);
        TrustReason suspended = only(r, "connector:" + c.name());
        assertThat(suspended.code()).isEqualTo("delivery.suspended");
        assertThat(suspended.path()).containsExactly("metric:" + c.metric(), "entity:" + c.entity(),
            "table:connector." + c.table(), "connector:" + c.name());
    }

    /** As above, its endpoint enabled but counting for no table, its delivery missed: late, on its connector. */
    @Test
    void aWriterLevelStreamWhoseDeliveryWasMissedIsLate() {
        Chain c = chain("07:00", "Europe/Paris");
        chains.publish(c);
        chains.judgedLastOnMonday(c.endpoint(), "2026-11-30T06:00:00Z", true);   // 07:00 in Paris
        chains.sweep(Instant.now());
        execSql(admin, "DELETE FROM connector.endpoint_table WHERE endpoint_id = '" + c.endpoint() + "'");

        TrustRead r = read(1L, target(c));

        assertThat(r.state()).isEqualTo(TrustState.LATE);
        TrustReason missed = only(r, "connector:" + c.name());
        assertThat(missed.code()).isEqualTo("delivery.missed");
        assertThat(missed.since()).isEqualTo(Instant.parse("2026-12-01T06:00:00Z"));
        assertThat(missed.zone()).isEqualTo("Europe/Paris");
    }

    /**
     * When G's digest cannot say which joined results it read — no result yet, one deleted since, or one from before
     * V107 — the joined metrics the live digest names are followed: a failed source beneath one is judged and named.
     */
    @Test
    void joinedMetricsAreFollowedWhenTheResultNamesNone() {
        Chain j = chains.joinable(1L, name(), dir, null, null, null, AS);
        chains.publish(j);
        Chain m = chains.joinable(1L, name(), dir, null, null, j, AS);
        chains.publish(m);
        run(j.connector(), j.endpoint(), "Failed", Instant.now().truncatedTo(ChronoUnit.MICROS), null);
        MetricTarget g = target(m);
        List<String> path = List.of("metric:" + m.metric(), "entity:" + m.entity(), "metric:" + j.metric(),
            "entity:" + j.entity(), "table:connector." + j.table(), endpoint(j, "default"));

        Map<String, MetricTarget> cases = Map.of(
            "no result yet", new MetricTarget(m.metric(), m.entity(), null, null, null),
            "its result deleted since", new MetricTarget(m.metric(), m.entity(), -1L, g.asOf(), null));
        cases.forEach((what, t) -> assertFailedBeneath(read(1L, t), what, path));

        // a readable digest written before #2349: no joined entry at all, though its entity joins a metric
        execSql(admin, "UPDATE core.metric_generation SET mutations = mutations - '" + MetricWatermark.JOINED
            + "' WHERE id = " + g.generation());
        assertFailedBeneath(read(1L, g), "its digest from before #2349", path);

        execSql(admin, "UPDATE core.metric_generation SET mutations = NULL WHERE id = " + g.generation());
        assertFailedBeneath(read(1L, g), "its result from before V107", path);
    }

    /**
     * #2645: an Entity reads the current generation of a metric it joins, whatever its version. Applied again, that
     * metric owes a build, and until it is built the Entity reads the result of its old definition:
     * {@code result.behind} on its path. The test profile runs no metric drain: nothing builds behind the test's back.
     */
    @Test
    void aJoinedResultOfAnOlderDefinitionIsBehindUntilItIsBuilt() {
        Chain j = chains.joinable(1L, name(), dir, null, null, null, AS);
        chains.publish(j);
        Chain m = chains.joinable(1L, name(), dir, null, null, j, AS);
        chains.publish(m);
        TrustRead built = read(1L, target(m));
        assertThat(codes(built)).as("built over the current definition").doesNotContain("result.behind");

        chains.applyMetric(j, true, AS);   // a new definition version, not built yet

        TrustRead behind = read(1L, target(m));
        assertThat(behind.state()).isEqualTo(TrustState.UNKNOWN);
        assertThat(behind.reasons()).filteredOn(r -> "result.behind".equals(r.code())).singleElement()
            .satisfies(r -> assertThat(r.path())
                .containsExactly("metric:" + m.metric(), "entity:" + m.entity(), "metric:" + j.metric()));

        chains.publish(j);
        chains.publish(m);
        TrustRead rebuilt = read(1L, target(m));
        assertThat(rebuilt.state()).as("as when it was built").isEqualTo(built.state());
        assertThat(codes(rebuilt)).doesNotContain("result.behind");
    }

    /**
     * A writer-level stream stands for a table no endpoint of its connector counts for: its endpoints' deliveries are
     * of other tables. Healthy there proves nothing here — the stream reads as before any delivery was read for it,
     * never attested.
     */
    @Test
    void aWriterLevelStreamIsNeverAttestedByHealthyDeliveriesOfOtherTables() {
        Chain c = chain(LuxChain.inTwelveHours(), null);
        chains.publish(c);
        execSql(admin, "DELETE FROM connector.endpoint_table WHERE endpoint_id = '" + c.endpoint() + "'");
        execSql(admin, "INSERT INTO connector.endpoint_table (tenant_id, endpoint_id, table_schema, table_name) "
            + "VALUES (1, '" + c.endpoint() + "', 'connector', 't_b" + c.name() + "')");
        run(c.connector(), null, "Completed", Instant.now(), Instant.now().minusSeconds(3600));

        TrustRead r = read(1L, target(c));

        assertThat(r.state()).isEqualTo(TrustState.UNWATCHED);
        assertThat(only(r, "connector:" + c.name()).code()).isEqualTo("expectation.none");
    }

    private static void assertFailedBeneath(TrustRead r, String what, List<String> path) {
        assertThat(r.state()).as(what).isEqualTo(TrustState.FAILED);
        assertThat(r.reasons()).as(what).filteredOn(x -> "run.failed".equals(x.code()))
            .singleElement().satisfies(x -> assertThat(x.path()).isEqualTo(path));
    }

    @Test
    void aFailedComputationIsFailed() {
        Chain c = chain(null, null);
        chains.publish(c);
        MetricTarget t = target(c);

        TrustRead r = read(1L, new MetricTarget(t.metric(), t.entity(), t.generation(), t.asOf(), "the build failed"));

        assertThat(r.state()).isEqualTo(TrustState.FAILED);
        TrustReason failed = only(r, "metric:" + c.metric());
        assertThat(failed.code()).isEqualTo("metric.computation-failed");
        assertThat(failed.path()).containsExactly("metric:" + c.metric());
    }

    /**
     * An endpoint whose only write was a Failed run's first chunk — beneath its table, never attested — then missed its
     * deadlines: late. A judged lateness is never hidden by a missing attestation.
     */
    @Test
    void anEndpointThatWroteOnlyInAFailedRunThenMissedIsLate() {
        Chain c = chains.csvFailedFirst(1L, name(), dir, "07:00", null, AS);
        chains.publish(c);
        chains.judgedLastOnMonday(c.endpoint(), "2026-11-30T07:00:00Z", true);
        run(c.connector(), c.endpoint(), "Completed", Instant.now(), null);   // looked after its failure: no new file
        chains.sweep(Instant.now());

        TrustRead r = read(1L, target(c));

        assertThat(r.state()).isEqualTo(TrustState.LATE);
        TrustReason missed = only(r, endpoint(c, "default"));
        assertThat(missed.code()).isEqualTo("delivery.missed");
        assertThat(missed.since()).isEqualTo(Instant.parse("2026-12-01T07:00:00Z"));
        assertThat(missed.zone()).as("declared with no zone: UTC, said so").isEqualTo("UTC");
        // nothing beneath ever attested: G has no date, and says so on the metric, never on the late endpoint
        assertThat(r.reasons()).filteredOn(x -> "attestation.none".equals(x.code()))
            .extracting(TrustReason::component).containsExactly("metric:" + c.metric());
    }

    /** A retry still running attests nothing and hides no failure: the last run is the newest one that ended. */
    @Test
    void aRunInProgressHidesNoFailure() {
        Chain c = chain(null, null);
        chains.publish(c);
        Instant failed = Instant.now().truncatedTo(ChronoUnit.MICROS);
        run(c.connector(), c.endpoint(), "Failed", failed, null);
        run(c.connector(), c.endpoint(), "Running", failed.plusSeconds(120), null);

        TrustRead r = read(1L, target(c));

        assertThat(r.state()).isEqualTo(TrustState.FAILED);
        assertThat(codes(r)).containsExactly("run.failed", "expectation.none");
        assertThat(r.reasons().get(0).since()).isEqualTo(failed.plusSeconds(60));
    }

    /** An expectation declared whose observation is not kept yet (its reconcile lost): unchecked, never « none ». */
    @Test
    void anExpectationNotObservedYetIsUnchecked() {
        Chain c = chain(LuxChain.inTwelveHours(), null);
        chains.publish(c);
        execSql(admin, "DELETE FROM connector.delivery_observation WHERE endpoint_id = '" + c.endpoint() + "'");

        TrustRead r = read(1L, target(c));

        assertThat(r.state()).isEqualTo(TrustState.UNKNOWN);
        TrustReason unchecked = only(r, endpoint(c, "default"));
        assertThat(unchecked.code()).isEqualTo("delivery.unchecked");
        assertThat(unchecked.since()).isNull();
    }

    /** An Entity whose reads end in no table (two Entities reading each other's view): nothing beneath, said on it. */
    @Test
    void anEntityThatReadsNoTableIsUnknown() {
        String a = name();
        String b = name();
        undo.add("DELETE FROM connector.entity_manifest WHERE name IN ('" + a + "', '" + b + "')");
        entityOverView(a, b);
        entityOverView(b, a);

        TrustRead r = read(1L, new MetricTarget(a + "_share", a, null, Instant.now(), null));

        assertThat(r.state()).isEqualTo(TrustState.UNKNOWN);
        TrustReason none = only(r, "entity:" + a);
        assertThat(none.code()).isEqualTo("attestation.none");
        assertThat(none.path()).containsExactly("metric:" + a + "_share", "entity:" + a);
        assertThat(r.reasons()).hasSize(1);
    }

    @Test
    void anEntityTheTenantCannotReadIsUnknown() {
        Chain c = chain(null, null);
        chains.publish(c);

        TrustRead r = read(2L, target(c));

        assertThat(r.state()).isEqualTo(TrustState.UNKNOWN);
        TrustReason none = only(r, "entity:" + c.entity());
        assertThat(none.code()).isEqualTo("attestation.none");
        assertThat(none.path()).containsExactly("metric:" + c.metric(), "entity:" + c.entity());
        assertThat(r.reasons()).hasSize(1);
    }

    /**
     * An answer reads its results together, what is beneath them read once: each is told what it is told alone. Here a
     * late source beneath a joined metric that is also read on its own, a table two connectors write, a failed last run,
     * a table no stream writes, and a second result over the same entity, sharing its tables and deliveries.
     */
    @Test
    void readTogetherEachIsAsReadAlone() {
        Chain j = chains.joinable(1L, name(), dir, "07:00", "Europe/Paris", null, AS);
        chains.publish(j);
        Chain m = chains.joinable(1L, name(), dir, null, null, j, AS);
        chains.publish(m);
        chains.judgedLastOnMonday(j.endpoint(), "2026-11-30T06:00:00Z", true);   // 07:00 in Paris
        chains.sweep(Instant.now());
        Chain a = chain(LuxChain.inTwelveHours(), null);
        chains.secondWriter(a, dir, LuxChain.inTwelveHours(), AS);
        chains.publish(a);
        Chain f = chain(null, null);
        chains.publish(f);
        run(f.connector(), f.endpoint(), "Failed", Instant.now().truncatedTo(ChronoUnit.MICROS), null);
        Chain n = chains.unwritten(1L, name(), AS);
        chains.publish(n);
        List<MetricTarget> targets = List.of(target(m), target(j), target(a), target(f), target(n),
            new MetricTarget(a.metric() + "_twin", a.entity(), null, null, null));

        Map<String, TrustRead> together = Jdbc.transaction(admin, "LuxTrustReaderIT.readAll",
            (Jdbc.TxFunction<Map<String, TrustRead>>) c -> {
                Jdbc.repeatableRead(c);
                return trust.readAll(c, 1L, targets);
            });

        assertThat(together).hasSize(targets.size());
        for (MetricTarget t : targets) assertThat(together.get(t.metric())).as(t.metric()).isEqualTo(read(1L, t));
        assertThat(together.get(m.metric()).state()).isEqualTo(TrustState.LATE);
        assertThat(together.get(a.metric()).state()).isEqualTo(TrustState.ATTESTED);
        assertThat(together.get(f.metric()).state()).isEqualTo(TrustState.FAILED);
        assertThat(together.get(n.metric()).state()).isEqualTo(TrustState.UNKNOWN);
    }

    /**
     * One live digest: what Lux reads of an entity ({@code MetricFreshness.digests}), read with another that shares its
     * table and its join, is byte for byte what the materialiser reads of it alone ({@code MetricFreshness.live}).
     */
    @Test
    void luxReadsTheMaterialisersDigest() {
        Chain j = chains.joinable(1L, name(), dir, null, null, null, AS);
        chains.publish(j);
        Chain m = chains.joinable(1L, name(), dir, null, null, j, AS);
        chains.publish(m);
        String over = name();   // over m's view: m's table, and m's join of j, beneath it
        undo.add("DELETE FROM connector.entity_manifest WHERE name = '" + over + "'");
        entityOverView(over, m.entity());
        record Digests(String lux, String luxOver, String live, String liveOver) {}

        Digests d = Jdbc.transaction(admin, "LuxTrustReaderIT.digests", (Jdbc.TxFunction<Digests>) c -> {
            Jdbc.repeatableRead(c);
            Map<String, Optional<Digest>> lux = MetricFreshness.digests(c, 1L, List.of(m.entity(), over));
            return new Digests(lux.get(m.entity()).orElseThrow().json(), lux.get(over).orElseThrow().json(),
                MetricFreshness.live(c, 1L, m.entity()).orElseThrow().mutations().json(),
                MetricFreshness.live(c, 1L, over).orElseThrow().mutations().json());
        });

        assertThat(d.lux()).isEqualTo(d.live())
            .contains("\"connector." + m.table() + "\"", "\"" + MetricWatermark.JOINED + "\"", j.metric());
        assertThat(d.luxOver()).isEqualTo(d.liveOver()).isEqualTo(d.live());
    }

    /**
     * The reader owns its snapshot rule: outside one {@code REPEATABLE READ} transaction — read committed, or each
     * statement its own — a run ending between two of its statements could read attested over a result behind it.
     */
    @Test
    void aReadOutsideOneSnapshotIsRefused() {
        MetricTarget t = new MetricTarget(name() + "_share", name(), null, null, null);

        assertThatThrownBy(() -> Jdbc.transaction(admin, "LuxTrustReaderIT.readCommitted",
            (Jdbc.TxFunction<TrustRead>) c -> trust.read(c, 1L, t)))
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("REPEATABLE READ");
        assertThatThrownBy(() -> {
            try (Connection c = admin.getConnection()) {
                trust.read(c, 1L, t);
            }
        }).isInstanceOf(IllegalStateException.class).hasMessageContaining("REPEATABLE READ");
    }

    /** A deadline passed and not judged: where {@code DeliveryJudgment.bringUpToDate} would replay, save and publish. */
    @Test
    void itWritesNothing() {
        Chain c = chain("07:00", null);
        chains.publish(c);
        chains.judgedLastOnMonday(c.endpoint(), "2026-11-30T07:00:00Z", true);
        MetricTarget t = target(c);
        List<String> before = snapshot(c);

        TrustRead r = read(1L, t);

        assertThat(codes(r)).containsExactly("delivery.unchecked");
        assertThat(snapshot(c)).isEqualTo(before);
    }

    private Chain chain(String expectsBy, String zone) {
        return chains.csv(1L, name(), dir, expectsBy, zone, AS);
    }

    /** An Entity owned by tenant 1 whose one source is the view of {@code other}, stored as an apply stores it. */
    private void entityOverView(String name, String other) {
        String yaml = """
            kind: Entity
            name: %s
            scopes: [%s]
            match: [code]
            sources:
              - table: v_%s
                map: { code: code }
            """.formatted(name, name, other);
        Jdbc.update(admin, "LuxTrustReaderIT.entity", "INSERT INTO connector.entity_manifest (name, yaml_text, "
            + "owner_tenant_id) VALUES (?, ?, 1)", ps -> {
                ps.setString(1, name);
                ps.setString(2, yaml);
            });
    }

    private static String name() {
        return "lux" + Long.toString(System.nanoTime() & Long.MAX_VALUE, 36);
    }

    /** The result the business verdict read: the chain's current generation, as {@link MetricReader} serves it. */
    private MetricTarget target(Chain c) {
        Availability a = reader.read(c.tenant(), c.metric(), 2, Optional.empty()).materialized().orElseThrow();
        return new MetricTarget(c.metric(), c.entity(), a.generation(), a.asOf(), a.lastError());
    }

    /** The trust of {@code t}, read as {@link LuxService} reads it: in one {@code REPEATABLE READ} transaction. */
    private TrustRead read(long tenant, MetricTarget t) {
        return Jdbc.transaction(admin, "LuxTrustReaderIT.read", (Jdbc.TxFunction<TrustRead>) c -> {
            Jdbc.repeatableRead(c);
            return trust.read(c, tenant, t);
        });
    }

    private static List<String> codes(TrustRead r) {
        return r.reasons().stream().map(TrustReason::code).toList();
    }

    /**
     * A second writer of {@code c}'s table, a database connector named {@code name} whose runs carry no endpoint,
     * registered as a run's first write registers it, undone after the test. Its id.
     */
    private UUID writerWithoutEndpoint(Chain c, String name) {
        UUID writer = UUID.randomUUID();
        undo.add("DELETE FROM connector.dynamic_table WHERE mapping_id = 'lux:" + writer + "'");
        undo.add("DELETE FROM connector.connector WHERE id = '" + writer + "'");
        execSql(admin, "INSERT INTO connector.connector (id, tenant_id, name, type_id, config, enabled, tags, sync_mode, "
            + "skip_policy) VALUES ('" + writer + "', 1, '" + name + "', 'jdbc-generic', '{}'::jsonb, true, ARRAY['"
            + c.name() + "'], 'Incremental', '{\"type\":\"SkipUpTo\",\"maxSkips\":1}'::jsonb)");
        execSql(admin, "INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, "
            + "schema_inferred, connector_id) VALUES (1, 'lux:" + writer + "', 'connector', '" + c.table() + "', '{}', '"
            + writer + "')");
        return writer;
    }

    /** The codes of the reasons on {@code component}, in order. */
    private static List<String> on(TrustRead r, String component) {
        return r.reasons().stream().filter(x -> component.equals(x.component())).map(TrustReason::code).toList();
    }

    private static TrustReason only(TrustRead r, String component) {
        List<TrustReason> on = r.reasons().stream().filter(x -> component.equals(x.component())).toList();
        assertThat(on).as("the reasons on " + component + " among " + r.reasons()).hasSize(1);
        return on.get(0);
    }

    private static String endpoint(Chain c, String name) {
        return "endpoint:" + c.name() + "/" + name;
    }

    /**
     * Another endpoint of the chain's connector, counting for its table: it wrote it once, as the run's write records
     * it (#2350), and no run of it is left. Its id.
     */
    private UUID endpointOf(Chain c, String name) {
        UUID id = UUID.randomUUID();
        execSql(admin, "INSERT INTO connector.connector_endpoint (id, connector_id, tenant_id, name, path, config) "
            + "VALUES ('" + id + "', '" + c.connector() + "', 1, '" + name + "', '/" + name + "', '{}'::jsonb)");
        execSql(admin, "INSERT INTO connector.endpoint_table (tenant_id, endpoint_id, table_schema, table_name) "
            + "VALUES (1, '" + id + "', 'connector', '" + c.table() + "')");
        return id;
    }

    /**
     * A run of {@code connector} ({@code endpoint} null: of the connector itself), ended a minute after it started, or
     * not ended while {@code Running}. Its id.
     */
    private UUID run(UUID connector, UUID endpoint, String status, Instant started, Instant attested) {
        return Jdbc.queryOne(admin, "LuxTrustReaderIT.run", "INSERT INTO connector.connector_run (tenant_id, "
            + "connector_id, endpoint_id, status, sync_mode, triggered_by, started_at, ended_at, source_coverage_at) "
            + "VALUES (1, ?, ?, ?, 'Incremental', 'test', ?, ?, ?) RETURNING id", ps -> {
                ps.setObject(1, connector);
                ps.setObject(2, endpoint);
                ps.setString(3, status);
                ps.setTimestamp(4, Timestamp.from(started));
                ps.setTimestamp(5, "Running".equals(status) ? null : Timestamp.from(started.plusSeconds(60)));
                ps.setTimestamp(6, attested == null ? null : Timestamp.from(attested));
            }, rs -> rs.getObject(1, UUID.class)).orElseThrow();
    }

    /** #2442: what {@code run} left its stream's content as — guessed, or read whole under a declared encoding. */
    private void encoded(UUID run, String how) {
        Jdbc.update(admin, "LuxTrustReaderIT.encoded", "UPDATE connector.connector_run SET content_encoding = ? "
            + "WHERE id = ?", ps -> {
                ps.setString(1, how);
                ps.setObject(2, run);
            });
    }

    /** #2470: what {@code run} left its stream's cells as — lost (one emptied), or read whole with none. Its id. */
    private UUID celled(UUID run, String how) {
        Jdbc.update(admin, "LuxTrustReaderIT.celled", "UPDATE connector.connector_run SET content_cells = ?, "
            + "cell_errors = CASE WHEN ? = 'lost' THEN 1 ELSE 0 END, records_out = 2 WHERE id = ?", ps -> {
                ps.setString(1, how);
                ps.setString(2, how);
                ps.setObject(3, run);
            });
        return run;
    }

    /** #2470: accepts, through the door, the loss of {@code c}'s runs — of its endpoint when {@code by} says so. */
    private void acceptLoss(String by, Chain c, int expected) {
        String query = "?connector=" + c.connector() + ("/endpoint".equals(by) ? "&endpoint=" + c.endpoint() : "");
        AS.apply(given()).when().post("/api/platform/runs/accept-loss" + query).then().statusCode(200)
            .body("accepted", equalTo(expected));
    }

    /** {@code "<cell_errors> <loss_accepted_by>"} of {@code run}, or {@code -} when no one accepted its loss. */
    private String acceptedBy(UUID run) {
        return Jdbc.queryOne(admin, "LuxTrustReaderIT.acceptedBy", "SELECT coalesce(cell_errors || ' ' || loss_accepted_by, '-') "
            + "FROM connector.connector_run WHERE id = ?", ps -> ps.setObject(1, run), rs -> rs.getString(1))
            .orElseThrow();
    }

    /**
     * A row {@code run} of {@code connector} ({@code endpoint} null: of the connector itself) dead-lettered for
     * {@code reason}, waiting, as the capture writes it (#2441). Its id.
     */
    private UUID deadLetter(UUID connector, UUID endpoint, UUID run, String reason) {
        return Jdbc.queryOne(admin, "LuxTrustReaderIT.deadLetter", "INSERT INTO connector.connector_dead_letter "
            + "(tenant_id, connector_id, endpoint_id, run_id, payload, skip_reason) "
            + "VALUES (1, ?, ?, ?, '{}'::jsonb, ?) RETURNING id", ps -> {
                ps.setObject(1, connector);
                ps.setObject(2, endpoint);
                ps.setObject(3, run);
                ps.setString(4, reason);
            }, rs -> rs.getObject(1, UUID.class)).orElseThrow();
    }

    /** A run that never ran (V60 {@code resolution_exempt}): Cancelled at {@code at}, a zero-length span. */
    private void neverRan(UUID connector, UUID endpoint, Instant at) {
        Jdbc.update(admin, "LuxTrustReaderIT.neverRan", "INSERT INTO connector.connector_run (tenant_id, connector_id, "
            + "endpoint_id, status, sync_mode, triggered_by, started_at, ended_at, resolution_exempt) "
            + "VALUES (1, ?, ?, 'Cancelled', 'Incremental', 'test', ?, ?, true)", ps -> {
                ps.setObject(1, connector);
                ps.setObject(2, endpoint);
                ps.setTimestamp(3, Timestamp.from(at));
                ps.setTimestamp(4, Timestamp.from(at));
            });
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
        return Jdbc.queryOne(admin, "LuxTrustReaderIT.rows", "SELECT coalesce(string_agg(x::text, E'\\n' "
            + "ORDER BY x::text), '') FROM " + from, ps -> { }, rs -> rs.getString(1)).orElseThrow();
    }
}
