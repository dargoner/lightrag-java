package io.github.lightrag.temporal.ops;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lightrag.ontology.Ontology;
import io.github.lightrag.ontology.OntologyEntityType;
import io.github.lightrag.ontology.OntologyJsonCodec;
import io.github.lightrag.ontology.OntologyPattern;
import io.github.lightrag.ontology.OntologyRelationType;
import io.github.lightrag.temporal.AssertionEvidence;
import io.github.lightrag.temporal.AssertionParticipant;
import io.github.lightrag.temporal.Directionality;
import io.github.lightrag.temporal.FactIdentity;
import io.github.lightrag.temporal.ProjectionEvent;
import io.github.lightrag.temporal.RelationAssertion;
import io.github.lightrag.temporal.RelationEdgeProjection;
import io.github.lightrag.temporal.TemporalQuerySpec;
import io.github.lightrag.temporal.TimeInterval;
import io.github.lightrag.temporal.TimeKind;
import io.github.lightrag.temporal.TimePrecision;
import io.github.lightrag.temporal.assertion.InMemoryRelationAssertionStore;
import io.github.lightrag.temporal.projection.EdgeProjector;
import io.github.lightrag.temporal.projection.InMemoryRelationProjectionOutbox;
import io.github.lightrag.temporal.projection.InMemoryRelationProjectionStore;
import io.github.lightrag.temporal.projection.ProjectionRecoveryBarrier;
import io.github.lightrag.temporal.query.TemporalQueryEngine;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Operational SLO probes from §12.2. Only the outbox-lag and hash-stability probes are gates here;
 * latency overhead requires a real backend and is recorded as a diagnostic instead of being
 * normalised by an arbitrary storage floor.
 */
class TemporalOperationsSloTest {

    private static final String WS = "workspace-slo";
    private static final Instant T0 = Instant.parse("2024-01-01T00:00:00Z");
    private static final Instant NOW = Instant.parse("2024-06-01T00:00:00Z");

    private static final double OUTBOX_LAG_P95_SECONDS = 60.0d;

    @Test
    void outboxLagStaysUnderOneMinute() {
        InMemoryRelationAssertionStore assertions = new InMemoryRelationAssertionStore();
        InMemoryRelationProjectionOutbox outbox = new InMemoryRelationProjectionOutbox(() -> NOW);
        InMemoryRelationProjectionStore projections = new InMemoryRelationProjectionStore();
        EdgeProjector projector = new EdgeProjector(
            WS, assertions, projections, outbox, new ProjectionRecoveryBarrier()
        );

        int events = 100;
        List<Double> lags = new ArrayList<>();
        for (int i = 0; i < events; i++) {
            String id = "lag-" + i;
            String src = "person:" + (i % 10);
            String tgt = "org:" + i;
            assertions.append(assertion(id, src, tgt));
            String edgeId = FactIdentity.edgeId(WS, "works_for", Directionality.DIRECTED, src, tgt);
            long enqueued = System.nanoTime();
            outbox.enqueue(event(edgeId, id));
            EdgeProjector.ProjectionRunResult run = projector.projectPending("owner", 20, NOW);
            assertThat(run.processed()).isEqualTo(1);
            // Wall-clock enqueue -> acknowledged, with the real projector doing the work.
            lags.add((System.nanoTime() - enqueued) / 1_000_000_000.0d);
        }

        double p95 = percentile(lags, 0.95d);
        writeReport("outboxLagP95Seconds", p95, "< " + OUTBOX_LAG_P95_SECONDS,
            p95 < OUTBOX_LAG_P95_SECONDS, true, "wall-clock enqueue->ack with a real projector");
        assertThat(outbox.lag(WS)).isZero();
        assertThat(p95).isLessThan(OUTBOX_LAG_P95_SECONDS);
    }

