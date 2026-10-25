package io.github.lightrag.storage.arcadedb;

import io.github.lightrag.temporal.TemporalDiagnostics;
import io.github.lightrag.temporal.TemporalValidationException;

/**
 * Declares ArcadeDB's explicit position in the bitemporal backend matrix.
 *
 * <p>ArcadeDB is intentionally outside the first-release six-backend temporal scope. Rather than
 * pretending to support temporal edges or silently falling back to another store, every temporal
 * accessor on the ArcadeDB provider fails with {@link TemporalDiagnostics#TEMPORAL_UNSUPPORTED}.
 * Keeping the decision in one small helper makes the behaviour directly testable without a live
 * database.</p>
 */
public final class ArcadeTemporalSupport {

    /** Backend identifier used in diagnostics and capability reports. */
    public static final String BACKEND = "arcadedb";

    /** Diagnostic code surfaced by every temporal accessor. */
    public static final String STATUS = TemporalDiagnostics.TEMPORAL_UNSUPPORTED;

    private ArcadeTemporalSupport() {
    }

    /**
     * ArcadeDB does not implement the temporal SPI in this release.
     *
     * @return always {@code false}
     */
    public static boolean supportsTemporal() {
        return false;
    }

    /**
     * Builds the explicit unsupported failure for a temporal operation.
     *
     * @param operation logical name of the temporal accessor being requested
     * @return validation exception carrying {@code TEMPORAL_UNSUPPORTED}
     */
    public static TemporalValidationException unsupported(String operation) {
        return new TemporalValidationException(
            STATUS,
            operation + " is not supported by the ArcadeDB backend; use a temporal-capable graph backend"
        );
    }
}
