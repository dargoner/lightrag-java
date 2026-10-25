package io.github.lightrag.storage;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

public final class SqlIdentifiers {

    private SqlIdentifiers() {
    }

    /**
     * Mirrors the server-side truncation PostgreSQL applies to identifiers longer than 63 bytes, so
     * that catalog lookups use the name that was actually stored.
     */
    public static String truncate(String value, int maxLength) {
        if (value.length() <= maxLength) {
            return value;
        }
        return value.substring(0, maxLength);
    }

    /**
     * Shortens an over-long identifier while keeping it deterministic and collision resistant.
     * Used where the server rejects the name instead of truncating it (MySQL) and for derived names
     * such as indexes whose truncation would collide on the shared prefix.
     */
    public static String shorten(String desired, int maxLength) {
        if (desired.length() <= maxLength) {
            return desired;
        }
        String hash = shortHash(desired);
        return desired.substring(0, maxLength - hash.length() - 1) + "_" + hash;
    }

    static String shortHash(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash, 0, 4);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 digest is not available", exception);
        }
    }
}
