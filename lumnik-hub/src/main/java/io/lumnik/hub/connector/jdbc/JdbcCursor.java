package io.lumnik.hub.connector.jdbc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.lumnik.common.json.Mappers;
import io.lumnik.hub.connector.mapping.Infinity;
import io.lumnik.hub.connector.mapping.Lookback;
import io.lumnik.hub.connector.api.types.ConnectorCursor;
import io.lumnik.hub.connector.mapping.writer.TimeOfDay;
import io.lumnik.hub.connector.mapping.writer.WallClockTimestamp;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.Time;
import java.sql.Timestamp;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetTime;
import java.time.ZoneId;
import java.util.Collections;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Composite watermark cursor for jdbc-generic.
 *
 * <p>JSON shape: {"type":"JdbcWatermark","col":"updated","value":"2026-05-23 10:00:00.0","valueType":"timestamp",
 *                  "keys":["order_id","line_no"],"pk":{"order_id":72,"line_no":3}}
 *
 * <p>{@code pk} carries every declared primary-key column, in declaration order — a composite key
 * that stored only its first column would resume at the next distinct value of that column and skip
 * the rest of the group the chunk stopped inside.
 *
 * <p>{@code keys} lists those columns as an ARRAY, and exists for one reason: the cursor is stored
 * in a {@code jsonb} column, and jsonb does not preserve the key order of an object — it reorders
 * them shortest-first, so {@code {order_id, line_no}} comes back as {@code {line_no, order_id}}.
 * A jsonb array does keep its order, so {@code keys} is what restores {@code pk}'s order on the way
 * back in. Without it the reader compares the cursor's key order against its own {@code pk_columns},
 * finds them different, and declares its OWN cursor foreign on every chunk — a table that restarts
 * for ever (found live: 2.3 million rows read on a 700-row table). Cursors written before this field
 * existed have none; they are single-column, so their order is not in question.
 *
 * <p><b>A key keeps its type and every digit, the watermark included</b> (#2607): what the next read binds is what
 * the source holds, or a row is skipped, read again, or the read refused. JSON carries a number, a string, a boolean.
 * Everything else is written as its text and its type:
 * <ul>
 *   <li>a source time without a zone, a {@link WallClockTimestamp}, its own digits as a {@code localdatetime}: a hub started
 *       again in another zone goes on from the same place (#2877). An earlier hub wrote it as a {@code timestamp};</li>
 *   <li>a {@code java.sql.Timestamp} or {@code Date}, its local digits, or {@code infinity}. A date is a {@code localdate}:
 *       a {@code date} was written by an earlier hub, whose text for {@code infinity} is a real day's too. There the position
 *       is not known, and the table is read again from the start, once (#2722);</li>
 *   <li>a {@code LocalTime} or {@code OffsetTime}: a key the reader read as a {@link TimeOfDay}, whose own
 *       {@code java.sql.Time} keeps milliseconds and writes seconds; a plain {@code java.sql.Time}, as its wall clock
 *       to the millisecond;</li>
 *   <li>a {@code BigDecimal}, whose JSON number reads back as a double, and a {@code Float}, which as a double is
 *       another value than the {@code real} it came from;</li>
 *   <li>a {@code UUID}.</li>
 * </ul>
 * A key's type goes in {@code pkTypes} ({@code {"VALID_FROM":"timestamp"}}), the watermark's in {@code valueType},
 * always written, {@code json} for a value JSON carries.
 *
 * <p>A cursor written before reads as it did: a key without a type as JSON gave it, a time to the second. Its
 * watermark, with no {@code valueType}, was always text: a primary-key column serving as the watermark takes the
 * key's typed value, the same one, and a timestamp's text is parsed back; any other stays text, which PostgreSQL
 * refuses for a number or a time ({@code bigint > character varying}).
 *
 * <p>A watermark position carries its {@link Passage} (#2717): the run that meets another's position starts a little
 * before the greatest watermark reached ({@link Lookback}), until nothing older can arrive. The run it names also moves
 * the stored position of a run that read the same last rows again, which the engine would take for one that does not move.
 *
 * <p>On resume we read rows with: {@code WHERE (col, pk...) > (value, lastPk...)} — one
 * lexicographic comparison, so ties in the watermark column are broken by the whole key.
 */
public record JdbcCursor(String col, Object value, Map<String, Object> pk, Passage passage) {

  /**
   * What a watermark run knows of the run that stored the position it starts from (#2717).
   *
   * @param run     the run that stored it: it goes on from its own exactly, another starts before {@code mark}
   * @param mark    the greatest watermark any run reached. A run that starts before it stores lower values on its way
   *                back up: stopped there, the next one starts from the same place, never from further back
   * @param since   when the hub first saw {@code mark}: whatever is stamped at or before it was stamped before that,
   *                whatever the source's clock and zone say
   * @param settled the lookback with which nothing stamped at or before {@code mark} can arrive any more: a run that
   *                began late enough after {@code since} read that far back once more. The next runs start right after
   *                the position, unless the manifest now asks for a longer one. Null while it may still arrive
   * @param ended   the read that stored this position had nothing left after it: false for a run stopped on its way
   */
  public record Passage(String run, Object mark, Instant since, Duration settled, boolean ended) {}


  private static final ObjectMapper M = Mappers.reading().build();
  private static final String TYPE_TAG = "JdbcWatermark";
  private static final String RUN_KEY = "run";
  private static final String MARK_KEY = "mark";
  private static final String MARK_TYPE_KEY = "markType";
  private static final String SINCE_KEY = "since";
  private static final String SETTLED_KEY = "settled";
  private static final String ENDED_KEY = "ended";
  private static final String VALUE_KEY = "value";
  private static final String VALUE_TYPE_KEY = "valueType";
  private static final String KEYS_KEY = "keys";
  private static final String PK_TYPES_KEY = "pkTypes";
  private static final String TIMESTAMP = "timestamp";
  /** A date as an earlier hub wrote it. */
  private static final String DATE = "date";
  private static final String LOCAL_DATE = "localdate";
  /** A time without a zone: the source's digits, which no zone moves. */
  private static final String LOCAL_DATE_TIME = "localdatetime";
  private static final String TIME = "time";
  private static final String LOCAL_TIME = "localtime";
  private static final String OFFSET_TIME = "offsettime";
  private static final String DECIMAL = "decimal";
  private static final String FLOAT = "float";
  private static final String UUID_TAG = "uuid";
  private static final String JSON = "json";

  /** A position without a passage: a full scan's, or one stored before #2717. */
  public JdbcCursor(String col, Object value, Map<String, Object> pk) {
    this(col, value, pk, null);
  }

  /**
   * Rebuilds {@code pk} in the order {@code keys} declares — the order jsonb dropped. A column named
   * in {@code keys} but absent from {@code pk} is skipped, and any column {@code keys} does not name
   * follows in the order the store returned it: the reader compares the result against its own
   * {@code pk_columns} and restarts the table when they differ, so a half-written cursor is refused
   * rather than obeyed.
   */
  private static Map<String, Object> inKeyOrder(Map<String, Object> pk, JsonNode keys) {
    Map<String, Object> ordered = new LinkedHashMap<>();
    if (keys != null && keys.isArray()) {
      for (JsonNode k : keys) {
        String name = k.asText();
        if (pk.containsKey(name)) ordered.put(name, pk.get(name));
      }
    }
    pk.forEach(ordered::putIfAbsent);
    return ordered;
  }

  /**
   * Whether a reader paging on {@code watermarkColumn} ({@code ""} for a full scan) and {@code pkColumns} goes on from
   * here. Not from a position another configuration stored, nor from one where a key column or the watermark is NULL, which
   * compares with no row, or not known ({@link Infinity#dateStoredBefore}), or the watermark is infinity, which nothing comes
   * after (#2722). The one rule the read and the measure of its target share.
   */
  boolean resumableBy(String watermarkColumn, List<String> pkColumns) {
    return !pk.isEmpty() && watermarkColumn.equals(col) && List.copyOf(pk.keySet()).equals(pkColumns)
        && pk.values().stream().noneMatch(Objects::isNull) && (value != null || col.isEmpty()) && !Infinity.after(value);
  }

  public static JdbcCursor empty() {
    return new JdbcCursor("", null, Collections.emptyMap());
  }

  public ConnectorCursor toConnectorCursor() {
    ObjectNode node = M.createObjectNode();
    node.put("type", TYPE_TAG);
    node.put("col", col);
    if (value != null) {
      String type = put(node, VALUE_KEY, value);
      node.put(VALUE_TYPE_KEY, type == null ? JSON : type);
    }
    node.putPOJO(KEYS_KEY, List.copyOf(pk.keySet()));
    ObjectNode pkNode = node.putObject("pk");
    ObjectNode types = M.createObjectNode();
    pk.forEach((name, v) -> {
      String type = put(pkNode, name, v);
      if (type != null) types.put(name, type);
    });
    if (!types.isEmpty()) node.set(PK_TYPES_KEY, types);
    if (passage != null) {
      node.put(RUN_KEY, passage.run());
      String type = put(node, MARK_KEY, passage.mark());
      node.put(MARK_TYPE_KEY, type == null ? JSON : type);
      node.put(SINCE_KEY, passage.since().toString());
      if (passage.settled() != null) node.put(SETTLED_KEY, passage.settled().toString());
      node.put(ENDED_KEY, passage.ended());
    }
    return new ConnectorCursor(node, Instant.now());
  }

  /** Writes {@code v} as {@code node}'s {@code name}: as its text and returns its type, or as itself, JSON's, and null. */
  private static String put(ObjectNode node, String name, Object v) {
    if (v instanceof TimeOfDay time) return put(node, name, time.exact());
    // A plain java.sql.Time, from a provider that returns one: its wall clock in this JVM's zone, to the millisecond
    // its toString() drops.
    if (v instanceof Time time) {
      return put(node, name, LocalTime.ofInstant(Instant.ofEpochMilli(time.getTime()), ZoneId.systemDefault()));
    }
    if (v instanceof WallClockTimestamp clock) {
      node.put(name, clock.toLocalDateTime().toString());
      return LOCAL_DATE_TIME;
    }
    String type = switch (v) {
      case Timestamp t -> TIMESTAMP;
      case Date d -> LOCAL_DATE;
      case LocalTime t -> LOCAL_TIME;
      case OffsetTime t -> OFFSET_TIME;
      case BigDecimal d -> DECIMAL;
      case Float f -> FLOAT;
      case UUID u -> UUID_TAG;
      case null, default -> null;
    };
    if (type == null) node.putPOJO(name, v);
    else node.put(name, Infinity.text(v));
    return type;
  }

  /** The text of a typed value back in its type; a text that does not parse, or a type it does not know, stays text. Null: not known. */
  private static Object typed(JsonNode type, Object raw) {
    if (type == null || !(raw instanceof String text)) return raw;
    try {
      return switch (type.asText()) {
        case TIMESTAMP -> Infinity.timestamp(text);
        case LOCAL_DATE_TIME -> WallClockTimestamp.digits(LocalDateTime.parse(text));
        case DATE -> Infinity.dateStoredBefore(text);
        case LOCAL_DATE -> Infinity.date(text);
        case TIME -> Time.valueOf(text);
        case LOCAL_TIME -> LocalTime.parse(text);
        case OFFSET_TIME -> OffsetTime.parse(text);
        case DECIMAL -> new BigDecimal(text);
        case FLOAT -> Float.valueOf(text);
        case UUID_TAG -> UUID.fromString(text);
        default -> text;
      };
    } catch (IllegalArgumentException | DateTimeException unreadable) {
      // keep the text: the database refuses it loudly, which beats a silent wrong position
      return text;
    }
  }

  /** A watermark written before #2607, always text: see the class's javadoc. */
  private static Object writtenBefore(String col, Object raw, Map<String, Object> pk) {
    if (pk.containsKey(col)) return pk.get(col);
    if (!(raw instanceof String text)) return raw;
    try {
      return Infinity.timestamp(text);
    } catch (IllegalArgumentException notATimestamp) {
      return text;
    }
  }

  /** The stored passage, or null: without all of it, the next run starts before the position's own value. */
  private static Passage passageOf(JsonNode v) {
    if (!v.hasNonNull(RUN_KEY) || !v.hasNonNull(MARK_KEY) || !v.hasNonNull(SINCE_KEY)) return null;
    try {
      Object mark = typed(v.get(MARK_TYPE_KEY), M.convertValue(v.get(MARK_KEY), Object.class));
      return mark == null ? null : new Passage(v.get(RUN_KEY).asText(), mark,
          Instant.parse(v.get(SINCE_KEY).asText()), v.hasNonNull(SETTLED_KEY) ? Duration.parse(v.get(SETTLED_KEY).asText()) : null,
          v.path(ENDED_KEY).asBoolean(false));
    } catch (DateTimeException unreadable) {
      return null;
    }
  }

  public static JdbcCursor fromConnectorCursor(ConnectorCursor cc) {
    if (cc == null || cc.isEmpty()) return empty();
    JsonNode v = cc.value();
    String col = v.has("col") ? v.get("col").asText("") : "";
    Map<String, Object> pk = v.has("pk") && !v.get("pk").isNull()
        ? M.convertValue(v.get("pk"), Map.class)
        : Collections.emptyMap();
    Map<String, Object> ordered = inKeyOrder(pk, v.get(KEYS_KEY));
    JsonNode types = v.get(PK_TYPES_KEY);
    if (types != null && types.isObject()) ordered.replaceAll((name, raw) -> typed(types.get(name), raw));
    Object value = null;
    if (v.has(VALUE_KEY) && !v.get(VALUE_KEY).isNull()) {
      Object raw = M.convertValue(v.get(VALUE_KEY), Object.class);
      value = v.has(VALUE_TYPE_KEY) ? typed(v.get(VALUE_TYPE_KEY), raw) : writtenBefore(col, raw, ordered);
    }
    return new JdbcCursor(col, value, ordered, passageOf(v));
  }
}
