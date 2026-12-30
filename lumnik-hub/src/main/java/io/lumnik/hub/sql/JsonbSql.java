package io.lumnik.hub.sql;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Gatherers;

/** A JSON object built in SQL, of any number of keys. */
public final class JsonbSql {

  /** The pairs one {@code jsonb_build_object} takes: PostgreSQL passes a function 100 arguments at most. */
  private static final int PAIRS = 50;

  private JsonbSql() {}

  /** The object of {@code pairs}, each {@code 'key', value}: calls joined by {@code ||}, in parentheses before a cast. */
  public static String object(List<String> pairs) {
    if (pairs.isEmpty()) return "'{}'::jsonb";
    return pairs.stream().gather(Gatherers.windowFixed(PAIRS))
        .map(window -> "jsonb_build_object(" + String.join(", ", window) + ")")
        .collect(Collectors.joining(" || "));
  }
}
