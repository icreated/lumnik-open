package io.lumnik.hub.export;

import io.lumnik.hub.export.run.StartResult;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** #2394: what the run door answers when no run was claimed because the Export is gone, or is another one now. */
class ExportRunResourceAnswerTest {

    @Test
    void anExportWithNoRowLeftIsNotFound() {
        Response r = ExportRunResource.answer("carrier-parcels", new StartResult.NotFound());
        assertThat(r.getStatus()).isEqualTo(404);
        assertThat(r.getEntity()).isEqualTo(Map.of("error", "no export named 'carrier-parcels'"));
    }

    @Test
    void anExportAppliedAgainWhileTheRunStartedIsAConflictToRunAgain() {
        Response r = ExportRunResource.answer("carrier-parcels", new StartResult.Changed());
        assertThat(r.getStatus()).isEqualTo(409);
        assertThat(r.getEntity())
            .isEqualTo(Map.of("error", "export 'carrier-parcels' changed while the run was starting: run it again"));
    }
}
