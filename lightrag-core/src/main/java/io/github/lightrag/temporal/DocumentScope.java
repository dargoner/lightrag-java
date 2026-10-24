package io.github.lightrag.temporal;

import java.util.Objects;
import java.util.Set;

/**
 * Explicit scope for "latest in force" selection. The server never guesses the topic scope.
 */
public record DocumentScope(
    String documentFamilyId,
    String topicKey,
    Set<String> provisionKeys
) {
    public DocumentScope {
        documentFamilyId = blankToNull(documentFamilyId);
        topicKey = blankToNull(topicKey);
        provisionKeys = provisionKeys == null ? Set.of() : Set.copyOf(provisionKeys);
    }

    public boolean isEmpty() {
        return documentFamilyId == null && topicKey == null && provisionKeys.isEmpty();
    }

    public boolean matches(DocumentValidity validity) {
        Objects.requireNonNull(validity, "validity");
        if (documentFamilyId != null && !documentFamilyId.equals(validity.documentFamilyId())) {
            return false;
        }
        if (topicKey != null && !topicKey.equals(validity.topicKey())) {
            return false;
        }
        return true;
    }

    public static DocumentScope family(String documentFamilyId) {
        return new DocumentScope(documentFamilyId, null, Set.of());
    }

    public static DocumentScope topic(String topicKey) {
        return new DocumentScope(null, topicKey, Set.of());
    }

    private static String blankToNull(String value) {
        if (value == null) {
            return null;
        }
        String stripped = value.strip();
        return stripped.isEmpty() ? null : stripped;
    }
}
