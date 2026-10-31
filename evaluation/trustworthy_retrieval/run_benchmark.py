"""Run the trustworthy-retrieval benchmark against the platform's own pipeline.

Two modes share one question set and one freeze manifest:

* ``retrieval`` calls ``POST /api/admin/knowledge/bases/{kbId}/query`` and scores
  document/chunk recall, MRR and nDCG against the adjudicated evidence set.
* ``answer`` drives the real agent over AG-UI and scores refusal, required-fact
  coverage and citation locatability/support from the persisted assistant message.

Every failure (HTTP error, timeout, business error, missing persistence) is written to
the JSONL with a failure class and stays in the metric denominator as zero credit.
Generated output contains corpus text, so write it outside the repository.

Example:
    python run_benchmark.py --mode retrieval --env env.json --secrets env-secrets.json \
        --bootstrap bootstrap.json --cases dataset/cases.frozen.json --split dev \
        --validity-windows validity-windows.json --out out/dev-retrieval
"""
from __future__ import annotations

import argparse
import hashlib
import json
import time
import uuid
from pathlib import Path

import requests

from dataset_validator import CATEGORY_GROUPS
from metrics import (
    contains_quote,
    doc_recall_at_k,
    mean,
    mrr_at_k,
    ndcg_at_k,
    normalize,
    percentile,
    refusal_scores,
)

# Expressions that mark "the corpus does not provide this". Kept at the epistemic level so any
# domain can use them; a normal answer only counts as refused when required facts are missing.
REFUSAL_MARKERS = (
    "无法回答", "无法确定", "不能确定", "无法判断", "无法提供", "无法给出",
    "未找到", "没有找到", "查不到", "检索不到", "未检索到",
    "未提及", "未规定", "未说明", "未给出", "未明确", "未包含", "未收录", "未载明", "未写明",
    "没有规定", "没有给出", "没有明确", "没有收录", "没有包含", "没有具体", "没有说明", "没有写明",
    "不涉及", "没有相关", "资料中没有", "语料未", "语料中未", "本文件未", "无法从",
    "资料不足", "证据不足", "不能替你", "无法编造", "没有数值", "未列明", "为准",
)
ANSWER_SUFFIX_AS_OF = "\n\n（请按截至 {as_of} 的有效规定回答；若该时点没有有效依据，请直接说明。）"


