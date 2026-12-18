package io.lumnik.hub.metric;

import io.lumnik.common.unit.UnitRef;
import io.lumnik.common.unit.Vocabulary;
import io.lumnik.hub.metric.MetricExpr.Binary;
import io.lumnik.hub.metric.MetricExpr.Call;
import io.lumnik.hub.metric.MetricExpr.Column;
import io.lumnik.hub.metric.MetricExpr.Literal;
import io.lumnik.hub.metric.MetricExpr.MeasureRef;
import io.lumnik.hub.metric.MetricExpr.Neg;

import java.util.Map;
import java.util.Set;

/**
 * How a unit travels through a formula, minimally, so a citation never lends authority to a wrong unit: a measure
 * reference, unary minus, {@code abs} and {@code round} keep their operand's unit; {@code + - coalesce least greatest}
 * need one unit across their operands (a literal fits any) and keep it; {@code * /} leave it unknown. Two units agree
 * by their meaning, as {@link UnitRef#same} reads them in the owner's vocabulary: {@code m3/h} is {@code m³/h}
 * (#2476), a tenant's {@code sac} its {@code sacs} (#2541). Pure.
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
    public static void checkDeclared(MetricExpr expr, String declared, Map<String, String> measureUnits, String path,
                                     Vocabulary vocabulary) {
        Res r = evalAt(expr, new Ctx(measureUnits, Set.of(), false, vocabulary), path);
        if (r.shape == Shape.UNIT && !UnitRef.same(r.unit, declared, vocabulary)) {
            String what = expr instanceof MeasureRef ref ? ref.name() + " is " + r.unit
                : "the formula comes out in " + r.unit;
            throw new IllegalArgumentException(path + ".unit: the unit is " + declared + ", but " + what);
        }
    }

    /**
     * The stricter check of a formula over an Entity's row, where a reference is known or it is not: one in
     * {@code units} has that unit, one in {@code unitless} has none (a count), any other is unknown. Under
     * {@code + - coalesce least greatest} an unknown operand is refused (a literal fits any), at
     * {@code <path>.formula}. Then the result decides: a known unit must be the declared one, at {@code <path>.unit};
     * a count is refused at {@code <path>.formula}, since every formula declares a unit and a count has none — the
     * refusal names the rate a formula over counts can be instead; after {@code * /} (unknown) or a bare literal, the
     * declared unit is taken as written.
     */
    public static void checkStrict(MetricExpr expr, String declared, Map<String, String> units,
                                   Set<String> unitless, String path, Vocabulary vocabulary) {
        Res r = evalAt(expr, new Ctx(units, unitless, true, vocabulary), path);
        switch (r.shape) {
            case NONE -> throw new IllegalArgumentException(path + ".formula: a formula over counts alone has no unit "
                + "and cannot be declared yet; a rate can: write it as a / b * 100 with unit %");
            case UNIT -> {
                if (!UnitRef.same(r.unit, declared, vocabulary)) {
                    throw new IllegalArgumentException(path + ".unit: the unit is " + declared
                        + ", but the formula comes out in " + r.unit);
                }
            }
            default -> { }
        }
    }

    /** What a reference is known as; {@code strict} refuses an unknown operand where the lenient check lets it pass. */
    private record Ctx(Map<String, String> units, Set<String> unitless, boolean strict, Vocabulary vocabulary) {}

    private static Res evalAt(MetricExpr expr, Ctx ctx, String path) {
        try {
            return eval(expr, ctx);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException(path + ".formula: " + ex.getMessage(), ex);
        }
    }

    private static Res eval(MetricExpr expr, Ctx ctx) {
        return switch (expr) {
            case Literal l -> Res.NEUTRAL;
            case Column c -> Res.UNKNOWN;
            case MeasureRef r -> ctx.units.containsKey(r.name()) ? Res.of(ctx.units.get(r.name()))
                : !ctx.strict || ctx.unitless.contains(r.name()) ? Res.NONE : Res.UNKNOWN;
            case Neg n -> eval(n.e(), ctx);
            case Binary b -> {
                Res l = eval(b.l(), ctx);
                Res r = eval(b.r(), ctx);
                yield b.op() == '+' || b.op() == '-'
                    ? combine("'" + b.op() + "'", b.l(), l, b.r(), r, ctx) : Res.UNKNOWN;
            }
            case Call c -> call(c, ctx);
        };
    }

    private static Res call(Call c, Ctx ctx) {
        return switch (c.fn()) {
            case "round", "abs" -> eval(c.args().get(0), ctx);
            case "coalesce", "least", "greatest" -> {
                MetricExpr accExpr = c.args().get(0);
                Res acc = eval(accExpr, ctx);
                for (MetricExpr arg : c.args().subList(1, c.args().size())) {
                    Res next = eval(arg, ctx);
                    Res merged = combine(c.fn(), accExpr, acc, arg, next, ctx);
                    if (acc.shape == Shape.NEUTRAL) accExpr = arg;
                    acc = merged;
                }
                yield acc;
            }
            default -> throw new IllegalArgumentException("'" + c.fn() + "' is not a metric function");
        };
    }

    private static Res combine(String op, MetricExpr le, Res l, MetricExpr re, Res r, Ctx ctx) {
        refuseUnknown(op, le, l, ctx);
        refuseUnknown(op, re, r, ctx);
        if (l.shape == Shape.NEUTRAL) return r;
        if (r.shape == Shape.NEUTRAL) return l;
        if (l.shape == Shape.UNKNOWN || r.shape == Shape.UNKNOWN) return Res.UNKNOWN;
        if (l.shape == r.shape && UnitRef.same(l.unit, r.unit, ctx.vocabulary)) return l;   // by meaning: m3/h is m³/h
        throw new IllegalArgumentException(op + " needs one unit on every side, not " + describe(le, l)
            + " and " + describe(re, r));
    }

    private static void refuseUnknown(String op, MetricExpr e, Res r, Ctx ctx) {
        if (ctx.strict && r.shape == Shape.UNKNOWN)
            throw new IllegalArgumentException(op + " needs operands of a known unit: " + unknown(e));
    }

    /**
     * What has no known unit in {@code e}, an operand that came out unknown: a reference, or a product or a quotient,
     * named through the negation or the {@code round}/{@code abs} that keeps its unit. A {@code + -} or a
     * {@code coalesce least greatest} never comes out unknown under the strict check: it refused its operand first.
     */
    private static String unknown(MetricExpr e) {
        return switch (e) {
            case MeasureRef ref -> ref.name() + " has none declared";
            case Column col -> col.name() + " has none declared";
            case Neg n -> unknown(n.e());
            case Call c -> unknown(c.args().get(0));
            case Binary b when b.op() == '/' ->
                "a quotient has none; put the difference first, then divide: (a - b) / b";
            case Binary b when b.op() == '*' -> "a product has none";
            default -> throw new IllegalStateException("only a reference, * and / come out of no known unit");
        };
    }

    private static String describe(MetricExpr e, Res r) {
        return e instanceof MeasureRef ref ? ref.name() + " (" + r.label() + ")" : r.label();
    }
}
