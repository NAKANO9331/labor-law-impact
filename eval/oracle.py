#!/usr/bin/env python3
"""照標準答案作答的模型替身。標準答案必須能通過整個系統（含 Java 查核）並拿到滿分，題目才算可解。

啟動後把 LLM_BASE_URL 指過來，再跑 law_eval.py agent --split all --trials 1。只能逐題進行，不能同時跑兩份測評。
"""
import json
import re
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent.parent / "agent" / "tests"))
import mock_llm  # noqa: E402

CURRENT = Path(__file__).parent / "results" / ".current.json"
plain = mock_llm.answer


def answer(schema, text):
    if schema not in ("Triage", "Draft", "NewRule"):
        return plain(schema, text)
    case = json.loads(CURRENT.read_text("utf-8"))
    gap = case["missing"] if isinstance(case["missing"], dict) else {"changes": [], "ref": ""}
    if schema == "Triage":
        seen = dict(re.findall(r'"no": "(C\d+)", "articleNo": "([0-9-]+)"', text))
        return {"verdicts": [{"changeNo": c, "relevantRuleNos": [n for n, m in case["must"].items() if article in m["changes"]], "missingRule": article in gap["changes"]} for c, article in seen.items()]}
    rule = re.search(r"現行工作規則第 (\S+) 條：(?:\\n)+(.*?)\"", text)
    if not rule:
        return {"issue": "MISSING", "quote": None, "basis": gap.get("basis"), "proposedText": gap["ref"], "note": "標準答案"}
    want = case["must"].get(rule.group(1))
    if not want:
        return {"issue": "NO_IMPACT", "quote": None, "proposedText": None, "note": "不受影響"}
    if want.get("basis"):  # 天數都對，只少了新增的保障
        return {"issue": "INCOMPLETE", "quote": None, "basis": want["basis"], "proposedText": want["ref"], "note": "少了新增的保障"}
    return {"issue": "BELOW_STANDARD", "quote": re.split(r"\\+n", rule.group(2))[0][:12], "proposedText": want["ref"], "note": "低於新標準"}


mock_llm.answer = answer
if __name__ == "__main__":
    mock_llm.Server(("127.0.0.1", int(sys.argv[1]) if len(sys.argv) > 1 else 8099), mock_llm.Handler).serve_forever()
