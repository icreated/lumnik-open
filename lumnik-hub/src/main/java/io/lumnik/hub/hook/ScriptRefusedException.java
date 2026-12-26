package io.lumnik.hub.hook;

/**
 * {@link KotlinScriptHost}'s refusal of a script reference — no hooks directory, a name it does not hold, a malformed
 * reference, a classpath: resource it does not find, a hooks: file it cannot read: its own sentence, naming the
 * reference the manifest wrote (#2683). A caller may show it; any other exception under the host is no refusal.
 */
public class ScriptRefusedException extends IllegalArgumentException {

    public ScriptRefusedException(String message) {
        super(message);
    }

    public ScriptRefusedException(String message, Throwable cause) {
        super(message, cause);
    }
}
