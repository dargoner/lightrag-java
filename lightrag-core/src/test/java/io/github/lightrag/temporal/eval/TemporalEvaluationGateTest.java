package io.github.lightrag.temporal.eval;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Release gate for plan §12.2. The dataset lives in {@code evaluation/temporal/policy_dataset.json}
 * so the same corpus can be inspected and extended without touching test code.
 */
class TemporalEvaluationGateTest {

    @Test
    void twelveGateMetricsPassOnThePolicyDataset() {
        var report = TemporalEvaluationHarness.run(datasetPath());

        assertThat(report.metrics()).hasSize(12);
        assertThat(report.metrics())
            .filteredOn(metric -> !metric.pass())
            .as("failing temporal evaluation gates")
            .isEmpty();
        assertThat(report.passed()).isTrue();
        assertThat(report.temporalAnswerAccuracy()).isEqualTo(1.0d);
        assertThat(report.baselineTemporalAnswerAccuracy())
            .as("legacy temporal=none baseline must be strictly worse")
            .isLessThan(report.temporalAnswerAccuracy());

        report.metrics().forEach(metric -> System.out.printf(
            "%-40s value=%.4f threshold=%.4f pass=%s (%s)%n",
            metric.name(), metric.value(), metric.threshold(), metric.pass(), metric.detail()));
        assertThat(Files.exists(Path.of("build", "temporal-evaluation", "latest-report.json"))).isTrue();
    }

    @Test
    void everyQueryInTheDatasetIsExercised() {
        var report = TemporalEvaluationHarness.run(datasetPath());

        assertThat(report.queries()).extracting(TemporalEvaluationHarness.QueryOutcome::id)
            .contains(
                "q-annual-2023",
                "q-annual-2024",
                "q-annual-2025-resumed",
                "q-annual-2026",
                "q-suspended-2025",
                "q-before-effective-2026",
                "q-year-2025-range",
                "q-year-2026-range",
                "q-latest-2025-03",
                "q-latest-2025-06",
                "q-latest-2025-08",
                "q-latest-2025-11",
                "q-latest-2026-10",
                "q-latest-before-2023",
                "q-retro-current",
                "q-retro-historical",
                "q-retracted-now",
                "q-retracted-history",
                "q-strict-unknown",
                "q-assertion-only",
                "q-cardinality-2024",
                "q-cardinality-2026",
                "q-version-audit");
        assertThat(report.queries())
            .filteredOn(outcome -> !outcome.pass())
            .isEmpty();
    }

    private static Path datasetPath() {
        List<Path> candidates = List.of(
            Path.of("evaluation", "temporal", "policy_dataset.json"),
            Path.of("..", "evaluation", "temporal", "policy_dataset.json")
        );
        return candidates.stream()
            .filter(Files::exists)
            .findFirst()
            .orElseThrow(() -> new IllegalStateException(
                "temporal evaluation dataset not found; looked in " + candidates));
    }
}
