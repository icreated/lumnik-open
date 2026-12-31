package io.lumnik.hub.connector.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.lumnik.hub.api.connector.InlineCredentials;
import io.lumnik.hub.audit.CanonicalHash;
import io.lumnik.hub.connector.api.ConnectorType;
import io.lumnik.hub.connector.api.types.ConnectorCursor;
import io.lumnik.hub.connector.api.types.RunScope;
import io.lumnik.hub.json.JsonNodes;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.UnaryOperator;

/**
 * Which source and hub table a stored position belongs to (#2832): {@link ConnectorType#place}, one hash per part. A
 * position says how far a run got in ONE source: in another database, table, path or topic, or toward another hub table,
 * it skips what no run read. Hashes, because a part may be an address the hub shows nobody.
 */
public final class CursorPlace {

  /** Enough of a SHA-256 to tell two addresses apart; it proves nothing to anyone. */
  private static final int LENGTH = 16;

  private CursorPlace() {}

  /**
   * The place {@code type} reads and writes under this effective config; empty for a type that names none. Without the
   * credentials an address or a path may carry (#2003): a rotated key reaches the same rows.
   */
  public static JsonNode of(ConnectorType type, Map<String, Object> config, String method, String path, UnaryOperator<String> secrets) {
    ObjectNode place = JsonNodeFactory.instance.objectNode();
    new TreeMap<>(type.place(InlineCredentials.redacted(config), method, InlineCredentials.redactedUrl(path), secrets))
        .forEach((part, value) -> place.put(part, CanonicalHash.of(value).substring(0, LENGTH)));
    return place;
  }

  /** The place the run works between, from the moment it measures its target: held by its scope. */
  record RunPlace(JsonNode place) implements AutoCloseable {
    @Override
    public void close() {
      // holds no resource
    }
  }

  /** The place of the run of {@code scope}, naming no part outside a run. */
  public static JsonNode ofRun(RunScope scope) {
    return scope.resource(RunPlace.class, () -> new RunPlace(JsonNodeFactory.instance.objectNode())).place();
  }

  /** {@code stored}, or no position when it belongs to another place than {@code now}: the one rule of every reader of it. */
  static ConnectorCursor resumable(ConnectorCursor stored, JsonNode now) {
    return moved(stored.place(), now).isEmpty() ? stored : ConnectorCursor.empty();
  }

  /**
   * The parts of {@code now} a position stored at {@code stored} does not share. A part only one of the two names cannot
   * tell: another release named it, or a secret was not read. Nor can a position stored before #2832.
   */
  public static List<String> moved(JsonNode stored, JsonNode now) {
    if (JsonNodes.absent(stored)) return List.of();
    List<String> parts = new ArrayList<>();
    now.fields().forEachRemaining(part -> {
      JsonNode was = stored.get(part.getKey());
      if (was != null && !was.equals(part.getValue())) parts.add(part.getKey());
    });
    return parts;
  }
}
