"""관측(R5): 지표 이름표가 경로 틀·결과만 쓰는지, 접근 로그에 본문이 없는지, traceparent를 이어 span을 보고하는지, 넘치면 버리고 세는지."""
from __future__ import annotations

import json
import logging

from fastapi.testclient import TestClient
from prometheus_client import generate_latest

from app import observability
from app.main import app, cstype_bundle

TRACE = "4bf92f3577b34da6a3ce929d0e0e4736"
PARENT = "00f067aa0ba902b7"


def _classify_body() -> dict:
    return {"requestId": "r-1", "organizationId": "1", "sourceId": "conversation:9", "sourceRevision": 2,
            "texts": ["받자마자 전원이 안 켜져요 010-1234-5678", "불량인 것 같아요"], "inputCutoff": "2026-10-26T00:00:00Z",
            "taxonomyVersion": "cs-route-map-v1", "allowedModelVersions": [cstype_bundle().version]}


class _Collect:
    def __init__(self) -> None:
        self.spans: list[dict] = []

    def report(self, span: dict) -> None:
        self.spans.append(span)


def test_metrics_use_route_templates_and_results_only(caplog) -> None:
    client = TestClient(app)
    with caplog.at_level(logging.INFO, logger="relayops.ai.access"):
        response = client.post("/ai/classify", json=_classify_body(), headers={"x-request-id": "0f8fad5b-d9cb-469f-a165-70867728950e"})
    assert response.status_code == 200
    client.put("/ai/policy-generations/42/gen-secret-7", json={})
    text = generate_latest(observability.REGISTRY).decode()
    assert 'relayops_ai_http_requests_total{method="POST",route="/ai/classify",status="200"}' in text
    assert 'route="/ai/policy-generations/{organization_id}/{generation_id}"' in text
    assert "gen-secret-7" not in text and 'organization_id="42"' not in text
    assert "relayops_ai_inference_duration_seconds_bucket" in text and 'task="cstype"' in text
    lines = [json.loads(record.message) for record in caplog.records if record.name == "relayops.ai.access"]
    classify = next(line for line in lines if line["route"] == "/ai/classify")
    assert classify["service"] == "relayops-ai" and classify["requestId"] == "0f8fad5b-d9cb-469f-a165-70867728950e"
    raw = " ".join(record.message for record in caplog.records)
    assert "전원" not in raw and "010-1234-5678" not in raw and "gen-secret-7" not in raw


def test_traceparent_continues_into_a_server_span(monkeypatch) -> None:
    collect = _Collect()
    monkeypatch.setattr(observability, "_reporter", collect)
    TestClient(app).post("/ai/classify", json=_classify_body(), headers={"traceparent": f"00-{TRACE}-{PARENT}-01"})
    span = collect.spans[-1]
    assert span["traceId"] == TRACE and span["parentId"] == PARENT and span["kind"] == "SERVER"
    assert span["tags"]["http.route"] == "/ai/classify" and span["localEndpoint"]["serviceName"] == "relayops-ai"
    # 표본에서 빠진 요청(flags 00)과 머리글 없는 요청은 보고하지 않는다
    TestClient(app).post("/ai/classify", json=_classify_body(), headers={"traceparent": f"00-{TRACE}-{PARENT}-00"})
    TestClient(app).post("/ai/classify", json=_classify_body())
    assert len(collect.spans) == 1


def test_full_queue_drops_and_counts_without_blocking() -> None:
    reporter = observability.ZipkinReporter.__new__(observability.ZipkinReporter)
    import queue
    reporter.spans = queue.Queue(maxsize=1)
    before = observability.SPANS_DROPPED.labels(reason="QUEUE_FULL")._value.get()
    reporter.report({"id": "a"})
    reporter.report({"id": "b"})
    assert observability.SPANS_DROPPED.labels(reason="QUEUE_FULL")._value.get() == before + 1
