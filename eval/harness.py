"""測評共用工具：重複試驗、信賴區間、成對比較、門檻與人工複核。只用標準函式庫。

設計原則
- 評結果，不評步驟：模型可以走不同的路，只要結論正確。
- 每個案例跑多次。平均通過率看能力，「每次都通過」看能不能放心用。
- 同一案例的多次試驗彼此相關，所以信賴區間以案例為單位重抽，不以次數計。
- 模型故障、逾時、改用規則，都算這次沒有通過，並另外列出，不會悄悄剔除。
"""
import concurrent.futures
import csv
import datetime
import hashlib
import json
import math
import random
import sys
import threading
import time
from pathlib import Path

HERE = Path(__file__).parent


def mean(xs):
    return sum(xs) / len(xs) if xs else 0.0


def pct(xs, q):
    s = sorted(xs)
    return s[min(len(s) - 1, int(q * len(s)))] if s else None


def interval(groups, stat, rounds=2000, seed=7, rate=True):
    """以案例為單位的 bootstrap 95% 區間。groups 是每個案例的資料，stat 把一組案例算成一個數字。"""
    r, keys = random.Random(seed), list(groups)
    if len(keys) < 2:
        return None
    values = sorted(v for v in (stat([groups[r.choice(keys)] for _ in keys]) for _ in range(rounds)) if v is not None)
    if not values:
        return None
    low, high = values[int(.025 * len(values))], values[int(.975 * len(values)) - 1]
    if rate and low == high in (0, 1):  # 全對或全錯時重抽不出差異，改用 Wilson 區間，免得十題全對就宣稱 100%
        n, z = sum(1 for g in groups.values() if stat([g]) is not None), 1.96
        mid, half = (low + z * z / (2 * n)) / (1 + z * z / n), z * math.sqrt(low * (1 - low) / n + z * z / (4 * n * n)) / (1 + z * z / n)
        low, high = max(0, mid - half), min(1, mid + half)
    return [round(low, 3), round(high, 3)]


def ratio(cases):
    a, b = sum(x[0] for c in cases for x in c), sum(x[1] for c in cases for x in c)
    return a / b if b else None


def by_case(rows):
    out = {}
    for r in rows:
        out.setdefault(r["case"], []).append(r)
    return out


def summarize(result):
    rows, groups = result["rows"], by_case(result["rows"])
    passed = {k: [r["passed"] for r in v] for k, v in groups.items()}
    checks = {}
    for r in rows:
        for k, ok in r["checks"].items():
            checks.setdefault(k, []).append(ok)
    s = {
        "cases": len(groups), "trials": result["meta"]["trials"],
        "pass_rate": round(mean([mean(v) for v in passed.values()]), 3), "pass_rate_ci95": interval(passed, lambda g: mean([mean(v) for v in g])),
        "every_time": round(mean([all(v) for v in passed.values()]), 3), "every_time_ci95": interval(passed, lambda g: mean([all(v) for v in g])),
        "checks": {k: round(mean(v), 3) for k, v in checks.items()},
        "critical_failures": sum(1 for r in rows if r["critical"]), "not_from_model": round(mean([not r["used_model"] for r in rows]), 3),
        "seconds_p50": pct([r["seconds"] for r in rows], .5), "seconds_p95": pct([r["seconds"] for r in rows], .95),
        "unstable": [k for k, v in passed.items() if 0 < sum(v) < len(v)], "always_failed": [k for k, v in passed.items() if not any(v)],
    }
    for name in sorted({k for r in rows for k in r.get("counts", {})}):  # 例如漏抓率：[抓到幾個, 應抓幾個]
        g = {k: [r["counts"][name] for r in v if name in r.get("counts", {})] for k, v in groups.items()}
        value = ratio(g.values())
        s[name], s[name + "_ci95"] = None if value is None else round(value, 3), interval(g, ratio)
    tokens = [(r.get("input_tokens") or 0, r.get("output_tokens") or 0) for r in rows]
    s["tokens_per_case"] = [round(mean([t[0] for t in tokens])), round(mean([t[1] for t in tokens]))]
    for split in ("dev", "test"):  # 開發題會被拿來調整提示詞，只有保留題的分數能代表沒看過的情況
        part = by_case([r for r in rows if r.get("split") == split])
        if part:
            s[f"pass_rate_{split}"] = round(mean([r["passed"] for v in part.values() for r in v]), 3)
            s[f"pass_rate_{split}_ci95"] = interval({k: mean([r["passed"] for r in v]) for k, v in part.items()}, mean)
    s["peak_input_tokens"] = max((r.get("peak_input_tokens") or 0 for r in rows), default=0)
    price = json.loads((HERE / "prices.json").read_text("utf-8")).get(result["meta"].get("model") or "")
    s["usd_per_case"] = round(mean([(a * price["input"] + b * price["output"]) / 1e6 for a, b in tokens]), 6) if price else None
    return s


