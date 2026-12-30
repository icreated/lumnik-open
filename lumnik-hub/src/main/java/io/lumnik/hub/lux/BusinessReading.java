package io.lumnik.hub.lux;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonInclude.Include;
import io.lumnik.hub.lux.LuxAnswer.Reason;
import io.lumnik.hub.lux.LuxAnswer.RuleVerdict;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Lux's answer for the business user (#2695): {@link LuxAnswer}'s two verdicts, side by side, and what a person reads
 * beside them. Codes, never sentences: the words are the app's. No component, no path, no run, no revision and no
 * figure but the number of rows the sources accept leaving out: what a source is called is the integrator's, whoever asks.
 */
public record BusinessReading(List<Line> vitals) {

    /**
     * One vital. {@code title} is its metric's, null when it has none to read. {@code dataAsOf} is what its sources
     * attest, null when nothing does. {@code reason} says why the business state is what it is. {@code omitted} counts
     * the reasons {@link LuxAnswer} left out of {@code doubts}: a cut list is never told as a whole one.
     * {@code accepted} is no doubt (#2720): absent when no source accepts anything.
     */
    public record Line(String name, String title, String business, String reason, String trust, boolean confirmed,
                       Instant dataAsOf, @JsonInclude(Include.NON_NULL) String owner, List<Doubt> doubts, int omitted,
                       @JsonInclude(Include.NON_EMPTY) List<Accepted> accepted) {}

    /** One reason to doubt the data, and since when: two sources in the same case are one doubt. */
    public record Doubt(String code, @JsonInclude(Include.NON_NULL) Instant since,
                        @JsonInclude(Include.NON_NULL) String zone) {}

    /**
     * What the sources of the figure accept leaving out of it (#2720): how many rows in all, of no named source; or an
     * older export put back (#2840), which counts nothing.
     */
    public record Accepted(String code, @JsonInclude(Include.NON_NULL) Long count) {}

    /** {@code answer} as the app reads it, {@code titles} by vital name. */
    static BusinessReading of(LuxAnswer answer, Map<String, String> titles) {
        return new BusinessReading(answer.rules().stream().map(r -> line(r, titles)).toList());
    }

    private static Line line(RuleVerdict r, Map<String, String> titles) {
        String name = r.business().policy().name();
        return new Line(name, titles.get(name), r.business().state(), r.business().reason(), r.trust().state(),
            r.confirmed(), r.trust().attestedUntil(), r.business().policy().owner(),
            doubts(r.trust().reasons()), r.trust().omitted(), accepted(r.trust().accepted()));
    }

    /** One count per code, whatever the number of sources: they are not named, so not told apart either. */
    static List<Accepted> accepted(List<Reason> accepted) {
        Map<String, Long> rows = new LinkedHashMap<>();
        for (Reason r : accepted) {
            if (r.count() == null) rows.putIfAbsent(r.code(), null);
            else rows.merge(r.code(), r.count(), Long::sum);
        }
        return rows.entrySet().stream().map(e -> new Accepted(e.getKey(), e.getValue())).toList();
    }

    /** One doubt per code and instant. A source hidden from the caller has no zone: the one another source gives is kept. */
    private static List<Doubt> doubts(List<Reason> reasons) {
        Map<Doubt, Doubt> kept = new LinkedHashMap<>();
        for (Reason r : reasons) {
            kept.merge(new Doubt(r.code(), r.since(), null), new Doubt(r.code(), r.since(), r.zone()),
                (known, same) -> known.zone() == null ? same : known);
        }
        return List.copyOf(kept.values());
    }
}
