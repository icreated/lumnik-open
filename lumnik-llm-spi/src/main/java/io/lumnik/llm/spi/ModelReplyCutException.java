package io.lumnik.llm.spi;

/**
 * The model answered, but its reply reached the output bound and was cut (#1067). Its runtime did not fail: an
 * operator raises the bound. A {@link ModelUnavailableException} still, so every door that refuses a model failure
 * refuses this one, and its {@link #hint()} says what an operator does about it.
 */
public class ModelReplyCutException extends ModelUnavailableException {
    public ModelReplyCutException(String portName) {
        super("the model's reply reached its output limit and was cut (" + portName + ")");
    }

    /** A higher bound, not a runtime to restart. */
    @Override
    public String hint() {
        return "an operator can raise the model's output limit, ASK_SQL_NUM_PREDICT: docs/rag/models.md";
    }
}
