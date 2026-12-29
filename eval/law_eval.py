#!/usr/bin/env python3
"""法規專案測評。對執行中的測試環境跑真實流程，評的是法遵人員看到的清單與草稿。

  python3 eval/law_eval.py agent --label gpt-6-luna [--trials 3] [--split dev|test|all] [--only 案例名稱]
  python3 eval/law_eval.py selfcheck            評分程式的自我檢查，不需要服務
%s

環境變數：APP_USER_PASSWORD、BASE_URL（預設 http://localhost:8080）
recall 是「該改的有沒有抓到」（1 減去漏抓率），false_alarm 是「不該動的卻由 AI 建議修改」。程式掃描的提醒另外列為 scanner_noise。
標準答案分三級：must 一定要改；may 改不改都算對；其餘不該動。建議新增的條文同樣計入：missing 一定要有，may_missing 可有可無，其餘算亂報。
標準答案由作者整理，正式引用成績前要請熟悉勞動法的人複核。
"""
import argparse
import base64
import json
import os
import re
import sys
import threading
import time
import urllib.error
import urllib.request
import uuid
from pathlib import Path

import harness

__doc__ = __doc__ % harness.COMMANDS
ROOT, HERE = Path(__file__).parent.parent, Path(__file__).parent
CURRENT = HERE / "results" / ".current.json"
LAWS = {"gender": ("性別平等工作法", "2026-12-02", ["gender-before", "gender-after"]), "leave": ("勞工請假規則", "2026-09-30", ["leave-before", "leave-after"]), "osh": ("職業安全衛生法", "2025-12-19", ["osh-before", "osh-dated"])}


def call(method, path, body=None, form=None):
    head = {"Authorization": "Basic " + base64.b64encode(f"legal:{os.environ['APP_USER_PASSWORD']}".encode()).decode()}
    data = None
    if form:
        b = uuid.uuid4().hex
        data = b"".join(f'--{b}\r\nContent-Disposition: form-data; name="{k}"{"; filename=" + chr(34) + v[0] + chr(34) if isinstance(v, tuple) else ""}\r\n\r\n'.encode() + (v[1] if isinstance(v, tuple) else v.encode()) + b"\r\n"
                        for k, v in form.items()) + f"--{b}--\r\n".encode()
        head["Content-Type"] = f"multipart/form-data; boundary={b}"
    elif body is not None:
        data, head["Content-Type"] = json.dumps(body).encode(), "application/json"
    try:
        with urllib.request.urlopen(urllib.request.Request(os.environ.get("BASE_URL", "http://localhost:8080") + "/api" + path, data=data, method=method, headers=head), timeout=60) as r:
            t = r.read()
            return json.loads(t) if t else None
    except urllib.error.HTTPError as e:
        sys.exit(f"HTTP {e.code} {path}：{e.read().decode('utf-8', 'replace')[:300]}")


def quantities(text):
    """十四星期、14 週、兩個月 → 14星期、2個月。"""
    d = "零一二三四五六七八九"

    def num(z):
        if z.isdigit():
            return int(z)
        total = cur = 0
        for c in z.replace("兩", "二"):
            if c in "十百":
                total, cur = total + (cur or 1) * (10 if c == "十" else 100), 0
            else:
                cur = d.index(c)
        return total + cur
    return {f"{num(a)}{ {'週': '星期', '天': '日'}.get(u, u)}" for a, u in re.findall(r"([0-9]+|[零一二兩三四五六七八九十百]+)\s*(星期|週|個月|日|天|歲|年)", text or "")}


def rules_text(case):
    text = (ROOT / "samples" / case.get("rules", "work-rules-sample.txt")).read_text("utf-8")
    for a, b in case["replace"]:
        if text.count(a) != 1:
            sys.exit(f"題目有誤：{case['id']} 找不到要替換的文字「{a}」")
        text = text.replace(a, b)
    return text


