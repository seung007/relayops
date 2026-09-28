import json

import pytest

from app.analysis.providers.local_baseline import LocalBaselineProvider
from app.evaluation.support_analysis import DEFAULT_CASES, load_results, metrics, run


def test_every_eval_case_converts_and_runs_once_with_local_baseline(tmp_path):
    cases = json.loads(DEFAULT_CASES.read_text(encoding="utf-8"))
    out = tmp_path / "local.jsonl"

    assert run(LocalBaselineProvider(), cases, out, None, log=lambda _: None) == len(cases)
    # 이미 기록한 사례는 다시 부르지 않는다 (무료 한도를 날짜별로 나눠 쓰기 위함)
    assert run(LocalBaselineProvider(), cases, out, None, log=lambda _: None) == 0

    results = load_results(out)
    assert {item["id"] for item in results} == {case["id"] for case in cases}
    assert metrics(results)["cases"] == len(cases)


def test_quota_error_stops_without_recording(tmp_path):
    class QuotaProvider:
        calls = 0

        def analyze(self, request, evidence):
            QuotaProvider.calls += 1
            raise RuntimeError("429 RESOURCE_EXHAUSTED")

    cases = json.loads(DEFAULT_CASES.read_text(encoding="utf-8"))[:3]
    out = tmp_path / "gemini.jsonl"

    assert run(QuotaProvider(), cases, out, None, log=lambda _: None) == 0
    assert QuotaProvider.calls == 1  # 한도 초과 뒤 남은 사례를 계속 부르지 않는다
    assert load_results(out) == []


@pytest.mark.parametrize("message", [
    "ConnectError: [Errno 11001] getaddrinfo failed",
    "503 UNAVAILABLE. This model is currently experiencing high demand.",
    "504 DEADLINE_EXCEEDED. Deadline expired before operation could complete.",
])
def test_environment_failures_stop_without_recording(tmp_path, message):
    class BrokenProvider:
        def analyze(self, request, evidence):
            raise OSError(message)

    cases = json.loads(DEFAULT_CASES.read_text(encoding="utf-8"))[:2]
    out = tmp_path / "gemini.jsonl"
    assert run(BrokenProvider(), cases, out, None, log=lambda _: None) == 0
    assert load_results(out) == []


def test_limit_caps_calls_per_run(tmp_path):
    cases = json.loads(DEFAULT_CASES.read_text(encoding="utf-8"))
    out = tmp_path / "local.jsonl"
    assert run(LocalBaselineProvider(), cases, out, 5, log=lambda _: None) == 5
    assert run(LocalBaselineProvider(), cases, out, 5, log=lambda _: None) == 5
    assert len(load_results(out)) == 10
