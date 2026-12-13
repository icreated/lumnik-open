package io.lumnik.hub.process.watch;

import io.lumnik.hub.view.ViewFilter;

import java.math.BigDecimal;

/**
 * A condition as a fingerprint writes it (#2211, #2287): {@code column op value}, a column operand as {@code {name}}.
 * A plain decimal the evaluator compares by value (an ordering, or {@code =} on a number column) is written by its
 * value, so {@code 15.0} is {@code 15}; on a text column {@code =} compares text, and {@code 01} stays {@code 01}. One
 * writer for the metric watch's fingerprint and the row watch's, so the two cannot drift.
 */
public final class ConditionText {

    private ConditionText() {}

    public static String written(ViewFilter f, boolean numberColumn) {
        String operand = f.operandColumn() != null ? "{" + f.operandColumn() + "}"
            : f.clock() != null ? f.clock().text() : f.value();
        if (f.operandColumn() == null && ViewFilter.isNumeric(f.value()) && (f.ordering() || numberColumn))
            operand = new BigDecimal(f.value().strip()).stripTrailingZeros().toPlainString();
        return f.column() + " " + f.op() + " " + operand;
    }
}
