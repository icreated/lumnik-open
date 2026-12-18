package io.lumnik.hub.lux;

import io.lumnik.hub.connector.domain.ConnectorRunStatus;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** The trust floor (#2336): a stream's facts to its reasons, the reasons to one state. */
public final class TrustRules {

    private TrustRules() {
    }

    /**
     * The last run first when it did not end Completed, then the rows the stream lost when some wait in the dead
     * letters, then its rows read under a guessed encoding when some remain, then exactly one reason for the delivery;
     * a judged delivery is never hidden by a missing attestation, and a state this hub does not read is never healthy.
     */
    public static List<TrustReason> reasons(EndpointFacts f) {
        List<TrustReason> out = new ArrayList<>();
        String last = f.lastRunStatus();
        if (ConnectorRunStatus.FAILED.sqlValue().equals(last)) {
            out.add(lastRun(f, ReasonCodes.RUN_FAILED, TrustState.FAILED));
        } else if (ConnectorRunStatus.PARTIAL.sqlValue().equals(last)) {
            // #2432: it did not read everything, or is not sure it read it right; its detail says which
            out.add(lastRun(f, ReasonCodes.RUN_PARTIAL, TrustState.UNKNOWN));
        } else if (ConnectorRunStatus.CANCELLED.sqlValue().equals(last)) {
            // #2432: cancelled while it read, so stopped before the end (one that never ran is not a last run)
            out.add(lastRun(f, ReasonCodes.RUN_CANCELLED, TrustState.UNKNOWN));
        }
        // #2441: a lost row is missing from what was computed until it is replayed or discarded, whatever ran since
        if (f.rowsLost()) out.add(plain(f, ReasonCodes.CONTENT_ROWS_LOST, TrustState.UNKNOWN));
        // #2442: rows read under a guessed encoding may hold wrong letters until the source is read again whole
        if (f.encodingGuessed()) out.add(plain(f, ReasonCodes.CONTENT_ENCODING_UNPROVEN, TrustState.UNKNOWN));
        // #2470: a value the source carried is missing until the source is read again whole or a person accepts it
        if (f.cellsLost()) out.add(plain(f, ReasonCodes.CONTENT_CELLS_LOST, TrustState.UNKNOWN));
        out.add(switch (f.delivery()) {
            case MISSED -> judged(f, ReasonCodes.DELIVERY_MISSED, TrustState.LATE);
            case UNCHECKED -> judged(f, ReasonCodes.DELIVERY_UNCHECKED, TrustState.UNKNOWN);
            case SUSPENDED -> judged(f, ReasonCodes.DELIVERY_SUSPENDED, TrustState.UNWATCHED);
            case UNREADABLE -> plain(f, ReasonCodes.EVALUATION_ERROR, TrustState.UNKNOWN);
            case HEALTHY -> f.everAttested() ? judged(f, ReasonCodes.DELIVERY_HEALTHY, TrustState.ATTESTED)
                : plain(f, ReasonCodes.ATTESTATION_NONE, TrustState.UNKNOWN);
            case null -> f.everAttested() ? plain(f, ReasonCodes.EXPECTATION_NONE, TrustState.UNWATCHED)
                : plain(f, ReasonCodes.ATTESTATION_NONE, TrustState.UNKNOWN);
        });
        return out;
    }

    /** The worst reason; attested only when some stream stands beneath. */
    public static TrustState state(List<TrustReason> reasons, int streams) {
        TrustState worst = reasons.stream().map(TrustReason::state)
                .max(Comparator.comparingInt(TrustState::severity)).orElse(TrustState.UNKNOWN);
        return worst == TrustState.ATTESTED && streams == 0 ? TrustState.UNKNOWN : worst;
    }

    /** Whether trust confirms the business answer: a known one, on attested data. Never a third verdict (#2428). */
    public static boolean confirmed(BusinessState business, TrustState trust) {
        return business != BusinessState.UNKNOWN && trust == TrustState.ATTESTED;
    }

    /** A reason on the stream's last run, since it ended. */
    private static TrustReason lastRun(EndpointFacts f, String code, TrustState state) {
        return reason(f, code, state, f.lastRunEnded(), null, null);
    }

    private static TrustReason judged(EndpointFacts f, String code, TrustState state) {
        return reason(f, code, state, f.streakSince(), f.zone(), f.lastJudged());
    }

    /** A reason on the stream with no instant, no zone, no judgment. */
    private static TrustReason plain(EndpointFacts f, String code, TrustState state) {
        return reason(f, code, state, null, null, null);
    }

    private static TrustReason reason(EndpointFacts f, String code, TrustState state, Instant since,
            String zone, Instant judgedAt) {
        return new TrustReason(code, state, f.component(), f.writer(), since, zone, judgedAt, f.path());
    }
}
