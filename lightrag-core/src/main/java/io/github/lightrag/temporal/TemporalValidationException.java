package io.github.lightrag.temporal;

import java.util.Objects;

/**
 * Diagnostic raised when temporal input violates a hard contract.
 */
public class TemporalValidationException extends IllegalArgumentException {

    private final String code;

    public TemporalValidationException(String code, String message) {
        super(Objects.requireNonNull(code, "code") + ": " + Objects.requireNonNull(message, "message"));
        this.code = code;
    }

    public String code() {
        return code;
    }
}
