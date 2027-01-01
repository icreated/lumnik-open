package io.lumnik.hub.export.run;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import io.lumnik.hub.export.SnapshotStats;
import io.lumnik.hub.export.destination.FileDestination;
import io.lumnik.hub.export.destination.FileDestinationCollisionException;
import io.lumnik.hub.export.destination.FileDestinationException;
import io.lumnik.hub.export.destination.FileDestinationException.Fault;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Mockito;

/** Spec 2026-11-30 §10's failure table as code (#2234): whose failure it is decides what the Export's queue does. */
class QueueReactionTest {

    static Stream<Arguments> theDocuments() {
        return Stream.of(
            Arguments.of(ExportFailureCode.EMPTY, new ExportRunFailure(ExportFailureCode.EMPTY, "no row")),
            Arguments.of(ExportFailureCode.DEFINITION, new ExportRunFailure(ExportFailureCode.DEFINITION,
                "the artifact name for this document is too long: a segment of 300 bytes in path — at most 255")),
            Arguments.of(ExportFailureCode.GENERATION, new IllegalStateException("a formatter could not write")),
            Arguments.of(ExportFailureCode.COLLISION, new FileDestinationCollisionException("already there", null)),
            Arguments.of(ExportFailureCode.PUBLICATION, new FileDestinationException(Fault.DOCUMENT,
                "export exceeds the S3 destination's maximum size", null)));
    }

    @ParameterizedTest
    @MethodSource("theDocuments")
    void aDocumentsFailureLetsTheQueueGoOn(ExportFailureCode code, Throwable failure) {
        assertThat(QueueReaction.after(code, failure)).isEqualTo(QueueReaction.GO_ON);
    }

    @Test
    void anUnreachableDestinationPausesTheQueue() {
        var failure = new FileDestinationException(Fault.UNREACHABLE, "SFTP destination: sftp:22 is unreachable", null);
        assertThat(QueueReaction.after(ExportFailureCode.PUBLICATION, failure)).isEqualTo(QueueReaction.PAUSE);
    }

    /** #2843: the file a run met after a lost one is gone when it is read: the document waits, the queue does not pass it. */
    @Test
    void aFileGoneSinceTheCollisionPausesTheQueue() {
        FileDestination met = Mockito.mock(FileDestination.class);
        Mockito.when(met.commit()).thenThrow(new FileDestinationCollisionException("already there", null));
        Mockito.when(met.existing(3, "abc")).thenThrow(new FileDestinationException(Fault.UNREACHABLE, "it is gone", null));

        Throwable failure = catchThrowable(() -> ExportRunner.commit(UUID.randomUUID(), met, new SnapshotStats(1, 3, "abc"),
            true));

        assertThat(failure).hasMessage("it is gone");
        assertThat(QueueReaction.after(ExportFailureCode.PUBLICATION, failure)).isEqualTo(QueueReaction.PAUSE);
    }

    @ParameterizedTest
    @MethodSource("codes")
    void aRefusedConfigurationSuspendsTheQueueWhereverItSitsInTheChain(ExportFailureCode code) {
        var refused = new FileDestinationException(Fault.REFUSED, "SFTP destination: the host key is refused", null);
        assertThat(QueueReaction.after(code, new RuntimeException("wrapped", refused)))
            .isEqualTo(QueueReaction.SUSPEND);
    }

    static Stream<ExportFailureCode> codes() {
        return Stream.of(ExportFailureCode.PUBLICATION, ExportFailureCode.DEFINITION);
    }

    /** #2288: a joined metric not computed yet is a wait, not the document's failure: the queue pauses and tries again. */
    @Test
    void aJoinedMetricNotComputedYetPausesTheQueue() {
        var failure = ExportRunFailure.joinedMetricNotComputed("metric open_by_customer is invalid: no column amt");
        assertThat(failure.code()).isEqualTo(ExportFailureCode.GENERATION);
        assertThat(failure.getMessage()).isEqualTo("metric open_by_customer is invalid: no column amt: the columns joined from it "
            + "would be empty — run the export again once it is computed");
        assertThat(QueueReaction.after(failure.code(), failure)).isEqualTo(QueueReaction.PAUSE);
    }

    @Test
    void anUnclassifiedDestinationFailureCountsAsUnreachable() {
        assertThat(QueueReaction.after(ExportFailureCode.PUBLICATION, new FileDestinationException("x")))
            .isEqualTo(QueueReaction.PAUSE);
        assertThat(QueueReaction.after(ExportFailureCode.PUBLICATION, new IllegalStateException("a client's own")))
            .isEqualTo(QueueReaction.PAUSE);
    }
}
