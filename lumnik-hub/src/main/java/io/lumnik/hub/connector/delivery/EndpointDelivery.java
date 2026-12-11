package io.lumnik.hub.connector.delivery;

import java.time.Instant;

/**
 * Where one endpoint's expected delivery stands (#2274), as {@code lm connector get} shows it: the state, the newest
 * file a run read to its end (#2281), the open streak — or, {@code UNCHECKED}, the first deadline passed that no
 * completed run has judged yet (#2359) — and the next deadline to judge: null while suspended or unchecked.
 */
public record EndpointDelivery(String endpoint, String state, String reason, Instant lastFile,
                               Instant nextDeadline, Instant streakSince) {}
