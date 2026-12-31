package io.lumnik.hub.connector.runtime;

import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.exceptions.AuthoredRunFailure;
import io.lumnik.hub.connector.exceptions.ConfigValidationException;
import io.lumnik.hub.connector.exceptions.ConnectorException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.nio.channels.ClosedByInterruptException;
import java.util.List;
import org.apache.http.conn.ConnectTimeoutException;
import org.apache.http.conn.ConnectionPoolTimeoutException;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.io.IOException;
import java.net.ConnectException;
import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;

/** #2683: the sentence a failed run serves — fail-closed, the exports' contract. */
class RunFailureTextTest {

    /** An authored refusal, the hub's words whole, with a database failure beneath it. */
    static final class Refused extends RuntimeException implements AuthoredRunFailure {
        Refused(String message, Throwable cause) {
            super(message, cause);
        }
    }

    @Test
    void anAuthoredRefusalIsServedAsWrittenEvenWithASqlCause() {
        var failure = new Refused("the subscriptions could not be read", new SQLException("permission denied for table s", "42501"));

        assertThat(RunFailureText.of(failure)).isEqualTo("the subscriptions could not be read");
    }

    @Test
    void aStructuralSqlDiagnosticKeepsTheDatabasesSentence() {
        var sql = new SQLException("ERROR: column \"ordered_at\" is of type timestamp with time zone but expression is of type character varying", "42804");
        var failure = new ConnectorException(Jdbc.failureText("DynamicTableWriter.insertRows", sql), sql);

        assertThat(RunFailureText.of(failure))
            .contains("SQLSTATE 42804").contains("ordered_at")
            .doesNotContain("DynamicTableWriter");   // a code label is the log's (#2262)
    }

    @Test
    void aRowValueInASqlFailureIsWithheld() {
        var sql = new SQLException("ERROR: duplicate key value violates unique constraint \"t_pkey\"\n  Detail: Key (id)=(4111222233334444) already exists.", "23505");
        var failure = new ConnectorException(Jdbc.failureText("DynamicTableWriter.upsert", sql), sql);

        assertThat(RunFailureText.of(failure)).contains("SQLSTATE 23505").doesNotContain("4111222233334444");
    }

    @Test
    void aRawAwsServiceFailureIsSaidByItsStatusAndCodeNeverItsMessage() {
        RuntimeException aws = S3Exception.builder().statusCode(403)
            .awsErrorDetails(AwsErrorDetails.builder().errorCode("AccessDenied").errorMessage("Access Denied for secret-bucket").build())
            .message("Access Denied (Service: S3, Status Code: 403, Request ID: R3QU35T)").build();

        assertThat(RunFailureText.of(aws)).isEqualTo("S3 failed: HTTP 403 AccessDenied");
    }

    @Test
    void aRawAwsClientFailureIsSaidByItsKindNeverTheHost() {
        RuntimeException aws = SdkClientException.builder()
            .message("Unable to execute HTTP request: Connect to minio.internal:9000 [minio.internal/10.0.0.5] failed")
            .cause(new ConnectException("Connection refused")).build();

        assertThat(RunFailureText.of(aws)).isEqualTo("S3 failed: connection failed");
    }

    @Test
    void aRawLibraryFailureIsTheGenericSentence() {
        assertThat(RunFailureText.of(new NumberFormatException("For input string: \"4111222233334444\"")))
            .isEqualTo(Jdbc.INTERNAL_STEP);
        assertThat(RunFailureText.of(new IllegalStateException("unexpected"))).isEqualTo(Jdbc.INTERNAL_STEP);
    }

    @Test
    void aFamilyIsServedAsWrittenNeverItsCausesText() {
        var failure = new ConnectorException("FileSource sftp failed", new IOException("host 10.0.0.5: Connection reset"));

        assertThat(RunFailureText.of(failure)).isEqualTo("FileSource sftp failed");
    }

    /** A family under a plain wrapper is still the hub's sentence, the wrapper's own words being the library's. */
    @Test
    void aFamilyBeneathAPlainWrapperIsFound() {
        var failure = new RuntimeException("wrapped", new ConfigValidationException("Unknown pagination kind: carrier-pigeon"));

        assertThat(RunFailureText.of(failure)).isEqualTo("Unknown pagination kind: carrier-pigeon");
    }

    /** A writer's code label over a non-database cause names a Java class: an internal step, for a reader (#2262). */
    @Test
    void aCodeLabelOverANonDatabaseCauseIsAnInternalStep() {
        var nfe = new NumberFormatException("For input string: \"x\"");
        var failure = new ConnectorException(Jdbc.failureText("DynamicTableWriter.insertRows", nfe), nfe);

        assertThat(RunFailureText.of(failure)).isEqualTo(Jdbc.INTERNAL_STEP);
    }

