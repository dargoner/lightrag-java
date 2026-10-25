package io.github.lightrag.temporal;

import java.util.Objects;

/**
 * Declared capability of a {@link RelationProjectionStore}. Consumers must use this descriptor
 * instead of assuming that a store implements the strongest contract: a level-C store is only safe
 * with a single writer, and its conditional rejection is explicitly best effort.
 *
 * @param backend short backend name used in diagnostics
 * @param level   A/B/C write capability
 * @param caveat  human-readable limitation, never {@code null}; empty means "no known caveat"
 */
public record ProjectionCapability(
    String backend,
    ProjectionCapabilityLevel level,
    String caveat
) {
    public ProjectionCapability {
        backend = Objects.requireNonNull(backend, "backend").strip();
        if (backend.isEmpty()) {
            throw new IllegalArgumentException("backend must not be blank");
        }
        level = Objects.requireNonNull(level, "level");
        caveat = caveat == null ? "" : caveat;
    }

    public static ProjectionCapability levelA(String backend, String caveat) {
        return new ProjectionCapability(backend, ProjectionCapabilityLevel.A, caveat);
    }

    public static ProjectionCapability levelB(String backend, String caveat) {
        return new ProjectionCapability(backend, ProjectionCapabilityLevel.B, caveat);
    }

    public static ProjectionCapability levelC(String backend, String caveat) {
        return new ProjectionCapability(backend, ProjectionCapabilityLevel.C, caveat);
    }

    public boolean conditionalWrite() {
        return level.conditionalWrite();
    }

    public boolean tombstone() {
        return level.tombstone();
    }

    public boolean requiresSingleWriter() {
        return level.requiresSingleWriter();
    }
}
