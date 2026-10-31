"""Structural validator for the trustworthy-retrieval question set.

It answers one question: can this frozen file be used for scoring at all? That means
unique ids, a family-isolated dev/holdout split, the six plan categories at their
target size, quotes that actually occur in the parsed corpus, and self-consistent
temporal fields. It never judges whether an answer is *correct*; that is the job of
adjudication and the runner.

Usage:
    python dataset_validator.py --cases cases.json --corpus-dir corpus-raw \
        --out validation.json [--min-cases 60] [--min-per-category 8]
"""
from __future__ import annotations

import argparse
import json
import sys
from collections import Counter, defaultdict
from datetime import date
from pathlib import Path

from metrics import normalize

REQUIRED_FIELDS = (
    "caseId",
    "split",
    "family",
    "categories",
    "query",
    "requiredFacts",
    "acceptableSources",
    "docScope",
    "asOf",
    "knownAsOf",
    "timeZone",
    "answerable",
)

# The six coverage buckets from plan section 3.2. A case may carry several labels;
# it is counted once per bucket it lands in.
CATEGORY_GROUPS = {
    "single_span": {"single_span"},
    "cross_document": {"cross_document"},
    "temporal": {"temporal_point", "temporal_interval", "temporal_rule", "repeal"},
    "doc_vs_relation_time": {"doc_vs_relation_time"},
    "missing_time": {"missing_time"},
    "unanswerable": {"unanswerable"},
}
KNOWN_CATEGORIES = set().union(*CATEGORY_GROUPS.values())


def _parse_date(value, field, case_id, errors):
    if value in (None, ""):
        return None
    try:
        return date.fromisoformat(str(value))
    except ValueError:
        errors.append(f"{case_id}: {field} is not an ISO date: {value!r}")
        return None


def load_corpus_texts(corpus_dir: Path) -> dict[str, str]:
    texts = {}
    if not corpus_dir.exists():
        return texts
    for path in sorted(corpus_dir.glob("*.txt")):
        texts[path.stem] = path.read_text(encoding="utf-8")
    return texts


