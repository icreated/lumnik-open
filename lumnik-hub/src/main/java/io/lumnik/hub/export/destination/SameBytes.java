package io.lumnik.hub.export.destination;

import java.io.IOException;
import java.io.InputStream;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Whether what a stream holds is a file known by its size and its SHA-256 (#2843). */
public final class SameBytes {

    private SameBytes() {}

    /** Reads {@code in} no further than one byte past {@code size}; never closes it. */
    public static boolean holds(InputStream in, long size, String sha256Hex) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
        DigestInputStream read = new DigestInputStream(in, digest);
        byte[] buffer = new byte[8192];
        long total = 0;
        for (int n = read.read(buffer); n >= 0; n = read.read(buffer)) {
            total += n;
            if (total > size) return false;
        }
        return total == size && HexFormat.of().formatHex(digest.digest()).equals(sha256Hex);
    }
}
