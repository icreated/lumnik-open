package io.lumnik.hub.connector.mapping.spec;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * The file of a drop folder the rows of a chunk come from (#2856).
 *
 * @param modified when it was modified
 * @param path     its path in the source
 * @param lot      the first run whose changes are still to judge: this one, or an earlier one of the endpoint that stopped before
 *                 the folder's end
 * @param redated  the files whose rows of the lot take another date, by path: one that grew while it was read is, whole, of the
 *                 date it has at its end
 */
public record SourceFile(Instant modified, String path, UUID lot, Map<String, Instant> redated) {}