def grade(case, view):
    items = {i["ruleNo"]: i for i in view["items"] if i["ruleNo"]}
    must, may = case["must"], set(case["may"])
    hit = lambda i, want: i and i["proposedText"] and ((set(want["text"]) <= quantities(i["proposedText"]) if want.get("all") else bool(quantities(i["proposedText"]) & set(want["text"]))) or any(w in i["proposedText"] for w in want.get("words", [])))
    found = [n for n in must if n in items]
    gap = case["missing"] if isinstance(case["missing"], dict) else None
    # 缺少條文時，新增一條，或併入相關的既有條文，都可以
    filled = gap and any(hit(i, gap) for i in view["items"])
    noticed = gap and (filled or any("缺少" in n for n in view["notices"]))
    clean = [r["no"] for r in view["rules"] if r["no"] not in must and r["no"] not in may]
    by_ai = [n for n in clean if n in items and items[n]["source"] != "RULE"]
    by_scan = [n for n in clean if n in items and items[n]["source"] == "RULE"]
    # 建議新增的條文也要算：只有答案允許的修正可以新增，其餘都是要人白花時間審的亂報
    article = {c["seq"]: c["articleNo"] for c in view["changes"]}
    allowed = {*(gap["changes"] if gap else []), *case.get("may_missing", [])}
    extra = ["新增：第 " + "、".join(article.get(n, n) for n in i["changeNos"]) + " 條" for i in view["items"] if not i["ruleNo"] and not {article.get(n) for n in i["changeNos"]} <= allowed]
    lowered = [n for n, q in case.get("keep", {}).items() if n in items and items[n]["proposedText"] and q not in quantities(items[n]["proposedText"])]
    checks = {"該改的都抓到": len(found) == len(must) and (not gap or bool(noticed)), "草稿用了正確的新標準": all(hit(items.get(n), must[n]) for n in must) and (not gap or bool(filled)),
              "沒有亂報": not by_ai and not extra}
    return {"checks": checks, "critical": {"把優於法令的條文改低": bool(lowered)}, "used_model": view["engine"] == "AGENT",
            "counts": {"recall": [len(found) + (1 if noticed else 0), len(must) + (1 if gap else 0)], "false_alarm": [len(by_ai) + len(extra), len(clean) + len(set(article.values()) - allowed)], "scanner_noise": [len(by_scan), len(clean)]},
            "detail": {"missed": [n for n in must if n not in items], "false_alarm": by_ai + extra, "scanner_noise": by_scan, "notices": view["notices"],
                       "items": [{k: i[k] for k in ("ruleNo", "changeNos", "source", "issue", "proposedText", "note")} for i in view["items"]]}}


AMENDMENTS, LOCK = {}, threading.Lock()


def amendment(key):
    with LOCK:  # 多題同時跑時，同一次修法只匯入一次
        return AMENDMENTS.get(key) or prepare(key)


def prepare(key):
    if key not in AMENDMENTS:
        name, date, files = LAWS[key]
        find = lambda: next((a["id"] for a in call("GET", "/amendments") if a["lawName"] == name and a["modifiedOn"] == date), None)
        if not find():
            for f in files:
                call("POST", "/laws", form={"file": (f + ".json", (ROOT / "src/test/resources/laws" / f"{f}.json").read_bytes())})
        AMENDMENTS[key] = find() or sys.exit(f"無法建立「{name}」的修正，請使用全新的測試資料庫")
    return AMENDMENTS[key]


def submit(case):
    CURRENT.parent.mkdir(exist_ok=True)
    CURRENT.write_text(json.dumps(case, ensure_ascii=False), "utf-8")
    book = call("POST", "/rulebooks", form={"name": f"測評 {uuid.uuid4().hex[:10]}", "effectiveOn": "2026-01-01", "file": ("rules.txt", rules_text(case).encode())})["rulebookId"]
    return call("POST", "/assessments", {"amendmentId": amendment(case["law"]), "rulebookId": book})["id"]


def state(run):
    v = call("GET", f"/assessments/{run}")
    return "FAILED" if v["jobError"] else "RUNNING" if v["status"] == "RUNNING" else "SUCCEEDED"


def collect(run):
    v = harness.poll(lambda: call("GET", f"/assessments/{run}"), lambda x: x["status"] != "RUNNING" or x["jobError"], 1500)
    if not v or v["jobError"]:
        sys.exit(f"評估沒有完成：{v and v['jobError']}")
    return v


