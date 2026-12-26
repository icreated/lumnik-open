package io.lumnik.hub.json;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lumnik.common.json.Mappers;
import io.lumnik.hub.manifest.HubYaml;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * #2670: a value Jackson could not read is said by its kind and its place, never by Jackson's text, which names Java
 * types and the hub's classes; a refusal the hub wrote itself, in a record's constructor, is said as written.
 */
class JsonFailuresTest {

    record Inner(String name, List<String> tags) {}

    record Outer(Inner inner, boolean flag, List<Inner> items) {}

    record Refusing(String name) {
        Refusing {
            if (name == null || name.isBlank()) throw new IllegalArgumentException("name must not be blank");
        }
    }

    record Copying(List<String> values) {
        Copying {
            values = List.copyOf(values);
        }
    }

    record Holder(Refusing refusing, Copying copying) {}

    /** A constructor the JDK refuses in: UUID.fromString quotes the text it read. */
    record Keyed(String key) {
        Keyed {
            UUID.fromString(key);
        }
    }

    record Counted(int count) {}

    private static final ObjectMapper LENIENT = Mappers.tolerant().build();
    private static final ObjectMapper STRICT = Mappers.reading().build();

    private static String wordsOf(ObjectMapper mapper, String json, Class<?> type) {
        Throwable e = catchThrowable(() -> mapper.readValue(json, type));
        assertThat(e).as("the value is refused").isNotNull();
        return JsonFailures.words(e);
    }

    @Test
    void aValueOfTheWrongTypeNamesItsPlace() {
        assertThat(wordsOf(LENIENT, "{\"flag\": \"maybe\"}", Outer.class)).isEqualTo("\"flag\" has the wrong type");
        assertThat(wordsOf(LENIENT, "{\"inner\": {\"tags\": \"x\"}}", Outer.class)).isEqualTo("\"inner.tags\" has the wrong type");
        assertThat(wordsOf(LENIENT, "{\"inner\": {\"tags\": [\"a\", {\"b\": 1}]}}", Outer.class))
            .isEqualTo("\"inner.tags[1]\" has the wrong type");
        assertThat(wordsOf(LENIENT, "{\"items\": [{}, {\"name\": []}]}", Outer.class)).isEqualTo("\"items[1].name\" has the wrong type");
    }

    @Test
    void aTextThatIsNotJsonIsSaidSo() {
        assertThat(wordsOf(LENIENT, "{\"flag\": tru", Outer.class)).isEqualTo("it is not well-formed");
        // a parse error met inside a list arrives wrapped: the chain is read, not its head
        assertThat(wordsOf(LENIENT, "{\"inner\": {\"tags\": [unquoted]}}", Outer.class)).isEqualTo("it is not well-formed");
    }

