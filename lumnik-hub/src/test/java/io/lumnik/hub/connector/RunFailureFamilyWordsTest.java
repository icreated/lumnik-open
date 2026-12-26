package io.lumnik.hub.connector;

import io.lumnik.hub.connector.runtime.RunFailureText;
import io.lumnik.testkit.sources.SourceTree;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The hub's typed refusals — {@code ConnectorException}, {@code MappingValidationException}, {@code AuthConfigException},
 * every subtype, and every {@code AuthoredRunFailure} — reach a run's served message as written (#2683): their words
 * must be the hub's. Inside a {@code catch}, a family built with the caught exception's text — a message getter,
 * {@code toString}, {@code + e}, {@code String.valueOf(e)}, {@code e.getCause().getMessage()} — pastes a library's
 * words (a value it quoted, a class it named) into the run. This guard reads the hub's PRODUCTION SOURCE, comments and
 * string literals blanked, each catch block whole (its braces matched).
 *
 * <p>The caught exception, and what a pattern binds it to, may appear in a family's arguments only as the bare cause,
 * inside a wording helper of the hub's ({@link #WORDING}), or through an accessor that holds no text
 * ({@link #NO_TEXT}). A catch of the families only is the hub's own words, and is not read. It is hygiene where the
 * words are written, as {@code SqlFailureWrapperInventoryTest} is for the driver's: a paste through a helper's own
 * parameter or a local variable stays invisible to it. {@link #ALLOWED} counts, per file, the pastes kept on purpose,
 * with the reason beside it. Exact counts, both ways.
 */
class RunFailureFamilyWordsTest {

    /**
     * The families' roots — the funnel's own list ({@link RunFailureText#FAMILIES}): every class extending one of these, or
     * implementing the marker, transitively, is a family.
     */
    private static final Set<String> ROOTS =
        RunFailureText.FAMILIES.stream().map(Class::getSimpleName).collect(Collectors.toUnmodifiableSet());

    /** The marker of a failure the run stores as written, whatever its type. */
    private static final String AUTHORED = "AuthoredRunFailure";

    /**
     * The hub's wording helpers, named with their owner: a caught exception passed to one of these is read to sort it,
     * never pasted. An unqualified call counts only inside its owner's file — a helper a file merely declares is no
     * exemption: {@code why(e)} returning {@code e.getMessage()} is the paste this guard exists for.
     */
    private static final Set<String> WORDING = Set.of("OutboundFailure.describe", "JsonFailures.words",
        "JsonFailures.wordsWithLine", "CsvFileReader.headerRefusal", "RemoteReadException.readFailed",
        "RemoteReadException.transferFailed", "ScriptFailures.kindAndLine", "ScriptFailures.doesNotCompile", "Jdbc.failureText",
        "Jdbc.failureTextForReader");

    /** Accessors that hold no text: a position, a status, a code. */
    private static final Set<String> NO_TEXT = Set.of("getIndex", "getStatus", "getSQLState", "getErrorCode");

    /** {@code class X extends Y} — X and Y captured. */
    private static final Pattern EXTENDS = Pattern.compile("\\bclass\\s+(\\w+)\\s+extends\\s+(\\w+)");

    /** {@code class X … implements … AuthoredRunFailure} — X captured. */
    private static final Pattern IMPLEMENTS = Pattern.compile("\\bclass\\s+(\\w+)[^{]*?\\bimplements\\b[^{]*?\\b" + AUTHORED + "\\b");

    /** A catch clause's head: its types and its variable captured, up to its opening brace. */
    private static final Pattern CATCH = Pattern.compile("catch\\s*\\(\\s*(?:final\\s+)?([\\w.|\\s]+?)\\s+(\\w+)\\s*\\)\\s*\\{");

    /** A {@code new T(} — T captured; its arguments are read with their parentheses matched. */
    private static final Pattern NEW = Pattern.compile("\\bnew\\s+([\\w.]+)\\s*\\(");

    /** File name → how many of its family constructions carry a caught exception's text on purpose. */
    private static final Map<String, Integer> ALLOWED = Map.of(
        // acquire(): a dialect provider's own reason, only from a plain IllegalArgumentException — the SPI's contract; a
        // JDK subclass (NumberFormatException…) that may quote a piece of the URL is worded by the hub instead
        "HikariPoolRegistry.java", 1,
        // resolveDialectId(): JdbcDialectRegistry.resolveFor's refusals, the hub's own sentences (no provider, two) — the
        // url's scheme named, a url with none said as an invalid JDBC URL, never quoted
        "JdbcConnectorType.java", 1,
        // uri(): URISyntaxException.getReason(), a fixed JDK phrase ("Illegal character in query") that quotes no input,
        // beside the index
        "RestHttpClient.java", 1,
        // inWords(): a ScriptRefusedException, the Kotlin host's refusal of a script reference — its own sentence naming
        // the reference the manifest wrote; any other exception is no refusal and is never pasted. A compile error is
        // said by its script, line and column (ScriptFailures.doesNotCompile), never the compiler's report
        "KotlinCellHook.java", 1);

    private static final Set<String> SAMPLE_FAMILIES = Set.of("ConnectorException", "ConfigValidationException", "MappingValidationException");

    @Test
    void the_scanner_sees_a_pasted_text_in_every_shape_and_not_the_hubs_own() {
        // pasted, in every shape
        assertThat(hits("catch (IOException e) { throw new ConnectorException(\"X: \" + e.getMessage(), e); }")).isOne();
        assertThat(hits("catch (PatternSyntaxException e) { throw new MappingValidationException(\"bad: \" + e.getDescription()); }")).isOne();
        assertThat(hits("catch (JsonProcessingException ex) {\n  throw new ConfigValidationException(\"X: \" + ex);\n}")).isOne();
        assertThat(hits("catch (RuntimeException e) { throw new ConnectorException(\"X: \" + e + \" in Y\", e); }")).isOne();
        assertThat(hits("catch (RuntimeException e) { throw new ConnectorException(String.valueOf(e)); }")).isOne();
        assertThat(hits("catch (RuntimeException e) { throw new ConnectorException(\"X: \" + e.getCause().getMessage()); }")).isOne();
        assertThat(hits("catch (IOException e) { if (x) { log(); } return new ConnectorException(\"X: \" + e.getMessage()); }")).isOne();
        assertThat(hits("catch (IOException e) { if (e instanceof SftpException s) throw new ConnectorException(s.getMessage()); }")).isOne();
        assertThat(hits("catch (IOException e) { for (Throwable t : Throwables.causeChain(e)) throw new ConnectorException(t.getMessage()); }")).isOne();
        assertThat(hits("catch (IOException e) { throw switch (e) { case SftpException s -> new ConnectorException(s.getMessage()); default -> e; }; }")).isOne();
        assertThat(hits("catch (IOException e) { throw new ConnectorException(\"X: \" + describe(e)); }")).isOne();   // a local describe is no helper of the hub's
        // the hub's own: a bare cause, a wording helper, an accessor with no text, another exception's, a family's catch
        assertThat(hits("catch (IOException e) { throw new ConnectorException(\"the transfer failed\", e); }")).isZero();
        assertThat(hits("catch (IOException e) { throw new ConnectorException(\"X: \" + OutboundFailure.describe(e), e); }")).isZero();
        assertThat(hits("catch (IOException e) { throw new ConnectorException(\"X\", e.getCause()); }")).isZero();
        // a local helper is no exemption, whatever it returns; a named helper of the hub's, in its owner's file, is
        assertThat(hits("static String why(Exception e) { return e.getMessage(); } void f() { try { } catch (IOException e) { throw new ConnectorException(why(e), e); } }")).isOne();
        assertThat(hits("catch (IOException e) { throw new ConnectorException(headerRefusal(e, cfg), e); }", "CsvFileReader")).isZero();
        assertThat(hits("catch (IOException e) { throw new ConnectorException(headerRefusal(e, cfg), e); }", "Elsewhere")).isOne();
        assertThat(hits("catch (PatternSyntaxException e) { throw new MappingValidationException(\"near index \" + e.getIndex(), e); }")).isZero();
        assertThat(hits("catch (IOException e) { throw new IllegalStateException(\"X: \" + e.getMessage(), e); }")).isZero();
        assertThat(hits("catch (ConfigValidationException e) { throw new ConnectorException(\"step: \" + e.getMessage(), e); }")).isZero();
        // a quote or a // in a string is a string's: "see https://x/y e" holds no e
        assertThat(hits("catch (IOException e) { throw new ConnectorException(\"see https://x/y \" + \"e\", e); }")).isZero();
    }

    @Test
    void no_family_is_built_with_a_caught_exceptions_text() throws IOException {
        SourceTree hub = SourceTree.of("lumnik-hub", "io/lumnik/hub");
        Map<Path, String> code = new TreeMap<>();
        for (Path file : hub.javaFiles()) code.put(file, blanked(Files.readString(file)));
        Set<String> families = families(code.values());

        Map<String, Integer> offenders = new TreeMap<>();
        Map<String, Integer> allowedFound = new TreeMap<>();
        code.forEach((file, source) -> {
            int hits = count(source, families, file.getFileName().toString().replace(".java", ""));
            if (hits == 0) return;
            String name = file.getFileName().toString();
            if (ALLOWED.containsKey(name)) allowedFound.put(name, hits);
            else offenders.put(hub.root().relativize(file).toString(), hits);
        });
        assertThat(offenders)
            .as("a family is built with a caught exception's text, which the run serves as written (#2683) — word it, "
                + "or add the file to ALLOWED with the reason its words are the hub's")
            .isEmpty();
        assertThat(allowedFound)
            .as("ALLOWED's counts no longer match the code — a new paste in an allowed file, or a stale entry")
            .isEqualTo(new TreeMap<>(ALLOWED));
    }

    private static int hits(String snippet) {
        return hits(snippet, "Sample");
    }

    private static int hits(String snippet, String owner) {
        return count(blanked(snippet), SAMPLE_FAMILIES, owner);
    }

    /** The roots, the marker's implementors, and every class that extends a family, until no new one appears. */
    private static Set<String> families(Iterable<String> sources) {
        Map<String, String> parent = new TreeMap<>();
        Set<String> families = new HashSet<>(ROOTS);
        for (String source : sources) {
            Matcher e = EXTENDS.matcher(source);
            while (e.find()) parent.put(e.group(1), e.group(2));
            Matcher i = IMPLEMENTS.matcher(source);
            while (i.find()) families.add(i.group(1));
        }
        boolean grew = true;
        while (grew) {
            grew = false;
            for (var e : parent.entrySet()) {
                if (families.contains(e.getValue()) && families.add(e.getKey())) grew = true;
            }
        }
        return families;
    }

    /** The family constructions in {@code code} that paste a caught exception's text; {@code owner} is the file's class. */
    private static int count(String code, Set<String> families, String owner) {
        int hits = 0;
        Matcher c = CATCH.matcher(code);
        while (c.find()) {
            if (Arrays.stream(c.group(1).split("\\|")).map(RunFailureFamilyWordsTest::simple).allMatch(families::contains)) {
                continue;   // the hub's own words, re-thrown under another
            }
            String block = code.substring(c.end(), matching(code, c.end() - 1, '{', '}'));
            String v = Pattern.quote(c.group(2));
            Set<String> caught = new HashSet<>(Set.of(c.group(2)));
            // what the caught exception is bound to: an instanceof pattern, a loop over its chain, a switch over it
            for (String binding : List.of("\\b" + v + "\\s+instanceof\\s+[\\w.]+\\s+(\\w+)",
                    "for\\s*\\(\\s*[\\w.]+\\s+(\\w+)\\s*:[^)]*\\b" + v + "\\b")) {
                Matcher bound = Pattern.compile(binding).matcher(block);
                while (bound.find()) caught.add(bound.group(1));
            }
            if (Pattern.compile("switch\\s*\\(\\s*" + v + "\\s*\\)").matcher(block).find()) {
                Matcher cases = Pattern.compile("\\bcase\\s+[\\w.]+\\s+(\\w+)\\s*->").matcher(block);
                while (cases.find()) caught.add(cases.group(1));
            }
            Matcher n = NEW.matcher(block);
            while (n.find()) {
                if (!families.contains(simple(n.group(1)))) continue;
                String args = block.substring(n.end(), matching(block, n.end() - 1, '(', ')'));
                if (caught.stream().anyMatch(name -> pastes(args, name, owner))) hits++;
            }
        }
        return hits;
    }

    /** Whether {@code name} appears in {@code args} other than as the bare cause, in a wording helper, or a no-text accessor. */
    private static boolean pastes(String args, String name, String owner) {
        Matcher m = Pattern.compile("\\b" + Pattern.quote(name) + "\\b").matcher(args);
        while (m.find()) {
            Matcher accessor = Pattern.compile("^\\s*\\.\\s*(\\w+)\\s*\\(\\s*\\)").matcher(args.substring(m.end()));
            if (accessor.find() && NO_TEXT.contains(accessor.group(1))) continue;
            if (insideWording(args, m.start(), owner) || bareArgument(args, m.start(), m.end())) continue;
            return true;
        }
        return false;
    }

    /** Whether position {@code at} sits inside the parentheses of a call to one of {@link #WORDING}. */
    private static boolean insideWording(String args, int at, String owner) {
        int depth = 0;
        for (int i = at - 1; i >= 0; i--) {
            char ch = args.charAt(i);
            if (ch == ')') {
                depth++;
            } else if (ch == '(') {
                if (depth > 0) {
                    depth--;
                    continue;
                }
                int end = i;
                while (end > 0 && Character.isWhitespace(args.charAt(end - 1))) end--;
                int start = end;
                while (start > 0 && (Character.isJavaIdentifierPart(args.charAt(start - 1)) || args.charAt(start - 1) == '.')) start--;
                String called = args.substring(start, end);
                if (WORDING.contains(called.contains(".") ? called : owner + "." + called)) return true;
            }
        }
        return false;
    }

    /** Whether the name is one whole top-level argument — the cause, never text. */
    private static boolean bareArgument(String args, int start, int end) {
        int depth = 0;
        int from = 0;
        for (int i = 0; i < start; i++) {
            char ch = args.charAt(i);
            if (ch == '(' || ch == '[' || ch == '{') depth++;
            else if (ch == ')' || ch == ']' || ch == '}') depth--;
            else if (ch == ',' && depth == 0) from = i + 1;
        }
        if (depth != 0) return false;
        int to = args.indexOf(',', end);
        String arg = args.substring(from, to < 0 ? args.length() : to).strip();
        String name = args.substring(start, end);
        return arg.equals(name) || arg.matches(Pattern.quote(name) + "\\s*\\.\\s*getCause\\s*\\(\\s*\\)");   // the cause, never text
    }

    /** The index of the bracket that closes the one at {@code open}. */
    private static int matching(String s, int open, char opening, char closing) {
        int depth = 0;
        for (int i = open; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == opening) depth++;
            else if (ch == closing && --depth == 0) return i;
        }
        return s.length();
    }

    private static String simple(String type) {
        String t = type.strip();
        return t.substring(t.lastIndexOf('.') + 1);
    }

    /** {@code source} with its comments removed and its string and char literals emptied: a quote or brace in one counts not. */
    static String blanked(String source) {
        StringBuilder out = new StringBuilder(source.length());
        int i = 0;
        int n = source.length();
        while (i < n) {
            char ch = source.charAt(i);
            if (source.startsWith("//", i)) {
                while (i < n && source.charAt(i) != '\n') i++;
            } else if (source.startsWith("/*", i)) {
                int close = source.indexOf("*/", i + 2);
                i = close < 0 ? n : close + 2;
            } else if (source.startsWith("\"\"\"", i)) {
                int j = i + 3;   // a text block: escapes skipped, closed by the first unescaped triple quote
                while (j < n && !source.startsWith("\"\"\"", j)) j += source.charAt(j) == '\\' ? 2 : 1;
                out.append("\"\"");
                i = Math.min(n, j + 3);
            } else if (ch == '"' || ch == '\'') {
                int j = i + 1;
                while (j < n && source.charAt(j) != ch) j += source.charAt(j) == '\\' ? 2 : 1;
                out.append(ch).append(ch);
                i = j + 1;
            } else {
                out.append(ch);
                i++;
            }
        }
        return out.toString();
    }
}
