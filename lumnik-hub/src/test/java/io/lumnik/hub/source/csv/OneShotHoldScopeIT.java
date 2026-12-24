package io.lumnik.hub.source.csv;

import static io.lumnik.hub.testsupport.EventItSupport.scalar;
import static io.restassured.RestAssured.given;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.auth.NoBypassOidcProfile;
import io.lumnik.hub.event.RowEventGate;
import io.lumnik.hub.event.SecondAskGate;
import io.lumnik.hub.testsupport.ConnectionGate;
import io.lumnik.hub.testsupport.LockWaits;
import io.lumnik.hub.testsupport.TestThreads;
import io.quarkus.agroal.DataSource;
import io.quarkus.arc.ClientProxy;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #2635, the security review of its first commit: each batch of a one-shot ingest takes the scope decision again under
 * its hold (#1212). A caller bound to a scope needs a real token, hence this profile.
 */
@QuarkusTest
@TestProfile(NoBypassOidcProfile.class)
class OneShotHoldScopeIT {

    @Inject RowEventGate gate;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    /**
     * A retag committed during the load, into a scope the caller does not hold, waits for the batch being written, then
     * stops the load at the next one: no row of this caller lands in the other scope after it.
     */
    @Test
    void a_retag_during_the_load_into_a_scope_the_caller_lacks_stops_it_at_the_next_batch(@TempDir Path dir)
        throws Exception {
        String name = "owner_retag_" + System.nanoTime();
        String table = "ext." + name;
        Path csv = dir.resolve("retag.csv");
        Files.writeString(csv, "id,email\n" + IntStream.rangeClosed(1, 1001).mapToObj(i -> i + ",a" + i + "@x")
            .collect(Collectors.joining("\n")) + "\n");
        ConnectionGate held = new ConnectionGate();
        QuarkusMock.installMockForType(new SecondAskGate(ClientProxy.unwrap(gate), table, () -> held.run(null)),
            RowEventGate.class);
        String token = NoBypassOidcProfile.token(Set.of("lm_integrator", "scope:retag_a"), null);
        CompletableFuture<Integer> ingest = CompletableFuture.supplyAsync(() -> given()
            .header("Authorization", "Bearer " + token).multiPart("file", csv.toFile()).multiPart("name", name)
            .multiPart("scope", "retag_a").post("/api/platform/sources/csv/ingest").statusCode(), TestThreads.OWN);
        held.awaitReached();

        CompletableFuture<Integer> retag = CompletableFuture.supplyAsync(() -> Jdbc.update(adminDs, "OneShotHoldScopeIT.retag",
            "UPDATE connector.connector SET tags = '{retag_b}' WHERE tenant_id = 1 AND name = ?", ps -> ps.setString(1, name)),
            TestThreads.OWN);
        try {
            LockWaits.awaitWaiterOn(adminDs, "connector.connector");
        } finally {
            held.release();
        }

        assertThat(retag.get(60, SECONDS)).isEqualTo(1);
        assertThat(ingest.get(60, SECONDS)).as("the next batch's hold finds a scope the caller lacks").isEqualTo(403);
        assertThat(scalar(adminDs, "SELECT count(*) FROM " + table)).as("no batch is written after the retag")
            .isBetween(1L, 1000L);
    }
}