def validate(cases: list[dict], corpus_texts: dict[str, str], min_cases: int = 60,
             min_per_category: int = 8) -> dict:
    errors: list[str] = []
    warnings: list[str] = []
    gaps: list[str] = []

    if not isinstance(cases, list) or not cases:
        return {"ok": False, "errors": ["cases file is empty or not a list"],
                "warnings": [], "gaps": [], "stats": {}}

    if len(cases) < min_cases:
        errors.append(f"only {len(cases)} cases, plan requires at least {min_cases}")

    seen_ids = Counter()
    seen_queries = defaultdict(list)
    family_splits = defaultdict(set)
    split_counts = Counter()
    group_counts = {name: {"dev": 0, "holdout": 0} for name in CATEGORY_GROUPS}
    category_counts = Counter()
    exposures = Counter()

    for index, case in enumerate(cases):
        label = case.get("caseId") or f"#{index}"
        missing = [field for field in REQUIRED_FIELDS if field not in case]
        if missing:
            errors.append(f"{label}: missing fields {missing}")
            continue

        seen_ids[label] += 1
        split = case["split"]
        if split not in ("dev", "holdout"):
            errors.append(f"{label}: split must be dev/holdout, got {split!r}")
        split_counts[split] += 1
        family_splits[case["family"]].add(split)
        seen_queries[normalize(case["query"])].append(label)

        categories = case["categories"]
        if not isinstance(categories, list) or not categories:
            errors.append(f"{label}: categories must be a non-empty list")
            categories = []
        unknown = set(categories) - KNOWN_CATEGORIES
        if unknown:
            errors.append(f"{label}: unknown categories {sorted(unknown)}")
        category_counts.update(categories)
        for name, labels in CATEGORY_GROUPS.items():
            if set(categories) & labels:
                group_counts[name][split] += 1

        if not normalize(case["query"]):
            errors.append(f"{label}: empty query")

        if case["answerable"]:
            if not case.get("expectedAnswer"):
                errors.append(f"{label}: answerable case has no expectedAnswer")
            if not case.get("requiredFacts"):
                errors.append(f"{label}: answerable case has no requiredFacts")
        else:
            if not (case.get("unknownBasis") or case.get("conflict") or case.get("validityWindow")):
                errors.append(f"{label}: unanswerable case must record unknownBasis/conflict/validityWindow")

        doc_scope = set(case["docScope"])
        sources = case["acceptableSources"]
        if not isinstance(sources, list):
            errors.append(f"{label}: acceptableSources must be a list")
            sources = []
        for source in sources:
            corpus_id = source.get("corpusId")
            if corpus_id not in doc_scope:
                errors.append(f"{label}: source {corpus_id!r} outside docScope {sorted(doc_scope)}")
            quote = source.get("quote")
            if not normalize(quote):
                errors.append(f"{label}: source {corpus_id!r} has an empty quote")
                continue
            if corpus_texts:
                body = corpus_texts.get(corpus_id)
                if body is None:
                    errors.append(f"{label}: no parsed text for corpus {corpus_id!r}")
                elif normalize(quote) not in normalize(body):
                    errors.append(f"{label}: quote not found in parsed {corpus_id}: {quote[:40]!r}")

        window = case.get("validityWindow")
        if window:
            start = _parse_date(window.get("validFrom"), "validityWindow.validFrom", label, errors)
            end = _parse_date(window.get("validTo"), "validityWindow.validTo", label, errors)
            if start and end and end < start:
                errors.append(f"{label}: validityWindow validTo precedes validFrom")

        as_of = _parse_date(case["asOf"], "asOf", label, errors)
        del as_of
        _parse_date(case["knownAsOf"], "knownAsOf", label, errors)

        if case.get("exposure"):
            exposures[case["exposure"]] += 1

    for case_id, count in seen_ids.items():
        if count > 1:
            errors.append(f"duplicate caseId {case_id} x{count}")
    for query, ids in seen_queries.items():
        if len(ids) > 1:
            errors.append(f"duplicate query across {ids}")
    for family, splits in family_splits.items():
        if len(splits) > 1:
            errors.append(f"family {family} leaks across splits {sorted(splits)}")

    if split_counts["dev"] < 20:
        gaps.append(f"dev split has {split_counts['dev']} questions, plan target 20")
    if split_counts["holdout"] < 40:
        gaps.append(f"holdout split has {split_counts['holdout']} questions, plan target 40")

    for name, counts in group_counts.items():
        total = counts["dev"] + counts["holdout"]
        if total < min_per_category:
            errors.append(f"category group {name} has {total} independent questions, target {min_per_category}")

    stats = {
        "total": len(cases),
        "splits": dict(split_counts),
        "categoryGroups": {name: c["dev"] + c["holdout"] for name, c in group_counts.items()},
        "categoryLabels": dict(category_counts),
        "families": {family: sorted(splits) for family, splits in sorted(family_splits.items())},
        "exposure": dict(exposures),
        "corpusTexts": sorted(corpus_texts),
    }
    return {
        "ok": not errors,
        "errors": errors,
        "warnings": warnings,
        "gaps": gaps,
        "stats": stats,
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--cases", required=True)
    parser.add_argument("--corpus-dir", default=None)
    parser.add_argument("--out", default=None)
    parser.add_argument("--min-cases", type=int, default=60)
    parser.add_argument("--min-per-category", type=int, default=8)
    args = parser.parse_args(argv)

    cases = json.loads(Path(args.cases).read_text(encoding="utf-8"))
    corpus_texts = load_corpus_texts(Path(args.corpus_dir)) if args.corpus_dir else {}
    report = validate(cases, corpus_texts, args.min_cases, args.min_per_category)
    payload = json.dumps(report, ensure_ascii=False, indent=2)
    if args.out:
        Path(args.out).write_text(payload, encoding="utf-8")
    print(payload)
    return 0 if report["ok"] else 1


if __name__ == "__main__":
    sys.stdout.reconfigure(encoding="utf-8")
    raise SystemExit(main())
