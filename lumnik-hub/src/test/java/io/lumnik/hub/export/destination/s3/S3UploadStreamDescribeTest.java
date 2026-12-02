package io.lumnik.hub.export.destination.s3;

import org.junit.jupiter.api.Test;

import java.net.ConnectException;

import static org.assertj.core.api.Assertions.assertThat;

/** #2258: a failure that is not the store's answer is said in words, never by a Java class. */
class S3UploadStreamDescribeTest {

    @Test
    void a_failure_outside_the_stores_answer_names_no_class() {
        assertThat(S3UploadStream.describe(new IllegalStateException("x", new ConnectException("refused"))))
            .isEqualTo("connection failed");
    }
}
