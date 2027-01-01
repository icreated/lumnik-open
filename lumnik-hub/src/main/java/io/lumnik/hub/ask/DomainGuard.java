package io.lumnik.hub.ask;

import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.extraction.spi.ask.SqlLexer;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Refuses a generated query that filters a column on a literal NOT in that column's declared
 * value-domain ({@link SchemaCard.Column#allowedValues()}). This blocks the cardinal sin of enterprise
 * RAG: a query that returns 0 rows for the wrong reason, then phrased as a confident "there are none."
 *
 * <p><b>High-confidence + fail-open.</b> Only clean {@code col = 'lit'} / {@code col <> 'lit'} /
 * {@code col IN ('a','b')} comparisons are inspected (exact, case-sensitive match of the literal against
 * the domain). A column wrapped in a function/cast (e.g. {@code lower(col) = '...'}) is NOT flagged —
 * better to miss one than to block a legitimate query on a parsing glitch. String literals become
 * single tokens (with {@code ''} escapes handled), so a column name appearing inside another column's
 * literal can never trigger a spurious refusal. Quoted-identifier filters ({@code "col" = '...'}) ARE
 * inspected: this sentence used to say the opposite, justified by "the SchemaCard advertises bare
 * names", and that stopped being true the day the card began rendering every column quoted — the only
 * form a model can copy for a name carrying a dot or a space. The assumed miss would have become a
 * hole: the model quotes, and this guard would have stopped seeing the filters it exists to check.
 *
 * <p>A bare {@code col} cannot be resolved to a specific table without parsing FROM/JOIN/aliases, so a
 * column NAME is only enforced when it has ONE consistent domain across the tables the query reads. A name with
 * divergent domains across tables (or declared in one table and undeclared in another) is ambiguous and
 * never enforced — again, fail-open over over-blocking.
 */
@ApplicationScoped
public class DomainGuard {

    /**
     * A filter literal that is not a declared value of the column. {@code label}: the column is a metric's class, whose
     * domain is its labels, declared in the metric's across (#2204) — not an entity's declared values.
     */
    public record Violation(String column, String value, List<String> allowed, boolean label) {
        public String message() {
            return message(null);
        }

        public String message(String lang) {
            return label ? AskSentences.outOfDomainLabel(lang, column, value, allowed)
                : AskSentences.outOfDomainValue(lang, column, value, allowed);
        }
    }

    /**
     * Resolve which column names carry an enforceable domain, then check every literal filter against
     * it. (S3776: a card fold and a filter scan living in one method.)
     */
    public Optional<Violation> check(String sql, SchemaCard card) {
        if (sql == null || card == null) return Optional.empty();
        List<SqlLexer.Token> tokens = SqlLexer.tokenize(sql);
        SchemaCard read = read(tokens, card);
        Map<String, Set<String>> domainByName = enforceableDomains(read);
        if (domainByName.isEmpty()) return Optional.empty();
        return firstOutOfDomainValue(unqualified(tokens, card), domainByName)
            .map(v -> new Violation(v.column(), v.value(), v.allowed(), isClassLabel(read, v.column())));
    }

    /**
     * #2883: the card's tables the query reads, whose values alone judge it: a source table of the scope often keeps the
     * column's name with no values declared. The whole card when the query names none of them as the card does.
     */
    private static SchemaCard read(List<SqlLexer.Token> tokens, SchemaCard card) {
        List<SchemaCard.Table> read = LeakGuard.tablesRead(tokens, card);
        return read.isEmpty() ? card : new SchemaCard(card.scope(), read);
    }

    /** The tokens without {@code c.} before a column when the query reads one table, {@code c}: every column is that table's. */
    private static List<SqlLexer.Token> unqualified(List<SqlLexer.Token> tokens, SchemaCard card) {
        List<SqlRelation> relations = SqlRelation.in(tokens).stream().filter(r -> r.on(card) != null).toList();
        if (relations.size() != 1) return tokens;
        List<SqlLexer.Token> out = new ArrayList<>();
        for (int i = 0; i < tokens.size(); i++) {
            boolean qualifier = i + 2 < tokens.size() && SqlFilters.isPunct(tokens.get(i + 1), ".")
                && tokens.get(i).kind() == SqlLexer.Kind.IDENT
                && SqlRelation.identifier(tokens.get(i)).equals(relations.getFirst().qualifier());
            if (qualifier) i++;
            else out.add(tokens.get(i));
        }
        return out;
    }

    /**
     * Is {@code name} a metric's class label (#2204)? Only when every table that gives it a domain lists it in its
     * across: an entity column that shares the name is the entity's, and keeps the entity's sentence. Asked once a
     * violation is found, never on the passing query.
     */
    private static boolean isClassLabel(SchemaCard card, String name) {
        boolean seen = false;
        for (SchemaCard.Table t : card.tables())
            for (SchemaCard.Column c : t.columns()) {
                if (!c.name().equals(name) || c.allowedValues() == null || c.allowedValues().isEmpty()) continue;
                if (!t.across().contains(name)) return false;
                seen = true;
            }
        return seen;
    }

    /**
     * Each column NAME resolved to its (consistent) domain across the tables of {@code card}. A name seen with two
     * different domains — or declared in one table and undeclared in another — is ambiguous for a bare
     * reference, so it is dropped and never enforced. Order preserved by insertion.
     */
    private static Map<String, Set<String>> enforceableDomains(SchemaCard card) {
        Map<String, Set<String>> domainByName = new LinkedHashMap<>();
        Set<String> ambiguous = new HashSet<>();
        for (SchemaCard.Table t : card.tables()) {
            for (SchemaCard.Column c : t.columns()) {
                if (ambiguous.contains(c.name())) continue;
                List<String> allowed = c.allowedValues();
                Set<String> dom = (allowed == null || allowed.isEmpty()) ? null : new LinkedHashSet<>(allowed);
                if (!domainByName.containsKey(c.name())) {
                    domainByName.put(c.name(), dom);
                } else if (!Objects.equals(domainByName.get(c.name()), dom)) {
                    ambiguous.add(c.name());
                    domainByName.remove(c.name());
                }
            }
        }
        domainByName.values().removeIf(Objects::isNull);
        return domainByName;
    }

    /**
     * Case-insensitive lookup that reports the DECLARED name (the old regex used {@code (?i)} and
     * reported the declared spelling).
     */
    private static Optional<Violation> firstOutOfDomainValue(List<SqlLexer.Token> tokens, Map<String, Set<String>> domainByName) {
        Map<String, String> declaredByLower = new HashMap<>();
        for (String name : domainByName.keySet()) declaredByLower.put(name.toLowerCase(Locale.ROOT), name);

        // A number column's domain holds against a number too (#1338): only DECLARED domain columns are read, so a
        // number compared to an aggregate alias never reaches this loop.
        for (SqlFilters.Filter f : Stream.concat(SqlFilters.columnLiteralFilters(tokens).stream(),
                SqlFilters.columnNumberFilters(tokens).stream()).toList()) {
            String declared = declaredByLower.get(f.column().toLowerCase(Locale.ROOT));
            if (declared == null) continue;                     // not a column with an enforceable domain
            Set<String> domain = domainByName.get(declared);
            List<String> allowed = new ArrayList<>(domain);
            for (String value : f.values()) {
                if (!domain.contains(value)) return Optional.of(new Violation(declared, value, allowed, false));
            }
        }
        return Optional.empty();
    }
}
