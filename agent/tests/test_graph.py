import asyncio
import json

import pytest
from langchain_core.messages import AIMessage
from langgraph.checkpoint.memory import InMemorySaver

from lawagent.graph import Limits, ablation, build, run
from lawagent.schema import Draft, NewRule, Triage

RULES = [{"no": str(i), "text": f"規則{i}"} for i in range(1, 6)]


class Tools(dict):
    def __init__(self, n_changes=2, read_all=True, hits=(), errors=()):
        self.log, pending = [], list(errors)

        def tool(name, fn):
            class T:
                async def ainvoke(_, args):
                    self.log.append((name, args))
                    return json.dumps(fn(args), ensure_ascii=False)
            self[name] = T()
        tool("get_overview", lambda _: {"lawName": "測試法", "readAllRules": read_all, "scannerHits": list(hits), "ruleIndex": [{"no": r["no"], "title": r["text"]} for r in RULES],
                                        "changes": [{"no": f"C{i}", "articleNo": str(i), "kind": "MODIFIED", "oldText": "舊", "newContent": [f"新{i}"], "newText": f"新{i}"} for i in range(1, n_changes + 1)]})
        tool("get_rules", lambda a: {"rules": [r for r in RULES if not a["nos"] or r["no"] in a["nos"]]})
        tool("search_rules", lambda _: {"rules": RULES[:2]})
        tool("check_draft", lambda _: (lambda e: {"accepted": not e, "errors": e})(pending.pop(0) if pending else []))


class Model:
    def __init__(self, triage, draft):
        self.fn, self.seen = {Triage: triage, Draft: draft, NewRule: draft}, {Triage: [], Draft: [], NewRule: []}

    def with_structured_output(self, schema, **_):
        outer = self

        class R:
            async def ainvoke(self, prompt):
                outer.seen[schema].append(prompt)
                await asyncio.sleep(0)
                out = outer.fn[schema](prompt, len(outer.seen[schema]))
                return {"raw": AIMessage("", usage_metadata={"input_tokens": 5, "output_tokens": 1, "total_tokens": 6}), "parsed": out}
        return R()


def changes_in(prompt):
    return [c["no"] for c in json.loads(prompt[1].content.split("\n")[1])]


def verdicts(mapping, missing=()):
    return lambda p, _: Triage(verdicts=[{"changeNo": c, "relevantRuleNos": mapping.get(c, []), "missingRule": c in missing} for c in changes_in(p)])


ok = lambda *_: Draft(issue="INCOMPLETE", proposedText="新內容")


def go(m, t, limits=Limits(), saver=None):
    return asyncio.run(run(build(m, t, limits, saver or InMemorySaver()), "r"))


def test_changes_for_one_rule_are_drafted_together():
    m = Model(verdicts({"C1": ["2"], "C2": ["2", "3"]}), ok)
    r = go(m, Tools())
    assert sorted((d["ruleNo"], tuple(d["changeNos"])) for d in r["drafts"]) == [("2", ("C1", "C2")), ("3", ("C2",))]
    assert r["triage"] == {"C1": ["2"], "C2": ["2", "3"]}


def test_every_change_is_triaged_in_batches():
    m = Model(verdicts({}), ok)
    r = go(m, Tools(n_changes=10))
    assert len(m.seen[Triage]) == 3 and len(r["triage"]) == 10 and r["drafts"] == []


def test_forgotten_change_is_asked_again():
    def forget(p, n):
        cs = changes_in(p) if n > 1 else ["C1"]
        return Triage(verdicts=[{"changeNo": c, "relevantRuleNos": [], "missingRule": False} for c in cs])
    m = Model(forget, ok)
    assert set(go(m, Tools())["triage"]) == {"C1", "C2"} and "C2" in m.seen[Triage][1][-1].content


def test_scanner_hits_are_always_reviewed_even_if_model_misses_them():
    r = go(Model(verdicts({}), ok), Tools(hits=[{"ruleNo": "4", "changeNos": ["C2"]}]))
    assert [d["ruleNo"] for d in r["drafts"]] == ["4"]


