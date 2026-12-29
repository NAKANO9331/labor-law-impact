#!/usr/bin/env python3
"""簡易追蹤收集器與時間軸，不需要 Docker：接收 OTLP/HTTP，輸出一個可以離線打開的 HTML。

  python eval/traceview.py --port 4318      然後設定 TRACING=true 啟動 Java 與 Agent，開 http://localhost:4318
正式環境請改用 Jaeger、Grafana Tempo 或 Langfuse，兩個服務送出的是標準格式，只要改 OTLP_TRACES_URL。
"""
import argparse
import gzip
import json
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from opentelemetry.proto.collector.trace.v1.trace_service_pb2 import ExportTraceServiceRequest

SPANS, LABELS, LOCK = {}, {}, threading.Lock()
KEEP = {"job.id", "job.attempt", "gen_ai.request.model", "gen_ai.usage.input_tokens", "gen_ai.usage.output_tokens", "app.queue_ms", "error.type", "exception", "status", "http.response.status_code"}


def value(v):
    return getattr(v, v.WhichOneof("value") or "string_value")


def receive(raw):
    for rs in ExportTraceServiceRequest.FromString(raw).resource_spans:
        service = next((value(a.value) for a in rs.resource.attributes if a.key == "service.name"), "?")
        for sc in rs.scope_spans:
            for s in sc.spans:
                attrs = {a.key: value(a.value) for a in s.attributes if a.key in KEEP}
                SPANS.setdefault(s.trace_id.hex(), {})[s.span_id.hex()] = {
                    "id": s.span_id.hex(), "parent": s.parent_span_id.hex(), "name": s.name, "service": service, "start": s.start_time_unix_nano / 1e6, "end": s.end_time_unix_nano / 1e6,
                    "error": s.status.code == 2, "attrs": attrs}


def traces():
    """只列出背景任務；一般網頁請求沒有參考價值。"""
    out = []
    for spans in SPANS.values():
        root = next((s for s in spans.values() if s["name"].lower().startswith("job ") and s["parent"] not in spans), None)
        if not root:
            continue
        kids = {}
        for s in spans.values():
            above = s["parent"]
            while above in spans and spans[above]["name"].startswith("fastapi."):  # 框架內部的層次不顯示，底下的往上接
                above = spans[above]["parent"]
            if not s["name"].startswith("fastapi."):
                kids.setdefault(above if above in spans else None, []).append(s)
        rows, stack = [], [(root, 0)]
        while stack:
            s, depth = stack.pop()
            rows.append({**s, "depth": depth, "start": round(s["start"] - root["start"], 1), "end": round(s["end"] - root["start"], 1)})
            stack += [(k, depth + 1) for k in sorted(kids.get(s["id"], []), key=lambda x: -x["start"])]
        key, chats = str(root["attrs"].get("job.id", "")), [s for s in rows if s["name"].startswith("chat ")]
        total = lambda k: sum(int(s["attrs"].get(k, 0)) for s in chats)
        out.append({"at": root["start"], "key": key, "label": LABELS.get(key, "準備題目用的舊案" if LABELS else ""), "attempt": root["attrs"].get("job.attempt", ""), "ms": root["end"] - root["start"], "calls": len(chats), "input": total("gen_ai.usage.input_tokens"),
                    "output": total("gen_ai.usage.output_tokens"), "error": any(s["error"] for s in rows), "spans": rows})
    return sorted(out, key=lambda t: t["at"])


