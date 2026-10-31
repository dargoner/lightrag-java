"""Re-score stored retrieval records with the de-duplicated nDCG/MRR relevance rule.

The runs recorded before the metric fix carry per-hit content, so ranking metrics can be
recomputed offline without calling the instance again. Answer records are copied as-is.

Usage:
    python rescore.py --run /path/to/run --cases /path/to/cases.frozen.json \
        --bootstrap /path/to/bootstrap.json --out /path/to/summary-rescored.json
"""
from __future__ import annotations

import argparse
import json
from pathlib import Path

from run_benchmark import Runner, summarize


def load(path):
    return json.loads(Path(path).read_text(encoding="utf-8"))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--run", required=True)
    parser.add_argument("--cases", required=True)
    parser.add_argument("--bootstrap", required=True)
    parser.add_argument("--validity", default=None)
    parser.add_argument("--top-k", type=int, default=10)
    parser.add_argument("--out", required=True)
    args = parser.parse_args()

    run_dir = Path(args.run)
    state = load(args.bootstrap)
    cases = {case["caseId"]: case for case in load(args.cases)}
    doc_map = {cid: item["id"] for cid, item in state["documents"].items()}
    validity = load(args.validity) if args.validity else {}
    config = {"topK": args.top_k}
    runner = Runner(None, config, doc_map, validity)

    records = []
    for line in (run_dir / "per-question.jsonl").read_text(encoding="utf-8").splitlines():
        record = json.loads(line)
        if record["mode"] != "retrieval" or record["status"] != "ok":
            records.append(record)
            continue
        rescored = runner.score_retrieval(
            cases[record["caseId"]],
            {"status": "ok", "hits": record["hits"],
             "temporalFilter": record.get("temporalFilter")})
        rescored["runIndex"] = record.get("runIndex", 0)
        rescored["latencyClass"] = record.get("latencyClass")
        rescored["latencyMs"] = record.get("latencyMs")
        records.append(rescored)

    summary = summarize(records)
    Path(args.out).write_text(json.dumps(summary, ensure_ascii=False, indent=2), encoding="utf-8")
    retrieval = summary["retrieval"]["overall"]
    print(json.dumps({k: retrieval[k] for k in
                      ("n", "docRecall10", "evidenceRecall10", "mrr10", "ndcg10")},
                     ensure_ascii=False))


if __name__ == "__main__":
    main()
