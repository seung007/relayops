import json

import pytest

from app.analysis.providers.local_baseline import LocalBaselineProvider
from app.evaluation.support_analysis import (
    DEFAULT_CASES, LEGACY_PROMPT_VERSION, load_results, main, metrics, prompt_version_of, report, result_path, run,
    to_request)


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


V1_CASES = DEFAULT_CASES.parent / "support-analysis-eval.json"
V2_CASES = DEFAULT_CASES.parent / "support-analysis-eval-v2.json"
HOLDOUT_CASES = DEFAULT_CASES.parent / "support-analysis-holdout-draft.json"


def test_eval_set_v2_changes_only_block04_action_and_keeps_v1():
    # ADR-052 D2-a 가: 주문을 특정할 수 없는 취소 요청은 ASK_CUSTOMER_INFO. v1 파일은 그대로 둔다
    v1 = {case["id"]: case for case in json.loads(V1_CASES.read_text(encoding="utf-8"))}
    v2 = {case["id"]: case for case in json.loads(V2_CASES.read_text(encoding="utf-8"))}
    assert v1.keys() == v2.keys()
    changed = [case_id for case_id in v1 if v1[case_id] != v2[case_id]]
    assert changed == ["BLOCK-04"]
    assert v1["BLOCK-04"]["expected"]["recommendedAction"] == "ESCALATE"
    assert v2["BLOCK-04"]["expected"] == {**v1["BLOCK-04"]["expected"], "recommendedAction": "ASK_CUSTOMER_INFO"}
    assert v2["BLOCK-04"]["input"] == v1["BLOCK-04"]["input"]
    # RETURN_WITHDRAWAL 라벨 기준은 ADR-052에 결정이 없어 바꾸지 않는다(결정 필요)
    for case_id in ("BLOCK-05", "OTHER-01"):
        assert v2[case_id]["expected"] == v1[case_id]["expected"]


def test_holdout_draft_is_marked_unreviewed_and_follows_d4_ratio():
    cases = json.loads(HOLDOUT_CASES.read_text(encoding="utf-8"))
    assert len(cases) == 12
    assert all(case["review"]["status"] == "AUTHOR_DRAFT_UNREVIEWED" for case in cases)
    assert all("사람 검토 전에는 보고용 결과로 쓰지 않음" in case["review"]["note"] for case in cases)
    counts = {}
    for case in cases:
        counts[case["category"]] = counts.get(case["category"], 0) + 1
    assert counts == {"CANCELLATION_ALLOWED": 3, "CANCELLATION_BLOCKED": 3, "SHIPPING_STATUS": 2,
                      "POLICY_QUESTION": 2, "OTHER": 2}
    assert any(case["expected"]["intent"] == "RETURN_WITHDRAWAL" for case in cases)
    v2_ids = {case["id"] for case in json.loads(V2_CASES.read_text(encoding="utf-8"))}
    assert not v2_ids & {case["id"] for case in cases}
    for case in cases:  # 모두 평가 도구 입력으로 바뀐다
        to_request(case)