PAGE = """<!doctype html><html lang="zh-Hant"><meta charset="utf-8"><meta name="viewport" content="width=device-width"><title>執行追蹤</title><style>
:root{color-scheme:light dark;--fg:light-dark(#1b1f23,#e6e8ea);--soft:light-dark(#5b6570,#9aa4ae);--line:light-dark(#d9dde1,#343a40);--bg:light-dark(#fff,#16191c);--pick:light-dark(#eef2f6,#23292f);--model:light-dark(#2457c5,#7ea6ff);--tool:light-dark(#0b7a5b,#4cc9a0);--step:light-dark(#b9c1c9,#56606a);--bad:light-dark(#b42318,#ff8a7a)}
*{box-sizing:border-box}body{margin:0;font:15px/1.5 system-ui,"Noto Sans TC","Microsoft JhengHei",sans-serif;color:var(--fg);background:var(--bg);display:grid;grid-template-columns:minmax(240px,330px) 1fr;height:100vh}
nav{border-right:1px solid var(--line);overflow:auto}main{overflow:auto;padding:20px 24px}h1{font-size:17px;margin:16px 16px 4px}h2{font-size:20px;margin:0 0 4px}p{margin:0 0 16px;color:var(--soft)}nav p{margin:0 16px 12px;font-size:13px}
button{display:block;width:100%;text-align:left;font:inherit;color:inherit;background:none;border:0;border-top:1px solid var(--line);padding:9px 16px;cursor:pointer}button[aria-current=true]{background:var(--pick)}button small{display:block;color:var(--soft)}button:focus-visible{outline:2px solid var(--model);outline-offset:-2px}
.row{display:grid;grid-template-columns:minmax(170px,300px) 1fr;gap:12px;align-items:center;min-height:27px;border-top:1px solid var(--line);font-size:14px}.name{overflow:hidden;text-overflow:ellipsis;white-space:nowrap}.track{position:relative;height:27px}
.bar{position:absolute;top:8px;height:11px;border-radius:2px;background:var(--step);min-width:2px}.chat{background:var(--model)}.tool{background:var(--tool)}.bad{background:var(--bad)}.t{position:absolute;top:3px;font-size:12px;color:var(--soft);white-space:nowrap;padding:0 6px}.err{color:var(--bad)}
.key{display:flex;gap:18px;flex-wrap:wrap;font-size:13px;color:var(--soft);margin-bottom:12px}.key i{display:inline-block;width:12px;height:10px;border-radius:2px;margin-right:6px}@media(max-width:760px){body{display:block;height:auto}nav{max-height:38vh;border-right:0;border-bottom:1px solid var(--line)}main{padding:16px}.row{grid-template-columns:130px 1fr}}
</style><nav><h1>執行追蹤</h1><p id="sum"></p><div id="list"></div></nav><main id="main"></main><script>const T=__DATA__;
const el=(t,c,x)=>{const e=document.createElement(t);if(c)e.className=c;if(x!=null)e.textContent=x;return e},sec=ms=>ms<1000?Math.round(ms)+' ms':(ms/1000).toFixed(1)+' 秒',num=n=>Number(n).toLocaleString();
const NAMES={'step load':'載入案情','step research':'決定要查什麼','step tools':'查資料','step diagnose':'提出診斷','step check':'查核','step triage':'初篩修正條文','step gather':'彙整','step draft':'起草'};
const kind=s=>s.name.startsWith('chat ')?'chat':/^(execute_tool|tool) /.test(s.name)?'tool':'';
const title=s=>NAMES[s.name]||(s.name.startsWith('chat ')?'模型 '+s.name.slice(5):s.name.startsWith('execute_tool ')?'工具 '+s.name.slice(13):s.name.startsWith('tool ')?'Java 執行 '+s.name.slice(5):s.name.startsWith('invoke_agent ')?'Agent 服務':s.name.toLowerCase().startsWith('job ')?'背景任務':s.name==='http post'?'Java 呼叫 Agent':/^http post .*mcp/i.test(s.name)?'Java 收到工具請求':/^POST \\//.test(s.name)?'Agent 收到請求':s.name);
document.getElementById('sum').textContent=T.length?`${T.length} 次執行，由舊到新`:'還沒有收到任何執行紀錄';
function show(i){const t=T[i],m=document.getElementById('main');m.replaceChildren();document.querySelectorAll('nav button').forEach((b,j)=>b.setAttribute('aria-current',j===i));
m.append(el('h2','',t.label||'任務 '+t.key),el('p','',`${sec(t.ms)}，模型呼叫 ${t.calls} 次，輸入 ${num(t.input)}、輸出 ${num(t.output)} tokens${t.attempt>1?`，第 ${t.attempt} 次嘗試`:''}`));
const k=el('div','key');[['chat','模型'],['tool','工具'],['','流程與服務'],['bad','出錯']].forEach(([c,x])=>{const s=el('span'),b=el('i','bar '+c);b.style.position='static';s.append(b,x);k.append(s)});m.append(k);
const end=Math.max(...t.spans.map(s=>s.end),1);for(const s of t.spans){const r=el('div','row'),n=el('div','name'+(s.error?' err':''),title(s)),tr=el('div','track'),b=el('div','bar '+(s.error?'bad':kind(s)));n.style.paddingLeft=s.depth*12+'px';n.title=s.service+'｜'+s.name;
const l=Math.max(0,s.start/end*100),w=(s.end-s.start)/end*100;b.style.left=l+'%';b.style.width=w+'%';const a=s.attrs,x=el('span','t',sec(s.end-s.start)+(a['gen_ai.usage.input_tokens']?`，${num(a['gen_ai.usage.input_tokens'])}＋${num(a['gen_ai.usage.output_tokens'])} tokens`:'')+(a['app.queue_ms']>50?`，排隊 ${sec(a['app.queue_ms'])}`:'')+(s.error?`，${a['error.type']||a.exception||'失敗'}`:''));
if(l+w>62)x.style.right=(100-l)+'%';else x.style.left=(l+w)+'%';if(l+w>62&&l<30){x.style.right=Math.max(0,100-l-w)+'%';x.style.color='#fff';x.style.top='4px';b.style.height='19px';b.style.top='4px';if(!kind(s)&&!s.error)x.style.color='inherit'}tr.append(b,x);r.append(n,tr);m.append(r)}}
T.forEach((t,i)=>{const b=el('button','',t.label||'任務 '+t.key);b.append(el('small',t.error?'err':'',`${sec(t.ms)}，${t.calls} 次模型呼叫${t.error?'，有錯誤':''}`));b.onclick=()=>show(i);document.getElementById('list').append(b)});if(T.length)show(0);</script></html>"""


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def answer(self, body=b"", kind="application/x-protobuf"):
        self.send_response(200)
        self.send_header("Content-Type", kind)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_POST(self):
        raw = self.rfile.read(int(self.headers.get("Content-Length", 0)))
        if self.headers.get("Content-Encoding") == "gzip":
            raw = gzip.decompress(raw)
        with LOCK:
            LABELS.update(json.loads(raw)) if self.path == "/labels" else receive(raw)
        self.answer()

    def do_GET(self):
        with LOCK:
            data = json.dumps(traces(), ensure_ascii=False).replace("<", "\\u003c")
        self.answer(data.encode(), "application/json; charset=utf-8") if self.path == "/traces.json" else self.answer(PAGE.replace("__DATA__", data).encode(), "text/html; charset=utf-8")


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--port", type=int, default=4318)
    ThreadingHTTPServer(("127.0.0.1", p.parse_args().port), Handler).serve_forever()
