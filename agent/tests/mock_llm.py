#!/usr/bin/env python3
"""模型替身：說三種協定，並依官方規則拒絕錯誤用法。供契約測試與壓測使用，不會產生費用。

  python3 mock_llm.py --port 8099 --median 2.0 --sigma 0.4 --error-rate 0.02

延遲取對數常態分布，模擬真實模型的長尾；錯誤一半是 429、一半是 500。
回答一律保守（看不出原因、不受影響），所以不能用它評估品質。GET /stats 可看呼叫次數與同時進行的最大數量。
"""
import argparse
import json
import math
import random
import re
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

CFG = {"median": 0.0, "sigma": 0.0, "error_rate": 0.0}
STATS = {"calls": 0, "errors": 0, "active": 0, "max_active": 0}
LOG: list[dict] = []  # 最近的請求，供契約測試檢查
LOCK = threading.Lock()


class Rejected(Exception):
    pass


def answer(schema: str, text: str) -> dict:
    if schema == "Probe":
        return {"answer": 42}
    if schema == "Diagnosis":
        ids = sorted(set(re.findall(r'"(F\d+)"', text)), key=lambda x: int(x[1:]))
        return {"items": [{"issueId": i, "causes": [{"type": "UNEXPLAINED", "evidenceRefs": []}], "hypothesis": None} for i in ids], "action": "MANUAL_REVIEW", "aliasSuggestions": []}
    if schema == "InvoiceFields":
        return {"invoiceNo": "PH00000001", "invoiceDate": "2026-12-01", "totalAmount": 945.0, "salesAmount": 900, "taxAmount": 45, "lines": []}
    if schema == "Triage":
        return {"verdicts": [{"changeNo": c, "relevantRuleNos": [], "missingRule": False} for c in dict.fromkeys(re.findall(r'"no": "(C\d+)"', text))]}
    if schema in ("Draft", "NewRule"):
        return {"issue": "NO_IMPACT", "quote": None, "proposedText": None, "note": "替身回覆"}
    raise Rejected(f"unknown schema {schema}")


def decide(tools: list[str], schema: str | None, text: str) -> tuple[str, str, dict]:
    """回傳（tool 或 text, 名稱, 內容）。"""
    if schema:
        return "text", schema, answer(schema, text)
    for t in tools:
        if t in ("Probe", "Diagnosis", "InvoiceFields", "Triage", "Draft", "NewRule"):
            return "tool", t, answer(t, text)
    if "get_stock" in tools:
        return "tool", "get_stock", {"sku": "PAPER-A4"}
    if "get_receipts" in tools and "已經查到的資料" not in text:
        return "tool", "get_receipts", {}
    return "text", "", {}


def chat(q: dict) -> dict:
    tools = [t["function"]["name"] for t in q.get("tools", [])]
    if tools and q["model"].startswith("gpt-6") and q.get("reasoning_effort") != "none":
        raise Rejected("Function tools with reasoning_effort are not supported for this model in /v1/chat/completions.")
    kind, name, out = decide(tools, (q.get("response_format") or {}).get("json_schema", {}).get("name"), json.dumps(q["messages"], ensure_ascii=False).replace('\\"', '"'))
    body = json.dumps(out, ensure_ascii=False) if name else "完成"
    msg = {"role": "assistant", "content": None, "tool_calls": [{"id": "c1", "type": "function", "function": {"name": name, "arguments": body}}]} if kind == "tool" else {"role": "assistant", "content": body}
    return {"id": "x", "object": "chat.completion", "created": 1, "model": q["model"], "choices": [{"index": 0, "logprobs": None, "finish_reason": "tool_calls" if kind == "tool" else "stop", "message": msg}],
            "usage": {"prompt_tokens": 2000, "completion_tokens": 200, "total_tokens": 2200}}