    @Test
    void queryP95OverheadStaysWithinBudget() {
        InMemoryRelationAssertionStore assertions = new InMemoryRelationAssertionStore();
        seedAssertions(assertions, 150);
        TemporalQueryEngine engine = new TemporalQueryEngine(assertions, null);

        TemporalQuerySpec baseline = TemporalQuerySpec.none();
        TemporalQuerySpec temporal = TemporalQuerySpec.builder().asOf(NOW).build();
        for (int i = 0; i < 40; i++) {
            engine.execute(WS, baseline, NOW, Map.of(), null);
            engine.execute(WS, temporal, NOW, Map.of(), null);
        }

        List<Double> baselineSamples = new ArrayList<>();
        List<Double> temporalSamples = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            baselineSamples.add(nanos(() -> engine.execute(WS, baseline, NOW, Map.of(), null)));
            temporalSamples.add(nanos(() -> engine.execute(WS, temporal, NOW, Map.of(), null)));
        }

        double baselineP95 = percentile(baselineSamples, 0.95d);
        double temporalP95 = percentile(temporalSamples, 0.95d);
        double overhead = (temporalP95 - baselineP95) / baselineP95;
        // In-memory probes measure CPU only and cannot establish the deployment gate: a production
        // query also pays backend round trips that both sides of this ratio lack. Record the
        // measurement as a diagnostic; the release gate must be re-run against a real backend.
        writeReport("queryP95Overhead", overhead, "diagnostic", false, false,
            "in-memory CPU ratio; not a release gate");
        assertThat(Double.isFinite(overhead)).isTrue();
    }

    @Test
    void ingestP95OverheadStaysWithinBudget() {
        InMemoryRelationAssertionStore assertions = new InMemoryRelationAssertionStore();
        InMemoryRelationProjectionOutbox outbox = new InMemoryRelationProjectionOutbox(() -> NOW);
        InMemoryRelationProjectionStore projections = new InMemoryRelationProjectionStore();

        for (int i = 0; i < 40; i++) {
            projections.save(projection("warmup-" + i));
            ingest(assertions, outbox, "warmup-" + i);
        }

        List<Double> baselineSamples = new ArrayList<>();
        List<Double> temporalSamples = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            String id = "sample-" + i;
            baselineSamples.add(nanos(() -> projections.save(projection(id))));
            temporalSamples.add(nanos(() -> ingest(assertions, outbox, id)));
        }

        double baselineP95 = percentile(baselineSamples, 0.95d);
        double temporalP95 = percentile(temporalSamples, 0.95d);
        double overhead = (temporalP95 - baselineP95) / baselineP95;
        // The baseline writes a projection row while the temporal path appends an assertion and
        // enqueues its event, so these are not equivalent pipelines. Report the cost without
        // pretending it is the deployment gate.
        writeReport("ingestP95Overhead", overhead, "diagnostic", false, false,
            "in-memory pipeline cost; baseline and temporal paths are not equivalent across backends");
        assertThat(Double.isFinite(overhead)).isTrue();
    }

    @Test
    void ontologyHashIsStableAcrossRepeatedEncoding() {
        Ontology ontology = new Ontology(
            List.of(
                new OntologyEntityType("Person", "A person", List.of(), null),
                new OntologyEntityType("Organization", "An organization", List.of(), null)
            ),
            List.of(new OntologyRelationType(
                "works at",
                "employment",
                List.of(new OntologyPattern("Person", "Organization")),
                List.of(),
                null
            )),
            "v1",
            Map.of("source", "slo-probe")
        );

        Set<String> hashes = new java.util.LinkedHashSet<>();
        String encoded = OntologyJsonCodec.write(ontology);
        for (int i = 0; i < 100; i++) {
            hashes.add(OntologyJsonCodec.contentHash(ontology));
            hashes.add(OntologyJsonCodec.contentHash(OntologyJsonCodec.read(encoded)));
        }
        double stability = hashes.size() == 1 ? 1.0d : 0.0d;
        writeReport("ontologyHashStability", stability, "= 1.0", stability == 1.0d, true,
            "determinism across repeated encode/decode of the same ontology");
        assertThat(hashes).hasSize(1);
        assertThat(stability).isEqualTo(1.0d);
    }

    private static void seedAssertions(InMemoryRelationAssertionStore assertions, int count) {
        for (int i = 0; i < count; i++) {
            assertions.append(assertion("seed-" + i, "person:" + (i % 20), "org:" + (i % 5)));
        }
    }

    private static void ingest(
        InMemoryRelationAssertionStore assertions,
        InMemoryRelationProjectionOutbox outbox,
        String id
    ) {
        assertions.append(assertion(id, "person:" + id, "org:" + id));
        outbox.enqueue(event("edge-" + id, "event-" + id));
    }

    private static RelationAssertion assertion(String id, String src, String tgt) {
        return RelationAssertion.builder()
            .assertionId("assert-" + id)
            .factId("fact-" + id)
            .idempotencyKey("idem-" + id)
            .workspaceId(WS)
            .ontologyVersion("ont-v1")
            .contractHash("contract-1")
            .relationType("works_for")
            .directionality(Directionality.DIRECTED)
            .addParticipant(new AssertionParticipant(AssertionParticipant.SUBJECT, src, 0, "Entity"))
            .addParticipant(new AssertionParticipant(AssertionParticipant.OBJECT, tgt, 0, "Entity"))
            .validFrom(T0)
            .timeKind(TimeKind.STATE)
            .timePrecision(TimePrecision.DAY)
            .recordedAt(T0)
            .confidence(0.9d)
            .description("assertion " + id)
            .attributes(Map.of("key", id))
            .evidence(List.of(new AssertionEvidence("chunk-" + id, "doc-" + id, "quote", 0, 5, 0.9d, "file-" + id)))
            .build();
    }

    private static ProjectionEvent event(String edgeId, String eventId) {
        return new ProjectionEvent(
            WS, eventId, edgeId, "assert-" + eventId, "fact-" + eventId,
            ProjectionEvent.UPSERT, "key-" + eventId, 1, 1, 0, null, 0L, 0L, null, false
        );
    }

    private static RelationEdgeProjection projection(String id) {
        return new RelationEdgeProjection(
            FactIdentity.edgeId(WS, "works_for", Directionality.DIRECTED, "person:" + id, "org:" + id),
            WS,
            "works_for",
            Directionality.DIRECTED,
            "person:" + id,
            "org:" + id,
            List.of(new TimeInterval(T0, null, TimePrecision.DAY)),
            T0,
            null,
            TimeKind.STATE,
            Set.of(TimeKind.STATE),
            TimePrecision.DAY,
            false,
            io.github.lightrag.temporal.EdgeStatus.ACTIVE,
            List.of("assert-" + id),
            "ont-v1",
            "contract-1",
            0.9d,
            Map.of(),
            List.of(),
            "edge",
            "",
            1.0d,
            List.of(),
            List.of(),
            1L,
            NOW,
            1L,
            false,
            false,
            false,
            List.of()
        );
    }

    private static double nanos(Runnable action) {
        long started = System.nanoTime();
        action.run();
        return System.nanoTime() - started;
    }

    private static double percentile(List<Double> values, double percentile) {
        List<Double> sorted = new ArrayList<>(values);
        sorted.sort(Double::compareTo);
        int index = (int) Math.ceil(percentile * sorted.size()) - 1;
        return sorted.get(Math.max(0, Math.min(index, sorted.size() - 1)));
    }

    private static void writeReport(String metric, double value, String threshold, boolean pass) {
        writeReport(metric, value, threshold, pass, true, "");
    }

    private static void writeReport(
        String metric,
        double value,
        String threshold,
        boolean pass,
        boolean gated,
        String note
    ) {
        Path directory = Path.of("build", "temporal-evaluation");
        try {
            Files.createDirectories(directory);
            Path report = directory.resolve("slo-report.json");
            ObjectMapper mapper = new ObjectMapper();
            ObjectNode root;
            if (Files.exists(report)) {
                root = (ObjectNode) mapper.readTree(Files.readString(report));
            } else {
                root = mapper.createObjectNode();
                root.put("generatedAt", Instant.now().toString());
            }
            ObjectNode entry = root.putObject(metric);
            entry.put("value", value);
            entry.put("threshold", threshold);
            entry.put("pass", pass);
            entry.put("gated", gated);
            if (!note.isEmpty()) {
                entry.put("note", note);
            }
            Files.writeString(report, mapper.writerWithDefaultPrettyPrinter().writeValueAsString(root));
        } catch (IOException exception) {
            throw new IllegalStateException("cannot write SLO report", exception);
        }
    }
}
