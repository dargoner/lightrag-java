package io.github.lightrag.temporal.assertion;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.lightrag.temporal.ReplacementStatus;
import io.github.lightrag.temporal.SourceReplacement;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class InMemorySourceReplacementStoreTest {

    private static final Instant T0 = Instant.parse("2024-01-01T00:00:00Z");
    private static final Instant T1 = Instant.parse("2024-02-01T00:00:00Z");

    private final InMemorySourceReplacementStore store = new InMemorySourceReplacementStore();

    @Test
    void deleteTerminalBeforeRemovesOnlyExpiredTerminalRows() {
        store.register(replacement("op-1"));
        store.markApplied("ws", "op-1", T0);
        store.register(replacement("op-2"));
        store.markFailed("ws", "op-2", T0, "failed");
        store.register(replacement("op-3"));

        assertThat(store.deleteTerminalBefore("ws", T1)).isEqualTo(2L);
        assertThat(store.find("ws", "op-1")).isEmpty();
        assertThat(store.find("ws", "op-2")).isEmpty();
        assertThat(store.find("ws", "op-3"))
                .isPresent()
                .hasValueSatisfying(
                        r -> assertThat(r.status()).isEqualTo(ReplacementStatus.REGISTERED));
    }

    @Test
    void deleteTerminalBeforeLeavesRowsAtCutoff() {
        store.register(replacement("op-1"));
        store.markApplied("ws", "op-1", T1);

        assertThat(store.deleteTerminalBefore("ws", T1)).isZero();
        assertThat(store.find("ws", "op-1")).isPresent();
    }

    @Test
    void deleteTerminalBeforeIsWorkspaceScoped() {
        store.register(replacement("op-1"));
        store.markApplied("ws", "op-1", T0);

        assertThat(store.deleteTerminalBefore("other-ws", T1)).isZero();
        assertThat(store.find("ws", "op-1")).isPresent();
    }

    @Test
    void reopenFailedForRetryPreservesOriginalChunkSet() {
        store.register(replacement("op-1"));
        store.markFailed("ws", "op-1", T0, "ingest failed");
        store.register(SourceReplacement.registered(
                "ws", "op-1", "doc-1", List.of("chunk-2"), "REPROCESS", "test", "task-1", T0));

        assertThat(store.find("ws", "op-1").orElseThrow().replacedChunkIds())
                .containsExactly("chunk-1");

        assertThat(store.reopenFailedForRetry("ws", "op-1", T1)).isTrue();
        var reopened = store.find("ws", "op-1").orElseThrow();
        assertThat(reopened.status()).isEqualTo(ReplacementStatus.REGISTERED);
        assertThat(reopened.replacedChunkIds()).containsExactly("chunk-1");
        assertThat(reopened.registeredAt()).isEqualTo(T0);
        assertThat(reopened.completedAt()).isNull();
        assertThat(reopened.failureReason()).isNull();

        store.markApplied("ws", "op-1", T1);
        assertThat(store.reopenFailedForRetry("ws", "op-1", T1)).isFalse();
        assertThat(store.find("ws", "op-1").orElseThrow().status())
                .isEqualTo(ReplacementStatus.APPLIED);
    }

    @Test
    void findByDocumentAndFindRegisteredCoverAllStatuses() {
        store.register(replacement("op-1"));
        store.register(replacement("op-2"));
        store.register(SourceReplacement.registered(
                "ws", "op-3", "doc-2", List.of("chunk-3"), "REPROCESS", "test", "task-1", T0));
        store.markApplied("ws", "op-1", T1);
        store.markFailed("ws", "op-2", T1, "failed");

        assertThat(store.findByDocument("ws", "doc-1"))
                .extracting(SourceReplacement::operationId)
                .containsExactly("op-1", "op-2");
        assertThat(store.findRegistered("ws"))
                .extracting(SourceReplacement::operationId)
                .containsExactly("op-3");

        store.reopenFailedForRetry("ws", "op-2", T1);
        assertThat(store.findRegistered("ws"))
                .extracting(SourceReplacement::operationId)
                .containsExactlyInAnyOrder("op-2", "op-3");
        assertThat(store.findByDocument("other-ws", "doc-1")).isEmpty();
    }

    @Test
    void deleteTerminalBeforeHonorsBatchLimit() {
        store.register(replacement("op-1"));
        store.markApplied("ws", "op-1", T0);
        store.register(replacement("op-2"));
        store.markFailed("ws", "op-2", T0, "failed");
        store.register(replacement("op-3"));
        store.markApplied("ws", "op-3", T0);

        assertThat(store.deleteTerminalBefore("ws", T1, 2)).isEqualTo(2L);
        assertThat(store.find("ws", "op-1")).isEmpty();
        assertThat(store.find("ws", "op-2")).isEmpty();
        assertThat(store.find("ws", "op-3")).isPresent();

        assertThat(store.deleteTerminalBefore("ws", T1, 2)).isEqualTo(1L);
        assertThat(store.find("ws", "op-3")).isEmpty();
    }

    @Test
    void deleteTerminalBeforeCanKeepFailedRecoveryRows() {
        store.register(replacement("op-1"));
        store.markApplied("ws", "op-1", T0);
        store.register(replacement("op-2"));
        store.markFailed("ws", "op-2", T0, "failed");

        assertThat(store.deleteTerminalBefore("ws", T1, 10, java.util.Set.of(ReplacementStatus.APPLIED)))
                .isEqualTo(1L);
        assertThat(store.find("ws", "op-1")).isEmpty();
        assertThat(store.find("ws", "op-2")).isPresent();

        assertThatThrownBy(
                        () -> store.deleteTerminalBefore(
                                "ws", T1, 10, java.util.Set.of(ReplacementStatus.REGISTERED)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void purgeTerminalBeforeSpansWorkspacesAndKeepsOpenRows() {
        store.register(replacement("op-1"));
        store.markApplied("ws", "op-1", T0);
        store.register(
                SourceReplacement.registered(
                        "other-ws", "op-2", "doc-2", List.of("chunk-2"), "REPROCESS", "test", "task-2", T0));
        store.markFailed("other-ws", "op-2", T0, "failed");
        store.register(replacement("op-open"));

        assertThat(store.purgeTerminalBefore(T1, 10)).isEqualTo(2L);
        assertThat(store.find("ws", "op-1")).isEmpty();
        assertThat(store.find("other-ws", "op-2")).isEmpty();
        assertThat(store.find("ws", "op-open"))
                .isPresent()
                .hasValueSatisfying(
                        r -> assertThat(r.status()).isEqualTo(ReplacementStatus.REGISTERED));
    }

    @Test
    void findRegisteredWorkspacesListsOnlyWorkspacesWithOpenRows() {
        store.register(replacement("op-1"));
        store.register(
                SourceReplacement.registered(
                        "converged", "op-2", "doc-2", List.of("chunk-2"), "REPROCESS", "test", "task-2", T0));
        store.markApplied("converged", "op-2", T0);

        assertThat(store.findRegisteredWorkspaces()).containsExactly("ws");
    }

    private static SourceReplacement replacement(String operationId) {
        return SourceReplacement.registered(
                "ws", operationId, "doc-1", List.of("chunk-1"), "REPROCESS", "test", "task-1", T0);
    }
}