    /**
     * The line a person opens to fix a YAML text, measured: what SnakeYAML was reading when it was left open (a quote,
     * a flow, a key without its colon), where it stopped when nothing was (a tab, a stray indicator), and the misplaced
     * line itself when a block mapping or list was broken by it (#2675) — not the block's first key.
     */
    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
        an unterminated quote            | kind: View\\nname: "abc\\nscope: s\\n           | 2
        a tab                            | kind: View\\nmetadata:\\n  name: x\\n\\tscope: s\\n | 4
        a key one space short            | kind: View\\nmetadata:\\n  name: x\\n scope: s\\n  | 4
        a key short in a nested block    | kind: View\\nspec:\\n  a:\\n    b: 1\\n   c: 2\\n  | 5
        a list item short                | kind: View\\nspec:\\n  c:\\n    - a\\n   - b\\n   | 5
        a list item in a mapping         | kind: View\\n- a\\nscope: s\\n                  | 2
        a key among list items           | kind: View\\nspec:\\n  c:\\n    - a\\n    - b\\n    d: 1\\n | 6
        a flow left open                 | kind: View\\nspec:\\n  c: [a, b\\n  d: 1\\n      | 3
        a key without its colon          | kind: View\\nmetadata\\n  name: x\\n             | 2
        """)
    void aYamlSyntaxErrorSaysTheLineToOpen(String what, String yaml, int line) {
        Throwable e = catchThrowable(() -> HubYaml.mapper().readTree(yaml.translateEscapes()));

        assertThat(JsonFailures.wordsWithLine(e)).as(what).isEqualTo("line " + line + ": it is not well-formed");
    }

    /** A character a YAML text may not hold (a pasted control character) is said so, with no line: SnakeYAML gives none. */
    @Test
    void aCharacterYamlDoesNotAllowIsSaidSoWithNoLine() {
        Throwable e = catchThrowable(() -> HubYaml.mapper().readTree("kind: View\nmetadata:\n  name: a\u0007b\n"));

        assertThat(JsonFailures.wordsWithLine(e)).isEqualTo("it holds a character YAML does not allow");
    }

    /** A text past SnakeYAML's size limit is too long to read, not a syntax error at the last value Jackson read. */
    @Test
    void aTextPastTheYamlLimitIsTooLongToRead() {
        String past = "kind: View\nnote: " + "x".repeat(3_200_000) + "\nother: 1\n";

        Throwable e = catchThrowable(() -> HubYaml.mapper().readTree(past));

        assertThat(JsonFailures.wordsWithLine(e)).isEqualTo("it is too long or too deep to read");
    }

    @Test
    void aRefusalTheHubWroteIsSaidAsWrittenAfterItsPlace() {
        assertThat(wordsOf(LENIENT, "{\"name\": \"  \"}", Refusing.class)).isEqualTo("name must not be blank");
        assertThat(wordsOf(LENIENT, "{\"refusing\": {\"name\": \"\"}}", Holder.class))
            .isEqualTo("\"refusing\": name must not be blank");
    }

    /** The JDK's refusal inside a constructor (UUID.fromString, Enum.valueOf) quotes the text or a class: never served. */
    @Test
    void aJdkRefusalInAConstructorIsNotTheHubsSentence() {
        assertThat(wordsOf(LENIENT, "{\"key\": \"not-a-uuid\"}", Keyed.class)).isEqualTo("a value does not fit");
    }

    /** A well-formed number too large for its place is out of range there, not text that is not JSON. */
    @Test
    void aNumberTooLargeForItsPlaceIsOutOfRange() {
        assertThat(wordsOf(LENIENT, "{\"count\": 99999999999}", Counted.class)).isEqualTo("\"count\" is out of range");
    }

    /** convertValue wraps Jackson's text in an IllegalArgumentException of its own: that one is not the hub's. */
    @Test
    void convertValuesWrapperIsNotTheHubsSentence() {
        Throwable e = catchThrowable(() -> LENIENT.convertValue(Map.of("flag", "maybe"), Outer.class));

        assertThat(JsonFailures.words(e)).isEqualTo("\"flag\" has the wrong type");
    }

    @Test
    void anUnknownKeyIsNamedAsOne() {
        assertThat(wordsOf(STRICT, "{\"inner\": {\"nmae\": \"x\"}}", Outer.class)).isEqualTo("\"inner.nmae\" is an unknown key");
    }

    @Test
    void aValueAConstructorCannotTakeNamesItsPlace() {
        assertThat(wordsOf(LENIENT, "{\"values\": [\"a\", null]}", Copying.class)).isEqualTo("a value does not fit");
        assertThat(wordsOf(LENIENT, "{\"copying\": {\"values\": [null]}}", Holder.class))
            .isEqualTo("\"copying\" holds a value that does not fit");
    }

    /** {@code initCause} refuses only self-causation: A→B→A is constructible, and the walk must end on it (#1289). */
    @Test
    void aCyclicCauseChainStillReturns() {
        var a = new RuntimeException("a");
        var b = new RuntimeException("b", a);
        a.initCause(b);
        assertThat(JsonFailures.words(a)).isEqualTo("its form is not one this hub reads");
    }
}
