from contextlib import suppress

import pytest
from opentelemetry import trace
from opentelemetry.sdk.trace import TracerProvider
from opentelemetry.sdk.trace.export import SimpleSpanProcessor
from opentelemetry.sdk.trace.export.in_memory_span_exporter import InMemorySpanExporter

from lawagent import tracing


@pytest.fixture
def spans(monkeypatch):
    out, provider = InMemorySpanExporter(), TracerProvider()
    provider.add_span_processor(SimpleSpanProcessor(out))
    monkeypatch.setattr(tracing, "_tracer", provider.get_tracer("t"))
    return out


def test_continues_the_trace_started_by_java(spans):
    tid = "0af7651916cd43dd8448eb211c80319c"
    with tracing.span("a", parent=tracing.parent({"traceparent": f"00-{tid}-b7ad6b7169203331-01"})):
        assert tid in tracing.outgoing()["traceparent"]
    assert format(spans.get_finished_spans()[0].context.trace_id, "032x") == tid


def test_errors_are_recorded_without_their_message(spans):
    with suppress(ValueError), tracing.span("a"):
        raise ValueError("發票 AB12345678 帳號 700-00998877")
    s = spans.get_finished_spans()[0]
    assert s.attributes["error.type"] == "ValueError" and s.status.status_code is trace.StatusCode.ERROR
    assert "700-0099" not in s.to_json()
