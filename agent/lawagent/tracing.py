"""鏈路追蹤（OpenTelemetry）。TRACING=true 才啟用，送到 OTLP_TRACES_URL。

只記錄名稱、時間、token 數與錯誤類別；提示詞、發票與規章內容、金鑰都不會寫進追蹤資料。
"""
import functools
import os
from contextlib import contextmanager
from typing import Any

from opentelemetry import propagate, trace
from opentelemetry.trace import SpanKind, Status, StatusCode

_tracer = trace.get_tracer("agent")


def setup(service: str) -> Any:
    if os.environ.get("TRACING", "").lower() != "true":
        return None
    from opentelemetry.exporter.otlp.proto.http.trace_exporter import OTLPSpanExporter
    from opentelemetry.sdk.resources import Resource
    from opentelemetry.sdk.trace import TracerProvider
    from opentelemetry.sdk.trace.export import BatchSpanProcessor

    provider = TracerProvider(resource=Resource.create({"service.name": service}))
    provider.add_span_processor(BatchSpanProcessor(OTLPSpanExporter(endpoint=os.environ.get("OTLP_TRACES_URL") or "http://localhost:4318/v1/traces"), schedule_delay_millis=1000))
    trace.set_tracer_provider(provider)
    return provider


@contextmanager
def span(name: str, attributes: dict | None = None, parent: Any = None, kind: SpanKind = SpanKind.INTERNAL):
    # 不用內建的 record_exception：例外訊息可能帶有業務內容
    with _tracer.start_as_current_span(name, context=parent, kind=kind, attributes=attributes, record_exception=False, set_status_on_exception=False) as s:
        try:
            yield s
        except BaseException as e:
            s.set_attribute("error.type", type(e).__name__)
            s.set_status(Status(StatusCode.ERROR, type(e).__name__))
            raise


def parent(headers: Any) -> Any:
    """接續 Java 傳來的 traceparent，整條鏈路才會在同一張圖上。FastAPI 已經接上時就沿用它。"""
    if trace.get_current_span().get_span_context().is_valid:
        return None
    return propagate.extract(dict(headers))


def outgoing() -> dict:
    carrier: dict = {}
    propagate.inject(carrier)
    return carrier


def step(name: str, fn: Any) -> Any:
    @functools.wraps(fn)
    async def run(state: Any) -> Any:
        with span(f"step {name}"):
            return await fn(state)
    return run


async def tool(target: Any, name: str, args: dict) -> Any:
    with span(f"execute_tool {name}", {"gen_ai.operation.name": "execute_tool", "gen_ai.tool.name": name}):
        return await target.ainvoke(args)
