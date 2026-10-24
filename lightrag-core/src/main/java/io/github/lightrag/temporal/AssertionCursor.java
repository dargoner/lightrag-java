package io.github.lightrag.temporal;

import java.util.List;

public record AssertionCursor(String value) {
    public AssertionCursor {
        value = value == null ? null : value.strip();
    }

    public static AssertionCursor start() {
        return new AssertionCursor(null);
    }
}
