package io.lumnik.hub.export.destination.s3;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** #2258: a client the hub could not build is said in words, never by a Java class. */
class S3FileDestinationReasonTest {

    @Test
    void an_unbuildable_client_names_no_class() {
        assertThat(S3FileDestinationFactory.reason(new IllegalStateException("bad region")))
            .isEqualTo("the client could not be built");
    }
}
