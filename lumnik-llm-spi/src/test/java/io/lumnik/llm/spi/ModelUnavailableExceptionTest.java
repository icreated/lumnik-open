package io.lumnik.llm.spi;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2662: the message names the port, never its cause's text, which a library wrote about the operator's runtime. A
 * reply cut by its output limit says so: its runtime did not fail.
 */
class ModelUnavailableExceptionTest {

    @Test
    void aLibrarysCauseIsKeptButNeverQuoted() {
        RuntimeException cause = new RuntimeException("Connect to ollama.internal:11434 failed");
        ModelUnavailableException e = new ModelUnavailableException("ollama-analytic", cause);

        assertThat(e).hasMessage("the model runtime failed or is unreachable (ollama-analytic)").hasCause(cause);
    }

    @Test
    void aCutReplySaysItWasCutNotThatTheRuntimeFailed() {
        ModelUnavailableException e = new ModelReplyCutException("ollama-analytic");

        assertThat(e).hasMessage("the model's reply reached its output limit and was cut (ollama-analytic)").hasNoCause();
    }

    /** #2664: the gesture an operator makes beside the error, said by the failure itself, for every door. */
    @Test
    void eachFailureSaysWhatAnOperatorDoesAboutIt() {
        assertThat(new ModelUnavailableException("ollama", null).hint()).contains("model runtime (Ollama) running");
        assertThat(new ModelReplyCutException("ollama-analytic").hint()).contains("ASK_SQL_NUM_PREDICT")
            .doesNotContain("Ollama");
    }
}
