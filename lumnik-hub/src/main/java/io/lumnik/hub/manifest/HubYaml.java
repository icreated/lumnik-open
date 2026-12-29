package io.lumnik.hub.manifest;

import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLParser;
import io.lumnik.common.json.Mappers;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.events.AliasEvent;
import org.yaml.snakeyaml.events.CollectionEndEvent;
import org.yaml.snakeyaml.events.DocumentEndEvent;
import org.yaml.snakeyaml.events.Event;
import org.yaml.snakeyaml.events.MappingStartEvent;
import org.yaml.snakeyaml.events.NodeEvent;
import org.yaml.snakeyaml.events.ScalarEvent;
import org.yaml.snakeyaml.events.SequenceStartEvent;
import org.yaml.snakeyaml.nodes.Tag;

import java.io.StringReader;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The hub's one way to build a YAML mapper (#1489). Every mapper it builds reads booleans as YAML 1.2's core
 * schema does: only {@code true}/{@code True}/{@code TRUE} and {@code false}/{@code False}/{@code FALSE}.
 *
 * <p>Jackson's default is YAML 1.1's: an unquoted {@code yes}, {@code no}, {@code on} or {@code off}, in any case,
 * is a boolean. Every text knob accepts a boolean and keeps its text, so a column named {@code no}, a
 * {@code filter-where} {@code in: [yes, no]} or a workflow state {@code OFF} became {@code "false"} in silence — and
 * {@code lm}'s own YAML (yaml.v3) already reads those words as text, so the same manifest meant two things depending
 * on the door. Here they are text, and a boolean knob written {@code yes} is refused as text by its own check.
 *
 * <p>{@code HubYamlTest} holds the rule: no other hub source builds a YAML mapper or factory.
 *
 * <p>Its mappers read and write by the hub's rules ({@link Mappers}, #2498). On Jackson 3 the boolean feature is gone,
 * and its YAML reads a plain value by its own rules, neither YAML 1.1's nor YAML 1.2's core schema (measured on #2593):
 * a number only in JSON's form, {@code true}, {@code false} and {@code null} in lower case only, the rest text. An
 * apply door therefore refuses, unquoted, each value the two readings part on ({@link #unambiguous}, #2615).
 */
public final class HubYaml {

    private HubYaml() {}

    /** A builder that already reads YAML 1.2 booleans, for a mapper that needs more configuration. */
    public static YAMLMapper.Builder builder() {
        return Mappers.reading(yaml());
    }

    public static YAMLMapper mapper() {
        return builder().build();
    }

    /**
     * {@link #mapper()}, for a document read into a typed shape that may carry keys the shape does not
     * declare: they are dropped instead of refused. For readers that tolerate what a newer file brings —
     * module manifests, screens, enums. A door that must name the keys it ignores reads the tree.
     */
    public static YAMLMapper lenientMapper() {
        return Mappers.tolerant(yaml()).build();
    }

    /**
     * How deep a text may nest, here and in every mapper built here (#2739). What SnakeYAML's scanner does for each token
     * grows with the levels open around it: 3 MB of brackets 900 deep, closed and opened again, take it 20 s, and under
     * 2 s at this depth. Jackson's own limit is 1000. No manifest comes near either.
     */
    static final int MAX_DEPTH = 100;

    /** YAML's builder, reading YAML 1.2's booleans: the start of every mapper built here. */
    private static YAMLMapper.Builder yaml() {
        YAMLFactory yaml = new YAMLFactory();   // its builder forgets that an empty value is null
        yaml.setStreamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(MAX_DEPTH).build());
        return YAMLMapper.builder(yaml).enable(YAMLParser.Feature.PARSE_BOOLEAN_LIKE_WORDS_AS_STRINGS);
    }

    /** A number in JSON's form: the only form Jackson 3's YAML reads as a number, and all three read it the same. */
    private static final Pattern JSON_NUMBER = Pattern.compile("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]*)?(?:[eE][-+]?[0-9]+)?");

    /**
     * A number as yaml.v3 reads one once it has dropped every {@code _}: an integer, binary to hex, or a float, and a
     * sign after a lower-case {@code 0b} or {@code 0o} ({@code 0b-1} is -1 to it).
     */
    private static final Pattern NUMBER = Pattern.compile("[-+]?(?:0[xX][0-9a-fA-F]+|0[bB][01]+|0[oO][0-7]+"
        + "|(?:\\.[0-9]+|[0-9]+(?:\\.[0-9]*)?)(?:[eE][-+]?[0-9]+)?)|0b[-+][01]+|0o[-+][0-7]+");

    /** Infinity and NaN: a parse error to the hub, a number to {@code lm}, which JSON cannot carry (#2616). */
    private static final Pattern INF_NAN = Pattern.compile("[-+]?\\.(?:inf|Inf|INF)|\\.(?:nan|NaN|NAN)");

    /** Booleans and nulls to the hub today and to {@code lm}, text to Jackson 3's YAML. */
    private static final Set<String> WORDS = Set.of("True", "TRUE", "False", "FALSE", "~", "Null", "NULL");

    /**
     * Whether a plain value reads apart in the hub today (YAML 1.1), the hub on Jackson 3 and {@code lm}, as measured
     * on #2615: one of {@link #WORDS}, infinity or NaN ({@link #INF_NAN}), or a value that starts as a number, is one
     * once its {@code _} are dropped, and is not in JSON's form. That is a number to the hub today or to {@code lm},
     * and text to Jackson 3: {@code 010}, {@code 007}, {@code 0x1F}, {@code .5}, {@code +1}, {@code 1_000}, {@code 08}
     * (8 to lm). A {@code _} first is text to all three. No part of it backtracks.
     */
    static boolean readsApart(String text) {
        if (WORDS.contains(text) || INF_NAN.matcher(text).matches()) return true;
        return startsAsNumber(text) && !JSON_NUMBER.matcher(text).matches()
            && NUMBER.matcher(text.replace("_", "")).matches();
    }

    private static boolean startsAsNumber(String text) {
        return !text.isEmpty() && "+-.0123456789".indexOf(text.charAt(0)) >= 0;
    }

    private static final Pattern OCTAL_PREFIX = Pattern.compile("[-+]?0[oO]");
    private static final Pattern READ_AS_OCTAL = Pattern.compile("[-+]?0+[1-7][0-7]+");

    /**
     * Whether an explicitly tagged value reads apart (#2615): every other tagged value reads the same in the three, and
     * passes. {@code !!int} on a {@code 0o} prefix (text to the hub today, a number to Jackson 3 and {@code lm});
     * {@code !!float} on infinity or NaN (a parse error to the hub, #2616) or on an integer of octal digits with a
     * leading zero ({@code 010}: 10 to the hub, 8 to {@code lm});
     * an empty {@code !!null} (text to the hub, null to {@code lm}); any {@code !!binary} (its text to the hub,
     * decoded by {@code lm}). Quoting does not lift a tag: the remedy says to drop it.
     */
    static boolean readsApart(String tag, String text) {
        return switch (tag) {
            case Tag.PREFIX + "int" -> OCTAL_PREFIX.matcher(text).lookingAt();
            case Tag.PREFIX + "float" -> INF_NAN.matcher(text).matches()
                || startsAsNumber(text) && READ_AS_OCTAL.matcher(text.replace("_", "")).matches();
            case Tag.PREFIX + "null" -> text.isEmpty();
            case Tag.PREFIX + "binary" -> true;
            case null, default -> false;
        };
    }

    /** How many values a refusal names; the rest are counted, so no text makes it grow without bound. */
    private static final int NAMED = 20;

    /** What a door refuses: a value (#2594, #2615), an alias or a merge key (#2618), a second manifest (#2706), a NUL (#2747). */
    public enum Form {
        VALUE("this value is not read the same by every YAML reader lumnik uses",
            "write a typed value as 31, 7, 0.5, 1, true or null; to keep the spelling, quote it with no tag, for"
                + " example \"007\""),
        /** The hub reads an alias as its anchor's name, {@code lm} as the anchored value. */
        ALIAS("this alias is not read the same by every YAML reader lumnik uses",
            "write the value out in full where it is used"),
        /** The hub keeps a {@code <<} key as a key, {@code lm} merges the mapping it names ({@link #mergedByLm}). */
        MERGE_KEY("this merge key is not read the same by every YAML reader lumnik uses",
            "write the merged keys out in the mapping"),
        /** A NUL, escaped in a quoted text (#2747): YAML refuses one written as it is, PostgreSQL either. */
        NUL("this text holds a NUL character, which the hub cannot store", "remove it"),
        /** A manifest after a {@code ---}: the mapper would leave it out in silence (#2706). */
        ANOTHER_MANIFEST("another manifest starts here after a ---, and only the first one would be read",
            "write one manifest per file"),
        /** Text after the first document that is no YAML: left out in silence too. */
        BROKEN_REST("the text from here on is not well-formed, and would not be read",
            "correct it, or write one manifest per file");

        private final String problem;
        private final String remedy;

        Form(String problem, String remedy) {
            this.problem = problem;
            this.remedy = remedy;
        }
    }

    /**
     * What {@link #versionDependent} finds, by where it sits: never by what it holds, which may be a secret a
     * manifest was not meant to carry.
     */
    public record VersionDependentValue(int line, String path, Form form) {

        public String problem() {
            return "line " + line + (path.isEmpty() ? "" : ", " + path) + ": " + form.problem;
        }

        public String remedy() {
            return form.remedy;
        }
    }

    /** The first {@link #NAMED} values found, and how many more. */
    public record VersionDependentValues(List<VersionDependentValue> named, int more) {}

    private static final VersionDependentValues NOTHING_FOUND = new VersionDependentValues(List.of(), 0);

    /**
     * What an apply refuses in a text its mapper would read: whatever follows the first document, which the mapper
     * leaves out in silence (#2706), and what, in that first one, reads one way here and another on Jackson 3 or to
     * {@code lm}: a plain value ({@link #readsApart(String)}), an explicitly tagged one ({@link
     * #readsApart(String, String)}), an alias, as a value or a key, and a merge key {@code <<} (#2618).
     * Also a NUL in a value or a key, quoted as it must be, which no column holds (#2747).
     * Quoted, any other value is text everywhere: that is the remedy. Any other key is text to the parser and is not judged; a
     * text that is no YAML has none, its parser refuses it; nor has one nested past {@link #MAX_DEPTH}, where
     * the walk stops as the mapper does.
     * SnakeYAML is the hub's own dependency (#2615): on Jackson 3, whose YAML reads through snakeyaml-engine, this walk
     * still compiles and parses the same structure.
     */
    public static VersionDependentValues versionDependent(String yaml) {
        Found found = new Found();
        Deque<Level> levels = new ArrayDeque<>();
        int rest = 0;   // the line the first document ends before, once it is read
        try {
            events:
            for (Event e : new Yaml().parse(new StringReader(yaml))) {
                if (levels.size() > MAX_DEPTH) return NOTHING_FOUND;
                if (rest > 0) {
                    // what a later document holds is not judged, only that it is there; an empty one is a trailing ---
                    if (!starts(e)) continue;
                    found.add(e, levels, Form.ANOTHER_MANIFEST);
                    break events;
                }
                switch (e) {
                    case DocumentEndEvent end -> rest = end.getStartMark().getLine() + 1;
                    case MappingStartEvent ignored -> push(levels, true);
                    case SequenceStartEvent ignored -> push(levels, false);
                    case CollectionEndEvent ignored -> levels.pop();
                    case AliasEvent a -> {
                        if (startsAKey(levels)) levels.peek().key = "*"; // never its anchor, which may say what it holds
                        found.add(a, levels, Form.ALIAS);
                    }
                    case ScalarEvent v -> {
                        boolean plain = v.getImplicit().canOmitTagInPlainScalar();
                        boolean key = startsAKey(levels);
                        if (v.getValue().indexOf('\0') >= 0) {
                            if (key) levels.peek().key = "?";
                            found.add(v, levels, Form.NUL);
                        } else if (key) {
                            levels.peek().key = v.getValue();
                            if (v.getValue().equals("<<") && mergedByLm(v)) found.add(v, levels, Form.MERGE_KEY);
                        } else if (plain ? readsApart(v.getValue()) : readsApart(v.getTag(), v.getValue())) {
                            found.add(v, levels, Form.VALUE);
                        }
                    }
                    default -> { }
                }
            }
        } catch (YAMLException | IllegalArgumentException notYaml) {
            if (rest > 0) {   // the first manifest is whole, what follows it is not
                found.addAt(rest, levels, Form.BROKEN_REST);
                return new VersionDependentValues(found.named, found.more);
            }
            // not YAML: the parser says so, with its line. SnakeYAML reads a \U escape with Integer.parseInt, whose
            // NumberFormatException quotes the text and is no YAMLException (#2670)
            return NOTHING_FOUND;
        }
        return new VersionDependentValues(found.named, found.more);
    }

    /** Whether a later document holds something: any node but the empty value a bare {@code ---} stands for. */
    private static boolean starts(Event e) {
        return e instanceof NodeEvent && !(e instanceof ScalarEvent v && v.isPlain() && v.getValue().isEmpty()
            && v.getTag() == null && v.getAnchor() == null);
    }

    /**
     * Whether yaml.v3 merges this {@code <<} key: plain with no tag or the {@code !} tag, or tagged {@code !!merge},
     * quoted included. A quoted {@code <<} otherwise is a key everywhere ({@code isMerge} once parsed, #2618).
     */
    private static boolean mergedByLm(ScalarEvent key) {
        String tag = key.getTag();
        return key.isPlain() && (tag == null || tag.equals("!")) || Tag.MERGE.getValue().equals(tag);
    }

    /**
     * The first {@link #NAMED} found, and a count of the rest. A path is built for a named one only: a body can hold
     * millions of aliases, each as deep as its nesting.
     */
    private static final class Found {
        final List<VersionDependentValue> named = new ArrayList<>();
        int more;

        void add(Event at, Deque<Level> levels, Form form) {
            addAt(at.getStartMark().getLine() + 1, levels, form);
        }

        void addAt(int line, Deque<Level> levels, Form form) {
            if (named.size() == NAMED) {
                more++;
            } else {
                named.add(new VersionDependentValue(line, path(levels), form));
            }
        }
    }

    /**
     * {@code yaml}, the text of a manifest an apply door reads, refused when it holds a value of {@link
     * #versionDependent}: the same manifest never means two things, today and on the day the hub reads YAML through
     * Jackson 3. A door only: a stored manifest is read again as it was applied.
     *
     * @throws IllegalArgumentException naming each such value by its line and key, with its remedy
     */
    public static String unambiguous(String yaml) {
        VersionDependentValues found = versionDependent(yaml);
        if (found.named().isEmpty()) return yaml;
        String each = found.named().stream().map(v -> v.problem() + ": " + v.remedy())
            .collect(Collectors.joining("; "));
        throw new IllegalArgumentException(found.more() == 0 ? each : each + "; and " + found.more() + " more");
    }

    /** A mapping or a sequence being read: where its last node sits. */
    private static final class Level {
        final boolean mapping;
        String key = "?";
        boolean onKey;   // a mapping's nodes alternate key, value
        int index = -1;

        Level(boolean mapping) {
            this.mapping = mapping;
        }
    }

    /** A mapping or a sequence starts: under a key of its own when it is one (a complex key, named "?"). */
    private static void push(Deque<Level> levels, boolean mapping) {
        if (startsAKey(levels)) levels.peek().key = "?";
        levels.push(new Level(mapping));
    }

    /** A node starts: whether it is a mapping's key. A sequence counts its item. */
    private static boolean startsAKey(Deque<Level> levels) {
        Level at = levels.peek();
        if (at == null) return false;
        if (!at.mapping) {
            at.index++;
            return false;
        }
        at.onKey = !at.onKey;
        return at.onKey;
    }

    /** {@code spec.where.code}, {@code list[1][0]}: where the value being read sits. */
    private static String path(Deque<Level> levels) {
        StringBuilder p = new StringBuilder();
        for (Iterator<Level> it = levels.descendingIterator(); it.hasNext(); ) {
            Level at = it.next();
            if (at.mapping) p.append(p.isEmpty() ? "" : ".").append(at.key);
            else p.append('[').append(at.index).append(']');
        }
        return p.toString();
    }
}
