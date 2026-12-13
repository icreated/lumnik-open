package io.lumnik.hub.lux;

/** The business side of a vital's answer (#2336): a state and the reason code behind it. */
public record BusinessVerdict(BusinessState state, String reason) {
}
