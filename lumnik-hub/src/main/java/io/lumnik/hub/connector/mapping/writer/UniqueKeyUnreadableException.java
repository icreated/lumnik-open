package io.lumnik.hub.connector.mapping.writer;

import io.lumnik.hub.connector.exceptions.AuthoredRunFailure;
import io.lumnik.hub.connector.exceptions.ConfigValidationException;
import io.lumnik.hub.json.JsonNodes;

import java.util.Locale;

/**
 * An item whose {@code unique_key} its transform cannot read: the key is the row's identity, so the run fails — said by
 * the key's path, the table, the transform and the value's type, never the value, which is the source's data (#2683).
 * Authored: the run stores it as written, never the JDK's text beneath it (a ClassCastException names its classes). A
 * {@link ConfigValidationException}, as {@link HybridTargetRefusedException}: a door that writes a hybrid target answers
 * it with a 400.
 */
public class UniqueKeyUnreadableException extends ConfigValidationException implements AuthoredRunFailure {

    UniqueKeyUnreadableException(HybridJsonbSpec spec, Object raw, RuntimeException cause) {
        super("unique_key '" + spec.uniqueKeyPath() + "' of " + spec.table() + ": "
            + spec.uniqueKeyTransform().orElseThrow().name().toLowerCase(Locale.ROOT)
            + " cannot read " + JsonNodes.typeOf(raw), cause);
    }
}
