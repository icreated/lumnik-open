package io.lumnik.hub.ask;

import io.quarkus.test.junit.QuarkusTestProfile;

import java.util.Map;

/**
 * Turns off the global {@code @Analytic} test mock ({@code MockAnalyticChatPort}, always
 * {@code SELECT 1}) so the real model answers. Every real-model IT uses this one profile.
 *
 * <p>The readonly datasource, which the Ask's pool follows, is enlisted in JTA as in production
 * ({@link ReadonlyTransactionsProfile}'s override; %test disables it): the Ask locks the metric views it reads before
 * its first query (#2156), which needs the transaction production gives it, and refuses to answer without one.
 */
public class RealAnalyticModelProfile implements QuarkusTestProfile {
    @Override
    public Map<String, String> getConfigOverrides() {
        return Map.of("lumnik.judgeeval.mock-analytic", "false",
            "quarkus.datasource.\"readonly\".jdbc.transactions", "enabled");
    }
}