NAMES = {"pass_rate_dev": "開發題通過率", "pass_rate_test": "保留題通過率（對外引用這個）", "recall": "該改的有抓到", "false_alarm": "不該改卻由 AI 建議修改", "scanner_noise": "不該改卻被關鍵字掃描標出", "field_accuracy": "欄位正確率", "every_time": "每次都通過的案例",
         "critical_failures": "重大錯誤次數", "not_from_model": "改用規則的比例", "seconds_p95": "p95 秒數"}


def show(result):
    s, m = result["summary"], result["meta"]
    p = lambda k: f"{s[k]:.1%}" + (f"（95% 區間 {s[k + '_ci95'][0]:.0%}–{s[k + '_ci95'][1]:.0%}）" if s.get(k + "_ci95") else "") if s.get(k) is not None else "無資料"
    out = [f"{m['suite']}｜{m['label']}｜模型 {m.get('model') or '未使用'}｜{s['cases']} 案 × {s['trials']} 次｜資料集 {m['dataset'][:8]}",
           f"  單次通過率　　　　{p('pass_rate')}", f"  每次都通過的案例　{p('every_time')}"]
    out += [f"  {NAMES.get(k, k)}　{p(k)}" for k in s if k + "_ci95" in s and k not in ("pass_rate", "every_time")]
    out += ["  各項檢查：" + "、".join(f"{k} {v:.0%}" for k, v in s["checks"].items()),
            f"  重大錯誤 {s['critical_failures']} 次；改用規則 {s['not_from_model']:.0%}",
            f"  時間 p50 {s['seconds_p50']:.1f} 秒、p95 {s['seconds_p95']:.1f} 秒；每案 tokens 輸入 {s['tokens_per_case'][0]}、輸出 {s['tokens_per_case'][1]}；單次呼叫最多 {s.get('peak_input_tokens', 0)}；每案費用 " + (f"US${s['usd_per_case']}" if s["usd_per_case"] is not None else "未知（請在 prices.json 填單價）")]
    if s["unstable"]:
        out.append("  時好時壞：" + "、".join(s["unstable"]))
    if s["always_failed"]:
        out.append("  全部失敗：" + "、".join(s["always_failed"]) + "（先確認題目與標準答案沒有問題）")
    return "\n".join(out)


def cost(model, r):
    price = json.loads((HERE / "prices.json").read_text("utf-8")).get(model or "")
    extra = r.get("setup_tokens") or [0, 0]  # 準備題目時也呼叫了模型（例如先調查一張舊發票），要算進花費，但不算進這一題的用量
    return (((r.get("input_tokens") or 0) + extra[0]) * price["input"] + ((r.get("output_tokens") or 0) + extra[1]) * price["output"]) / 1e6 if price else 0.0