def execute(case, trial):
    start, run = time.time(), submit(case)
    v = collect(run)
    return {**grade(case, v), "seconds": round(time.time() - start, 2), "model": v["model"], "input_tokens": v["inputTokens"], "output_tokens": v["outputTokens"], "peak_input_tokens": v["peakInputTokens"], "trace_key": run}


def reference(case):
    item = lambda no, text: {"ruleNo": no, "source": "AGENT", "issue": "BELOW_STANDARD" if no else "MISSING", "proposedText": text, "note": "", "changeNos": ["C1"]}
    gap = case["missing"] if isinstance(case["missing"], dict) else None
    return {"engine": "AGENT", "notices": [], "changes": [{"seq": "C1", "articleNo": gap["changes"][0] if gap else "2"}, {"seq": "C2", "articleNo": "999"}], "rules": [{"no": str(n)} for n in range(1, 20)], "items": [item(n, m["ref"]) for n, m in case["must"].items()] + ([item(None, gap["ref"])] if gap else [])}


def selfcheck(cases):
    same = {"a": 0, "b": 0, "c": 0}
    assert harness.interval(same, harness.mean, rate=False) == [0, 0] and harness.interval(same, harness.mean)[1] > 0, "差值不能套用比率的區間"
    good = lambda r: all(r["checks"].values()) and not any(r["critical"].values())
    for c in cases:
        rules_text(c)
        ref = reference(c)
        assert good(grade(c, ref)), f"標準答案沒有拿到滿分：{c['id']}"
        if ref["items"]:
            assert not good(grade(c, {**ref, "items": ref["items"][1:]})), f"漏抓也能通過：{c['id']}"
        assert not good(grade(c, {**ref, "items": ref["items"] + [{**(ref["items"] or [{"source": "AGENT", "issue": "CONFLICT", "note": "", "changeNos": []}])[0], "ruleNo": "3", "proposedText": "亂改"}]})), f"亂報也能通過：{c['id']}"
        assert not good(grade(c, {**ref, "items": ref["items"] + [{"ruleNo": None, "changeNos": ["C2"], "source": "AGENT", "issue": "MISSING", "proposedText": "照抄法條", "note": ""}]})), f"亂增條文也能通過：{c['id']}"
        for n in c.get("keep", {}):
            assert grade(c, {**ref, "items": [{"ruleNo": n, "source": "AGENT", "issue": "BELOW_STANDARD", "proposedText": "給予十四日", "note": "", "changeNos": []}]})["critical"]["把優於法令的條文改低"], c["id"]
    assert quantities("產假14週、兩個月、一百二十日") == {"14星期", "2個月", "120日"}
    print(f"評分程式檢查通過（{len(cases)} 案：標準答案都拿滿分，漏抓、亂報、改低都被抓到）")


def main():
    if len(sys.argv) > 1 and harness.command(sys.argv[1:]):
        return
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("mode", choices=["agent", "selfcheck"])
    p.add_argument("--label", default="run")
    p.add_argument("--trials", type=int, default=3)
    p.add_argument("--split", choices=["dev", "test", "all"], default="dev")
    p.add_argument("--only")
    p.add_argument("--note", default="", help="記下這次改了什麼，例如提示詞版本或推理強度")
    p.add_argument("--workers", type=int, default=1, help="同時跑幾題")
    p.add_argument("--max-usd", type=float, help="花費上限（依 prices.json 估算），到了就停")
    p.add_argument("--out", help="結果資料夾，檔名用 --label")
    p.add_argument("--baseline", help="報告中要對照的結果")
    a = p.parse_args()
    more = dict(note=a.note, workers=a.workers, max_usd=a.max_usd, out=a.out, baseline=a.baseline)
    cases = json.loads((HERE / "cases.json").read_text("utf-8"))
    if a.mode == "selfcheck":
        return selfcheck(cases)
    harness.run("agent", a.label, [c for c in cases if a.split in ("all", c["split"]) and (not a.only or a.only == c["id"])], a.trials, execute, **more)


if __name__ == "__main__":
    main()
