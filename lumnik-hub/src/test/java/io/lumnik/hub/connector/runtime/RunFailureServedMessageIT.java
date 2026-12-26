package io.lumnik.hub.connector.runtime;

import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.tenant.TenantContext;
import io.lumnik.hub.connector.api.types.RunStatus;
import io.lumnik.hub.connector.domain.ConnectorRun;
import io.lumnik.hub.connector.exceptions.ConnectorException;
import io.lumnik.hub.connector.repository.ConnectorEndpointRepository;
import io.lumnik.hub.connector.repository.ConnectorRepository;
import io.lumnik.hub.connector.repository.ConnectorRunRepository;
import io.lumnik.hub.connector.runtime.RunRowFixtures.Seeded;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2683's acceptance: what a failed run SERVES — the message on its row, the one {@code lm run get} prints — read after
 * a real run whose reader throws. Sergey's three cases: an authored refusal with a SQL cause, a structural SQL
 * diagnostic, a raw SDK exception; and the generic sentence for anything else.
 */
@QuarkusTest
class RunFailureServedMessageIT {

    @Inject ConnectorEngine engine;
    @Inject ConnectorRepository connectors;
    @Inject ConnectorEndpointRepository endpoints;
    @Inject ConnectorRunRepository runs;

    private RunRowFixtures fixtures;

    @BeforeEach
    void fixtures() {
        fixtures = new RunRowFixtures(connectors, endpoints, runs);
    }

    @Test
    void anAuthoredRefusalWithASqlCauseIsServedAsWritten() {
        var failure = new RunFailureTextTest.Refused("the subscriptions could not be read", new SQLException("permission denied for table s", "42501"));

        assertThat(served(failure)).isEqualTo("the subscriptions could not be read");
    }

    @Test
    void aStructuralSqlDiagnosticIsServedWithTheDatabasesSentence() {
        var sql = new SQLException("ERROR: column \"ordered_at\" is of type timestamp with time zone but expression is of type character varying", "42804");

        assertThat(served(new ConnectorException(Jdbc.failureText("DynamicTableWriter.insertRows", sql), sql)))
            .contains("SQLSTATE 42804").contains("ordered_at").doesNotContain("DynamicTableWriter");
    }

    @Test
    void aRawSdkExceptionIsServedByItsStatusAndCodeNeverItsMessage() {
        RuntimeException aws = S3Exception.builder().statusCode(403)
            .awsErrorDetails(AwsErrorDetails.builder().errorCode("AccessDenied").errorMessage("Access Denied for secret-bucket").build())
            .message("Access Denied (Service: S3, Status Code: 403, Request ID: R3QU35T, host minio.internal)").build();

        assertThat(served(aws)).isEqualTo("S3 failed: HTTP 403 AccessDenied");
    }

    /** Review of #2689: a stranger's words above a SQL cause stay off the run row; the diagnostic travels alone. */
    @Test
    void aPlainWrapperAboveASqlCauseIsNotServed() {
        var sql = new SQLException("ERROR: relation \"orders\" does not exist", "42P01");

        assertThat(served(new RuntimeException("GET https://reader:SENTINEL-7f3@erp.example/orders failed", sql)))
            .isEqualTo("ERROR: relation \"orders\" does not exist");
    }

    /** Review of #2689: an S3-compatible endpoint's own error code stays off the run row; its status travels. */
    @Test
    void anS3CodeOfNoneOfS3sIsNotServed() {
        RuntimeException aws = S3Exception.builder().statusCode(502)
            .awsErrorDetails(AwsErrorDetails.builder().errorCode("Gateway-SENTINEL-7f3").build()).build();

        assertThat(served(aws)).isEqualTo("S3 failed: HTTP 502");
    }

    @Test
    void anyOtherFailureIsServedAsTheGenericSentence() {
        assertThat(served(new NumberFormatException("For input string: \"4111222233334444\""))).isEqualTo(Jdbc.INTERNAL_STEP);
    }

    /** Runs one endpoint whose reader throws {@code failure}, and reads the message its run row serves. */
    private String served(RuntimeException failure) {
        var type = new ChunkLoopNoProgressNetIT.ProbeType(n -> { throw failure; });
        Seeded s = fixtures.seed(type.id(), "served-");

        RunStatus status = TenantContext.callAsSystem(() -> engine.runChunks(s.connector(), s.endpoint(), s.runId(), type));

        assertThat(status).isInstanceOf(RunStatus.Failed.class);
        ConnectorRun run = fixtures.persistedRun(s.runId());
        assertThat(run.getStatus()).isEqualTo("Failed");
        return run.getErrorMessage();
    }
}
