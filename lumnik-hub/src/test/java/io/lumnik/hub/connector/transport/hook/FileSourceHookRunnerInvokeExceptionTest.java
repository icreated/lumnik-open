package io.lumnik.hub.connector.transport.hook;

import io.lumnik.hub.connector.mapping.hooks.cell.ScriptFailedException;
import io.lumnik.hub.connector.transport.FileDescriptor;
import io.lumnik.hub.hook.KotlinScriptHost;
import io.lumnik.hub.hook.kts.ScriptCompileException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A script's own failure — its thrown exception, or a signature the runner cannot call — is a
 * {@code ScriptFailedException("Hook X#fn() failed: …")}, never an {@code IllegalArgumentException}: that
 * is the refusal's type, and {@code CsvIngestResource} maps it to a 4xx.
 */
class FileSourceHookRunnerInvokeExceptionTest {

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"test/throws-iae.kt", "test/wrong-signature.kt"})
    void a_scripts_own_failure_is_wrapped_not_mistaken_for_a_refusal(String scriptRef) {
        FileSourceHookRunner runner = new FileSourceHookRunner();
        runner.scriptHost = new KotlinScriptHost();

        var hook = new HookSpec("kotlin", scriptRef);
        var file = new FileDescriptor("/x.csv", 100, Instant.now(), null);

        RuntimeException ex = assertThrows(RuntimeException.class,
            () -> runner.shouldProcess(hook, file, null));
        assertFalse(ex instanceof IllegalArgumentException,
            "a script's own failure must not surface as the refusal's type: " + ex.getClass());
        assertTrue(ex.getMessage() != null && ex.getMessage().contains("#shouldProcess()"),
            "must name the hook and the function: " + ex.getMessage());
    }

    @Test
    void a_failure_names_the_kind_and_line_never_the_value_it_could_not_read() {   // #1435
        FileSourceHookRunner runner = new FileSourceHookRunner();
        runner.scriptHost = new KotlinScriptHost();

        var hook = new HookSpec("kotlin", "test/reads-a-value.kt");
        var file = new FileDescriptor("/x.csv", 100, Instant.now(), null);

        // a family: RunFailureFamilyWordsTest reads the words it is built with (#2683)
        ScriptFailedException ex = assertThrows(ScriptFailedException.class, () -> runner.shouldProcess(hook, file, null));
        assertEquals("Hook test/reads-a-value.kt#shouldProcess() failed: NumberFormatException at line 3",
            ex.getMessage());
        assertTrue(ex.getCause().getMessage().contains("env. 4 kg"), "the cause keeps it, for the hub's log");
    }

    /** #2495: K2 compiles a {@code .kt} hook under a {@code .kts} name; what it says still names the hook as written. */
    @Test
    void a_kt_hook_that_does_not_compile_is_named_as_written() {
        FileSourceHookRunner runner = new FileSourceHookRunner();
        runner.scriptHost = new KotlinScriptHost();
        var hook = new HookSpec("kotlin", "test/does-not-compile.kt");
        var file = new FileDescriptor("/x.csv", 100, Instant.now(), null);
        // #2683: the script, its line and column, never the compiler's report — the hub's log keeps it
        ScriptFailedException ex = assertThrows(ScriptFailedException.class, () -> runner.shouldProcess(hook, file, null));
        assertTrue(ex.getMessage().matches("Hook test/does-not-compile\\.kt does not compile at line 2, column \\d+"), ex::getMessage);
        String report = assertInstanceOf(ScriptCompileException.class, ex.getCause()).getReport();
        assertTrue(report.contains("does-not-compile.kt:2:"), report);
        assertFalse(report.contains(".kt.kts"), report);
    }

    /**
     * A call the declared signature cannot take fails in the hub's runner, not in the script: no line is named — the
     * runner's own would send the author to a line of their script that is not the cause (code-review of #2683 4/4).
     */
    @Test
    void a_failure_in_the_hubs_runner_names_no_line_of_the_script() {
        FileSourceHookRunner runner = new FileSourceHookRunner();
        runner.scriptHost = new KotlinScriptHost();
        var hook = new HookSpec("kotlin", "test/wrong-signature.kt");
        var file = new FileDescriptor("/x.csv", 100, Instant.now(), null);

        ScriptFailedException ex = assertThrows(ScriptFailedException.class, () -> runner.shouldProcess(hook, file, null));
        assertEquals("Hook test/wrong-signature.kt#shouldProcess() failed: IllegalStateException", ex.getMessage());
    }

    @Test
    void the_line_is_the_scripts_not_the_kotlin_stdlibs() {
        FileSourceHookRunner runner = new FileSourceHookRunner();
        runner.scriptHost = new KotlinScriptHost();

        var hook = new HookSpec("kotlin", "test/stdlib-throws.kt");
        var file = new FileDescriptor("/x.csv", 100, Instant.now(), null);

        RuntimeException ex = assertThrows(RuntimeException.class, () -> runner.shouldProcess(hook, file, null));
        assertEquals("Hook test/stdlib-throws.kt#shouldProcess() failed: NoSuchElementException at line 3",
            ex.getMessage());
    }
}
