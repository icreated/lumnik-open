package io.lumnik.hub.export.run;

import static io.lumnik.hub.export.ExportOnEntryFixture.EXPORT;
import static io.lumnik.hub.export.ExportOnEntryFixture.TENANT;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;

import io.lumnik.common.sql.Jdbc;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #2234: a held queue is released by {@code lm export resume} or a re-apply, and its head leaves at once — the drainer
 * is woken after the release commits, with no tick and no sweep (the scheduler stays off: only a wake can start it).
 * A retry is refused while the queue is held: resume is that gesture (spec 2026-11-30 §10, §14 14c).
 */
@QuarkusTest
class ExportResumeIT extends ExportEntryITSupport {

    private static final String WRONG_KEY = "SHA256:PnqbSTfTnUIsj9hthQnLoFIT3BRkCbegRFVt/1XwEqg";

    @AfterEach
    void cadenceOff() {
        drainer.cadence("off");
    }

    static ValidatableResponse resume(String name) {
        return given().headers(TestIdentity.tenantAndUser(TENANT)).post("/api/exports/" + name + "/resume").then();
    }

    static ValidatableResponse retry(UUID run) {
        return given().headers(TestIdentity.tenantAndUser(TENANT))
            .post("/api/exports/" + EXPORT + "/runs/" + run + "/retry").then();
    }

    String loadings() {
        return path("loading-${doc_key}-${entry_seq}.csv");
    }

    boolean held() {
        return Jdbc.exists(adminDs, "held", "SELECT 1 FROM connector.export_queue_hold WHERE tenant_id = ? "
            + "AND export_name = ?", ps -> {
                ps.setLong(1, TENANT);
                ps.setString(2, EXPORT);
            });
    }

    /** Both loadings delivered, 42 then 43, by the drainer alone. */
    void bothLeaveInOrder() {
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
            assertThat(remote(path("loading-42-1.csv"))).isNotNull();
            assertThat(remote(path("loading-43-1.csv"))).isNotNull();
        });
        List<ExportRunView> delivered = runs().stream().filter(r -> r.status() == ExportRunStatus.COMPLETED).toList();
        assertThat(delivered).extracting(ExportRunView::docKey).containsExactly("42", "43");
    }

    @Test
    void resumeAnswers404ForAnUnknownExport() {
        resume("no-such-export").statusCode(404).body("error", equalTo("no export named 'no-such-export'"));
    }

    @Test
    void resumeOfAPaddedNameIs404() {
        resume(" " + EXPORT + " ").statusCode(404);
    }

    @Test
    void resumeAnswers409WhenTheQueueIsNotHeld() {
        resume(EXPORT).statusCode(409)
            .body("error", equalTo("export '" + EXPORT + "' is not paused or suspended: nothing to resume"));
    }

    @Test
    void aResumeStartsTheHeadWithNoTickAndNoSweep() throws Exception {
        testSecrets.put(TENANT, PASS_ENV, "not-the-password", List.of("logistics"));
        parcel("42", "P-1", "1.5");
        parcel("43", "P-2", "2.5");
        enter("42", "43");
        drainAll();
        assertThat(held()).as("the server refused the credentials").isTrue();

        testSecrets.put(TENANT, PASS_ENV, PASS, List.of("logistics"));   // lm secret set
        drainer.cadence("1h");
        resume(EXPORT).statusCode(202).body("resumed", equalTo("suspended")).body("waiting", equalTo(2));

        assertThat(held()).isFalse();
        bothLeaveInOrder();
    }

    @Test
    void anApplyThatReleasesAHoldStartsTheHeadWithNoTick() throws Exception {
        applyExportAs(EXPORT, destination(loadings(), port, WRONG_KEY)).statusCode(200);
        parcel("42", "P-1", "1.5");
        parcel("43", "P-2", "2.5");
        enter("42", "43");
        drainAll();
        assertThat(held()).as("the host key was refused").isTrue();

        drainer.cadence("1h");
        applyExport(loadings()).statusCode(200).body("resumed", equalTo("suspended"));

        bothLeaveInOrder();   // 14c: after the fix, the waiting loadings leave in order
        applyExport(loadings()).statusCode(200).body("resumed", nullValue());
    }

    /** Final review: the hold never hides "already delivered" — resuming would not make that retry possible. */
    @Test
    void aDeliveredRunSaysSoEvenWhileTheQueueIsHeld() throws Exception {
        enter("41");   // no parcel yet: its first attempt fails empty
        drainAll();
        UUID failedFirst = runs().getFirst().id();
        parcel("41", "P-0", "1.0");
        retry(failedFirst).statusCode(202);
        drainAll();   // its second attempt delivers it
        applyExportAs(EXPORT, destination(loadings(), port, WRONG_KEY)).statusCode(200);
        parcel("42", "P-1", "1.5");
        enter("42");
        drainAll();
        assertThat(held()).isTrue();

        retry(failedFirst).statusCode(409).body("error", equalTo("already delivered"));
    }

    @Test
    void retryIsRefusedWhileTheQueueIsHeld() throws Exception {
        enter("E1");   // no parcel: its run fails empty, the queue goes on
        drainAll();
        UUID empty = runs().getFirst().id();

        applyExportAs(EXPORT, destination(loadings(), port, WRONG_KEY)).statusCode(200);
        parcel("42", "P-1", "1.5");
        enter("42");
        drainAll();
        retry(empty).statusCode(409)
            .body("error", containsString("is suspended"))
            .body("error", containsString("lm export resume " + EXPORT));

        try (TogglePort down = TogglePort.to(port)) {
            applyExportAs(EXPORT, destination(loadings(), down.port(), fingerprint)).statusCode(200);
            drainAll();
            retry(empty).statusCode(409)
                .body("error", containsString("is paused: its next attempt is at"))
                .body("error", containsString("lm export resume " + EXPORT));
        }
    }
}
