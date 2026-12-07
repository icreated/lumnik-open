package io.lumnik.hub.period;

import io.lumnik.common.security.ScopeGrants;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * A closed period (#2302): the attested state at a declared close, kept so that nothing applied or ingested after it
 * changes what it says. « Period » is the users' word; what is kept is the close snapshot. {@code replacedBy} is read
 * back (the close a correction names as replaced), never stored on this one; {@code subjects} is empty in a listing.
 */
public record CloseSnapshot(String name, String scope, Source source, List<Tier> tiers, String defaultTier,
                            List<Map<String, Object>> metrics, List<Map<String, Object>> freshness,
                            Instant closedAt, Long closedBy, String replaces, String replacedBy, int subjectCount,
                            List<Subject> subjects) {

    /** A close's name and a tier's: the database's check, so no record holds one it would refuse. */
    static final Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9_-]{0,62}");

    /** What the tiers watch: an Entity's view ({@code entity}) or a metric ({@code metric}), by name. */
    public record Source(String kind, String name) {
        public Source {
            if (!"entity".equals(kind) && !"metric".equals(kind))
                throw new IllegalArgumentException("a period's source is an entity or a metric");
            if (name == null || name.isBlank()) throw new IllegalArgumentException("a period's source names its " + kind);
        }
    }

    /**
     * One tier: its name, the Process whose condition defines it, and that Process's revision at the close — null when a
     * stored close does not hold it, never a plausible 0.
     */
    public record Tier(String name, String process, Long processRevision) {
        public Tier {
            requireName(name, "a tier");
            if (process == null || process.isBlank()) throw new IllegalArgumentException("tier " + name + " names no process");
        }
    }

    /**
     * One subject at the close: its keys, its resolved tier (null when unresolved), its membership per tier
     * ({@code INSIDE}, {@code OUTSIDE}, {@code UNKNOWN}) and each figure shown, as a decision cites it.
     */
    public record Subject(Map<String, Object> subject, String tier, Map<String, String> membership,
                          List<Map<String, Object>> values) {
        public Subject {
            if (subject == null || membership == null || values == null)
                throw new IllegalArgumentException("a subject holds its keys, its membership and its values");
        }
    }

    public CloseSnapshot {
        requireName(name, "a period");
        requireName(defaultTier, "the default tier");
        if (scope == null || !scope.equals(scope.strip()) || ScopeGrants.nameProblem(scope).isPresent())
            throw new IllegalArgumentException("a period's scope is a scope tag, never blank nor padded");
        if (source == null || closedAt == null) throw new IllegalArgumentException("a period has a source and a cut");
        if (tiers == null || tiers.isEmpty()) throw new IllegalArgumentException("a period has at least one tier");
        tiers = List.copyOf(tiers);
        metrics = metrics == null ? List.of() : List.copyOf(metrics);
        freshness = freshness == null ? List.of() : List.copyOf(freshness);
        subjects = subjects == null ? List.of() : List.copyOf(subjects);
        if (replaces != null) requireName(replaces, "the period it replaces");
        // the microsecond PostgreSQL keeps: what is read back, and audited, is what the record says
        closedAt = closedAt.truncatedTo(ChronoUnit.MICROS);
    }

    /** This close with {@code subjects}: a stored close's header, then what it holds. */
    CloseSnapshot withSubjects(List<Subject> subjects) {
        return new CloseSnapshot(name, scope, source, tiers, defaultTier, metrics, freshness, closedAt, closedBy, replaces,
            replacedBy, subjectCount, subjects);
    }

    /** A name as the database checks it: lower-case letters, digits, {@code -} and {@code _}, at most 63, never padded. */
    static String requireName(String name, String what) {
        if (name == null || !NAME.matcher(name).matches())
            throw new IllegalArgumentException(what + "'s name is lower-case letters, digits, - and _ (at most 63)");
        return name;
    }
}