def run(suite, label, cases, trials, execute, note="", workers=1, max_usd=None, out=None, baseline=None):
    """execute(case, trial) 回傳 dict：checks、critical、used_model、seconds、model、input_tokens、output_tokens、counts、detail。

    中途停止或出錯時，已完成的部分仍會存檔，並註明沒有跑完。
    """
    if not cases:
        sys.exit("沒有符合條件的案例")
    rows, stamp, lock, state = [], datetime.datetime.now().astimezone(), threading.Lock(), {"usd": 0.0, "skipped": 0, "stop": False}

    def one(c, t):
        if state["stop"]:
            return
        if max_usd is not None and state["usd"] >= max_usd:
            with lock:
                state["skipped"] += 1
            return
        r = execute(c, t)
        critical = [k for k, bad in r.pop("critical").items() if bad]
        r = {"case": c["id"], "split": c.get("split"), "trial": t, "passed": all(r["checks"].values()) and not critical, "critical": critical, **r}
        with lock:
            rows.append(r)
            state["usd"] += cost(r.get("model"), r)
            why = "通過" if r["passed"] else "未通過：" + "、".join(critical + [k for k, ok in r["checks"].items() if not ok])
            print(f"  [{t + 1}/{trials}] {c['id']} {why}{'' if r['used_model'] else '｜改用規則'}（{r['seconds']:.1f} 秒）", flush=True)

    problem = None
    with concurrent.futures.ThreadPoolExecutor(workers) as pool:
        try:
            for t in range(trials):  # 先跑完一輪再跑下一輪，避免同一案例的試驗擠在同一時段
                for f in concurrent.futures.as_completed([pool.submit(one, c, t) for c in cases]):
                    f.result()
        except BaseException as e:  # noqa: BLE001  Ctrl+C 與題目錯誤都要先存檔再結束
            problem, state["stop"] = e, True
    if not rows:
        raise problem or SystemExit("沒有任何結果")
    order = {c["id"]: i for i, c in enumerate(cases)}
    rows.sort(key=lambda r: (r["trial"], order[r["case"]]))
    model = next((r["model"] for r in rows if r.get("model")), None)
    dataset = hashlib.sha256(json.dumps(cases, ensure_ascii=False, sort_keys=True).encode()).hexdigest()
    complete = problem is None and not state["skipped"]
    result = {"meta": {"suite": suite, "label": label, "model": model, "trials": trials, "dataset": dataset, "started": stamp.isoformat(timespec="seconds"), "note": note,
                       "complete": complete, "skipped_by_budget": state["skipped"], "usd": round(state["usd"], 4)}, "rows": rows}
    result["summary"] = summarize(result)
    folder, name = Path(out) if out else HERE / "results", label if out else f"{suite}-{label}-{stamp:%Y%m%d-%H%M%S}"
    folder.mkdir(parents=True, exist_ok=True)
    path = folder / f"{name}.json"
    path.write_text(json.dumps(result, ensure_ascii=False, indent=1), "utf-8")
    path.with_suffix(".md").write_text(markdown(result, load(baseline) if baseline else None), "utf-8")
    print("\n" + show(result) + ("" if complete else f"\n  ⚠ 沒有跑完：{'到達花費上限，少跑 ' + str(state['skipped']) + ' 次' if state['skipped'] else '中途停止'}") + f"\n\n已存到 {path}")
    if isinstance(problem, KeyboardInterrupt):
        sys.exit(130)
    if problem:
        raise problem
    return result


def markdown(result, baseline=None):
    m, s = result["meta"], result["summary"]
    bad, groups = shortfalls(result), by_case(result["rows"])
    lines = [f"# {m['label']} 測評報告", "", f"{m['started'][:16].replace('T', ' ')}　模型 {m['model'] or '未使用'}　花費約 ${m['usd']:.3f}　總判定：**{'未跑完，不能判定' if not m['complete'] else '未達上線門檻' if bad else '達到上線門檻'}**", "",
             "```text", show(result), "```", ""]
    if bad:
        lines += ["## 沒有達到的門檻", ""] + [f"- {b}" for b in bad] + [""]
    if baseline and baseline["meta"]["dataset"] == m["dataset"]:
        base = {k: mean([r["passed"] for r in v]) for k, v in by_case(baseline["rows"]).items()}
        lines += [f"不用 AI 的通過率是 {baseline['summary']['pass_rate']:.0%}，這次是 {s['pass_rate']:.0%}。", ""]
    else:
        base = {}
    lines += ["## 每一題", "", "| 題目 | 通過 |" + (" 不用 AI |" if base else "") + " 沒過的原因 |", "|---|---|" + ("---|" if base else "") + "---|"]
    for k, v in groups.items():
        why = sorted({x for r in v for x in r["critical"] + [c for c, ok in r["checks"].items() if not ok]})
        lines.append(f"| {k} | {sum(r['passed'] for r in v)}/{len(v)} |" + (f" {'過' if base.get(k) else '沒過'} |" if base else "") + f" {'、'.join(why)} |")
    return "\n".join(lines) + "\n"


def load(path):
    return json.loads(Path(path).read_text("utf-8"))


