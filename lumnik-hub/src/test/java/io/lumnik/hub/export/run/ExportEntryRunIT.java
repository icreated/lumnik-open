package io.lumnik.hub.export.run;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static io.lumnik.hub.export.ExportOnEntryFixture.EXPORT;
import static io.lumnik.hub.export.ExportOnEntryFixture.TENANT;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2233: one entry run (spec 2026-11-30 §11) — it reads its document's rows only, names its file by the key encoded
 * into one safe segment, publishes nothing for a document without a row, fails one document whose name does not fit,
 * and delivers an event at most once. Cases 14 and 14a; Review Focus 1.
 */
@QuarkusTest
class ExportEntryRunIT extends ExportEntryITSupport {

    private static final Instant OBSERVED = Instant.parse("2026-11-30T08:15:00Z");

    private ExportRunner.Launch launch(long event, String key) {
        RunCause.Entered cause = new RunCause.Entered(event, key, 1, OBSERVED);
        return runner.launch(new ExportRunRequest(TENANT, EXPORT, cause, null, cause.observedAt(), 1, null));
    }

    private ExportRunView delivered(ExportRunner.Launch launch) throws Exception {
        assertThat(launch.result()).isInstanceOf(StartResult.Started.class);
        awaitWorker(launch.worker());
        return view(((StartResult.Started) launch.result()).runId());
    }

    @Test
    void an_entry_run_delivers_its_documents_rows_under_its_encoded_name() throws Exception {
        parcel("WH/OUT/00042", "P2", "4");
        parcel("WH/OUT/00042", "P1", "3");
        parcel("L-7", "P3", "9");

        ExportRunView run = delivered(launch(900_001, "WH/OUT/00042"));

        assertThat(run.status()).isEqualTo(ExportRunStatus.COMPLETED);
        assertThat(run.trigger()).isEqualTo(ExportTrigger.ENTRY);
        assertThat(run.eventId()).isEqualTo(900_001L);
        assertThat(run.docKey()).as("the key as the ERP wrote it").isEqualTo("WH/OUT/00042");
        assertThat(run.entrySeq()).isEqualTo(1L);
        assertThat(run.location()).isEqualTo(path("loading-WH%2FOUT%2F00042-1.csv"));
        assertThat(remote(path("loading-WH%2FOUT%2F00042-1.csv")))
            .isEqualTo("\"parcel_no\",\"loading_no\",\"weight_kg\"\r\n\"P1\",\"WH/OUT/00042\",\"3\"\r\n"
                + "\"P2\",\"WH/OUT/00042\",\"4\"\r\n");
    }

    @Test
    void a_document_without_a_row_fails_empty_and_publishes_nothing() throws Exception {
        parcel("L-7", "P3", "9");

        ExportRunView run = delivered(launch(900_002, "L-NONE"));

        assertThat(run.status()).isEqualTo(ExportRunStatus.FAILED);
        assertThat(run.failureCode()).isEqualTo(ExportFailureCode.EMPTY);
        assertThat(run.failureReason()).isEqualTo("no row of entity ExportOnEntryParcel matches this document "
            + "(L-NONE): nothing was published");
        assertThat(files()).as("no file, no temporary file").isEmpty();
    }

    @Test
    void a_document_whose_name_does_not_fit_fails_alone() throws Exception {
        ExportRunView run = delivered(launch(900_003, "é".repeat(300)));

        assertThat(run.status()).isEqualTo(ExportRunStatus.FAILED);
        assertThat(run.failureCode()).isEqualTo(ExportFailureCode.DEFINITION);
        assertThat(run.failureReason()).startsWith("the artifact name for this document is too long: a segment of ");
        assertThat(files()).isEmpty();
    }

    @Test
    void a_key_with_a_control_character_is_shown_escaped() throws Exception {
        ExportRunView run = delivered(launch(900_004, "L\n9"));

        assertThat(run.failureCode()).isEqualTo(ExportFailureCode.EMPTY);
        assertThat(run.failureReason()).contains("(L\\u000a9)").doesNotContain("\n");
    }

    @Test
    void an_event_is_delivered_once() throws Exception {
        parcel("L-8", "P8", "1");
        UUID first = delivered(launch(900_005, "L-8")).id();

        ExportRunner.Launch again = launch(900_005, "L-8");

        assertThat(again.result()).isInstanceOf(StartResult.OccurrenceTaken.class);
        assertThat(runs()).extracting(ExportRunView::id).containsExactly(first);
    }
}
