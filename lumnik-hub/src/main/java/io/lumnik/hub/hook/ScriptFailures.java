package io.lumnik.hub.hook;

import io.lumnik.hub.hook.kts.ScriptCompileException;

/** What an operator's Kotlin script failure may say about itself without quoting the value it could not read. */
public final class ScriptFailures {

    private ScriptFailures() {}

    /**
     * "{@code <Kind> at line N}" of the script's own frame — what a script failure may say without quoting a value
     * (#1432, #1435). The line is left out when the failure is not in the script's text.
     */
    public static String kindAndLine(Throwable e) {
        for (StackTraceElement frame : e.getStackTrace()) {
            String file = frame.getFileName();
            // The stdlib is Kotlin too (_Collections.kt), and so is the hub's runner (KtsScriptRunner.kt): their frames
            // are skipped, or the author would be sent to a line of their script that is not the cause.
            if (file != null && (file.endsWith(".kts") || file.endsWith(".kt")) && frame.getLineNumber() > 0
                    && !frame.getClassName().startsWith("kotlin.") && !frame.getClassName().startsWith("io.lumnik.")) {
                return e.getClass().getSimpleName() + " at line " + frame.getLineNumber();
            }
        }
        return e.getClass().getSimpleName();
    }

    /**
     * "{@code does not compile at line N, column C}" — what a refusal may say of a script that does not compile (#2683):
     * the compiler's report can quote the script's text, and the hub's log keeps it. No position when it gave none.
     */
    public static String doesNotCompile(ScriptCompileException e) {
        return e.getRefusal();
    }
}
