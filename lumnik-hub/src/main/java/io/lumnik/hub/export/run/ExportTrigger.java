package io.lumnik.hub.export.run;

import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Arrays;
import java.util.Locale;

/** What started a {@code connector.export_run}: the {@code trigger} {@code CHECK}'s values (V54, V111, V113). */
public enum ExportTrigger {
  MANUAL,
  /** A due cron slot; the only trigger that carries an {@code occurrence}. */
  SCHEDULE,
  /** A document entered a Workflow entry (#2233); the only trigger that carries an {@code event_id}. */
  ENTRY,
  /** A materialised metric's newest result (#2242); the only trigger that carries a {@code metric}. */
  METRIC;

  private final String sql = name().toLowerCase(Locale.ROOT);

  /** Also the REST spelling: the REST value is the column value ({@code "schedule"}). */
  @JsonValue
  public String sqlValue() {
    return sql;
  }

  public static ExportTrigger fromSql(String value) {
    return Arrays.stream(values())
        .filter(t -> t.sql.equals(value))
        .findFirst()
        .orElseThrow(() -> new IllegalArgumentException("unknown export_run.trigger: " + value));
  }
}
