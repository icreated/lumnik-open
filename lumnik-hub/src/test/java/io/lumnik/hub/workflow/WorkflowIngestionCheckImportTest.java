package io.lumnik.hub.workflow;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** #2164: the check after a one-shot import runs once the import committed; its failure never fails the import. */
class WorkflowIngestionCheckImportTest {

    @Test
    void a_check_that_fails_after_an_import_is_swallowed() {
        WorkflowIngestionCheck check = new WorkflowIngestionCheck();
        check.registry = mock(WorkflowRegistry.class);
        when(check.registry.checkedOnIngestion(anyLong(), any())).thenThrow(new IllegalStateException("registry down"));

        assertThatCode(() -> check.checkAfterImport(1L, "ext.orders")).doesNotThrowAnyException();
    }
}
