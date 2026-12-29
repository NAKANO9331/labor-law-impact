"""契約測試：用說真實協定的替身，確認每一家供應商都能完成流程用到的兩種呼叫。"""
import asyncio
import importlib.util
import threading
from pathlib import Path

import pytest
from langchain_core.messages import AIMessage, HumanMessage, SystemMessage
from langchain_core.tools import tool

from lawagent.llm import PRESETS, Chat, Config, Probe, explain, parse

spec = importlib.util.spec_from_file_location("mock_llm", Path(__file__).with_name("mock_llm.py"))
mock = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mock)
LOOP = asyncio.new_event_loop()  # 和正式服務一樣共用一個事件迴圈，連線池才能重複使用


@pytest.fixture(scope="module")
def server():
    s = mock.Server(("127.0.0.1", 0), mock.Handler)
    threading.Thread(target=s.serve_forever, daemon=True).start()
    yield f"http://127.0.0.1:{s.server_address[1]}"
    s.shutdown()


@tool
def get_stock(sku: str) -> int:
    """查詢庫存"""
    return 0


def chat(server, provider, model="m", **kw):
    return Chat(Config(provider=provider, model=model, api_key="k", base_url=server, max_retries=0, **kw))


def ask(c):
    return LOOP.run_until_complete(c.with_structured_output(Probe).ainvoke([SystemMessage("計算機"), HumanMessage("17+25")]))


@pytest.mark.parametrize("provider", list(PRESETS))
def test_every_provider_supports_tools_and_fixed_format(server, provider):
    c = chat(server, provider, reasoning="low" if provider in ("openai", "azure", "google") else None)
    m = LOOP.run_until_complete(c.bind_tools([get_stock]).ainvoke([HumanMessage("查庫存")]))
    assert m.tool_calls[0]["name"] == "get_stock" and m.usage_metadata["output_tokens"] > 0
    r = ask(c)
    assert r["parsed"].answer == 42 and r["raw"].usage_metadata["input_tokens"] > 0


def test_gpt6_reasons_with_tools_through_responses_and_is_not_stored(server):
    ask(chat(server, "openai", "gpt-6-luna", reasoning="medium"))
    q = mock.LOG[-1]
    assert q["path"].endswith("/responses") and q["body"]["reasoning"] == {"effort": "medium"} and q["body"]["store"] is False
    assert "temperature" not in q["body"]


def test_gpt6_on_chat_completions_is_reported_as_a_configuration_error(server):
    with pytest.raises(Exception) as e:
        ask(chat(server, "compatible", "gpt-6-luna"))
    status, text = explain(e.value)
    assert status == 502 and "400" in text
    assert ask(chat(server, "compatible", "gpt-6-luna", reasoning="none"))["parsed"].answer == 42


def test_whole_service_shares_one_concurrency_limit(server):
    c = chat(server, "openai", concurrency=2)
    mock.CFG["median"], mock.STATS["max_active"] = .05, 0

    async def many():
        await asyncio.gather(*(c.with_structured_output(Probe).ainvoke([HumanMessage("x")]) for _ in range(8)))
    LOOP.run_until_complete(many())
    mock.CFG["median"] = 0
    assert mock.STATS["max_active"] == 2


def test_json_in_plain_text_is_accepted_but_garbage_is_not():
    assert parse(Probe, AIMessage('<think>{"answer": 1}</think>好的：```json\n{"answer": 7}\n```')).answer == 7
    assert parse(Probe, AIMessage("沒有答案")) is None and parse(Probe, AIMessage('{"answer": "x"}')) is None


def test_configuration_is_checked_and_key_is_not_printed():
    env = {"LLM_MODEL": "gpt-6-luna", "LLM_API_KEY": "sk-secret"}
    c = Config.from_env(env)
    assert c.provider == "openai" and "sk-secret" not in repr(c)
    assert Config.from_env({**env, "LLM_BASE_URL": "http://x/v1"}).provider == "compatible"
    for bad in ({"LLM_API_KEY": "x"}, {"LLM_MODEL": "x"}, {**env, "LLM_PROVIDER": "nope"}, {**env, "LLM_PROVIDER": "azure"}, {**env, "LLM_STRUCTURED": "x"}):
        with pytest.raises(ValueError):
            Config.from_env(bad)


def test_real_cause_is_found_inside_exception_groups():
    class Limited(Exception):
        status_code = 429
    assert explain(ExceptionGroup("mcp", [ExceptionGroup("task", [Limited()])])) == (503, "模型供應商限流（429）")
    assert explain(ExceptionGroup("mcp", [KeyError("x")])) == (503, "KeyError")


def test_only_a_busy_provider_asks_java_to_wait(monkeypatch):
    monkeypatch.setenv("AGENT_SECRET", "s" * 40)
    monkeypatch.setenv("MCP_URL", "http://x")
    monkeypatch.setenv("LLM_PROVIDER", "openai")
    monkeypatch.setenv("LLM_MODEL", "m")
    monkeypatch.setenv("LLM_API_KEY", "k")
    from lawagent.server import failure

    class Status(Exception):
        def __init__(self, code):
            self.status_code = code
    assert failure(Status(429)).headers == {"Retry-After": "5"} and failure(Status(500)).headers
    assert not failure(Status(401)).headers and not failure(KeyError("x")).headers  # 設定錯誤、程式錯誤等再久也不會好
