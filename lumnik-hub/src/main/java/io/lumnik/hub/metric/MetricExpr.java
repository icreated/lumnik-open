package io.lumnik.hub.metric;

import java.math.BigDecimal;
import java.util.List;

/** A parsed metric expression. The hub writes SQL from this tree, never from the text it came from. */
public sealed interface MetricExpr {

    /** The expressions directly under this one, in order; none for a leaf. */
    default List<MetricExpr> children() {
        return switch (this) {
            case Neg n -> List.of(n.e());
            case Binary b -> List.of(b.l(), b.r());
            case Call c -> c.args();
            case Column c -> List.of();
            case MeasureRef r -> List.of();
            case Literal l -> List.of();
        };
    }

    /** A column of the entity (inside {@code sum/avg/min/max}); the name keeps the case it was written in. */
    record Column(String name) implements MetricExpr {}

    /** A measure of the same metric (inside {@code formula}). */
    record MeasureRef(String name) implements MetricExpr {}

    /** A plain decimal literal. Named {@code Literal}, not {@code Number}: that would shadow {@code java.lang.Number}. */
    record Literal(BigDecimal value) implements MetricExpr {}

    record Neg(MetricExpr e) implements MetricExpr {}

    /** {@code op} is one of {@code + - * /}. */
    record Binary(char op, MetricExpr l, MetricExpr r) implements MetricExpr {}

    record Call(String fn, List<MetricExpr> args) implements MetricExpr {}
}