def test_missing_rule_has_no_rule_number_and_unknown_rules_are_dropped():
    r = go(Model(verdicts({"C1": ["999"]}, missing=["C2"]), lambda *_: NewRule(issue="MISSING", proposedText="x")), Tools())
    assert len(r["drafts"]) == 1 and "ruleNo" not in r["drafts"][0] and r["triage"]["C1"] == []


def test_long_rulebook_uses_search_plus_scanner_hits():
    t = Tools(n_changes=1, read_all=False, hits=[{"ruleNo": "5", "changeNos": ["C1"]}])
    m = Model(verdicts({"C1": ["1"]}), ok)
    r = go(m, t)
    assert "規則5" in m.seen[Triage][0][1].content and "規則3" not in m.seen[Triage][0][1].content
    assert {d["ruleNo"] for d in r["drafts"]} == {"1", "5"} and all("規則" in p[1].content for p in m.seen[Draft])


def test_repair_twice_then_hand_over():
    m = Model(verdicts({"C1": ["1"]}), ok)
    r = go(m, Tools(errors=[["數量沒有出處：99日"], ["還是錯"], ["第三次"], ["不會有第四次"]]))
    assert len(m.seen[Draft]) == 3 and "99日" in m.seen[Draft][1][-1].content and len(r["drafts"]) == 1


def test_number_of_drafts_is_capped():
    m = Model(verdicts({f"C{i}": [str(j) for j in range(1, 6)] for i in range(1, 5)}, missing=["C1", "C2", "C3"]), ok)
    assert len((r := go(m, Tools(n_changes=4), Limits(tasks=3)))["drafts"]) == 3 and r["missing"] == ["C1", "C2", "C3"]


def test_retry_keeps_finished_parallel_drafts():
    saver, failed = InMemorySaver(), []

    def flaky(p, _):
        if "現行工作規則第 3 條" in p[1].content and not failed:
            failed.append(1)
            raise RuntimeError("斷線")
        return ok()
    m, t = Model(verdicts({"C1": ["1", "2", "3"]}), flaky), Tools(n_changes=1)
    with pytest.raises(RuntimeError):
        go(m, t, saver=saver)
    r = go(m, t, saver=saver)
    assert {d["ruleNo"] for d in r["drafts"]} == {"1", "2", "3"} and len(m.seen[Triage]) == 1
    assert sum("現行工作規則第 1 條" in p[1].content for p in m.seen[Draft]) == 1  # 成功的不重做


def test_finished_drafts_are_saved_while_others_are_still_waiting():
    saver, saved = InMemorySaver(), []

    class Slow(Model):
        def with_structured_output(self, schema, **kw):
            inner = super().with_structured_output(schema, **kw)

            class R:
                async def ainvoke(_, prompt):
                    await asyncio.sleep(.02)
                    if schema is Draft:
                        saved.append(sum(w[1] == "drafts" for ws in saver.writes.values() for w in ws.values()))
                    return await inner.ainvoke(prompt)
            return R()

    m = Slow(verdicts({"C1": ["1", "2", "3", "4"]}), lambda p, _: Draft(issue="NO_IMPACT", note="無"))
    go(m, Tools(1), Limits(concurrency=1), saver)
    assert saved == [0, 1, 2, 3]  # 輪到下一項時，前面做完的都已保存


def test_triage_ablation_only_drafts_scanner_hits():
    hits = [{"ruleNo": "3", "changeNos": ["C1"]}]
    m = Model(verdicts({"C1": ["1"]}), ok)
    r = go(m, Tools(hits=hits), Limits(off=ablation("triage")))
    assert not m.seen[Triage] and [d["ruleNo"] for d in r["drafts"]] == ["3"] and r["triage"] == {}


def test_repair_ablation_stops_after_first_attempt():
    m = Model(verdicts({"C1": ["1"]}), ok)
    go(m, Tools(n_changes=1, errors=[["錯"], []]), Limits(off=ablation("repair")))
    assert len(m.seen[Draft]) == 1


