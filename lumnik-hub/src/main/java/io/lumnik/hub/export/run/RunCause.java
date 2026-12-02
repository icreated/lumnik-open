package io.lumnik.hub.export.run;

import java.time.Instant;

/**
 * Why an export run exists (spec 2026-11-30 §15.3): one case per trigger, each with only what that trigger carries,
 * so a cron slot or, later, an entry's document is never a nullable field kept "non-null iff" by hand. Who asked
 * stays on the request beside it: a retry of a cron slot is asked by a person. The {@code trigger} column and its
 * {@code CHECK} stay as they are; this is the Java side.
 */
public sealed interface RunCause {

    /** The ledger's {@code trigger} value for this cause. */
    ExportTrigger trigger();

    /** Asked by hand. */
    record Manual() implements RunCause {
        @Override
        public ExportTrigger trigger() {
            return ExportTrigger.MANUAL;
        }
    }

    /** A due cron slot. */
    record Scheduled(Instant occurrence) implements RunCause {
        public Scheduled {
            if (occurrence == null) throw new IllegalArgumentException("a scheduled run needs its occurrence");
        }

        @Override
        public ExportTrigger trigger() {
            return ExportTrigger.SCHEDULE;
        }
    }

    /**
     * A document entered a Workflow entry (#2233): the fact's event, the document's key as the ERP wrote it, its
     * {@code entry_seq}, and when the entry was observed, which the artifact name's {@code ${date}} resolves against.
     */
    record Entered(long eventId, String docKey, long entrySeq, Instant observedAt) implements RunCause {
        public Entered {
            if (docKey == null || observedAt == null)
                throw new IllegalArgumentException("an entry run needs its document and its observation");
        }

        @Override
        public ExportTrigger trigger() {
            return ExportTrigger.ENTRY;
        }
    }

    /**
     * A materialised metric's newest result (#2242): which result is read when the run reads it, never when it is
     * claimed, so the cause names the metric only.
     */
    record Published(String metric) implements RunCause {
        public Published {
            if (metric == null) throw new IllegalArgumentException("a metric run needs its metric");
        }

        @Override
        public ExportTrigger trigger() {
            return ExportTrigger.METRIC;
        }
    }

    /**
     * The cause a ledger row's {@code trigger} and {@code occurrence} columns describe. Not an entry: an entry run is
     * rebuilt from its delivery, never from a row's two columns.
     */
    static RunCause of(ExportTrigger trigger, Instant occurrence) {
        return switch (trigger) {
            case MANUAL -> new Manual();
            case SCHEDULE -> new Scheduled(occurrence);
            case ENTRY -> throw new IllegalArgumentException("an entry run is rebuilt from its delivery");
            case METRIC -> throw new IllegalArgumentException("a metric run is rebuilt from its delivery");
        };
    }

    /** The cron slot, for the cause that has one; null otherwise. */
    static Instant occurrenceOf(RunCause cause) {
        return switch (cause) {
            case Scheduled s -> s.occurrence();
            case Manual m -> null;
            case Entered e -> null;
            case Published p -> null;
        };
    }
}
