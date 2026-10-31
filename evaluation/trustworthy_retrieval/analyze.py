"""Post-run analysis that the per-run summary cannot express on its own.

The runner scores retrieval evidence against the acceptable-source set. For questions that
carry an ``asOf`` time point the right check is whether the *answer* states the temporal
stance (still valid / not yet effective / expired), not whether the expired document was
still retrieved. This script re-reads ``per-question.jsonl`` and reports:

* temporal answer accuracy (answerable -> required facts covered; unanswerable -> declined)
* refusal confusion and per-case answer table
* citation locatability / required-source coverage
* latency by class
"""
import argparse
import json
import math
from pathlib import Path

from metrics import mean, percentile, refusal_scores


def wilson(successes, total, z=1.96):
    """95% Wilson score interval for a binomial proportion."""
    if not total:
        return None
    p = successes / total
    denominator = 1 + z * z / total
    centre = (p + z * z / (2 * total)) / denominator
    margin = z * math.sqrt(p * (1 - p) / total + z * z / (4 * total * total)) / denominator
    return {"rate": p, "low": max(0.0, centre - margin), "high": min(1.0, centre + margin),
            "n": total, "successes": successes}


def load_records(paths):
    records = []
    for path in paths:
        with path.open(encoding="utf-8") as stream:
            records.extend(json.loads(line) for line in stream if line.strip())
    return records


def temporal_accuracy(answers):
    cases = [record for record in answers if record.get("asOf")]
    correct = sum(1 for record in cases
                  if (record["factsCovered"] if record["answerable"] else record["refused"]))
    return {
        "n": len(cases),
        "correct": correct,
        "accuracy": (correct / len(cases)) if cases else None,
        "cases": [{"caseId": record["caseId"], "asOf": record["asOf"],
                   "answerable": record["answerable"],
                   "factsCovered": record["factsCovered"], "refused": record["refused"],
                   "missingFacts": record.get("missingFacts"),
                   "temporalFilter": record.get("temporalFilter")} for record in cases],
    }


def main(argv=None):
    parser = argparse.ArgumentParser()
    parser.add_argument("--runs", required=True, help="comma separated run directories")
    parser.add_argument("--out", required=True)
    args = parser.parse_args(argv)

    records = load_records([Path(item) / "per-question.jsonl" for item in args.runs.split(",")])
    answers = [record for record in records if record["mode"] == "answer" and record["status"] == "ok"]
    retrievals = [record for record in records if record["mode"] == "retrieval" and record["status"] == "ok"]

    refusals = refusal_scores([record["refused"] for record in answers],
                              [record["answerable"] for record in answers])
    locatable = [record["citationLocatable"] for record in answers
                 if record.get("citationLocatable") is not None]
    coverage = [record["citationSupported"] for record in answers
                if record.get("citationSupported") is not None]

    by_class = {}
    for record in retrievals + answers:
        label = record.get("latencyClass") or "hot"
        by_class.setdefault(label, []).append(record["latencyMs"])

    temporal = temporal_accuracy(answers)
    answerable_answers = [record for record in answers if record["answerable"]]
    answerable_retrievals = [record for record in retrievals if record["answerable"]]
    unanswerable_answers = [record for record in answers if not record["answerable"]]
    intervals = {
        "evidenceRecallAt10Strict": wilson(
            sum(1 for record in answerable_retrievals
                if (record.get("evidenceRecall") or 0.0) >= 1.0),
            len(answerable_retrievals)),
        "docRecallAt10Strict": wilson(
            sum(1 for record in answerable_retrievals
                if (record.get("docRecall") or 0.0) >= 1.0),
            len(answerable_retrievals)),
        "factCoverageStrict": wilson(
            sum(1 for record in answerable_answers if record["factsCovered"]),
            len(answerable_answers)),
        "refusalRecall": wilson(
            sum(1 for record in unanswerable_answers if record["refused"]),
            len(unanswerable_answers)),
        "refusalPrecision": wilson(
            sum(1 for record in answerable_answers if not record["refused"]),
            len(answerable_answers)),
        "temporalAnswerStrict": wilson(temporal["correct"], temporal["n"]),
        "citationLocatable": wilson(sum(1 for flag in locatable if flag), len(locatable)),
        "requiredSourceCoverageStrict": wilson(
            sum(1 for value in coverage if value >= 1.0), len(coverage)),
    }
    result = {
        "count": len(records),
        "failures": sum(1 for record in records if record["status"] != "ok"),
        "temporalAnswer": temporal,
        "refusal": refusals,
        "citation": {
            "locatableRate": mean(locatable),
            "locatableDenominator": len(locatable),
            "requiredSourceCoverage": mean(coverage),
            "coverageDenominator": len(coverage),
        },
        "intervals": intervals,
        "latencyByClass": {
            label: {"n": len(values), "p50": percentile(values, 0.5), "p95": percentile(values, 0.95)}
            for label, values in sorted(by_class.items())},
        "answerTable": [{
            "caseId": record["caseId"], "split": record["split"],
            "categories": record["categories"], "asOf": record.get("asOf"),
            "answerable": record["answerable"], "factsCovered": record["factsCovered"],
            "missingFacts": record.get("missingFacts"), "refused": record["refused"],
            "citationCount": record.get("citationCount"),
            "requiredSourceCoverage": record.get("citationSupported"),
        } for record in answers],
    }
    Path(args.out).write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps({key: result[key] for key in ("count", "failures", "refusal", "citation")},
                     ensure_ascii=False))
    print(json.dumps({"temporalAnswer": {k: temporal[k] for k in ("n", "correct", "accuracy")}},
                     ensure_ascii=False))
    print(json.dumps({"intervals": intervals}, ensure_ascii=False))


if __name__ == "__main__":
    main()
