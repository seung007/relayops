"""관측(무료 배포 최종 보강 R5): 지표·구조화 접근 로그·호출 추적.

- 지표는 업무 포트(8000)가 아니라 RELAYOPS_AI_METRICS_PORT의 별도 내부 포트에서만 낸다. 값이 없으면 지표 서버를 띄우지 않는다.
- 이름표는 경로 틀(route)·방법·상태·작업·결과·모델 판처럼 정해진 값만 쓴다. 회사·고객·요청 번호·원래 주소는 이름표에 넣지 않는다.
- 접근 로그는 한 줄 JSON(시각·서비스·수준·사건·경로 틀·상태·걸린 시간·requestId·traceId). 본문·질의어·토큰·머리글 값은 남기지 않는다.
- 추적: Java가 보낸 W3C traceparent를 이어 서버 span을 Zipkin에 보고한다. 큐 1,000개를 넘으면 버리고 그 수를 지표로 센다.
  보고는 별도 스레드가 하므로 Zipkin이 느리거나 죽어도 요청은 기다리지 않는다.
"""
from __future__ import annotations

import json
import logging
import os
import queue
import re
import secrets
import sys
import threading
import time
import urllib.request
from typing import Any

from prometheus_client import CollectorRegistry, Counter, Gauge, Histogram, start_http_server

REGISTRY = CollectorRegistry(auto_describe=True)
BUCKETS = (0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1.0, 2.5, 5.0, 10.0)

HTTP_REQUESTS = Counter("relayops_ai_http_requests", "HTTP 요청 수", ["route", "method", "status"], registry=REGISTRY)
HTTP_SECONDS = Histogram("relayops_ai_http_request_duration_seconds", "HTTP 요청 시간", ["route", "method"], buckets=BUCKETS,
                         registry=REGISTRY)
INFERENCE_SECONDS = Histogram("relayops_ai_inference_duration_seconds", "추론 시간(상담 유형 제안)", ["task"], buckets=BUCKETS,
                              registry=REGISTRY)
INFERENCES = Counter("relayops_ai_inferences", "추론 결과(채택·기각)", ["task", "result", "model_version"], registry=REGISTRY)
POLICY_SEARCH_SECONDS = Histogram("relayops_ai_policy_search_duration_seconds", "정책 검색 시간", buckets=BUCKETS, registry=REGISTRY)
POLICY_SEARCHES = Counter("relayops_ai_policy_searches", "정책 검색 결과", ["result"], registry=REGISTRY)
MODEL_INFO = Gauge("relayops_ai_model_loaded", "상담 유형 모델 묶음이 실렸는가(1) 규칙 판으로 돌아갔는가(0)", ["model_version"],
                   registry=REGISTRY)
SPANS_REPORTED = Counter("relayops_ai_zipkin_spans_reported", "Zipkin에 보낸 span 수", registry=REGISTRY)
SPANS_DROPPED = Counter("relayops_ai_zipkin_spans_dropped", "버린 span 수(큐 넘침·보고 실패)", ["reason"], registry=REGISTRY)

_TRACEPARENT = re.compile(r"^00-([0-9a-f]{32})-([0-9a-f]{16})-([0-9a-f]{2})$")
_REQUEST_ID = re.compile(r"^[0-9a-fA-F-]{8,64}$")
_log = logging.getLogger("relayops.ai.access")


def _setup_log() -> None:
    if _log.handlers:
        return
    handler = logging.StreamHandler(sys.stdout)
    handler.setFormatter(logging.Formatter("%(message)s"))
    _log.addHandler(handler)
    _log.setLevel(logging.INFO)
    _log.propagate = False


def log_event(level: str, event: str, **fields: Any) -> None:
    record = {"ts": time.strftime("%Y-%m-%dT%H:%M:%S", time.gmtime()) + f".{int(time.time() * 1000) % 1000:03d}Z",
              "service": "relayops-ai", "level": level, "event": event}
    record.update({key: value for key, value in fields.items() if value is not None})
    _log.log(logging.ERROR if level == "ERROR" else logging.WARNING if level == "WARN" else logging.INFO, json.dumps(record, ensure_ascii=False))


