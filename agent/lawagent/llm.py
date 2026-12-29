"""所有模型供應商的唯一入口，由環境變數決定。流程程式不需要知道用的是哪一家。

連線檢查（會實際呼叫兩次模型，花費極少）：python -m <套件>.llm
"""
import asyncio
import json
import os
import re
import time
from dataclasses import dataclass, field
from typing import Any, Literal

from langchain_core.messages import HumanMessage, SystemMessage
from pydantic import BaseModel, ValidationError

from . import tracing

# 協定、預設網址、結構化輸出方式
#   tool   強制模型呼叫指定工具
#   schema 供應商原生的結構化輸出
#   auto   提供工具但不強制，也接受直接回傳 JSON；推理模式下常不允許強制工具的供應商用這個
PRESETS: dict[str, tuple[str, str | None, str]] = {
    "openai": ("responses", None, "tool"),
    "azure": ("responses", None, "tool"),  # 必填 LLM_BASE_URL，例如 https://<資源>.openai.azure.com/openai/v1/
    "google": ("google", None, "schema"),
    "deepseek": ("chat", "https://api.deepseek.com", "auto"),
    "xai": ("chat", "https://api.x.ai/v1", "tool"),
    "mistral": ("chat", "https://api.mistral.ai/v1", "tool"),
    "groq": ("chat", "https://api.groq.com/openai/v1", "auto"),
    "openrouter": ("chat", "https://openrouter.ai/api/v1", "auto"),
    "qwen": ("chat", "https://dashscope-intl.aliyuncs.com/compatible-mode/v1", "auto"),
    "moonshot": ("chat", "https://api.moonshot.ai/v1", "auto"),
    "zhipu": ("chat", "https://open.bigmodel.cn/api/paas/v4", "auto"),
    "ollama": ("chat", "http://localhost:11434/v1", "auto"),
    "compatible": ("chat", None, "auto"),  # 其他相容 OpenAI Chat Completions 的端點，必填 LLM_BASE_URL
}


@dataclass(frozen=True)
class Config:
    provider: str
    model: str
    api_key: str = field(repr=False)  # 不讓金鑰出現在紀錄中
    base_url: str | None = None
    reasoning: str | None = None  # 原樣傳給供應商，例如 none、low、medium、high
    structured: Literal["tool", "schema", "auto"] | None = None
    max_output_tokens: int = 16_000  # 含推理 token
    concurrency: int = 8
    timeout: float = 90
    max_retries: int = 2

    @classmethod
    def from_env(cls, env: Any = os.environ) -> "Config":
        get = lambda k: (env.get(k) or "").strip() or None
        base = get("LLM_BASE_URL")
        c = cls(provider=(get("LLM_PROVIDER") or ("compatible" if base else "openai")).lower(), model=get("LLM_MODEL") or "", api_key=get("LLM_API_KEY") or "", base_url=base,
                reasoning=get("LLM_REASONING"), structured=get("LLM_STRUCTURED"), max_output_tokens=int(get("LLM_MAX_OUTPUT_TOKENS") or 16_000),
                concurrency=int(get("LLM_CONCURRENCY") or 8), timeout=float(get("LLM_TIMEOUT") or 90), max_retries=int(get("LLM_MAX_RETRIES") or 2))
        if c.provider not in PRESETS:
            raise ValueError(f"LLM_PROVIDER 不支援 {c.provider}，可用：{'、'.join(PRESETS)}")
        if not c.model:
            raise ValueError("請設定 LLM_MODEL")
        if not c.api_key and c.provider != "ollama":
            raise ValueError("請設定 LLM_API_KEY")
        if c.provider in ("azure", "compatible") and not base:
            raise ValueError(f"LLM_PROVIDER={c.provider} 必須設定 LLM_BASE_URL")
        if c.structured not in (None, "tool", "schema", "auto"):
            raise ValueError("LLM_STRUCTURED 只能是 tool、schema 或 auto")
        return c


def _client(c: Config) -> Any:
    protocol, default_url, _ = PRESETS[c.provider]
    url, effort = c.base_url or default_url, {"reasoning_effort": c.reasoning} if c.reasoning else {}
    if protocol == "google":
        from langchain_google_genai import ChatGoogleGenerativeAI
        return ChatGoogleGenerativeAI(model=c.model, google_api_key=c.api_key, max_output_tokens=c.max_output_tokens, timeout=c.timeout, max_retries=c.max_retries + 1, **({"base_url": url} if url else {}), **effort)
    from langchain_openai import ChatOpenAI
    common = dict(model=c.model, api_key=c.api_key or "none", base_url=url, timeout=c.timeout, max_retries=c.max_retries)
    if protocol == "responses":
        # GPT-6 系列要帶推理又要呼叫工具，只能走 Responses API；store=False 不在供應商端保存對話
        return ChatOpenAI(**common, use_responses_api=True, store=False, max_tokens=c.max_output_tokens, **({"reasoning": {"effort": c.reasoning}} if c.reasoning else {}))
    return ChatOpenAI(**common, use_responses_api=False, extra_body={"max_tokens": c.max_output_tokens}, **effort)


def parse(schema: type[BaseModel], message: Any) -> BaseModel | None:
    """優先取工具參數，其次取文字中的 JSON；都不符合格式就回 None，由流程要求修正。"""
    candidates: list[Any] = [t["args"] for t in getattr(message, "tool_calls", []) if t["name"] == schema.__name__]
    content = message.content
    text = content if isinstance(content, str) else "".join(b.get("text", "") for b in content if isinstance(b, dict) and b.get("type") == "text")
    text = re.sub(r"<think>.*?</think>", "", text, flags=re.S)
    if "{" in text:
        try:
            candidates.append(json.JSONDecoder().raw_decode(text[text.index("{"):])[0])
        except json.JSONDecodeError:
            pass
    for c in candidates:
        try:
            return schema.model_validate(c)
        except ValidationError:
            continue
    return None


