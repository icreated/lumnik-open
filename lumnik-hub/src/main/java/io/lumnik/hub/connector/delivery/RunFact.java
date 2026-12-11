package io.lumnik.hub.connector.delivery;

import io.lumnik.hub.connector.domain.ConnectorRunStatus;

import java.time.Instant;

/**
 * What one run of the endpoint says to the replay: whether it ended, its status, and the coverage it attests — the
 * newest {@code mtime} of the files it read to their end, null when it read nothing new.
 */
record RunFact(RunRef ref, Instant endedAt, String status, Instant coverage, long filesUnchanged) {

    boolean completed() {
        return ConnectorRunStatus.COMPLETED.sqlValue().equals(status);
    }

    /**
     * Whether it brings a file: a Completed run, or a Partial one that read its source to the end (#2351, #2374) — its
     * doubt is about the content, not about the file, which came.
     */
    boolean attests() {
        return coverage != null && ConnectorRunStatus.mayAttest(status);
    }
}
