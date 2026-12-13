package io.lumnik.hub.lux;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * Parsed manifests by name (#2336), each kept while its stored text stays the one it was parsed from: a read parses a
 * name's YAML once per text, not once per read. A new text replaces the name's entry, so there is at most one per
 * name. Only the parse is kept: what it says is judged on every read.
 */
final class ParsedManifests<T> {

    private record Parsed<T>(String yaml, T value) {}

    private final Map<String, Parsed<T>> byName = new ConcurrentHashMap<>();
    private final Function<String, T> parse;

    ParsedManifests(Function<String, T> parse) {
        this.parse = parse;
    }

    /** {@code yaml}, the stored text of manifest {@code name}, parsed; a parse that throws is never kept. */
    T of(String name, String yaml) {
        Parsed<T> kept = byName.get(name);
        if (kept != null && kept.yaml().equals(yaml)) return kept.value();
        T value = parse.apply(yaml);
        byName.put(name, new Parsed<>(yaml, value));
        return value;
    }
}
