package io.lumnik.hub.view;

import io.lumnik.hub.sql.SqlIdentifiers;

import static io.lumnik.hub.sql.SqlIdentifiers.quoteIdent;

/**
 * #2177: {@link FilterSql} as it rendered before the native companion — verbatim, test only — the oracle of
 * {@link NativeFilterDifferentialIT}. Never edit it: the new rendering must keep exactly the rows this one keeps.
 */
final class ReferenceFilterSql {

    private ReferenceFilterSql() {}

    static String bound(ViewFilter f, String pgType) {
        return render(f, pgType, "?", "?");
    }

    static String boundValue(ViewFilter f) {
        return "~".equals(f.op()) ? containsPattern(f.value()) : f.value();
    }

    static String inlined(ViewFilter f, String pgType) {
        String literal = SqlIdentifiers.quoteLiteral(boundValue(f));
        // Where the bound form has a bare ?, the driver sends a varchar: the literal is typed the same.
        return render(f, pgType, literal, literal + "::varchar");
    }

    private static String render(ViewFilter f, String pgType, String operand, String textOperand) {
        String col = quoteIdent(f.column());
        if ("~".equals(f.op())) return col + "::text ILIKE " + textOperand + " ESCAPE '\\'";
        if ("=".equals(f.op())) {
            // A date against a date or timestamp column is equal as an instant, as a process compares it (#1310).
            ColumnKind kind = ColumnKind.ofType(pgType);
            if (f.temporalOperand() && kind.temporal())
                return kind.orderingSql(col, "=", ViewFilter.OperandType.TEMPORAL, operand, null);
            // A number against a number column is equal by value, natively: 12.0 finds 12 (#1338).
            if (kind.number() && ViewFilter.equalsAsNumber(f.value()))
                return kind == ColumnKind.FLOAT ? col + " = " + operand + "::float8"
                                                : col + "::numeric = " + operand + "::numeric";
            return ColumnKind.isTextual(pgType) ? col + " = " + textOperand : col + "::text = " + textOperand;
        }
        if (!f.ordering() || f.operandType() == null)
            throw new IllegalStateException("not a valid ordering filter: " + f.op() + " " + f.value());
        return ColumnKind.ofType(pgType).orderingSql(col, f.op(), f.operandType(), operand, null);
    }

    private static String containsPattern(String v) {
        return "%" + v.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
    }
}
