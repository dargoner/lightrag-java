package io.github.lightrag.temporal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Content proof for the exact source text an assertion was extracted from.
 *
 * <p>The digest is SHA-256 over the UTF-8 bytes of the raw chunk text, lowercase hex, without
 * trimming, newline folding or Unicode normalization: any rewrite of the source must change the
 * proof. It is evidence of content consistency, not a signature.
 */
public final class SourceTextProof {

    /** SDK-reserved assertion attribute; business attributes and model output must not set it. */
    public static final String RESERVED_ATTRIBUTE = "__lightrag_source_text_sha256";

    private SourceTextProof() {}

    /** Returns the lowercase 64-character hex digest, or {@code null} for a null text. */
    public static String sha256(String text) {
        if (text == null) {
            return null;
        }
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(bytes.length * 2);
            for (byte value : bytes) {
                hex.append(Character.forDigit((value >> 4) & 0xF, 16));
                hex.append(Character.forDigit(value & 0xF, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 is unavailable", failure);
        }
    }

    /** Removes only the SDK proof key before a business idempotency key is computed. */
    public static Map<String, Object> withoutReserved(Map<String, Object> attributes) {
        if (attributes == null || attributes.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> copy = new LinkedHashMap<>(attributes);
        copy.remove(RESERVED_ATTRIBUTE);
        return copy;
    }

    public static boolean isProof(String value) {
        return value != null && value.matches("[0-9a-f]{64}");
    }
}
