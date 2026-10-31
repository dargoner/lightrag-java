"""Collect model token usage and tool-call counts for answer-mode records.

Token accounting comes from the persisted assistant message (``promptTokens`` /
``completionTokens`` / ``totalTokens`` / ``usageSource``). Embedding tokens are not exposed by
the admin API, so they are reported as unavailable rather than estimated.
"""
import argparse
import json
from pathlib import Path
from statistics import mean

from run_benchmark import Client


def load(path):
    return json.loads(Path(path).read_text(encoding="utf-8"))


def main(argv=None):
    parser = argparse.ArgumentParser()
    parser.add_argument("--run", required=True, help="run directory with per-question.jsonl")
    parser.add_argument("--env", required=True)
    parser.add_argument("--secrets", required=True)
    parser.add_argument("--out", required=True)
    args = parser.parse_args(argv)

    env = load(args.env)
    secrets = load(args.secrets)
    client = Client(env["server_port"], secrets["admin_password_digest"])
    client.login()

    records = [json.loads(line) for line in
               (Path(args.run) / "per-question.jsonl").open(encoding="utf-8") if line.strip()]
    answers = [record for record in records if record["mode"] == "answer" and record["status"] == "ok"]
    cache, cases = {}, []
    for record in answers:
        session_id = record.get("sessionId")
        if not session_id:
            continue
        if session_id not in cache:
            messages = client.call("GET", f"/api/admin/agents/sessions/{session_id}/messages")
            assistant = [item for item in messages if item.get("role") == "assistant"]
            cache[session_id] = assistant[-1] if assistant else {}
        message = cache[session_id]
        tools = (message.get("toolResults") or {}).get("executedTools") or []
        cases.append({
            "caseId": record["caseId"], "sessionId": session_id,
            "promptTokens": message.get("promptTokens"),
            "completionTokens": message.get("completionTokens"),
            "totalTokens": message.get("totalTokens"),
            "usageSource": message.get("usageSource"),
            "modelDurationMs": message.get("durationMs"),
            "toolCalls": [{"tool": tool.get("toolKey"), "status": tool.get("status")} for tool in tools],
        })

    def total(key):
        values = [case[key] for case in cases if isinstance(case.get(key), (int, float))]
        return {"n": len(values), "sum": sum(values), "mean": mean(values) if values else None}

    result = {
        "cases": len(cases),
        "promptTokens": total("promptTokens"),
        "completionTokens": total("completionTokens"),
        "totalTokens": total("totalTokens"),
        "toolCalls": sum(len(case["toolCalls"]) for case in cases),
        "toolCallStatus": {
            status: sum(1 for case in cases for tool in case["toolCalls"] if tool["status"] == status)
            for status in {tool["status"] for case in cases for tool in case["toolCalls"]}},
        "embeddingTokens": "not exposed by the admin API",
        "perCase": cases,
    }
    Path(args.out).write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps({key: result[key] for key in
                      ("cases", "promptTokens", "completionTokens", "totalTokens", "toolCalls")},
                     ensure_ascii=False))


if __name__ == "__main__":
    main()