def test_new_rule_is_decided_with_related_rules_in_view():
    """初篩同時說「第 1 條相關」又說「缺少條文」時，判斷新增的模型要看得到第 1 條，才不會重複新增。"""
    m = Model(verdicts({"C1": ["1"]}, missing=["C1"]), lambda p, _: ok() if "現行工作規則第" in p[1].content else NewRule(issue="NO_IMPACT", note="第 1 條已處理"))
    r = go(m, Tools(n_changes=1))
    seen = m.seen[NewRule][0][1].content
    assert "規則1" in seen and "現有條文目錄" in seen
    assert sorted(d["issue"] for d in r["drafts"]) == ["INCOMPLETE", "NO_IMPACT"]


def test_brand_new_article_always_gets_a_decision_after_existing_rules():
    """真實模型試跑時，改舊條文的和判斷新增的互相推託，整個新假別沒有人提出。"""
    t = Tools(n_changes=1)
    plain = t["get_overview"]

    class Added:
        async def ainvoke(self, args):
            o = json.loads(await plain.ainvoke(args))
            o["changes"][0]["kind"] = "ADDED"
            return json.dumps(o, ensure_ascii=False)
    t["get_overview"] = Added()
    m = Model(verdicts({"C1": ["1"]}), lambda p, _: Draft(issue="INCOMPLETE", proposedText="第一條改好了") if "現行工作規則第" in p[1].content else NewRule(issue="MISSING", proposedText="新增"))
    r = go(m, t)
    assert "第一條改好了" in m.seen[NewRule][0][1].content  # 看得到舊條文改完的樣子才判斷
    assert [d["issue"] for d in r["drafts"]] == ["INCOMPLETE", "MISSING"]


def test_articles_added_together_are_one_new_rule():
    t = Tools(n_changes=3)
    plain = t["get_overview"]

    class Added:
        async def ainvoke(self, args):
            o = json.loads(await plain.ainvoke(args))
            for c, no in zip(o["changes"], ("22-1", "22-2", "40")):
                c.update(kind="ADDED", articleNo=no)
            return json.dumps(o, ensure_ascii=False)
    t["get_overview"] = Added()
    r = go(Model(verdicts({}, missing=["C1", "C2", "C3"]), lambda *_: NewRule(issue="MISSING", proposedText="x")), t)
    assert sorted(d["changeNos"] for d in r["drafts"]) == [["C1", "C2"], ["C3"]]


def test_administrative_amendment_never_becomes_a_new_rule():
    """補助、罰則、授權訂定辦法這類修正，程式已經知道沒有員工需要的內容，不問模型也不花錢。"""
    t = Tools(n_changes=1)
    plain = t["get_overview"]

    class Empty:
        async def ainvoke(self, args):
            o = json.loads(await plain.ainvoke(args))
            o["changes"][0].update(kind="ADDED", newContent=[])
            return json.dumps(o, ensure_ascii=False)
    t["get_overview"] = Empty()
    m = Model(verdicts({"C1": []}, missing=["C1"]), ok)
    r = go(m, t)
    assert not m.seen[NewRule] and [d["issue"] for d in r["drafts"]] == ["NO_IMPACT"]


def test_drafter_sees_other_rules_touched_by_the_same_amendment():
    m = Model(verdicts({"C1": ["1", "2"]}), ok)
    go(m, Tools(n_changes=1))
    first = next(p[1].content for p in m.seen[Draft] if "現行工作規則第 1 條" in p[1].content)
    assert "其他相關條文" in first and "規則2" in first


def test_refused_edit_does_not_hide_a_missing_rule():
    """育兒假被塞進事假那一條、查核沒通過時，判斷新增條文的模型不能以為已經有人處理了。"""
    m = Model(verdicts({"C1": ["1"]}, missing=["C1"]), lambda p, _: Draft(issue="INCOMPLETE", proposedText="塞錯地方") if "現行工作規則第" in p[1].content else NewRule(issue="MISSING", proposedText="新增"))
    go(m, Tools(n_changes=1, errors=[["不屬於這條"]] * 3))
    assert "塞錯地方" not in m.seen[NewRule][0][1].content
