package io.lumnik.hub.unit;

import io.lumnik.common.unit.Conversion;
import io.lumnik.common.unit.Unit;
import io.lumnik.common.unit.UnitCatalogue;
import io.lumnik.common.unit.Vocabulary;
import io.lumnik.hub.sql.SqlIdentifiers;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.lumnik.hub.sql.SqlIdentifiers.quoteLiteral;

/**
 * A conversion as SQL (#2480): the one renderer of the hub's units. {@code ((x)::numeric * N + O) / D}, the value cast
 * to {@code numeric} whatever its caller hands in — a {@code bigint} would divide as an integer — the factors as literals
 * of the catalogue, one division, trailing zeros dropped: PostgreSQL's own precision for the division, never rounded
 * here (the view keeps the value; a display rounds it). A unit read per row is a {@code CASE} over every name of the
 * target's dimension the catalogue converts, read as text whatever the column's type, exact once trimmed — a simple
 * {@code CASE}, so the row's unit is read once — any other is {@code NULL}. The names read are the owner's vocabulary's
 * (#2540): its own units first — a name it defined keeps its meaning — then the catalogue's.
 */
public final class UnitSql {

    private UnitSql() {}

    /** {@code expr}, a number, in the unit {@code c} converts into; the identity leaves it as it is. */
    public static String fixed(String expr, Conversion c) {
        boolean plain = c.offsetNumerator().signum() == 0 && c.denominator().compareTo(BigDecimal.ONE) == 0;
        if (plain && c.numerator().compareTo(BigDecimal.ONE) == 0) return expr;
        String x = "(" + expr + ")::numeric";
        if (plain) return "trim_scale(" + x + " * " + literal(c.numerator()) + ")";
        return "trim_scale((" + x + " * " + literal(c.numerator()) + " + " + literal(c.offsetNumerator()) + ") / "
            + literal(c.denominator()) + ")";
    }

    /** {@code expr} in {@code target}, its unit read per row from {@code unitExpr}; null when the row's is none of them. */
    public static String perRow(String expr, String unitExpr, Unit target, Vocabulary units) {
        StringBuilder sql = new StringBuilder("CASE ").append(text(unitExpr));
        convertible(target, units).forEach((name, u) -> sql.append(" WHEN ").append(quoteLiteral(name)).append(" THEN ")
            .append(fixed(expr, UnitCatalogue.conversion(u, target))));
        return sql.append(" END").toString();
    }

    /**
     * What a row whose value, {@code valueExpr}, is lost names (#2488): its unit as written when it converts into no
     * {@code target}, {@code ''} — none — when it gives no unit. Null when the value converts, or when there is none.
     */
    public static String unconvertible(String valueExpr, String unitExpr, Unit target, Vocabulary units) {
        String u = "nullif(" + text(unitExpr) + ", '')";
        String names = convertible(target, units).keySet().stream().map(SqlIdentifiers::quoteLiteral)
            .collect(Collectors.joining(", "));
        return "CASE WHEN (" + valueExpr + ") IS NULL THEN NULL WHEN " + u + " IS NULL THEN '' WHEN " + u + " NOT IN ("
            + names + ") THEN " + u + " END";
    }

    /** A unit column as trimmed text, whatever the source typed it (#2482 review: a code written as a number). */
    private static String text(String unitExpr) {
        return "btrim((" + unitExpr + ")::text)";
    }

    /**
     * Every name a row may write that converts into {@code target} ({@link UnitCatalogue#converts}), with its unit: the
     * owner's first, then the catalogue's but for a name the owner defined — read as the owner's, whatever it converts.
     */
    private static Map<String, Unit> convertible(Unit target, Vocabulary units) {
        Map<String, Unit> byName = new LinkedHashMap<>();
        for (Unit u : units.units())
            if (UnitCatalogue.converts(u, target)) for (String name : names(u)) byName.put(name, u);
        for (Unit u : UnitCatalogue.all())
            if (UnitCatalogue.converts(u, target))
                for (String name : names(u)) if (!units.defines(name)) byName.putIfAbsent(name, u);
        return byName;
    }

    /** {@code u}'s names: its symbol, then its aliases. */
    private static List<String> names(Unit u) {
        return Stream.concat(Stream.of(u.symbol()), u.aliases().stream()).toList();
    }

    private static String literal(BigDecimal b) {
        String plain = b.stripTrailingZeros().toPlainString();
        return b.signum() < 0 ? "(" + plain + ")" : plain;
    }
}
