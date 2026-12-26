package io.lumnik.llm.spi;

/**
 * The model runtime failed or is unreachable — not running, model not pulled, out of
 * memory, stale GPU drivers… A deployment state, not a bug: owed an honest refusal at
 * the API door, never an anonymous 500. Thrown by the port implementations at their
 * boundary; lives in the SPI so every caller can translate it without knowing the
 * provider.
 *
 * <p>The message names the port, never its cause's text: a library wrote it about the operator's runtime (a host, an
 * address, a client method), and a door shows the message to whoever asked (#2662). The cause stays attached, for the
 * log.
 */
public class ModelUnavailableException extends RuntimeException {

    public ModelUnavailableException(String portName, Throwable cause) {
        super("the model runtime failed or is unreachable (" + portName + ")", cause);
    }

    /** A model failure the hub words itself, its runtime not in question: {@link ModelReplyCutException}. */
    protected ModelUnavailableException(String message) {
        super(message);
    }

    /** What an operator does about it, which a door gives beside the message (#2664): a runtime that answers. */
    public String hint() {
        return "is the model runtime (Ollama) running, the model pulled, with enough free memory and fresh GPU drivers?";
    }
}