class Chat:
    """流程只用到兩種能力：可選擇的工具，以及固定格式的輸出。"""

    def __init__(self, config: Config, client: Any = None):
        self.config, self.client = config, client or _client(config)
        self.mode = config.structured or PRESETS[config.provider][2]
        self._gate = asyncio.Semaphore(config.concurrency)  # 整個服務共用，避免任務一多就撞上供應商的流量上限

    def _limited(self, call: Any) -> Any:
        gate, config = self._gate, self.config

        class Limited:
            async def ainvoke(self, prompt: Any) -> Any:
                queued = time.perf_counter()
                async with gate:
                    with tracing.span(f"chat {config.model}", {"gen_ai.operation.name": "chat", "gen_ai.provider.name": config.provider, "gen_ai.request.model": config.model,
                                                               "app.queue_ms": round((time.perf_counter() - queued) * 1000)}, kind=tracing.SpanKind.CLIENT) as s:
                        r = await call(prompt)
                        u = getattr(r["raw"] if isinstance(r, dict) else r, "usage_metadata", None) or {}
                        s.set_attributes({"gen_ai.usage.input_tokens": u.get("input_tokens", 0), "gen_ai.usage.output_tokens": u.get("output_tokens", 0)})
                        return r
        return Limited()

    def bind_tools(self, tools: list) -> Any:
        return self._limited(self.client.bind_tools(tools).ainvoke)

    def with_structured_output(self, schema: type[BaseModel], **_: Any) -> Any:
        if self.mode != "auto":
            return self._limited(self.client.with_structured_output(schema, method="json_schema" if self.mode == "schema" else "function_calling", include_raw=True).ainvoke)
        bound, hint = self.client.bind_tools([schema]), f"\n\n一定要呼叫工具 {schema.__name__} 提交結果，不要用文字回答。"

        async def call(prompt: list) -> dict:
            first = prompt[0]
            raw = await bound.ainvoke([SystemMessage(first.content + hint), *prompt[1:]] if isinstance(first, SystemMessage) else [SystemMessage(hint.strip()), *prompt])
            return {"raw": raw, "parsed": parse(schema, raw), "parsing_error": None}
        return self._limited(call)


def explain(e: BaseException) -> tuple[int, str]:
    """把各家的錯誤整理成（狀態碼, 說明）。設定錯誤重試也不會好，要讓人看得出來。"""
    queue, last = [e], e
    while queue:
        seen = queue.pop(0)
        queue += list(getattr(seen, "exceptions", ())) + ([seen.__cause__] if seen.__cause__ else [])  # MCP 連線會把錯誤包成 ExceptionGroup
        last = seen if not isinstance(seen, BaseExceptionGroup) else last
        status = getattr(seen, "status_code", None) or getattr(seen, "code", None)
        if isinstance(status, int) and 400 <= status < 600:
            if "insufficient_quota" in str(seen) or "billing" in str(seen).lower():
                return 502, "帳號沒有可用額度，請到供應商的帳單頁儲值"
            if status == 429:
                return 503, "模型供應商限流（429）"
            if status < 500 and status != 408:
                why = {401: "金鑰不正確，請重新複製貼上", 403: "帳號或所在地區沒有權限", 404: "找不到這個模型，或帳號還不能使用"}.get(status, "請檢查 LLM_* 設定")
                return 502, f"模型供應商拒絕請求（{status}），{why}"
            return 503, f"模型供應商暫時無法服務（{status}）"
    return 503, type(last).__name__


class Probe(BaseModel):
    """回報計算結果。"""

    answer: int


async def probe() -> None:
    chat = Chat(Config.from_env())
    print(f"供應商 {chat.config.provider}，模型 {chat.config.model}，推理 {chat.config.reasoning or '供應商預設'}，結構化輸出 {chat.mode}")

    from langchain_core.tools import tool

    @tool
    def get_stock(sku: str) -> int:
        """查詢庫存數量"""
        return 0

    async def step(name: str, run: Any, ok: Any) -> bool:
        t = time.perf_counter()
        try:
            r = await run()
        except Exception as e:
            print(f"✗ {name}：{explain(e)[1]}｜{str(e)[:300]}")
            return False
        m = r["raw"] if isinstance(r, dict) else r
        u = getattr(m, "usage_metadata", None) or {}
        good = ok(r)
        print(f"{'✓' if good else '✗'} {name}：{time.perf_counter() - t:.1f} 秒，輸入 {u.get('input_tokens', '?')}、輸出 {u.get('output_tokens', '?')} tokens{'' if good else '｜回應不符預期'}")
        return good

    a = await step("工具呼叫", lambda: chat.bind_tools([get_stock]).ainvoke([HumanMessage("用工具查料號 PAPER-A4 的庫存")]), lambda r: any(t["name"] == "get_stock" for t in r.tool_calls))
    b = await step("固定格式", lambda: chat.with_structured_output(Probe).ainvoke([SystemMessage("你是計算機。"), HumanMessage("17 加 25 等於多少？")]), lambda r: r["parsed"] is not None and r["parsed"].answer == 42)
    raise SystemExit(0 if a and b else 1)


if __name__ == "__main__":
    asyncio.run(probe())
