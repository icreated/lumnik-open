package io.lumnik.hub.entity;

import io.lumnik.hub.entity.JoinedWindows.Cited;
import io.lumnik.hub.metric.MetricCompiler;
import io.lumnik.hub.metric.StoredCitation;
import io.lumnik.hub.metric.StoredCitation.Unfolded;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * #2300: an Entity formula as its readers cite it — a decision on its row, a period close, the chat's card. A formula
 * has no definition of its own a metric could state: its definition unfolds down to the metrics, so the proof says what
 * was computed from what. Written from the parsed tree, never from the text, so two texts of one tree read the same and
 * two trees never do (the spec's « injective »).
 */
public final class EntityFormulaCitation {

    private EntityFormulaCitation() {
    }

    /**
     * The definition: {@code formula(<as written>)}, then each column it reads, depth first, each once:
     * {@code <col> ← <metric>: <its unfolded definition>} for a joined measure (#2303; {@code <metric> (no definition)}
     * when {@code byMetric} holds no citation of it), {@code <col> ← formula(<as written>)} for another formula, its own
     * operands right after it, and {@code <col> ← the row} for a column the row holds. {@code formula} is one of
     * {@code m}'s formulas; {@code byMetric}: each joined metric's citation, of the definition version the reader read.
     * And the parts it joins (#2369), each whole — a joined measure's part holds its metric's whole definition: what a
     * decision's « Chiffres composés » says once across its formulas, as « Pourquoi » says a metric's parts (#2362).
     */
    static Unfolded unfolding(EntityManifest m, String formula, Map<String, StoredCitation> byMetric) {
        return unfolded(m, formula, byMetric, written(m, formula));
    }

    /**
     * The definition ({@link #unfolding}) as the chat's card writes it: the formula's declared unit right after the formula as written,
     * where it cannot read as an operand's.
     */
    public static String definitionWithUnit(EntityManifest m, String formula, Map<String, StoredCitation> byMetric) {
        String unit = m.formulaOf(formula).orElseThrow().unit();
        return unfolded(m, formula, byMetric, written(m, formula) + " (" + unit + ")").definition();
    }

    /**
     * The {@link #unfolding} of each formula among {@code read}: a reader that cites many rows with one set of
     * citations (a period close) unfolds them once and hands them to {@link #valuesOf} on every row.
     */
    public static Map<String, Unfolded> unfoldings(EntityManifest m, Set<String> read,
                                                   Map<String, StoredCitation> byMetric) {
        Map<String, Unfolded> unfoldings = new LinkedHashMap<>();
        for (String column : read)
            if (m.formulaOf(column).isPresent()) unfoldings.put(column, unfolding(m, column, byMetric));
        return unfoldings;
    }

    /**
     * Each formula among {@code read}, in its order: its column, its value on the row, its declared unit and its
     * definition, from {@code unfoldings} ({@link #unfoldings} of the same {@code read}). A column of {@code read}
     * that is no formula is not one of them. A formula over a window (#2304) carries exactly that window — the one its
     * row was read with, from {@code byMetric}'s citations — as the window's own columns do: its definition followed by
     * it, and a {@code window} object; over none, or over a row with none, as before, with the parts its definition
     * joins (#2369). One over a window has none: its last part is no window's rule, the window belongs to the operand
     * that reads it. {@code windows}: the windows the reader's batch of rows holds, each read once.
     */
    public static List<Map<String, Object>> valuesOf(EntityManifest m, Set<String> read, Map<String, Object> content,
                                                     Map<String, Unfolded> unfoldings,
                                                     Map<String, StoredCitation> byMetric, JoinedWindows.Memo windows) {
        List<Map<String, Object>> values = new ArrayList<>();
        for (String column : read)
            m.formulaOf(column).ifPresent(f -> {
                Map<String, Object> value = new LinkedHashMap<>();
                value.put("column", column);
                value.put("value", content.get(column));
                value.put("unit", f.unit());
                Unfolded unfolded = unfoldings.get(column);
                windowOf(m, column, byMetric, content, windows).ifPresentOrElse(
                    w -> w.window().cite(value, w.entry(), unfolded.definition()), () -> {
                        value.put("definition", unfolded.definition());
                        value.put(Unfolded.PARTS, unfolded.parts());
                    });
                values.add(value);
            });
        return values;
    }

    /**
     * The window {@code formula} reads on the row {@code content}: that of the first column it reads, transitively,
     * that is a window's. The apply refuses a formula over two (#2304), so the first is the only one.
     */
    private static Optional<Cited> windowOf(EntityManifest m, String formula, Map<String, StoredCitation> byMetric,
                                            Map<String, Object> content, JoinedWindows.Memo windows) {
        for (String column : m.withFormulaOperands(List.of(formula))) {
            Optional<Cited> window = m.metricJoinOf(column).flatMap(j -> JoinedWindows.of(content, j.metric(),
                byMetric.get(j.metric()), j.measureOf(column), windows));
            if (window.isPresent()) return window;
        }
        return Optional.empty();
    }

    /** {@code head}, then each column {@code formula} reads as {@link #definition} unfolds it, joined by semicolons. */
    private static Unfolded unfolded(EntityManifest m, String formula, Map<String, StoredCitation> byMetric,
                                     String head) {
        List<String> parts = new ArrayList<>(List.of(head));
        unfold(m, formula, byMetric, new HashSet<>(Set.of(formula)), parts);
        return new Unfolded(String.join("; ", parts), parts);
    }

    /** The parser refuses a cycle and caps the formulas: the recursion is as deep as a chain of them, at most. */
    private static void unfold(EntityManifest m, String formula, Map<String, StoredCitation> byMetric, Set<String> seen,
                               List<String> parts) {
        for (String operand : m.formulaOf(formula).orElseThrow().operands()) {
            if (!seen.add(operand)) continue;
            if (m.formulaOf(operand).isPresent()) {
                parts.add(operand + " ← " + written(m, operand));
                unfold(m, operand, byMetric, seen, parts);
            } else {
                parts.add(operand + " ← " + source(m, operand, byMetric));
            }
        }
    }

    /** Where a column that is no formula comes from: its metric and the measure's definition, or the row itself. */
    private static String source(EntityManifest m, String column, Map<String, StoredCitation> byMetric) {
        return m.metricJoinOf(column).map(j -> {
            StoredCitation citation = byMetric.get(j.metric());
            String unfolded = citation == null ? null : citation.unfolded(j.measureOf(column));
            return unfolded == null ? j.metric() + " (no definition)" : j.metric() + ": " + unfolded;
        }).orElse("the row");
    }

    private static String written(EntityManifest m, String formula) {
        return "formula(" + MetricCompiler.written(m.formulaOf(formula).orElseThrow().expr()) + ")";
    }
}