def compare(a, b):
    """成對比較：同一批案例相減，才不會被題目難易影響。"""
    diff, d, ci = difference(a, b)
    print(f"{a['meta']['label']} → {b['meta']['label']}：單次通過率 {a['summary']['pass_rate']:.1%} → {b['summary']['pass_rate']:.1%}，差 {d:+.1%}" + (f"（95% 區間 {ci[0]:+.0%} 到 {ci[1]:+.0%}）" if ci else ""))
    print("  結論：" + ("案例太少，無法判斷" if not ci else "後者較好" if ci[0] > 0 else "後者較差" if ci[1] < 0 else "差異還在誤差範圍內，不能宣稱誰比較好；需要更多案例"))
    for name, keep in (("變差", lambda v: v < 0), ("變好", lambda v: v > 0)):
        hit = [f"{k}（{v:+.0%}）" for k, v in sorted(diff.items(), key=lambda x: x[1]) if keep(v)]
        if hit:
            print(f"  {name}：" + "、".join(hit))
    for k, unit in (("seconds_p95", " 秒"), ("usd_per_case", " 美元")):
        print(f"  {k}：{a['summary'][k]} → {b['summary'][k]}{unit}")
    return diff


def difference(a, b):
    """同一批案例相減後的平均與 95% 區間。題目不同就不能比。"""
    if a["meta"]["dataset"] != b["meta"]["dataset"]:
        sys.exit("兩次測評用的案例不同，不能比較")
    ga, gb = by_case(a["rows"]), by_case(b["rows"])
    diff = {k: mean([r["passed"] for r in gb[k]]) - mean([r["passed"] for r in ga[k]]) for k in ga if k in gb}
    return diff, mean(list(diff.values())), interval(diff, mean, rate=False)  # 差值不是比率，不能套用 Wilson


def ablation(full, variants):
    """消融報告：每次只關掉一項功能，看通過率、token 與時間差多少。"""
    lines = ["# 消融評測", "", f"模型 {full['meta']['model']}，{full['summary']['cases']} 題 × {full['summary']['trials']} 次。每次只關掉一項功能，其他條件相同。", "",
             "| 版本 | 通過率 | 與完整版相差（95% 區間） | 每次都對 | 嚴重錯誤 | 每題 tokens | 單次最多輸入 | p95 秒數 |", "|---|---|---|---|---|---|---|---|"]
    notes = []
    for r in [full, *variants]:
        s, m = r["summary"], r["meta"]
        gap = "—"
        if r is not full:
            diff, d, ci = difference(full, r)
            gap = f"{d:+.0%}" + (f"（{ci[0]:+.0%} 到 {ci[1]:+.0%}）" if ci else "")
            worse, better = [k for k, v in diff.items() if v < 0], [k for k, v in diff.items() if v > 0]
            verdict = "每一題的通過次數都相同，看不出這項功能的作用" if not worse and not better else "這項功能有幫助" if ci and ci[1] < 0 else "關掉反而較好，應檢討這項功能" if ci and ci[0] > 0 else "差異在誤差範圍內，不能宣稱有幫助；需要更多題目"
            spent = sum(s["tokens_per_case"]) / max(1, sum(full["summary"]["tokens_per_case"])) - 1
            notes.append(f"- **{m['label']}**：{verdict}。每題 tokens {spent:+.0%}。" + (f"變差的題目：{'、'.join(worse)}。" if worse else "") + (f"變好的題目：{'、'.join(better)}。" if better else ""))
        lines.append(f"| {m['label']}{'' if m.get('complete', True) else '（沒跑完）'} | {s['pass_rate']:.0%} | {gap} | {s['every_time']:.0%} | {s['critical_failures']} | {sum(s['tokens_per_case'])} | {s.get('peak_input_tokens', 0)} | {s['seconds_p95']:.1f} |")
    return "\n".join(lines + ["", "## 判讀", ""] + notes + ["", "Java 端的最終查核是安全防線，不提供關閉；「關掉自動修正」就是查核不通過後不給模型第二次機會。", ""])


