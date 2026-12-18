package io.lumnik.hub.lux;

import io.lumnik.hub.connector.delivery.DeliveryFact;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * What the hub knows of one stream, written by connector {@code writer}. {@code delivery} is where its expected
 * delivery stands, or null when no expectation is declared. {@code rowsLost}: a row of one of its runs waits in the
 * dead letters, neither replayed nor discarded (#2441). {@code encodingGuessed}: rows its runs read under a guessed
 * encoding are still in it, not read again whole under a declared one (#2442). {@code cellsLost}: values its runs
 * emptied are still missing, neither read again whole nor accepted missing by a person (#2470).
 */
public record EndpointFacts(String component, UUID writer, List<String> path, DeliveryFact.State delivery,
        Instant streakSince, String zone, Instant lastJudged, String lastRunStatus, Instant lastRunEnded,
        boolean everAttested, boolean rowsLost, boolean encodingGuessed, boolean cellsLost) {
}