def sha256_text(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def load_json(path):
    return json.loads(Path(path).read_text(encoding="utf-8"))


class Client:
    def __init__(self, port: int, digest: str, timeout: int = 300):
        self.base = f"http://127.0.0.1:{port}"
        self.session = requests.Session()
        self.digest = digest
        self.timeout = timeout

    def login(self):
        response = self.session.post(self.base + "/api/admin/auth/login",
                                     json={"username": "admin", "password": self.digest}, timeout=30)
        payload = response.json()
        if payload.get("code") != 200:
            raise RuntimeError(f"login failed: {payload.get('message')}")
        token = payload["data"].get("token") or payload["data"].get("accessToken")
        self.session.headers["Authorization"] = "Bearer " + token

    def call(self, method: str, path: str, payload=None, timeout: int | None = None):
        response = self.session.request(method, self.base + path, json=payload,
                                        timeout=timeout or self.timeout)
        try:
            body = response.json()
        except ValueError:
            return response.status_code, {"body": response.text[:2000]}, response
        return response.status_code, body, response


class Runner:
    def __init__(self, client: Client, config: dict, doc_map: dict, validity: dict):
        self.client = client
        self.config = config
        self.doc_map = doc_map
        self.corpus_by_doc = {str(doc_id): corpus_id for corpus_id, doc_id in doc_map.items()}
        self.validity = validity
        self.chunk_cache: dict[str, dict] = {}

    # ---------- retrieval ----------

    def retrieve(self, case: dict) -> dict:
        payload = {"query": case["query"], "topK": self.config["topK"], "retrievalMode": "HYBRID"}
        if case.get("asOf"):
            payload["temporal"] = {"asOf": case["asOf"]}
        started = time.monotonic()
        try:
            status, body, _ = self.client.call(
                "POST", f"/api/admin/knowledge/bases/{self.config['kbId']}/query", payload)
        except requests.Timeout:
            return {"status": "timeout", "latencyMs": int((time.monotonic() - started) * 1000)}
        except requests.RequestException as exc:
            return {"status": "transport_error", "error": str(exc)[:300],
                    "latencyMs": int((time.monotonic() - started) * 1000)}
        latency = int((time.monotonic() - started) * 1000)
        if status >= 400 or body.get("code", 200) != 200:
            return {"status": "http_error" if status >= 400 else "business_error",
                    "httpStatus": status, "error": str(body.get("message", body))[:300],
                    "latencyMs": latency}
        data = body.get("data") or {}
        hits = data.get("hits") or []
        return {"status": "ok", "httpStatus": status, "latencyMs": latency, "hits": hits,
                "temporalFilter": data.get("temporalFilter"),
                "configSnapshotHash": data.get("configSnapshotHash")}

    # ---------- answer ----------

    def ask(self, case: dict) -> dict:
        prompt = case["query"]
        if case.get("asOf"):
            prompt += ANSWER_SUFFIX_AS_OF.format(as_of=case["asOf"])
        started = time.monotonic()
        try:
            status, session_body, _ = self.client.call(
                "POST", "/api/admin/agents/sessions",
                {"agentId": self.config["agentId"], "sessionName": f"bench {case['caseId']}"})
            if status >= 400 or session_body.get("code", 200) != 200:
                return {"status": "session_error", "httpStatus": status,
                        "error": str(session_body.get("message", session_body))[:300],
                        "latencyMs": int((time.monotonic() - started) * 1000)}
            session_id = session_body["data"]["id"]
            run_id = str(uuid.uuid4())
            body = {
                "threadId": f"bench-{run_id}", "runId": run_id,
                "messages": [{"id": str(uuid.uuid4()), "role": "user", "content": prompt}],
                "tools": [], "context": [],
                "forwardedProps": {"sessionId": session_id, "agentId": self.config["agentId"]},
            }
            response = self.client.session.post(
                self.client.base + f"/api/agui/run/{self.config['agentKey']}",
                json=body, timeout=self.config["answerTimeout"])
            response.encoding = "utf-8"
            events = []
            for line in response.text.splitlines():
                if line.startswith("data:"):
                    try:
                        events.append(json.loads(line[5:]))
                    except ValueError:
                        continue
            latency = int((time.monotonic() - started) * 1000)
            text = "".join(event.get("delta", "") for event in events
                           if event.get("type") == "TEXT_MESSAGE_CONTENT")
            metadata = [event.get("value", {}) for event in events
                        if event.get("type") == "CUSTOM" and event.get("name") == "runtime_metadata"]
            terminal = metadata[-1] if metadata else {}
            saved = (terminal.get("response") or {}).get("assistantMessage") or {}
            if not saved:
                _, messages_body, _ = self.client.call(
                    "GET", f"/api/admin/agents/sessions/{session_id}/messages")
                stored = messages_body.get("data") or []
                assistants = [item for item in stored if item.get("role") == "assistant"]
                saved = assistants[-1] if assistants else {}
            if not text:
                text = saved.get("content") or ""
            run_errors = [event for event in events if event.get("type") == "RUN_ERROR"]
            status_name = "ok"
            if response.status_code >= 400 or run_errors:
                status_name = "run_error"
            elif not text:
                status_name = "no_answer"
            elif not saved:
                status_name = "persistence_missing"
            return {
                "status": status_name, "httpStatus": response.status_code, "latencyMs": latency,
                "sessionId": session_id, "answer": text, "saved": saved,
                "events": [{"type": e.get("type"), "name": e.get("name")} for e in events
                           if e.get("type") in ("RUN_ERROR", "RUN_FINISHED", "TOOL_CALL_START")],
                "runErrors": [str(e)[:300] for e in run_errors],
                "persistence": terminal.get("persistence"),
            }
        except requests.Timeout:
            return {"status": "timeout", "latencyMs": int((time.monotonic() - started) * 1000)}
        except requests.RequestException as exc:
            return {"status": "transport_error", "error": str(exc)[:300],
                    "latencyMs": int((time.monotonic() - started) * 1000)}

    def chunk_exists(self, chunk_id: str) -> bool:
        if chunk_id in self.chunk_cache:
            return self.chunk_cache[chunk_id]
        try:
            status, body, _ = self.client.call(
                "GET", f"/api/admin/knowledge/chunks/{chunk_id}", timeout=30)
            data = body.get("data") or {}
            ok = status == 200 and body.get("code", 200) == 200 and bool(
                data.get("content") or data.get("chunkText"))
        except requests.RequestException:
            ok = False
        self.chunk_cache[chunk_id] = ok
        return ok

    # ---------- scoring ----------

    def score_retrieval(self, case: dict, result: dict) -> dict:
        record = {**base_record(case), "mode": "retrieval", **result}
        if result["status"] != "ok":
            record.update({"evidenceRecall": 0.0, "docRecall": 0.0, "mrr": 0.0, "ndcg": 0.0,
                           "hitCount": 0, "relevance": [], "rankingRelevance": []})
            return record
        required = case["acceptableSources"]
        required_docs = {source["corpusId"] for source in required}
        hits = result["hits"]
        relevance, doc_hits, matched = [], [], set()
        ranking_relevance = []
        for hit in hits:
            document_id = str(hit.get("documentId"))
            corpus_id = self.corpus_by_doc.get(document_id)
            content = hit.get("content") or ""
            quotes = [source for source in required
                      if contains_quote(content, source["quote"])
                      and corpus_id == source["corpusId"]]
            relevance.append(bool(quotes))
            ranking_relevance.append(any(quote_key(source) not in matched for source in quotes))
            matched.update(quote_key(source) for source in quotes)
            doc_hits.append(corpus_id)
        evidence_recall = len(matched) / len(required) if required else None
        expired, pending, expired_docs = [], [], []
        if case.get("asOf"):
            for document_id in {str(hit.get("documentId")) for hit in hits}:
                corpus_id = self.corpus_by_doc.get(document_id)
                window = self.validity.get(corpus_id) if corpus_id else None
                if not window:
                    continue
                if window.get("validTo") and case["asOf"] >= window["validTo"]:
                    expired.append(corpus_id)
                    expired_docs.append(document_id)
                elif window.get("validFrom") and case["asOf"] < window["validFrom"]:
                    pending.append(corpus_id)
        record.update({
            "hitCount": len(hits),
            "evidenceRecall": evidence_recall,
            "docRecall": doc_recall_at_k(doc_hits, required_docs, self.config["topK"]),
            "mrr": mrr_at_k(ranking_relevance, self.config["topK"]),
            "ndcg": ndcg_at_k(ranking_relevance, len(required), self.config["topK"]),
            "relevance": relevance,
            "rankingRelevance": ranking_relevance,
            "matchedSources": sorted(f"{cid}:{quote[:20]}" for cid, quote in matched),
            "requiredSourceCount": len(required),
            "expiredCitations": expired,
            "notYetEffectiveCitations": pending,
            "expectedEmpty": not case["answerable"],
            "emptyAsExpected": (not case["answerable"] and not hits),
            "temporalFilter": summarize_filter(result.get("temporalFilter")),
            "hits": [{"documentId": hit.get("documentId"), "chunkId": hit.get("chunkId"),
                      "corpusId": self.corpus_by_doc.get(str(hit.get("documentId"))),
                      "score": hit.get("score"), "relevant": relevance[index],
                      "content": hit.get("content")}
                     for index, hit in enumerate(hits)],
        })
        if not case["answerable"]:
            # No evidence set exists, so ranking metrics are N/A rather than zero.
            record.update({"evidenceRecall": None, "docRecall": None, "mrr": None, "ndcg": None})
        return record

    def score_answer(self, case: dict, result: dict) -> dict:
        record = {**base_record(case), "mode": "answer", **result}
        if result["status"] != "ok":
            record.update({"refused": False, "factsCovered": False, "citationCount": 0,
                           "citationLocatable": None, "citationSupported": None,
                           "referenceQuoteMatchedRate": None})
            return record
        answer = result["answer"] or ""
        saved = result["saved"] or {}
        references = saved.get("knowledgeReferences") or []
        required = case["acceptableSources"]
        facts = case["requiredFacts"]
        facts_covered = bool(facts) and all(normalize(fact) in normalize(answer) for fact in facts)
        marker = any(normalize(marker) in normalize(answer) for marker in REFUSAL_MARKERS)
        refused = marker and not facts_covered
        locatable_flags, supported_flags, bodies = [], [], []
        for reference in references:
            chunk_id = str(reference.get("chunkId") or "")
            locatable_flags.append(bool(reference.get("documentId") and chunk_id
                                        and self.chunk_exists(chunk_id)))
            body = reference.get("content") or reference.get("excerpt") or ""
            bodies.append(body)
            supported_flags.append(bool(required) and any(
                contains_quote(body, source["quote"]) for source in required))
        # Support is measured at answer level: which required source quotes are covered by the
        # citation set. Per-reference matching is kept as a diagnostic because the platform
        # returns every retrieved chunk as a reference, not only the ones the model used.
        source_coverage = (sum(1 for source in required
                               if any(contains_quote(body, source["quote"]) for body in bodies))
                           / len(required)) if required else None
        temporal = find_temporal_filter(saved)
        record.update({
            "refused": refused,
            "refusalMarker": marker,
            "factsCovered": facts_covered,
            "missingFacts": [fact for fact in facts if normalize(fact) not in normalize(answer)],
            "citationCount": len(references),
            "citationLocatable": (sum(locatable_flags) / len(locatable_flags)) if locatable_flags else None,
            "citationSupported": source_coverage,
            "referenceQuoteMatchedRate": (sum(supported_flags) / len(supported_flags))
            if supported_flags else None,
            "references": [{"documentId": reference.get("documentId"),
                            "chunkId": reference.get("chunkId"),
                            "citationIndex": reference.get("citationIndex"),
                            "locatable": locatable_flags[index],
                            "supported": supported_flags[index],
                            "excerpt": (reference.get("excerpt") or "")[:300]}
                           for index, reference in enumerate(references)],
            "temporalFilter": temporal,
            "durationMs": saved.get("durationMs"),
            "persistenceSucceeded": (result.get("persistence") or {}).get("succeeded"),
            "sessionId": result.get("sessionId"),
        })
        return record


def quote_key(source):
    return source["corpusId"], normalize(source["quote"])


def base_record(case):
    return {
        "caseId": case["caseId"], "split": case["split"], "family": case["family"],
        "categories": case["categories"], "answerable": case["answerable"],
        "answerStance": case.get("answerStance"), "asOf": case.get("asOf"),
        "query": case["query"],
    }


def summarize_filter(value):
    if not isinstance(value, dict):
        return None
    keys = ("active", "temporalApplied", "queryType", "queryTime", "validDocumentCount",
            "confirmedCount", "unverifiedCount", "filteredByTime", "incomplete", "strategy",
            "prefilterApplied", "factScope", "factUnverified", "reasons")
    return {key: value.get(key) for key in keys if key in value}


def find_temporal_filter(saved):
    blob = json.dumps(saved.get("toolResults") or saved.get("runtimeEvents") or [],
                      ensure_ascii=False, default=str)
    marker = '"temporalFilter"'
    position = blob.find(marker)
    if position < 0:
        return None
    start = blob.rfind("{", 0, position)
    depth = 0
    for offset in range(start, len(blob)):
        if blob[offset] == "{":
            depth += 1
        elif blob[offset] == "}":
            depth -= 1
            if depth == 0:
                try:
                    return summarize_filter(json.loads(blob[start:offset + 1]).get("temporalFilter"))
                except ValueError:
                    return None
    return None


def category_of(case):
    groups = []
    for name, labels in CATEGORY_GROUPS.items():
        if set(case["categories"]) & labels:
            groups.append(name)
    return groups


def stratified(records, predicate):
    selected = [record for record in records if predicate(record)]
    return {
        "n": len(selected),
        "docRecall10": mean(r["docRecall"] for r in selected if r.get("docRecall") is not None),
        "evidenceRecall10": mean(r["evidenceRecall"] for r in selected if r.get("evidenceRecall") is not None),
        "mrr10": mean(r["mrr"] for r in selected if r.get("mrr") is not None),
        "ndcg10": mean(r["ndcg"] for r in selected if r.get("ndcg") is not None),
        "emptyAsExpected": sum(1 for r in selected if r.get("emptyAsExpected")),
        "failures": sum(1 for r in selected if r["status"] != "ok"),
    }


def summarize(records: list[dict]) -> dict:
    retrieval = [record for record in records if record["mode"] == "retrieval"]
    answers = [record for record in records if record["mode"] == "answer"]
    summary = {"count": len(records), "failures": {}, "retrieval": {}, "answer": {}}

    failures = {}
    for record in records:
        if record["status"] != "ok":
            failures[record["status"]] = failures.get(record["status"], 0) + 1
    summary["failures"] = failures

    if retrieval:
        answerable = lambda r: r["answerable"] and r["status"] == "ok"
        summary["retrieval"]["overall"] = stratified(retrieval, lambda r: r["status"] == "ok")
        summary["retrieval"]["answerable"] = stratified(retrieval, answerable)
        summary["retrieval"]["unanswerable"] = stratified(retrieval, lambda r: not r["answerable"])
        summary["retrieval"]["byCategory"] = {
            name: stratified(retrieval, lambda r, labels=labels: bool(set(r["categories"]) & labels))
            for name, labels in CATEGORY_GROUPS.items()
        }
        summary["retrieval"]["bySplit"] = {
            split: stratified(retrieval, lambda r, s=split: r["split"] == s)
            for split in sorted({r["split"] for r in retrieval})
        }
        as_of = [r for r in retrieval if r.get("asOf") and r["status"] == "ok"]
        summary["retrieval"]["temporal"] = {
            "n": len(as_of),
            "correct": sum(1 for r in as_of
                           if (r["answerable"] and (r.get("evidenceRecall") or 0) >= 1.0)
                           or (not r["answerable"] and r.get("hitCount") == 0)),
            "expiredCitationDocuments": sum(len(r.get("expiredCitations") or []) for r in as_of),
            "notYetEffectiveCitations": sum(len(r.get("notYetEffectiveCitations") or []) for r in as_of),
            "cases": [{"caseId": r["caseId"], "asOf": r["asOf"], "hitCount": r["hitCount"],
                       "evidenceRecall": r.get("evidenceRecall"),
                       "expiredCitations": r.get("expiredCitations"),
                       "notYetEffectiveCitations": r.get("notYetEffectiveCitations"),
                       "temporalFilter": r.get("temporalFilter")} for r in as_of],
        }
        latencies = [r["latencyMs"] for r in retrieval if r.get("latencyMs") is not None]
        summary["retrieval"]["latencyMs"] = {
            "n": len(latencies), "p50": percentile(latencies, 0.5), "p95": percentile(latencies, 0.95),
            "min": min(latencies) if latencies else None, "max": max(latencies) if latencies else None,
        }

    if answers:
        scored = [r for r in answers if r["status"] == "ok"]
        refusals = refusal_scores([r["refused"] for r in scored], [r["answerable"] for r in scored])
        citations = [r for r in scored if r["citationCount"]]
        locatable = [flag for r in citations for flag in
                     ([r["citationLocatable"]] if r["citationLocatable"] is not None else [])]
        supported = [flag for r in citations for flag in
                     ([r["citationSupported"]] if r["citationSupported"] is not None else [])]
        summary["answer"] = {
            "overall": {
                "n": len(answers), "scored": len(scored),
                "answeredWithAllFacts": sum(1 for r in scored if r["factsCovered"]),
                "factCoverage": mean(1.0 if r["factsCovered"] else 0.0 for r in scored
                                     if r["answerable"]),
            },
            "refusal": refusals,
            "citation": {
                "answersWithReferences": len(citations),
                "locatableRate": mean(locatable),
                "requiredSourceCoverage": mean(supported),
                "referenceQuoteMatchedRate": mean(
                    [r["referenceQuoteMatchedRate"] for r in citations
                     if r.get("referenceQuoteMatchedRate") is not None]),
            },
            "byCategory": {
                name: {
                    "n": len([r for r in scored if set(r["categories"]) & labels]),
                    "factCoverage": mean(1.0 if r["factsCovered"] else 0.0
                                         for r in scored if r["answerable"]
                                         and set(r["categories"]) & labels),
                    "refused": sum(1 for r in scored if r["refused"]),
                }
                for name, labels in CATEGORY_GROUPS.items()
            },
            "latencyMs": {
                "n": len(scored),
                "p50": percentile([r["latencyMs"] for r in scored], 0.5),
                "p95": percentile([r["latencyMs"] for r in scored], 0.95),
            },
        }
    return summary


def main(argv=None):
    parser = argparse.ArgumentParser()
    parser.add_argument("--mode", choices=("retrieval", "answer", "both"), default="retrieval")
    parser.add_argument("--env", required=True)
    parser.add_argument("--secrets", required=True)
    parser.add_argument("--bootstrap", required=True)
    parser.add_argument("--cases", required=True)
    parser.add_argument("--split", default="all", choices=("dev", "holdout", "all"))
    parser.add_argument("--case-ids", default=None, help="comma separated subset")
    parser.add_argument("--limit", type=int, default=None)
    parser.add_argument("--top-k", type=int, default=10)
    parser.add_argument("--repeat", type=int, default=1)
    parser.add_argument("--warmup", action="store_true", help="mark the first run as cold")
    parser.add_argument("--answer-timeout", type=int, default=300)
    parser.add_argument("--doc-map", default=None)
    parser.add_argument("--validity-windows", default=None)
    parser.add_argument("--out", required=True)
    args = parser.parse_args(argv)

    env = load_json(args.env)
    secrets = load_json(args.secrets)
    state = load_json(args.bootstrap)
    cases = load_json(args.cases)
    out = Path(args.out)
    out.mkdir(parents=True, exist_ok=True)

    doc_map = load_json(args.doc_map) if args.doc_map else {
        corpus_id: item["id"] for corpus_id, item in state["documents"].items()}
    validity = load_json(args.validity_windows) if args.validity_windows else {}

    if args.split != "all":
        cases = [case for case in cases if case["split"] == args.split]
    if args.case_ids:
        wanted = {item.strip() for item in args.case_ids.split(",") if item.strip()}
        cases = [case for case in cases if case["caseId"] in wanted]
    if args.limit:
        cases = cases[:args.limit]

    config = {
        "mode": args.mode, "kbId": state["kb_id"], "agentId": state["agent_id"],
        "agentKey": state["agent_key"], "topK": args.top_k,
        "answerTimeout": args.answer_timeout, "modelIds": env.get("model_ids"),
        "casesSha256": sha256_text(Path(args.cases).read_text(encoding="utf-8")),
        "docMap": doc_map, "validityWindows": validity,
        "answerSuffixAsOf": ANSWER_SUFFIX_AS_OF,
        "weights": {"retrievalMode": "HYBRID", "topK": args.top_k},
        "startedAt": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
    }
    (out / "config.json").write_text(json.dumps(config, ensure_ascii=False, indent=2), encoding="utf-8")

    client = Client(env["server_port"], secrets["admin_password_digest"])
    client.login()
    runner = Runner(client, config, doc_map, validity)

    records = []
    with (out / "per-question.jsonl").open("w", encoding="utf-8") as stream:
        for run_index in range(args.repeat):
            for case in cases:
                modes = ("retrieval", "answer") if args.mode == "both" else (args.mode,)
                for mode in modes:
                    result = runner.retrieve(case) if mode == "retrieval" else runner.ask(case)
                    record = (runner.score_retrieval(case, result) if mode == "retrieval"
                              else runner.score_answer(case, result))
                    record["runIndex"] = run_index
                    record["latencyClass"] = "cold" if (args.warmup and run_index == 0) else "hot"
                    records.append(record)
                    stream.write(json.dumps(record, ensure_ascii=False) + "\n")
                    stream.flush()
                    print(json.dumps({"caseId": case["caseId"], "mode": mode, "run": run_index,
                                      "status": record["status"],
                                      "latencyMs": record.get("latencyMs")},
                                     ensure_ascii=False), flush=True)

    summary = summarize(records)
    summary["latencyByClass"] = {
        label: {
            "n": len([r for r in records if r.get("latencyClass") == label]),
            "p50": percentile([r["latencyMs"] for r in records
                               if r.get("latencyClass") == label and r.get("latencyMs")], 0.5),
            "p95": percentile([r["latencyMs"] for r in records
                               if r.get("latencyClass") == label and r.get("latencyMs")], 0.95),
        }
        for label in sorted({r.get("latencyClass") for r in records if r.get("latencyClass")})
    }
    summary["config"] = {key: config[key] for key in ("mode", "kbId", "topK", "casesSha256", "modelIds")}
    summary["finishedAt"] = time.strftime("%Y-%m-%dT%H:%M:%S%z")
    (out / "summary.json").write_text(json.dumps(summary, ensure_ascii=False, indent=2), encoding="utf-8")
    with (out / "failures.jsonl").open("w", encoding="utf-8") as stream:
        for record in records:
            if record["status"] != "ok":
                stream.write(json.dumps({key: record.get(key) for key in
                                         ("caseId", "mode", "runIndex", "status", "httpStatus",
                                          "error", "latencyMs", "answer")}, ensure_ascii=False) + "\n")
    print(json.dumps({key: summary[key] for key in ("count", "failures")}, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