def responses(q: dict) -> dict:
    if (q.get("reasoning") or {}).get("effort", "medium") != "none" and ("temperature" in q or "top_p" in q):
        raise Rejected("temperature is not supported with reasoning")
    if q.get("store") is not False:
        raise Rejected("測試要求 store=false")
    fmt = (q.get("text") or {}).get("format") or {}
    kind, name, out = decide([t["name"] for t in q.get("tools", [])], fmt.get("name") if fmt.get("type") == "json_schema" else None, json.dumps(q["input"], ensure_ascii=False).replace('\\"', '"'))
    body = json.dumps(out, ensure_ascii=False) if name else "完成"
    item = {"type": "function_call", "id": "fc_1", "call_id": "c1", "name": name, "arguments": body, "status": "completed"} if kind == "tool" else \
        {"type": "message", "id": "msg_1", "role": "assistant", "status": "completed", "content": [{"type": "output_text", "text": body, "annotations": []}]}
    return {"id": "resp_1", "object": "response", "created_at": 1, "status": "completed", "model": q["model"], "output": [{"type": "reasoning", "id": "rs_1", "summary": []}, item],
            "parallel_tool_calls": True, "tool_choice": "auto", "tools": [], "error": None, "incomplete_details": None, "instructions": None, "metadata": {}, "temperature": None, "top_p": None,
            "usage": {"input_tokens": 2000, "output_tokens": 200, "total_tokens": 2200, "input_tokens_details": {"cached_tokens": 0}, "output_tokens_details": {"reasoning_tokens": 120}}}


def google(q: dict) -> dict:
    tools = [f["name"] for t in q.get("tools", []) for f in t.get("functionDeclarations", [])]
    g = q.get("generationConfig") or {}
    fmt = g.get("responseJsonSchema") or g.get("responseSchema") or {}
    schema = next((s for s, k in (("Diagnosis", "aliasSuggestions"), ("Triage", "verdicts"), ("Draft", "proposedText"), ("InvoiceFields", "buyerTaxId"), ("Probe", "answer")) if k in json.dumps(fmt)), None)
    kind, name, out = decide(tools, schema, json.dumps(q["contents"], ensure_ascii=False).replace('\\"', '"'))
    part = {"functionCall": {"name": name, "args": out}} if kind == "tool" else {"text": json.dumps(out, ensure_ascii=False) if name else "完成"}
    return {"candidates": [{"index": 0, "finishReason": "STOP", "content": {"role": "model", "parts": [part]}}], "usageMetadata": {"promptTokenCount": 2000, "candidatesTokenCount": 200, "totalTokenCount": 2200}, "modelVersion": "mock"}


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *_):
        pass

    def reply(self, status: int, body: dict) -> None:
        data = json.dumps(body, ensure_ascii=False).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        self.reply(200, STATS)

    def do_POST(self):
        q = json.loads(self.rfile.read(int(self.headers.get("Content-Length", 0))))
        path = self.path.split("?")[0]
        with LOCK:
            STATS["calls"] += 1
            STATS["active"] += 1
            STATS["max_active"] = max(STATS["max_active"], STATS["active"])
            LOG.append({"path": path, "body": q})
            del LOG[:-200]
        try:
            if CFG["median"]:
                time.sleep(random.lognormvariate(math.log(CFG["median"]), CFG["sigma"]))
            if random.random() < CFG["error_rate"]:
                with LOCK:
                    STATS["errors"] += 1
                status = random.choice((429, 500))
                return self.reply(status, {"error": {"message": "mock", "type": "mock"}})
            fn = responses if path.endswith("/responses") else chat if path.endswith("/chat/completions") else google if "generateContent" in path else None
            self.reply(200, fn(q)) if fn else self.reply(404, {"error": {"message": path}})
        except Rejected as e:
            self.reply(400, {"error": {"message": str(e), "type": "invalid_request_error", "code": 400, "status": "INVALID_ARGUMENT"}})
        finally:
            with LOCK:
                STATS["active"] -= 1


class Server(ThreadingHTTPServer):
    daemon_threads = True
    request_queue_size = 512

    def handle_error(self, *_):  # 用戶端提早關閉連線，不影響測試
        pass


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--port", type=int, default=8099)
    p.add_argument("--median", type=float, default=2.0, help="延遲中位數（秒）")
    p.add_argument("--sigma", type=float, default=0.4, help="長尾程度")
    p.add_argument("--error-rate", type=float, default=0.0)
    a = p.parse_args()
    CFG.update(median=a.median, sigma=a.sigma, error_rate=a.error_rate)
    Server(("127.0.0.1", a.port), Handler).serve_forever()
