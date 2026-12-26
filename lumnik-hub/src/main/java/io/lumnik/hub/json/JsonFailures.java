package io.lumnik.hub.json;

import com.fasterxml.jackson.core.JacksonException;
import com.fasterxml.jackson.core.JsonLocation;
import com.fasterxml.jackson.core.exc.InputCoercionException;
import com.fasterxml.jackson.core.exc.StreamConstraintsException;
import com.fasterxml.jackson.core.exc.StreamReadException;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException;
import com.fasterxml.jackson.databind.exc.ValueInstantiationException;
import io.lumnik.common.error.Throwables;
import io.lumnik.common.text.Text;
import org.yaml.snakeyaml.error.Mark;
import org.yaml.snakeyaml.error.MarkedYAMLException;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.reader.ReaderException;

import java.util.List;
import java.util.Set;

/**
 * A value Jackson could not read, said in words: its kind and its place, never Jackson's text, which names Java types
 * and the hub's classes (#2258, #2670). A refusal the hub wrote itself, in a record's constructor, is said as written.
 * The parser's own text stays the exception's, for the log and for a model's retry.
 */
public final class JsonFailures {

    private JsonFailures() {}

    /** The words for {@code failure}: {@code "match" has the wrong type}, {@code it is not well-formed}. */
    public static String words(Throwable failure) {
        for (Throwable t : Throwables.causeChain(failure)) {
            String words = switch (t) {
                // a constructor's refusal, which Jackson hands back as the cause of its own
                case ValueInstantiationException v -> ownSentence(v.getCause())
                    ? (place(v.getPath()).isEmpty() ? "" : quoted(v.getPath()) + ": ") + v.getCause().getMessage()
                    : place(v.getPath()).isEmpty() ? "a value does not fit" : quoted(v.getPath()) + " holds a value that does not fit";
                case UnrecognizedPropertyException u -> quoted(u.getPath()) + " is an unknown key";
                case MismatchedInputException m -> subject(m.getPath()) + " has the wrong type";
                // a well-formed number too large for its place, which databind wraps with that place
                case JsonMappingException j when j.getCause() instanceof InputCoercionException ->
                    subject(j.getPath()) + " is out of range";
                case StreamReadException s -> s.getCause() instanceof YAMLException y && !(y instanceof MarkedYAMLException)
                    ? unmarked(y) : "it is not well-formed";
                case StreamConstraintsException _ -> "it is too long or too deep to read";
                default -> null;
            };
            if (words != null) return words;
        }
        return "its form is not one this hub reads";
    }

    /**
     * {@link #words}, after the line of the text it stands at: for a text a person wrote and will open, a manifest. A
     * YAML syntax error says SnakeYAML's own mark: the start of what it was reading when that was left open (a quote, a
     * flow, a key without its colon), else where it stopped (a tab, a misplaced line), and no line when it gave no mark;
     * Jackson's location is the last value it read, measured a line short on a tab. A constructor's refusal says no line: Jackson holds it where the
     * value ends, at the next key.
     */
    public static String wordsWithLine(Throwable failure) {
        List<Throwable> chain = Throwables.causeChain(failure);
        int line = 0;
        if (chain.stream().noneMatch(ValueInstantiationException.class::isInstance)) {
            line = chain.stream().filter(YAMLException.class::isInstance).findFirst().map(JsonFailures::yamlLine)
                .orElseGet(() -> chain.stream().filter(JacksonException.class::isInstance)
                    .map(t -> ((JacksonException) t).getLocation())
                    .filter(at -> at != null && at != JsonLocation.NA && at.getLineNr() > 0)
                    .mapToInt(JsonLocation::getLineNr).findFirst().orElse(0));
        }
        return line > 0 ? "line " + line + ": " + words(failure) : words(failure);
    }

    /**
     * SnakeYAML's line for a failure it raised; none when it gave no mark (a character it refuses, its size limit),
     * never Jackson's location, which is only the last value read.
     */
    private static int yamlLine(Throwable failure) {
        if (!(failure instanceof MarkedYAMLException y)) return 0;
        Mark mark = y.getContextMark() != null && !BROKEN_BLOCKS.contains(y.getContext()) ? y.getContextMark() : y.getProblemMark();
        return mark == null ? 0 : mark.getLine() + 1;
    }

    /**
     * SnakeYAML's refusal without a mark, which Jackson wraps as a syntax error: a character a YAML text may not hold
     * (a pasted control character), its size limit, else what it says, a text not well-formed.
     */
    private static String unmarked(YAMLException y) {
        if (y instanceof ReaderException) return "it holds a character YAML does not allow";
        return y.getMessage() != null && y.getMessage().startsWith(SIZE_LIMIT)
            ? "it is too long or too deep to read" : "it is not well-formed";
    }

    /** How SnakeYAML's scanner starts the refusal of a text past its code-point limit (LoaderOptions). */
    private static final String SIZE_LIMIT = "The incoming YAML document exceeds the limit";

    /**
     * A block mapping or list a misplaced line broke: SnakeYAML's context is the block's first key, its problem the
     * misplaced line, the one to open (#2675). Its context, not its type, tells it from a flow left open.
     */
    private static final Set<String> BROKEN_BLOCKS = Set.of("while parsing a block mapping", "while parsing a block collection");

    /**
     * The hub's own sentence: an IllegalArgumentException the hub threw itself, not one the JDK threw inside a
     * constructor (Enum.valueOf names a class, UUID.fromString and Integer.parseInt quote the text they read), nor
     * convertValue's wrapper of Jackson's text.
     */
    private static boolean ownSentence(Throwable t) {
        if (!(t instanceof IllegalArgumentException) || t.getCause() instanceof JacksonException
            || Text.blank(t.getMessage())) return false;
        StackTraceElement[] at = t.getStackTrace();
        return at.length > 0 && at[0].getClassName().startsWith("io.lumnik.");
    }

    private static String subject(List<JsonMappingException.Reference> path) {
        return place(path).isEmpty() ? "a value" : quoted(path);
    }

    private static String quoted(List<JsonMappingException.Reference> path) {
        return "\"" + place(path) + "\"";
    }

    /** Where, {@code sources[0].table}: names of the value's shape, never a value. */
    private static String place(List<JsonMappingException.Reference> path) {
        StringBuilder at = new StringBuilder();
        for (JsonMappingException.Reference r : path) {
            if (r.getFieldName() != null) at.append(at.isEmpty() ? "" : ".").append(r.getFieldName());
            else if (r.getIndex() >= 0) at.append('[').append(r.getIndex()).append(']');
        }
        return at.toString();
    }
}