def shortfalls(result):
    rules, s, bad = json.loads((HERE / "gates.json").read_text("utf-8"))[result["meta"]["suite"]], result["summary"], []
    for k, lim in rules.items():
        v = s.get(k)
        if v is None or ("min" in lim and v < lim["min"]) or ("max" in lim and v > lim["max"]):
            bad.append(f"{NAMES.get(k, k)}：{v}，要求 {'至少 ' + str(lim['min']) if 'min' in lim else '最多 ' + str(lim['max'])}")
    return bad


def gate(result, baseline=None):
    """上線門檻。未達標時結束碼為 1，可放進 CI。"""
    bad = shortfalls(result)
    if not result["meta"].get("complete", True):
        bad.append("這次沒有跑完")
    if baseline:
        ci = interval(compare(baseline, result), mean)
        if ci and ci[1] < 0:
            bad.append("比基準版本明顯變差")
    print("未達上線門檻：\n  - " + "\n  - ".join(bad) if bad else "達到上線門檻")
    return not bad


def export_review(result, out, limit=30):
    """抽樣給人工複核：未通過的全部列出，其餘隨機補滿。兩位審查者各填一份，彼此不要先討論。"""
    rows = sorted(result["rows"], key=lambda r: (r["passed"], random.Random(f"{r['case']}{r['trial']}").random()))[:limit]
    with open(out, "w", newline="", encoding="utf-8-sig") as f:
        w = csv.writer(f)
        w.writerow(["案例", "次數", "輸出內容", "人工判定（1 正確 0 錯誤）", "說明"])
        for r in rows:  # 不顯示程式評分，避免先入為主
            w.writerow([r["case"], r["trial"], "'" + json.dumps(r["detail"], ensure_ascii=False), "", ""])
    print(f"已輸出 {len(rows)} 筆到 {out}")


def kappa(x, y):
    n, agree = len(x), mean([a == b for a, b in zip(x, y)])
    chance = sum((x.count(v) / n) * (y.count(v) / n) for v in set(x) | set(y))
    return agree, 1.0 if chance == 1 else (agree - chance) / (1 - chance)


def score_review(result, files):
    def read(p):
        with open(p, encoding="utf-8-sig") as f:
            return {(r["案例"], int(r["次數"])): int(r["人工判定（1 正確 0 錯誤）"]) for r in csv.DictReader(f) if r["人工判定（1 正確 0 錯誤）"].strip()}
    people, auto = [read(p) for p in files], {(r["case"], r["trial"]): int(r["passed"]) for r in result["rows"]}
    pairs = [("程式評分與第一位", auto, people[0])] + ([("第一位與第二位", people[0], people[1])] if len(people) > 1 else [])
    for name, a, b in pairs:
        keys = [k for k in b if k in a]
        if not keys:
            sys.exit("沒有可比對的判定")
        agree, k = kappa([a[x] for x in keys], [b[x] for x in keys])
        print(f"{name}：{len(keys)} 筆，一致 {agree:.0%}，Cohen's kappa {k:.2f}" + ("（偏低，先統一評分標準再採信自動分數）" if k < .6 else ""))


COMMANDS = """
  compare A.json B.json                 成對比較兩次結果
  gate R.json [基準.json]               檢查上線門檻，未達標時結束碼為 1
  ablation 完整版.json 變體.json...     消融比較表
  show R.json                           重新顯示摘要
  review-export R.json 輸出.csv         抽樣給人工複核
  review-score R.json 甲.csv [乙.csv]   人工與程式評分的一致程度"""


def command(argv):
    """處理與案例無關的指令；處理了就回 True。"""
    name, args = argv[0], argv[1:]
    if name == "compare" and len(args) == 2:
        compare(load(args[0]), load(args[1]))
    elif name == "gate" and args:
        sys.exit(0 if gate(load(args[0]), load(args[1]) if len(args) > 1 else None) else 1)
    elif name == "ablation" and len(args) >= 2:
        print(ablation(load(args[0]), [load(x) for x in args[1:]]))
    elif name == "show" and args:
        print(show(load(args[0])))
    elif name == "review-export" and len(args) == 2:
        export_review(load(args[0]), args[1])
    elif name == "review-score" and len(args) >= 2:
        score_review(load(args[0]), args[1:3])
    else:
        return False
    return True


def poll(fetch, done, seconds):
    end = time.time() + seconds
    while time.time() < end:
        r = fetch()
        if done(r):
            return r
        time.sleep(1)
    return None
