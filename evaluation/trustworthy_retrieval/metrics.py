"""Metric functions for the trustworthy-retrieval benchmark.

Binary relevance is decided by the caller; every function here is pure so the
denominators are explicit and testable. Failed / timed-out / empty cases are
counted by the runner as zero-credit entries (they must stay in the denominator).
"""
from __future__ import annotations

import math
from typing import Iterable, Sequence


def recall_at_k(relevance: Sequence[bool], total_relevant: int, k: int = 10) -> float:
    """Chunk-level recall@k.

    ``relevance`` is the per-rank relevance of retrieved items. ``total_relevant`` is
    the number of distinct relevant items in the gold evidence set; when it is 0 the
    caller must not use this metric (return 0.0 and report N/A separately).
    """
    if total_relevant <= 0:
        return 0.0
    hits = sum(1 for flag in relevance[:k] if flag)
    return min(hits / total_relevant, 1.0)


def doc_recall_at_k(retrieved_docs: Sequence[str], relevant_docs: Iterable[str], k: int = 10) -> float:
    relevant = set(relevant_docs)
    if not relevant:
        return 0.0
    got = {doc for doc in retrieved_docs[:k]}
    return len(got & relevant) / len(relevant)


def mrr_at_k(relevance: Sequence[bool], k: int = 10) -> float:
    for index, flag in enumerate(relevance[:k], start=1):
        if flag:
            return 1.0 / index
    return 0.0


def ndcg_at_k(relevance: Sequence[bool], total_relevant: int, k: int = 10) -> float:
    """Binary-gain nDCG@k with ideal ranking of min(total_relevant, k) relevant items.

    Gain is capped at ``total_relevant``: when parent and child chunks both carry the same
    gold quote the retriever earns one unit of gain for that evidence, not two.
    """
    if total_relevant <= 0:
        return 0.0
    dcg = 0.0
    counted = 0
    for index, flag in enumerate(relevance[:k], start=1):
        if flag and counted < total_relevant:
            dcg += 1.0 / math.log2(index + 1)
            counted += 1
    ideal = min(total_relevant, k)
    idcg = sum(1.0 / math.log2(index + 1) for index in range(1, ideal + 1))
    return dcg / idcg if idcg > 0 else 0.0


def mean(values: Iterable[float]) -> float | None:
    items = list(values)
    return sum(items) / len(items) if items else None


def percentile(values: Sequence[float], fraction: float) -> float | None:
    if not values:
        return None
    ordered = sorted(values)
    if len(ordered) == 1:
        return ordered[0]
    position = (len(ordered) - 1) * fraction
    lower = math.floor(position)
    upper = math.ceil(position)
    if lower == upper:
        return ordered[int(position)]
    return ordered[lower] + (ordered[upper] - ordered[lower]) * (position - lower)


def refusal_scores(refused_flags: Sequence[bool], answerable_flags: Sequence[bool]) -> dict:
    """Refusal precision/recall over the unanswerable subset plus the false-refusal count."""
    true_refusals = sum(1 for r, a in zip(refused_flags, answerable_flags) if r and not a)
    false_refusals = sum(1 for r, a in zip(refused_flags, answerable_flags) if r and a)
    all_refusals = true_refusals + false_refusals
    unanswerable = sum(1 for a in answerable_flags if not a)
    answerable = sum(1 for a in answerable_flags if a)
    return {
        "refusalPrecision": (true_refusals / all_refusals) if all_refusals else None,
        "refusalRecall": (true_refusals / unanswerable) if unanswerable else None,
        "falseRefusalCount": false_refusals,
        "answeredCount": answerable - false_refusals,
        "unanswerableCount": unanswerable,
    }


def normalize(text: str | None) -> str:
    if not text:
        return ""
    return "".join(str(text).split())


def contains_quote(content: str | None, quote: str | None) -> bool:
    """Whitespace-insensitive containment (documents use full-width punctuation)."""
    needle = normalize(quote)
    return bool(needle) and needle in normalize(content)
