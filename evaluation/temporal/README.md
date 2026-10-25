# Temporal evaluation gates

Deterministic evaluation of the temporal knowledge path (plan §12). The dataset and harness are
checked in so a release candidate can be evaluated without an external model, database, or network.

## Dataset

`policy_dataset.json` is a stepwise housing-fund withdrawal corpus:

- 2023, 2024, 2025 and 2026 annual policies with publish/repeal events;
- a 2025 suspension and resume, with a 2025 supplement that repeats the 2025 rule;
- a policy published in 2025 but effective in 2026;
- a 2026 regional tie (two supplements effective the same day), plus a related national policy;
- a retroactive assertion correction (`asOf` vs `knownAsOf`), a retraction, and a version chain;
- an `ASSERTION_ONLY` statement whose source document was later repealed;
- an unknown-time fact and a document whose validity cannot be determined;
- a deliberate one-to-one cardinality conflict that ends when both licenses expire.

Documents and assertions are seeded directly into the in-memory temporal stores; no LLM extraction
runs, so the corpus measures query semantics and gates, not model quality.

## Twelve gates

| Metric | Gate | Evaluation |
|---|---|---|
| TemporalAnswerAccuracy | 1.0, and baseline + 0.25 | as-of, strict and retraction questions |
| StaleCitationRate | strict 0, default document-scoped 0, default assertion-scoped ≤ 0.5 | reported separately by scope; assertion-only citations of repealed sources are diagnostic, not stale |
| YearPolicyScopeAccuracy | 1.0 | annual windows intersect the year, suspension gap preserved |
| LatestPolicyAccuracy | 1.0 | latest in force within `documentScope`, ties preserved, empty state |
| InForceCitationAccuracy | 1.0 | document-scoped citations only |
| RetroactiveCorrectionAccuracy | 1.0 | corrected value at `asOf`, original at historical `knownAsOf` |
| VersionChainCorrectness | 1.0 | supersede link, predecessor status, shared `factId` |
| CardinalityConflictPrecision/Recall | 1.0 / 1.0 | per fact/rule, not per evidence row |
| TemporalAnnotationRate | required 1.0, document determinability ≥ 0.85 | required facts annotated; unknown documents counted separately |
| TimeUnknownLeakRate | 0.0 | strict as-of queries |
| TemporalHallucinationRate | 0.0 | every returned interval must trace to a dataset assertion |
| ProjectionRecoveryCorrectness | 1.0 | rebuild, lease takeover, stale upsert, tombstone, rebuild after delete |

The legacy baseline runs the same factual questions with `TemporalQuerySpec.none()`; it must be
strictly worse than the temporal path, so a regression cannot hide behind a passing absolute score.

## Run

```bash
./gradlew :lightrag-core:test --tests 'io.github.lightrag.temporal.eval.*'
```

The human-readable report is written to `lightrag-core/build/temporal-evaluation/latest-report.json`.
The JSON contains per-query outcomes and the failing/passing gate detail; it is generated output and
not checked in.
