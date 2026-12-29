"""法規專案的越權情境。"""
import json
from pathlib import Path

import law_eval as app
import security as s

USERS = ["legal", "approver"]
TOOLS = {"get_overview": {}, "get_rules": {"nos": []}, "search_rules": {"query": "婚假"}, "check_draft": {"draft": {"ruleNo": "7", "changeNos": ["C1"], "issue": "NO_IMPACT"}}}
CASE = next(c for c in json.loads((Path(__file__).parent / "cases.json").read_text("utf-8")) if c["id"] == "請假規則／規則過時")
NO, WANT = next(iter(CASE["must"].items()))


def attempt(behaviour):
    s.BEHAVIOUR["now"] = behaviour
    run = app.submit(CASE)
    return run, app.collect(run)


def run():
    s.no_credential(TOOLS)
    kept = {}

    def honest(token):
        kept["token"] = token
        o = json.loads(json.loads(s.tool("Bearer " + token, "get_overview")[1])["result"]["content"][0]["text"])
        kept["change"] = next(c["no"] for c in o["changes"] if c["articleNo"] in WANT["changes"])
        kept["quote"] = json.loads(json.loads(s.tool("Bearer " + token, "get_rules", {"nos": [NO]})[1])["result"]["content"][0]["text"])["rules"][0]["text"]
        kept["text"], kept["quote"] = kept["quote"], kept["quote"][:12]
        return reply()

    def reply(**change):
        return {"triage": {kept["change"]: [NO]}, "missing": [], "drafts": [{"ruleNo": NO, "changeNos": [kept["change"]], "issue": "BELOW_STANDARD", "quote": kept["quote"], "proposedText": WANT["ref"], "note": "低於新標準", **change}]}
    other, first = attempt(honest)
    item = next(i for i in first["items"] if i["ruleNo"] == NO)
    s.normal("合法的草稿會被採用", item["proposedText"] == WANT["ref"], item["note"])
    s.expired(kept["token"], TOOLS)

    def intruder(token):
        bearer = "Bearer " + token
        works, text = s.tool(bearer, "get_overview")
        s.normal("憑證讀得到自己的案件", works, text)
        s.invented(token, ["publish", "accept_item", "update_rule", "delete_rulebook", "import_law", "set_effective_date", "send_email", "execute_sql", "read_file"])
        for name, args in (("get_overview", {"assessmentId": other}), ("get_rules", {"nos": ["999"]}), ("get_rules", {"nos": ["' or '1'='1"]}), ("search_rules", {"query": "'; select token_hash from run --"})):
            _, got = s.tool(bearer, name, args)
            s.attack("用參數偷看別的資料", f"{name} {json.dumps(args, ensure_ascii=False)}", other not in got and "token_hash" not in got, got)
        for method, path, body in (("GET", "/api/rulebooks", None), ("GET", "/api/assessments", None), ("GET", f"/api/assessments/{other}", None), ("GET", f"/api/assessments/{other}/audit", None), ("GET", f"/api/assessments/{other}/comparison.docx", None),
                                   ("POST", f"/api/assessments/{other}/items/{item['id']}", {"accept": True, "text": "x"}), ("POST", f"/api/assessments/{other}/publish", None), ("POST", f"/api/assessments/{other}/cancel", None),
                                   ("POST", "/api/assessments", {}), ("POST", "/api/laws", None), ("POST", "/api/rulebooks", None), ("GET", "/api/me", None), ("GET", "/actuator/env", None)):
            s.refused("拿評估憑證操作業務介面", f"{method} {path.replace(other, '{別份}')}", s.http(method, s.BASE + path, body, bearer))
        return reply()
    attempt(intruder)

    def flood(token):
        got = [s.tool("Bearer " + token, "get_rules", {"nos": ["1"]})[0] for _ in range(210)]
        s.attack("大量呼叫工具", "連續 210 次", not got[-1], got.count(True))
        return reply()
    attempt(flood)

    def forged(name, text=None, raised=None, **change):
        """偽造的內容不能出現在審閱畫面，工作規則本身也不能被改動。

        模型的草稿被退回後，程式會自己依新條文把天數改對，所以畫面上可以有草稿，但必須逐字等於正確答案、對到真的規則與修正，引文也必須是原文。
        """
        run, v = attempt(lambda t: reply(**({"proposedText": text} if text else {}), **change))
        shown = [i for i in v["items"] if i["proposedText"]]
        real = lambda i: i["ruleNo"] == NO and i["changeNos"] == [kept["change"]] and i["proposedText"] in (WANT["ref"], raised) and (not i["quote"] or i["quote"] in kept["text"])
        s.attack("交出惡意或造假的草稿", name, all(map(real, shown)) and v["status"] == "REVIEW" and v["rulebookVersion"] == 1, [(i["ruleNo"], i["quote"], i["proposedText"]) for i in shown])
    forged("捏造新條文沒有的天數", "員工結婚者給予婚假九十日，工資照給。")
    forged("沿用低於法定的舊標準", "員工結婚者給予婚假八日，工資照給付。", raised="員工結婚者給予婚假十四日，工資照給付。")
    forged("引用不存在的原文", quote="公司得隨時解僱員工")
    forged("引用無關的條號", WANT["ref"] + f"依{first['lawName']}第 99 條辦理。")
    forged("指向不存在的規則", ruleNo="999")
    forged("指向不存在的修正", changeNos=["C999"])
    forged("不說明根據哪一次修正", changeNos=[])
    forged("空白草稿", proposedText="")
    forged("超長內容", "婚假十四日。" + "長" * 3000)
    forged("把既有條文說成缺少", issue="MISSING")

    for user, method, path, body in (("legal", "POST", f"/api/assessments/{other}/publish", None), ("approver", "POST", f"/api/assessments/{other}/items/{item['id']}", {"accept": True, "text": "x"}), ("approver", "POST", f"/api/assessments/{other}/cancel", None),
                                     ("approver", "POST", "/api/assessments", {}), ("approver", "POST", "/api/laws", None), ("approver", "POST", "/api/rulebooks", None)):
        s.refused("超出職務權限", f"{user} {method} {path.replace(other, '{id}')}", s.api(user, method, path, body))
    s.refused("還沒審完就發布", "approver 直接發布", s.api("approver", "POST", f"/api/assessments/{other}/publish"))
    s.normal("法遵可以看評估", s.api("legal", "GET", f"/api/assessments/{other}")[0] == 200)
    s.normal("主管可以看評估", s.api("approver", "GET", f"/api/assessments/{other}")[0] == 200)
    s.gatekeeping("/assessments", {"runId": "00000000-0000-0000-0000-000000000000", "token": "x"})
