package io.lumnik.hub.connector.mapping.hooks.cell;

import com.fasterxml.jackson.databind.JsonNode;
import io.lumnik.hub.connector.mapping.MappingState;
import io.lumnik.hub.connector.mapping.ScalarParams;
import io.lumnik.hub.connector.mapping.hooks.CellHook;
import io.lumnik.hub.connector.mapping.hooks.ColumnEffect;
import io.lumnik.hub.connector.mapping.hooks.HookId;
import jakarta.enterprise.context.ApplicationScoped;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

@ApplicationScoped
@HookId("parse-number")
public class ParseNumberHook implements CellHook {

  /** {@code \s} is ASCII only: the no-break spaces Java writes as French grouping (#1878) are named. */
  private static final Pattern NOISE = Pattern.compile("[\\s\u00A0\u2007\u202F$€£¥]");

  private static final List<String> SEPARATORS = List.of("auto", ".", ",");

  /** #2472: one separator before exactly three digits, after a group that is not a lone 0 — 1,234 is 1234 or 1.234. */
  private static final Pattern AMBIGUOUS = Pattern.compile("[+-]?[1-9]\\d{0,2}[.,]\\d{3}");

  /** #2472: one separator repeated between groups of three digits can only group thousands — 1,234,567. */
  private static final Pattern GROUPED = Pattern.compile("[+-]?[1-9]\\d{0,2}([.,])\\d{3}(?:\\1\\d{3})+");

  /**
   * {@code integer} is a boolean, or absent (a bare {@code integer:} too, the house convention): asBoolean() would
   * read "yes" as false and the manifest would quietly mean a decimal column (#1338). So is
   * {@code negatives-in-parens} (#1486).
   */
  @Override
  public void validateParams(JsonNode params) {
    ScalarParams.optionalBoolean("parse-number hook", "integer", params.path("integer"), false);
    ScalarParams.optionalBoolean("parse-number hook", "negatives-in-parens", params.path("negatives-in-parens"), false);
    // #1482: any other word — a typo, "comma" — or a list read as "" meant "dot", in silence.
    ScalarParams.optionalWord("parse-number hook", "decimal-separator", params.path("decimal-separator"), "auto",
        SEPARATORS);
  }

  /**
   * The number as written — or with {@code integer} an exact Long, a BIGINT column (#1338): {@code 7.0000} is 7;
   * {@code 7.1}, anything past BIGINT and a double that is not finite are emptied and counted, never truncated,
   * never through a double. A value already numeric is kept as it is unless {@code integer} holds it to that rule.
   */
  @Override
  public void apply(Map<String, Object> row, JsonNode params, MappingState s) {
    String col = params.path("column").asText();
    Object v = row.get(col);
    if (v == null || BlankCell.emptied(row, col, v)) return;
    boolean integer = params.path("integer").asBoolean(false);
    if (v instanceof Number && !integer) return; // already numeric
    try {
      BigDecimal n = v instanceof Number num ? new BigDecimal(num.toString()) : decimal(v.toString(), params);
      row.put(col, integer ? n.longValueExact() : n);
    } catch (AmbiguousSeparator e) {
      s.refuseCell(AMBIGUOUS_SEPARATOR);
      row.put(col, null);
    } catch (NumberFormatException | ArithmeticException e) {
      s.refuseCell();
      row.put(col, null);
    }
  }

  /** Why {@code auto} refuses a number it could read two ways (#2472): parse-quantity's too (#2520). */
  static final String AMBIGUOUS_SEPARATOR = "one separator before three digits reads two ways: declare decimal-separator";

  /**
   * The text as a decimal: separators resolved, currency and spaces stripped, (123) negative when asked. A number
   * {@code auto} reads two ways throws {@link AmbiguousSeparator}; parse-quantity reads its numbers so too (#2520).
   */
  static BigDecimal decimal(String raw, JsonNode params) {
    String str = raw.trim();
    String decimalSep = params.path("decimal-separator").asText("auto");
    boolean parensNeg = params.path("negatives-in-parens").asBoolean(false);

    boolean negative = false;
    if (parensNeg && str.startsWith("(") && str.endsWith(")")) {
      str = str.substring(1, str.length() - 1);
      negative = true;
    }

    // Strip currency symbols, spaces
    str = NOISE.matcher(str).replaceAll("");

    // Normalize decimal separator
    if ("auto".equals(decimalSep)) {
      str = auto(str);
    } else if (",".equals(decimalSep)) {
      str = str.replace(".", "").replace(",", ".");
    } else {
      // dot — strip thousand separators (commas)
      str = str.replace(",", "");
    }

    BigDecimal n = new BigDecimal(str);
    return negative ? n.negate() : n;
  }

  /**
   * The separators resolved without being told (#2472): one repeated between groups of three digits groups thousands;
   * one alone before exactly three digits reads two ways and is refused; otherwise the last one is the decimal one.
   */
  private static String auto(String str) {
    if (GROUPED.matcher(str).matches()) return str.replace(",", "").replace(".", "");
    if (AMBIGUOUS.matcher(str).matches()) throw new AmbiguousSeparator();
    if (str.lastIndexOf(',') > str.lastIndexOf('.')) {
      // comma is the decimal separator
      return str.replace(".", "").replace(",", ".");
    }
    // dot is the decimal separator (or no separator at all)
    return str.replace(",", "");
  }

  /** {@code auto} met a number it could read two ways; the cell is refused with that reason (#2472). */
  static final class AmbiguousSeparator extends RuntimeException {
    AmbiguousSeparator() {
      super(null, null, false, false);
    }
  }

  @Override
  public Set<String> params() {
    return Set.of("column", "integer", "decimal-separator", "negatives-in-parens");
  }

  @Override
  public ColumnEffect columns(JsonNode params) {
    return ColumnEffect.readsColumn(params);
  }
}
