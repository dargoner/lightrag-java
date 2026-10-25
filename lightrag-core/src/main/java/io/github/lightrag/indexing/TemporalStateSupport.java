package io.github.lightrag.indexing;

import io.github.lightrag.persistence.LegacyTemporalBackfill;
import io.github.lightrag.storage.SnapshotStore;
import io.github.lightrag.storage.StorageProvider;
import io.github.lightrag.temporal.TemporalDiagnostics;
import io.github.lightrag.temporal.TemporalSnapshot;
import io.github.lightrag.temporal.TemporalValidationException;

import java.util.Map;
import java.util.Objects;

/**
 * Bridges the provider temporal store with snapshot capture/import.
 *
 * <p>Capture is appended to a snapshot only for providers that persist assertions. Import treats a
 * missing temporal section as a legacy artifact and runs the v1 backfill. A temporal section is
 * never dropped silently: importing one into a provider without temporal storage fails loudly.</p>
 */
public final class TemporalStateSupport {

    private TemporalStateSupport() {
    }

    public static boolean supported(StorageProvider provider) {
        try {
            Objects.requireNonNull(provider, "provider").relationAssertionStore();
            return true;
        } catch (TemporalValidationException exception) {
            if (TemporalDiagnostics.TEMPORAL_UNSUPPORTED.equals(exception.code())) {
                return false;
            }
            throw exception;
        }
    }

    public static Map<String, TemporalSnapshot> capture(StorageProvider provider, String workspaceId) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        if (!supported(provider)) {
            return Map.of();
        }
        TemporalSnapshot state = provider.temporalStateStore().capture(workspaceId);
        return state.isEmpty() ? Map.of() : Map.of(workspaceId, state);
    }

    public static void restoreImported(
        StorageProvider provider,
        String workspaceId,
        SnapshotStore.Snapshot snapshot
    ) {
        Objects.requireNonNull(provider, "provider");
        Objects.requireNonNull(workspaceId, "workspaceId");
        var value = Objects.requireNonNull(snapshot, "snapshot");
        var states = value.temporalStates();
        if (!supported(provider)) {
            if (!states.isEmpty()) {
                throw new TemporalValidationException(
                    TemporalDiagnostics.TEMPORAL_UNSUPPORTED,
                    "content export carries temporal state but the provider does not persist assertions"
                );
            }
            return;
        }
        var store = provider.temporalStateStore();
        if (states.isEmpty()) {
            TemporalSnapshot backfill = LegacyTemporalBackfill.from(value, workspaceId);
            if (!backfill.isEmpty()) {
                store.restore(workspaceId, backfill);
            }
            return;
        }
        for (Map.Entry<String, TemporalSnapshot> entry : states.entrySet()) {
            if (!workspaceId.equals(entry.getKey())) {
                throw new TemporalValidationException(
                    TemporalDiagnostics.CORRECTION_SCOPE_MISMATCH,
                    "content export temporal state belongs to workspace " + entry.getKey()
                        + " but the import target is " + workspaceId
                );
            }
            store.restore(entry.getKey(), entry.getValue());
        }
    }
}
