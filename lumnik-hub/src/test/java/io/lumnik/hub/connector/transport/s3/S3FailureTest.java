package io.lumnik.hub.connector.transport.s3;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.net.ConnectException;

import static org.assertj.core.api.Assertions.assertThat;

/** One S3 translator for a run's source and an export's destination (#2258, #2658, #2683). */
class S3FailureTest {

    @Test
    void a_store_answer_is_its_status_and_code_never_its_message() {
        RuntimeException aws = S3Exception.builder().statusCode(403)
            .awsErrorDetails(AwsErrorDetails.builder().errorCode("AccessDenied").errorMessage("Access Denied for secret-bucket").build())
            .message("Access Denied (Service: S3, Status Code: 403, Request ID: R3QU35T)").build();

        assertThat(S3Failure.describe(aws)).isEqualTo("HTTP 403 AccessDenied");
    }

    @Test
    void a_failure_outside_the_stores_answer_names_no_class() {
        assertThat(S3Failure.describe(new IllegalStateException("x", new ConnectException("refused"))))
            .isEqualTo("connection failed");
    }

    /** The code comes from whatever answers at endpoint_url: one S3 does not define is not said (review of #2689). */
    @Test
    void a_code_s3_does_not_define_is_not_said() {
        RuntimeException aws = S3Exception.builder().statusCode(502)
            .awsErrorDetails(AwsErrorDetails.builder().errorCode("Gateway-SENTINEL-7f3").build()).build();

        assertThat(S3Failure.describe(aws)).isEqualTo("HTTP 502");
    }
}
