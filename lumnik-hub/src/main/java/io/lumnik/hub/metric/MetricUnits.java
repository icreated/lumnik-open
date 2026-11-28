package io.lumnik.hub.metric;

import io.lumnik.hub.metric.MetricExpr.Binary;
import io.lumnik.hub.metric.MetricExpr.Call;
import io.lumnik.hub.metric.MetricExpr.Column;
import io.lumnik.hub.metric.MetricExpr.Literal;
import io.lumnik.hub.metric.MetricExpr.MeasureRef;
import io.lumnik.hub.metric.MetricExpr.Neg;

import java.util.Map;
import java.util.Objects;

/**
 * How a unit travels through a formula, minimally, so a citation never lends authority to a wrong unit: a measure
 * reference, unary minus, {@code abs} and {@code round} keep their operand's unit; {@code + - coalesce least greatest}
 * need one unit across their operands (a literal fits any) and keep it; {@code * /} leave it unknown. Pure.
 */
public final class MetricUnits {

    private MetricUnits() {}

    /** A literal fits any unit, NONE is a measure without one (a count), UNKNOWN is the result of {@code * /}. */
    private enum Shape { NEUTRAL, NONE, UNIT, UNKNOWN }

    private record Res(Shape shape, String unit) {
        static final Res NEUTRAL = new Res(Shape.NEUTRAL, null);
        static final Res NONE = new Res(Shape.NONE, null);
        static final Res UNKNOWN = new Res(Shape.UNKNOWN, null);

        static Res of(String unit) {
            return new Res(Shape.UNIT, unit);
        }

        String label() {
            return shape == Shape.UNIT ? unit : "no unit";
        }
    }

    /**
     * Refuses a formula of measure {@code path} whose operands of {@code +}, {@code -}, {@code coalesce},
     * {@code least} or {@code greatest} disagree, at {@code <path>.formula}; then a declared unit that differs from
     * the one the formula comes out in, when that is known (not under {@code *} or {@code /}, nor without a unit),
     * at {@code <path>.unit}.
     */
    public static void checkDeclared(MetricExpr expr, String declared, Map<String, String> measureUnits, String path) {
        Res r;
        try {
            r = eval(expr, measureUnits);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException(path + ".formula: " + ex.getMessage(), ex);
        }
        if (r.shape == Shape.UNIT && !r.unit.equals(declared)) {
            String what = expr instanceof MeasureRef ref ? ref.name() + " is " + r.unit
                : "the formula comes out in " + r.unit;
            throw new IllegalArgumentException(path + ".unit: the unit is " + declared + ", but " + what);
        }
    }

    private static Res eval(MetricExpr expr, Map<String, String> units) {
        return switch (expr) {
            case Literal l -> Res.NEUTRAL;
            case Column c -> Res.UNKNOWN;
            case MeasureRef r -> units.containsKey(r.name()) ? Res.of(units.get(r.name())) : Res.NONE;
            case Neg n -> eval(n.e(), units);
            case Binary b -> {
                Res l = eval(b.l(), units);
                Res r = eval(b.r(), units);
                yield b.op() == '+' || b.op() == '-'
                    ? combine("'" + b.op() + "'", b.l(), l, b.r(), r) : Res.UNKNOWN;
            }
            case Call c -> call(c, units);
        };
    }

    private static Res call(Call c, Map<String, String> units) {
        return switch (c.fn()) {
            case "round", "abs" -> eval(c.args().get(0), units);
            case "coalesce", "least", "greatest" -> {
                MetricExpr accExpr = c.args().get(0);
                Res acc = eval(accExpr, units);
                for (MetricExpr arg : c.args().subList(1, c.args().size())) {
                    Res next = eval(arg, units);
                    Res merged = combine(c.fn(), accExpr, acc, arg, next);
                    if (acc.shape == Shape.NEUTRAL) accExpr = arg;
                    acc = merged;
                }
                yield acc;
            }
            default -> throw new IllegalArgumentException("'" + c.fn() + "' is not a metric function");
        };
    }

    private static Res combine(String op, MetricExpr le, Res l, MetricExpr re, Res r) {
        if (l.shape == Shape.NEUTRAL) return r;
        if (r.shape == Shape.NEUTRAL) return l;
        if (l.shape == Shape.UNKNOWN || r.shape == Shape.UNKNOWN) return Res.UNKNOWN;
        if (l.shape == r.shape && Objects.equals(l.unit, r.unit)) return l;
        throw new IllegalArgumentException(op + " needs one unit on every side, not " + describe(le, l)
            + " and " + describe(re, r));
    }

    private static String describe(MetricExpr e, Res r) {
        return e instanceof MeasureRef ref ? ref.name() + " (" + r.label() + ")" : r.label();
    }
}
