package io.lumnik.hub.secret;

import io.lumnik.common.sql.Jdbc;

/**
 * A stored secret that the hub's key does not read (#2884): the hub was started with another key than the one it was stored
 * with, a new {@code .env} most often. Refused as {@link SecretNotServedException} is, by every reader that takes that one
 * for the run's or the export's final answer: no retry reads it.
 */
public class SecretUnreadableException extends SecretNotServedException {

    /** pgcrypto's SQLSTATE for a value its key does not decrypt ({@code Wrong key or corrupt data}). */
    private static final String SQLSTATE = "39000";

    private SecretUnreadableException(String message) {
        super(message);
    }

    /** Whether a read failed because the key does not decrypt the value. */
    public static boolean causedBy(Throwable failure) {
        return SQLSTATE.equals(Jdbc.sqlStateOf(failure));
    }

    /** A secret of {@code lm secret}, by its name. */
    static SecretUnreadableException named(String name) {
        return new SecretUnreadableException("secret " + name + " cannot be read with this hub's LUMNIK_SECRET_MASTER_KEY: put back "
            + "the key it was stored with, or set it again (lm secret set " + name + " -)");
    }

    /** A connector's password or a webhook's token, stored beside what uses it. */
    public static SecretUnreadableException credential() {
        return new SecretUnreadableException("a stored password or token cannot be read with this hub's LUMNIK_CRYPTO_SECRET_KEY: "
            + "put back the key it was stored with, or enter it again");
    }
}
