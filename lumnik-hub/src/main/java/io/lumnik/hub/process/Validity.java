package io.lumnik.hub.process;

import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.view.ClockOperand;

import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * How long each reading of an Entity stays attested (#2419): {@code columns.<col>.valid_for}, counted from the instant
 * its {@code observed_at} holds. A value past it — or with no instant, or no duration to count — is never judged by its
 * last value: {@link #masked} hands the lines a row where it is empty, and so is each formula of the Entity computed
 * from it; an empty value says nothing, so the subject keeps its band (« unknown: the row keeps its band »). A band's
 * lines in the decision say what was judged; its message, fields and evidence read the row as it is. Pure.
 *
 * @param columns each column declaring a validity, with its window and the formulas computed from it
 */
public record Validity(Map<String, Window> columns) {

    /** No column declares one: a row is judged as it is read. */
    public static final Validity NONE = new Validity(Map.of());

    /**
     * A column's window: the column holding when it was measured, the clock as long before now as it stays valid (null
     * for a duration this hub cannot read: never attested), and the Entity's formulas that read the column.
     */
    record Window(String observedAt, ClockOperand ago, Set<String> formulas) {}

    /** The windows {@code m}'s columns declare; {@link #NONE} when none does, or there is no Entity (a table). */
    public static Validity of(EntityManifest m) {
        if (m == null) return NONE;
        Map<String, Window> windows = new LinkedHashMap<>();
        m.columns().forEach((col, meta) -> {
            if (meta == null || meta.validFor() == null) return;
            Set<String> formulas = new LinkedHashSet<>();
            for (String f : m.formulas().keySet())
                if (m.withFormulaOperands(Set.of(f)).contains(col)) formulas.add(f);
            windows.put(col, new Window(meta.observedAt(), ClockOperand.ago(meta.validFor()), Set.copyOf(formulas)));
        });
        return windows.isEmpty() ? NONE : new Validity(Map.copyOf(windows));
    }

    /** {@code row} as the lines read it at {@code now}: each value no longer attested empty; the row itself untouched. */
    public Map<String, Object> masked(Map<String, Object> row, Instant now) {
        if (columns.isEmpty() || now == null) return row;
        Map<String, Object> masked = null;
        for (Map.Entry<String, Window> e : columns.entrySet()) {
            if (attested(e.getValue(), row, now)) continue;
            if (masked == null) masked = new HashMap<>(row);
            masked.put(e.getKey(), null);
            for (String f : e.getValue().formulas()) masked.put(f, null);
        }
        return masked == null ? row : masked;
    }

    /** Whether the reading was measured no longer ago than its window allows; never without an instant or a duration. */
    private static boolean attested(Window w, Map<String, Object> row, Instant now) {
        if (w.ago() == null || w.observedAt() == null) return false;
        Object seen = row.get(w.observedAt());
        Instant measured = seen == null ? null : ProcessRuleEvaluator.instantOf(seen);
        Instant bound = ProcessRuleEvaluator.bound(w.ago(), row, now);
        return measured != null && bound != null && !measured.isBefore(bound);
    }
}
