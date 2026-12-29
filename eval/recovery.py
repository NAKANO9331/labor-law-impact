#!/usr/bin/env python3
"""中断恢復實驗：任務執行到一半時強制終止 Agent 或 Java，重啟後看能不能自己接續並交出模型結果。

模型用替身（agent/tests/mock_llm.py），不花錢。由測評包的 5-reliability.bat 呼叫；需要的環境變數：
  SERVICES   JSON：{"agent": {cmd, cwd, env, log, url}, "java": {...}}，由這支程式負責啟動、強制終止與重啟
  MOCK_URL   模型替身的網址，用來計算模型呼叫次數
  BASE_URL、APP_USER_PASSWORD、BUYER_TAX_ID   同一般測評
"""
import argparse
import json
import os
import random
import subprocess
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path

HERE = Path(__file__).parent
if (HERE / "invoice_eval.py").exists():
    import invoice_eval as app
    submit = lambda c: app.submit(c)[:2]
    collect = lambda ids: app.collect(*ids)
    MODEL = "LLM"
else:
    import law_eval as app
    submit, collect, MODEL = app.submit, app.collect, "AGENT"

SERVICES, RUNNING = json.loads(os.environ["SERVICES"]), {}


def start(name):
    s = SERVICES[name]
    with open(s["log"], "a") as log:
        RUNNING[name] = subprocess.Popen(s["cmd"], cwd=s["cwd"], env=s["env"], stdout=log, stderr=log, stdin=subprocess.DEVNULL)
    end = time.time() + 180
    while time.time() < end and RUNNING[name].poll() is None:
        try:
            urllib.request.urlopen(s["url"], timeout=3).close()
            return
        except urllib.error.HTTPError:
            return
        except OSError:
            time.sleep(.2)
    sys.exit(f"{name} 無法啟動，請看 {s['log']}")


def kill(name):
    RUNNING[name].kill()  # 不給收尾的機會，等同當機或斷電
    RUNNING[name].wait()


def model_calls():
    return json.loads(urllib.request.urlopen(os.environ["MOCK_URL"], timeout=10).read())["calls"]


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--target", type=int, default=50, help="累積中斷幾個執行中的任務")
    p.add_argument("--batch", type=int, default=4, help="每輪同時幾個任務，不要超過 worker 數")
    p.add_argument("--java-every", type=int, default=5, help="每幾輪改為終止 Java")
    p.add_argument("--seed", type=int, default=7)
    p.add_argument("--out", required=True)
    a = p.parse_args()
    rnd, cases = random.Random(a.seed), [c for c in json.loads((HERE / "cases.json").read_text("utf-8")) if not c.get("past")]
    rows, spent = [], {}
    try:
        for s in ("java", "agent"):
            start(s)
        # 先量沒有中斷時的時間與呼叫次數，才知道該在什麼時候下手、多花了多少
        before, took = model_calls(), []
        usable = []
        for c in cases:
            t = time.time()
            if collect(submit(c))["engine"] == MODEL:
                usable.append(c)
            took.append(time.time() - t)
            spent[c["id"]], before = model_calls() - before, model_calls()
        skipped, cases = len(cases) - len(usable), usable  # 替身的固定答案在這些題目過不了查核，不中斷也會改用規則，不能算恢復失敗
        normal, i = sorted(took)[len(took) // 2], 0
        print(f"沒有中斷時：每個任務約 {normal:.1f} 秒、模型呼叫共 {sum(spent.values())} 次（{len(cases)} 題可用，{skipped} 題因替身答案過不了查核而不用）", flush=True)
        while len([r for r in rows if r["interrupted"]]) < a.target and i < a.target * 2:
            victim = "java" if a.java_every and i % a.java_every == a.java_every - 1 else "agent"
            chosen, calls = [rnd.choice(cases) for _ in range(a.batch)], model_calls()
            ids = [submit(c) for c in chosen]
            time.sleep(rnd.uniform(.5, max(.8, normal * .95)))
            hit = [app.state(x) == "RUNNING" for x in ids]
            t = time.time()
            kill(victim)
            start(victim)
            for c, x, h in zip(chosen, ids, hit):
                r = collect(x)
                rows.append({"round": i, "victim": victim, "case": c["id"], "interrupted": h, "recovered": r["engine"] == MODEL})
            extra = model_calls() - calls - sum(spent[c["id"]] for c in chosen)
            rows[-1]["round_extra_calls"], rows[-1]["round_seconds"], rows[-1]["round_normal_calls"] = extra, round(time.time() - t, 1), sum(spent[c["id"]] for c in chosen)
            i += 1
            print(f"  第 {i} 輪終止 {victim}：中斷 {sum(hit)} 個，恢復 {sum(r['recovered'] for r in rows[-a.batch:] if r['interrupted'])} 個，多呼叫模型 {extra} 次", flush=True)
    finally:
        for s in RUNNING.values():
            s.kill()
            s.wait()
    cut = [r for r in rows if r["interrupted"]]
    count = lambda v: (sum(r["recovered"] for r in cut if r["victim"] == v), sum(r["victim"] == v for r in cut))
    ends = [r for r in rows if "round_extra_calls" in r]
    out = {"interrupted": len(cut), "recovered": sum(r["recovered"] for r in cut), "agent": count("agent"), "java": count("java"), "extra_calls": sum(r["round_extra_calls"] for r in ends),
           "normal_calls": sum(r["round_normal_calls"] for r in ends), "rows": rows}
    path = Path(a.out)
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(out, ensure_ascii=False, indent=1), "utf-8")
    print(f"\n中斷 {out['interrupted']} 個任務，自行恢復並交出模型結果 {out['recovered']} 個（終止 Agent {out['agent'][0]}/{out['agent'][1]}，終止 Java {out['java'][0]}/{out['java'][1]}）；"
          f"模型呼叫比正常多 {out['extra_calls']} 次（正常 {out['normal_calls']} 次）")
    sys.exit(0 if cut and out["recovered"] == out["interrupted"] else 1)


if __name__ == "__main__":
    main()
