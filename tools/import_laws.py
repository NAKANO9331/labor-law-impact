#!/usr/bin/env python3
"""匯入勞動法規，只用標準函式庫。

官方最新版（每月執行一次）：
  python3 tools/import_laws.py official
歷史版本（建立最初的比對基準，或重放過去的修法）：
  git clone https://github.com/kong0107/mojLawSplitJSON /path/to/repo
  python3 tools/import_laws.py history /path/to/repo --since 2025-10-01

環境變數：APP_USER_PASSWORD、BASE_URL（預設 http://localhost:8080）
原始資料來源為全國法規資料庫（https://law.moj.gov.tw/）；mojLawSplitJSON 是第三方整理的歷史備份。
"""
import argparse, base64, json, os, re, subprocess, sys, tempfile, urllib.error, urllib.request, uuid, zipfile

BASE = os.environ.get("BASE_URL", "http://localhost:8080")
OFFICIAL = ["https://law.moj.gov.tw/api/ch/law/json", "https://law.moj.gov.tw/api/ch/order/json"]
CODES = {
    "N0030001": "勞動基準法", "N0030002": "勞動基準法施行細則", "N0030006": "勞工請假規則", "N0030014": "性別平等工作法",
    "N0030015": "性別平等工作法施行細則", "N0030018": "育嬰留職停薪實施辦法", "N0060001": "職業安全衛生法",
}


def post(doc: bytes) -> dict:
    boundary = uuid.uuid4().hex
    body = f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="law.json"\r\n\r\n'.encode() + doc + f"\r\n--{boundary}--\r\n".encode()
    auth = base64.b64encode(f"legal:{os.environ['APP_USER_PASSWORD']}".encode()).decode()
    req = urllib.request.Request(BASE + "/api/laws", data=body, headers={"Content-Type": f"multipart/form-data; boundary={boundary}", "Authorization": "Basic " + auth})
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            return json.loads(r.read())
    except urllib.error.HTTPError as e:
        detail = e.read().decode("utf-8", "replace")
        return {"outcome": f"HTTP {e.code}", "name": detail[:200]}


def convert(law: dict) -> dict:
    """官方 API 欄位 → 本系統使用的欄位。"""
    return {
        "法規名稱": law["LawName"], "法規網址": law["LawURL"], "最新異動日期": law["LawModifiedDate"],
        "生效日期": law.get("LawEffectiveDate") or "", "生效內容": law.get("LawEffectiveNote") or "", "沿革內容": law.get("LawHistories") or "",
        "法規內容": [{"條號": a["ArticleNo"], "條文內容": a.get("ArticleContent") or ""} for a in law["LawArticles"] if a["ArticleType"] == "A"],
    }


def official(codes: set[str]):
    for url in OFFICIAL:
        with urllib.request.urlopen(url, timeout=300) as r, tempfile.TemporaryFile() as f:
            while chunk := r.read(1 << 20):
                f.write(chunk)
            f.seek(0)
            with zipfile.ZipFile(f) as z:
                name = next(n for n in z.namelist() if re.fullmatch(r"Ch(Law|Order)\.json", os.path.basename(n)))
                data = json.loads(z.read(name).decode("utf-8-sig"))
        for law in data["Laws"]:
            m = re.search(r"pcode=(\w+)", law["LawURL"], re.I)
            if m and m.group(1).upper() in codes:
                yield json.dumps(convert(law), ensure_ascii=False).encode()


def history(codes: set[str], repo: str, since: str):
    def git(*a: str) -> bytes:
        return subprocess.run(["git", "-C", repo, *a], check=True, capture_output=True).stdout
    for code in sorted(codes):
        path = f"FalVMingLing/{code}.json"
        commits = git("log", f"--since={since}", "--reverse", "--format=%H", "--", path).decode().split()
        base = git("log", f"--before={since}", "-1", "--format=%H", "--", path).decode().split()
        if not base + commits:
            print(f"{code}：找不到歷史版本（淺層複製沒有歷史）", file=sys.stderr)
        for commit in base + commits:
            yield git("show", f"{commit}:{path}")


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("mode", choices=["official", "history"])
    p.add_argument("repo", nargs="?")
    p.add_argument("--since", default="2025-10-01")
    p.add_argument("--codes", nargs="+", default=list(CODES), help="法規代碼，預設為常用勞動法規")
    a = p.parse_args()
    if a.mode == "history" and not a.repo:
        p.error("history 需要指定 repo 路徑")
    for doc in official(set(a.codes)) if a.mode == "official" else history(set(a.codes), a.repo, a.since):
        r = post(doc)
        print(r["outcome"], r.get("name", ""))
        if r["outcome"] == "HTTP 401":
            sys.exit("帳號或密碼錯誤")