    /**
     * A family over a family: the outer one says what stopped, the inner one why — both the hub's words. The hybrid
     * writer's registration wraps a scope refusal under a code label, which alone is an internal step (code-review).
     */
    @Test
    void aFamilyOverAFamilyKeepsTheInnerSentence() {
        var refusal = new ConfigValidationException("connector.orders is read by an entity whose scopes connector 'erp' does not carry");
        var failure = new ConnectorException("connector.orders: its writer could not be recorded, so no row is written: "
            + Jdbc.failureText("HybridJsonbWriter.registerIfNeeded", refusal), refusal);

        assertThat(RunFailureText.of(failure))
            .startsWith("connector.orders: its writer could not be recorded")
            .endsWith(" — connector.orders is read by an entity whose scopes connector 'erp' does not carry");
    }

    /** An inner family the outer one already quotes is said once. */
    @Test
    void anInnerFamilyAlreadyQuotedIsNotRepeated() {
        var inner = new ConfigValidationException("unknown pagination kind");
        var failure = new ConnectorException("endpoint orders: unknown pagination kind", inner);

        assertThat(RunFailureText.of(failure)).isEqualTo("endpoint orders: unknown pagination kind");
    }

    /** An authored message is the hub's, but a code label in it is the log's, as at every other step (#2262). */
    @Test
    void anAuthoredMessageGivesItsCodeLabelToTheLogOnly() {
        var failure = new Refused("the subscriptions could not be read (RowEventGate.read failed (SQLSTATE 08006))", null);

        assertThat(RunFailureText.of(failure))
            .isEqualTo("the subscriptions could not be read (a database statement failed (SQLSTATE 08006))");
    }

    /** An authored failure with no words is not served as nothing: the next step speaks. */
    @Test
    void anAuthoredFailureWithNoMessageIsNotServedAsNothing() {
        assertThat(RunFailureText.of(new Refused(null, null))).isEqualTo(Jdbc.INTERNAL_STEP);
    }

    /**
     * A SQL cause does not make a stranger's words the hub's: a wrapper that is no family lends the diagnostic nothing,
     * whatever its message quotes (review of #2689).
     */
    @Test
    void aPlainWrapperOverASqlCauseLendsItNothing() {
        var sql = new SQLException("ERROR: relation \"orders\" does not exist", "42P01");
        var failure = new RuntimeException("GET https://reader:SENTINEL-7f3@erp.example/orders failed", sql);

        assertThat(RunFailureText.of(failure)).isEqualTo("ERROR: relation \"orders\" does not exist").doesNotContain("SENTINEL");
    }

    /** A family above the SQL keeps its context; a plain wrapper between them still lends nothing. */
    @Test
    void aFamilyAboveTheSqlKeepsItsWordsAndOnlyThem() {
        var sql = new SQLException("ERROR: relation \"orders\" does not exist", "42P01");
        var failure = new ConnectorException("the write to ext.orders failed", new RuntimeException("SENTINEL-7f3", sql));

        assertThat(RunFailureText.of(failure))
            .isEqualTo("the write to ext.orders failed — ERROR: relation \"orders\" does not exist");
    }

    /** An S3-compatible endpoint answers what it likes: a code outside S3's own is not said (review of #2689). */
    @Test
    void anS3CodeOfNoneOfS3sIsNotSaid() {
        RuntimeException aws = S3Exception.builder().statusCode(502)
            .awsErrorDetails(AwsErrorDetails.builder().errorCode("Gateway-SENTINEL-7f3").build()).build();

        assertThat(RunFailureText.of(aws)).isEqualTo("S3 failed: HTTP 502");
    }

    /**
     * #2688, code-review: a worker interrupted mid-chunk — a cancel, or the hub shutting down — is no hub defect, wherever
     * the interrupt surfaces in the chain; a library may absorb the thread's flag and throw its own kind of it.
     */
    @Test
    void anInterruptInTheChainIsSaidToBeAnInterrupt() {
        assertThat(RunFailureText.of(new RuntimeException("x", new InterruptedException("SENTINEL-7f3"))))
            .isEqualTo(RunFailureText.INTERRUPTED);
        assertThat(RunFailureText.of(new IllegalStateException("read", new InterruptedIOException("SENTINEL-7f3"))))
            .isEqualTo(RunFailureText.INTERRUPTED);
        assertThat(RunFailureText.of(new RuntimeException(new ClosedByInterruptException())))
            .isEqualTo(RunFailureText.INTERRUPTED);
    }

    /** A socket timeout is an InterruptedIOException in the JDK's hierarchy, and no interrupt at all. */
    @Test
    void aSocketTimeoutIsNoInterrupt() {
        assertThat(RunFailureText.of(new IllegalStateException("read", new SocketTimeoutException("Read timed out"))))
            .isEqualTo(Jdbc.INTERNAL_STEP);
    }

    /** #2853: the S3 client's connect timeout is an InterruptedIOException too, and said as what it is. */
    @Test
    void theS3ClientsConnectTimeoutIsNoInterrupt() {
        for (IOException timeout : List.of(new ConnectTimeoutException("SENTINEL-7f3"), new ConnectionPoolTimeoutException("SENTINEL-7f3"))) {
            SdkClientException sdk = SdkClientException.create("SENTINEL-7f3", timeout);
            assertThat(RunFailureText.interrupted(sdk)).isFalse();
            assertThat(RunFailureText.of(sdk)).isEqualTo("S3 failed: connect timeout");
        }
    }
}
