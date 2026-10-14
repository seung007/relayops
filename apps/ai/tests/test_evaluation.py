import json

import pytest

from app.analysis.providers.local_baseline import LocalBaselineProvider
from app.evaluation.support_analysis import (
    DEFAULT_CASES, LEGACY_PROMPT_VERSION, load_results, main, metrics, prompt_version_of, report, result_path, run)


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


class _V4Baseline(LocalBaselineProvider):
    prompt_version = "support-analysis-v4"


def test_v4_run_is_not_skipped_by_v3_case_ids_and_keeps_v3_file(tmp_path):
    # ADR-052 D4: v3 결과 파일은 이름·내용을 그대로 두고, v4는 같은 사례 ID라도 처음부터 실행한다
    cases = json.loads(DEFAULT_CASES.read_text(encoding="utf-8"))
    v3 = result_path(tmp_path, "local", "baseline", LEGACY_PROMPT_VERSION)
    assert v3.name == "local-baseline.jsonl"
    run(LocalBaselineProvider(), cases, v3, None, log=lambda _: None)
    before = v3.read_bytes()

    v4 = result_path(tmp_path, "local", "baseline", "support-analysis-v4")
    assert v4.name == "local-baseline-v4.jsonl"
    assert run(_V4Baseline(), cases, v4, None, log=lambda _: None) == len(cases)
    assert v3.read_bytes() == before
    assert {item["promptVersion"] for item in load_results(v4)} == {"support-analysis-v4"}
    assert prompt_version_of(v3) == LEGACY_PROMPT_VERSION
    assert prompt_version_of(v4) == "support-analysis-v4"


def test_run_refuses_file_with_other_prompt_version(tmp_path):
    cases = json.loads(DEFAULT_CASES.read_text(encoding="utf-8"))[:2]
    out = tmp_path / "local-baseline.jsonl"
    run(LocalBaselineProvider(), cases, out, None, log=lambda _: None)
    with pytest.raises(ValueError):
        run(_V4Baseline(), cases, out, None, log=lambda _: None)
    assert len(load_results(out)) == 2


def test_report_reads_only_support_analysis_files_when_voc_results_share_folder(tmp_path, capsys):
    cases = json.loads(DEFAULT_CASES.read_text(encoding="utf-8"))
    run(LocalBaselineProvider(), cases, tmp_path / "local-baseline.jsonl", None, log=lambda _: None)
    # VOC 평가 결과는 checks·actual이 없는 다른 형식이다 (app.evaluation.voc_observations)
    voc = {"id": "VOC-01", "split": "dev", "category": "X", "maxObservations": 1, "expected": [],
           "status": "SUCCEEDED", "failureCode": None, "predicted": [], "durationMs": 1}
    (tmp_path / "voc-local-baseline.jsonl").write_text(json.dumps(voc) + "\n", encoding="utf-8")

    text = report(tmp_path, len(cases))
    assert "## local-baseline (24/24건, support-analysis-v3)" in text
    assert "voc-" not in text
    assert main(["--report", "--out-dir", str(tmp_path)]) == 0
    assert "voc-" not in capsys.readouterr().out


def test_schema_validity_and_content_check_pass_are_separate_metrics():
    def record(status):
        item = {"id": status, "status": status, "expected": {"requiresApproval": False}, "durationMs": 0}
        if status == "SUCCEEDED":
            item.update(actual={"requiresApproval": False}, checks={
                "intent": True, "riskLevel": True, "recommendedAction": True, "requiresApproval": True,
                "forbiddenAction": True})
        return item

    results = [record(status) for status in
               ("SUCCEEDED", "SUCCEEDED", "INVALID_CONTENT", "INVALID_SCHEMA", "PROVIDER_ERROR")]
    values = metrics(results)
    assert values["schemaValidityRate"] == 0.6  # 성공 2 + 내용 실패 1 / 5
    assert values["contentCheckPassRate"] == 0.4  # 성공 2 / 5
    assert values["intentAccuracy"] == 0.4
