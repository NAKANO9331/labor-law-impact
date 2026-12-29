"""只供 Java 後端呼叫的內部服務。不連業務資料庫，所有資料都經由 MCP 取得。"""
import asyncio
import logging
import os
import secrets
from contextlib import asynccontextmanager
from uuid import UUID

from fastapi import Depends, FastAPI, Header, HTTPException, Request as HttpRequest
from langchain_mcp_adapters.client import MultiServerMCPClient
from langchain_mcp_adapters.tools import load_mcp_tools
from langgraph.checkpoint.memory import InMemorySaver
from langgraph.checkpoint.sqlite.aio import AsyncSqliteSaver
from pydantic import BaseModel, SecretStr

from . import tracing
from . import graph
from .llm import Chat, Config, explain

log = logging.getLogger("lawagent")
SECRET = os.environ["AGENT_SECRET"]
MCP_URL = os.environ["MCP_URL"]  # 由部署設定決定，不接受呼叫端指定
LLM = Config.from_env()
LIMITS = graph.Limits(off=graph.ablation(os.environ.get("AGENT_ABLATION", "")))
DEADLINE = float(os.environ.get("AGENT_DEADLINE_SECONDS", "390"))  # 要小於 Java 端的 timeout
if len(SECRET) < 32:
    raise RuntimeError("AGENT_SECRET 至少 32 字元")


@asynccontextmanager
async def lifespan(app: FastAPI):
    provider = tracing.setup("labor-law-agent")
    app.state.llm = Chat(LLM)
    async with AsyncSqliteSaver.from_conn_string(os.environ.get("CHECKPOINT_DB", "checkpoints.sqlite")) as saver:
        app.state.saver = InMemorySaver() if "checkpoint" in LIMITS.off else saver
        yield
    if provider:
        provider.shutdown()


app = FastAPI(lifespan=lifespan, docs_url=None, redoc_url=None, openapi_url=None)


def authorize(x_agent_secret: str = Header(default="")) -> None:
    if not secrets.compare_digest(x_agent_secret.encode(), SECRET.encode()):
        raise HTTPException(401)


def failure(e: BaseException) -> HTTPException:
    """供應商限流、連不上或暫時故障時加上 Retry-After：這不是任務做錯了，Java 會等一下再試，不消耗重試次數。"""
    status, text = explain(e)
    busy = status == 503 and (text.startswith("模型供應商") or text in ("APIConnectionError", "APITimeoutError"))
    return HTTPException(status, text, {"Retry-After": "5"} if busy else None)


class Request(BaseModel):
    runId: UUID
    token: SecretStr


@app.get("/health")
async def health() -> dict:
    return {"status": "ok"}


@app.post("/assessments", dependencies=[Depends(authorize)])
async def assess(req: Request, http: HttpRequest) -> dict:
    with tracing.span("invoke_agent labor-law-agent", {"gen_ai.operation.name": "invoke_agent", "app.run_id": str(req.runId)}, tracing.parent(http.headers), tracing.SpanKind.SERVER):
        return await assess_run(req)


async def assess_run(req: Request) -> dict:
    run_id = str(req.runId)
    client = MultiServerMCPClient({"case": {"transport": "streamable_http", "url": MCP_URL, "headers": {**tracing.outgoing(), "Authorization": f"Bearer {req.token.get_secret_value()}"}}})
    try:
        async with asyncio.timeout(DEADLINE):
            async with client.session("case") as session:
                tools = {t.name: t for t in await load_mcp_tools(session)}
                result = await graph.run(graph.build(app.state.llm, tools, LIMITS, app.state.saver), run_id)
    except TimeoutError:
        raise HTTPException(504, "評估逾時")
    except Exception as e:
        log.exception("run %s failed", run_id)
        raise failure(e)  # 已完成的步驟在 checkpoint，重試時會接續
    await app.state.saver.adelete_thread(run_id)  # 內容含公司工作規則，完成後不保留
    result["usage"]["model"] = LLM.model
    if LIMITS.off:
        result["usage"]["promptVersion"] += "-no-" + "+".join(sorted(LIMITS.off))  # 消融的紀錄不能和正式版本混在一起
    return result
