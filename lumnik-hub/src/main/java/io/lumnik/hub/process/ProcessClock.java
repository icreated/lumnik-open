package io.lumnik.hub.process;

import jakarta.enterprise.context.ApplicationScoped;

import java.time.Instant;

/**
 * The instant a row Process judges a line reading the clock at ({@code observed_at<now-12h}, #2409): the hub's own,
 * taken once a batch's subjects are held and their rows read. A bean, so a test moves time without waiting for it.
 */
@ApplicationScoped
public class ProcessClock {

    public Instant now() {
        return Instant.now();
    }
}
