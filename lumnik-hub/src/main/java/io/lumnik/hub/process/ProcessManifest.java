package io.lumnik.hub.process;

import java.util.List;

/**
 * A hand-written kind:Process (notify) manifest: trigger → when-conditions → the event to emit.
 * {@code emitFields} are the columns the payload carries besides those the message names (#1365),
 * never null. {@code emitKey} is the column whose value keys the decision, {@code null} for the row hash (#1823).
 * Exactly one of {@code onTable} (a {@code data.row.changed} Process) and {@code onMetric} (a {@code metric.published}
 * one, #2212) is set. {@code roll} (#2304) is what a Process on a periods column does when its period rolls, null when
 * the manifest declares none. {@code bands} (#2301) is the table a Process on rows declares in place of a {@code when}:
 * then {@code when} and {@code emitMessage} are null and {@code emitFields} is empty; null for a {@code when} Process.
 * {@code hold} (#2435) is how long a {@code when} on rows must hold before it decides, as written ({@code 30m},
 * {@code {hold_minutes}m}); null when the manifest declares none. {@code members} (#2426) are the members of the row's
 * group its decision names; null when it names none. {@code heldBy} (#2425) is the parent Process whose condition holds
 * this one's decisions for a key; null when none does.
 */
public record ProcessManifest(String name, String scope, String onEvent, String onTable,
                              List<String> when, String emitType, String emitMessage, List<String> emitFields,
                              String emitKey, String onMetric, Roll roll, BandTable bands, String hold,
                              DecisionMembers members, HeldBy heldBy) {

    /** A Process no other holds (#2425). */
    public ProcessManifest(String name, String scope, String onEvent, String onTable,
                           List<String> when, String emitType, String emitMessage, List<String> emitFields,
                           String emitKey, String onMetric, Roll roll, BandTable bands, String hold,
                           DecisionMembers members) {
        this(name, scope, onEvent, onTable, when, emitType, emitMessage, emitFields, emitKey, onMetric, roll, bands, hold,
            members, null);
    }

    /** A Process naming no members (#2426). */
    public ProcessManifest(String name, String scope, String onEvent, String onTable,
                           List<String> when, String emitType, String emitMessage, List<String> emitFields,
                           String emitKey, String onMetric, Roll roll, BandTable bands, String hold) {
        this(name, scope, onEvent, onTable, when, emitType, emitMessage, emitFields, emitKey, onMetric, roll, bands, hold,
            null);
    }

    /** A Process with no hold (#2435). */
    public ProcessManifest(String name, String scope, String onEvent, String onTable,
                           List<String> when, String emitType, String emitMessage, List<String> emitFields,
                           String emitKey, String onMetric, Roll roll, BandTable bands) {
        this(name, scope, onEvent, onTable, when, emitType, emitMessage, emitFields, emitKey, onMetric, roll, bands, null);
    }

    /** A Process with no table of bands (#2301): a {@code when}. */
    public ProcessManifest(String name, String scope, String onEvent, String onTable,
                           List<String> when, String emitType, String emitMessage, List<String> emitFields,
                           String emitKey, String onMetric, Roll roll) {
        this(name, scope, onEvent, onTable, when, emitType, emitMessage, emitFields, emitKey, onMetric, roll, null);
    }

    /** A Process with no roll (#2304): every manifest that reads no period. */
    public ProcessManifest(String name, String scope, String onEvent, String onTable,
                           List<String> when, String emitType, String emitMessage, List<String> emitFields,
                           String emitKey, String onMetric) {
        this(name, scope, onEvent, onTable, when, emitType, emitMessage, emitFields, emitKey, onMetric, null, null);
    }
}