class ZipkinReporter:
    """span을 모아 1초마다(또는 100개마다) Zipkin v2 JSON으로 보낸다. 넘치거나 실패하면 버리고 센다."""

    def __init__(self, endpoint: str, max_queue: int = 1000) -> None:
        self.endpoint = endpoint
        self.spans: queue.Queue[dict[str, Any]] = queue.Queue(maxsize=max_queue)
        threading.Thread(target=self._run, name="zipkin-reporter", daemon=True).start()

    def report(self, span: dict[str, Any]) -> None:
        try:
            self.spans.put_nowait(span)
        except queue.Full:
            SPANS_DROPPED.labels(reason="QUEUE_FULL").inc()

    def _run(self) -> None:
        while True:
            batch = [self.spans.get()]
            deadline = time.monotonic() + 1.0
            while len(batch) < 100 and time.monotonic() < deadline:
                try:
                    batch.append(self.spans.get(timeout=max(0.0, deadline - time.monotonic())))
                except queue.Empty:
                    break
            try:
                request = urllib.request.Request(self.endpoint, data=json.dumps(batch).encode(), method="POST",
                                                 headers={"Content-Type": "application/json"})
                # 내부 주소만 부른다. 사내 프록시 환경 변수를 따르지 않게 직접 연결한다.
                opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
                with opener.open(request, timeout=2) as response:
                    response.read()
                SPANS_REPORTED.inc(len(batch))
            except Exception as failure:  # 관측 백엔드 장애는 업무에 번지지 않게 세기만 한다
                SPANS_DROPPED.labels(reason="SEND_FAILED").inc(len(batch))
                log_event("WARN", "zipkin_report_failed", error=type(failure).__name__, spans=len(batch))


_reporter: ZipkinReporter | None = None


def start() -> None:
    """프로그램 시작 때 한 번. 지표는 RELAYOPS_AI_METRICS_PORT가 있을 때, 추적은 RELAYOPS_TRACING_ENABLED=true이고 Zipkin 주소가 있을 때만 켠다(Java와 같은 스위치)."""
    global _reporter
    _setup_log()
    port = os.getenv("RELAYOPS_AI_METRICS_PORT")
    if port:
        start_http_server(int(port), addr=os.getenv("RELAYOPS_AI_METRICS_ADDR", "0.0.0.0"), registry=REGISTRY)
    endpoint = os.getenv("RELAYOPS_ZIPKIN_ENDPOINT")
    if os.getenv("RELAYOPS_TRACING_ENABLED", "false").lower() == "true" and endpoint and _reporter is None:
        _reporter = ZipkinReporter(endpoint)


def model_loaded(version: str, loaded: bool) -> None:
    MODEL_INFO.clear()
    MODEL_INFO.labels(model_version=version).set(1 if loaded else 0)


class ObservabilityMiddleware:
    """순수 ASGI 미들웨어. 경로 틀은 라우팅이 끝난 뒤 scope["route"]에서 읽는다(맞는 경로가 없으면 UNMATCHED)."""

    def __init__(self, app: Any) -> None:
        self.app = app

    async def __call__(self, scope: dict[str, Any], receive: Any, send: Any) -> None:
        if scope["type"] != "http":
            await self.app(scope, receive, send)
            return
        started = time.perf_counter()
        start_us = int(time.time() * 1_000_000)
        headers = {key.decode("latin-1").lower(): value.decode("latin-1") for key, value in scope.get("headers", [])}
        parent = _TRACEPARENT.match(headers.get("traceparent", ""))
        request_id = headers.get("x-request-id")
        request_id = request_id if request_id and _REQUEST_ID.match(request_id) else None
        status = {"code": 500}

        async def capture(message: dict[str, Any]) -> None:
            if message["type"] == "http.response.start":
                status["code"] = message["status"]
            await send(message)

        try:
            await self.app(scope, receive, capture)
        finally:
            elapsed = time.perf_counter() - started
            route_obj = scope.get("route")
            route = getattr(route_obj, "path", None) or "UNMATCHED"
            method = scope.get("method", "GET")
            HTTP_REQUESTS.labels(route=route, method=method, status=str(status["code"])).inc()
            HTTP_SECONDS.labels(route=route, method=method).observe(elapsed)
            trace_id = parent.group(1) if parent else None
            if parent and _reporter is not None and int(parent.group(3), 16) & 1:
                _reporter.report({"traceId": trace_id, "parentId": parent.group(2), "id": secrets.token_hex(8), "kind": "SERVER",
                                  "name": f"{method.lower()} {route}", "timestamp": start_us, "duration": max(1, int(elapsed * 1_000_000)),
                                  "localEndpoint": {"serviceName": "relayops-ai"},
                                  "tags": {"http.method": method, "http.route": route, "http.status_code": str(status["code"])}})
            if route != "/health":
                log_event("ERROR" if status["code"] >= 500 else "INFO", "http_request", route=route, method=method, status=status["code"],
                          durationMs=round(elapsed * 1000, 1), requestId=request_id, traceId=trace_id)
