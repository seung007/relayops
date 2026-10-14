"""MVP 2 첫 조각 Python 쪽 (CONTRACTS 9.2, TEST-PLAN 4.4)."""

from __future__ import annotations

import json
from types import SimpleNamespace

import pytest
from fastapi.testclient import TestClient
from langchain_core.exceptions import OutputParserException

from app.evaluation.voc_observations import (
    DEFAULT_CASES, case_text, gold, java_checks, match, metrics, taxonomy_payload)
from app.main import app, voc_provider
from app.voc.gemini import GeminiVocDraft, GeminiVocItem, GeminiVocProvider, GeminiWholeLabel
from app.voc.local_baseline import LocalVocBaseline
from app.voc.models import Taxonomy, VocObservation, VocRequest, VocResponse
from app.voc.spans import locate

TAXONOMY = taxonomy_payload()
COMPOUND = "맛은 좋은데 포장이 터져서 왔어요"


def request(text: str, maximum: int = 10) -> VocRequest:
    return VocRequest.model_validate({"sourceId": 1, "text": text, "taxonomy": TAXONOMY, "maxObservations": maximum})


def labels(response: VocResponse) -> list[tuple]:
    return [(item.span_start, item.span_end, item.quote, item.subject_type, item.attribute, item.polarity)
            for item in response.observations]


# ── 원문 구간 계산 ─────────────────────────────────────────────────────

def test_locate_uses_code_points_and_leftmost_unused_occurrence() -> None:
    text = "👍 좋아요\n\n좋아요"
    assert locate(text, ["좋아요", "좋아요", "좋아요"]) == [(2, 5), (7, 10), (2, 5)]
    assert locate(text, ["없는 문장", "좋아요 "]) == [None, None]  # 고치지 않으므로 공백 하나만 달라도 못 찾는다


# ── Local Baseline ─────────────────────────────────────────────────────

def test_baseline_reproduces_contract_example() -> None:
    assert labels(LocalVocBaseline().extract(request(COMPOUND))) == [
        (0, 6, "맛은 좋은데", "PRODUCT", "QUALITY", "POSITIVE"),
        (7, 18, "포장이 터져서 왔어요", "PACKAGING", "DAMAGE", "NEGATIVE"),
    ]


def test_baseline_handles_no_opinion_negation_and_message_boundary() -> None:
    baseline = LocalVocBaseline()
    assert baseline.extract(request("네")).observations == []
    assert labels(baseline.extract(request("맛은 나쁘지 않아요 🙂")))[0][5] == "POSITIVE"
    assert labels(baseline.extract(request("맛이 좋지 않네요")))[0][5] == "NEGATIVE"
    # "좋진 않네요"(지는 → 진 줄임)는 voc-rules-v1이 놓친다. 확인용 평가 뒤 규칙을 고치지 않으려고 한계로 남긴다
    crossing = labels(baseline.extract(request("결제하려고 하는데\n\n카드 결제가 계속 실패해요")))
    assert crossing == [(0, 25, "결제하려고 하는데\n\n카드 결제가 계속 실패해요", "ORDER", "PAYMENT", "NEGATIVE")]


def test_baseline_whole_text_mode_and_unknown_labels() -> None:
    whole = labels(LocalVocBaseline().extract(request(COMPOUND, maximum=1)))
    assert whole == [(0, 18, COMPOUND, "PRODUCT", "QUALITY", "POSITIVE")]
    narrow = dict(TAXONOMY, subjects=[subject for subject in TAXONOMY["subjects"] if subject["code"] == "PACKAGING"])
    only_packaging = LocalVocBaseline().extract(
        VocRequest.model_validate({"text": COMPOUND, "taxonomy": narrow}))
    assert [item.subject_type for item in only_packaging.observations] == ["PACKAGING"]


# ── API ───────────────────────────────────────────────────────────────

class FakeProvider:
    def __init__(self, observations: list[VocObservation] | None = None, error: Exception | None = None) -> None:
        self.observations = observations or []
        self.error = error

    def extract(self, voc_request: VocRequest) -> VocResponse:
        if self.error:
            raise self.error
        return VocResponse(provider="fake", model="fake-1", prompt_version="t", taxonomy_version=voc_request.taxonomy.version,
                           observations=self.observations)


@pytest.fixture
def client():
    yield TestClient(app)
    app.dependency_overrides.pop(voc_provider, None)


def body(text: str = COMPOUND, maximum: int = 10) -> dict:
    return {"sourceId": 7, "sourceType": "SUPPORT_REQUEST", "text": text, "context": {"csType": "B3"},
            "taxonomy": TAXONOMY, "maxObservations": maximum}


def test_endpoint_returns_contract_shape_with_local_baseline(client: TestClient, monkeypatch) -> None:
    monkeypatch.setenv("AI_PROVIDER", "local")
    response = client.post("/ai/voc/observations", json=body())
    assert response.status_code == 200
    payload = response.json()
    assert payload["provider"] == "local-baseline"
    assert payload["taxonomyVersion"] == "voc-taxonomy-v1"
    assert payload["observations"][1] == {"spanStart": 7, "spanEnd": 18, "quote": "포장이 터져서 왔어요",
                                          "subjectType": "PACKAGING", "attribute": "DAMAGE", "polarity": "NEGATIVE",
                                          "confidence": 0.5, "severity": None}  # severity는 10.3에서 더한 선택 필드


def test_endpoint_sends_null_span_for_unfound_quote(client: TestClient) -> None:
    unfound = VocObservation(span_start=None, span_end=None, quote="원문에 없는 문장", subject_type="PRODUCT",
                             attribute="QUALITY", polarity="POSITIVE")
    app.dependency_overrides[voc_provider] = lambda: FakeProvider([unfound])
    observation = client.post("/ai/voc/observations", json=body()).json()["observations"][0]
    assert observation["spanStart"] is None and observation["spanEnd"] is None


def test_endpoint_rejects_bad_input_too_many_and_provider_failure(client: TestClient) -> None:
    assert client.post("/ai/voc/observations", json=body(maximum=0)).status_code == 422
    assert client.post("/ai/voc/observations", json=body(text="")).status_code == 422

    two = [VocObservation(span_start=0, span_end=6, quote="맛은 좋은데", subject_type="PRODUCT", attribute="QUALITY",
                          polarity="POSITIVE")] * 2
    app.dependency_overrides[voc_provider] = lambda: FakeProvider(two)
    too_many = client.post("/ai/voc/observations", json=body(maximum=1))
    assert too_many.status_code == 422
    assert too_many.json()["error"]["code"] == "INVALID_AI_OUTPUT"

    app.dependency_overrides[voc_provider] = lambda: FakeProvider(error=TimeoutError("slow"))
    failed = client.post("/ai/voc/observations", json=body())
    assert failed.status_code == 503
    assert failed.json()["detail"]["error"]["code"] == "PROVIDER_FAILURE"

    # 모델 출력이 형식에 맞지 않으면(구조화 출력 해석 실패) Provider 장애가 아니라 형식 오류다
    app.dependency_overrides[voc_provider] = lambda: FakeProvider(error=OutputParserException("missing polarity"))
    malformed = client.post("/ai/voc/observations", json=body())
    assert malformed.status_code == 422
    assert malformed.json()["error"]["code"] == "INVALID_AI_OUTPUT"


def test_harness_stops_on_timeout_and_records_format_errors(tmp_path) -> None:
    from app.evaluation.voc_observations import run
    cases = json.loads(DEFAULT_CASES.read_text(encoding="utf-8"))[:2]
    out = tmp_path / "voc-test.jsonl"
    logs: list[str] = []
    assert run(FakeProvider(error=TimeoutError("read timed out")), cases, out, None, 10, logs.append) == 0
    assert not out.exists() or out.read_text(encoding="utf-8") == ""  # 시간 초과는 기록하지 않는다
    assert run(FakeProvider(error=OutputParserException("bad json")), cases, out, None, 10, logs.append) == 2
    assert {json.loads(line)["status"] for line in out.read_text(encoding="utf-8").splitlines()} == {"INVALID_SCHEMA"}

# ── Gemini Provider (네트워크 없이 모델 응답만 바꿔 끼움) ─────────────────

class FakeModel:
    def __init__(self, result) -> None:
        self.result = result
        self.prompts: list[str] = []

    def with_structured_output(self, schema):
        return SimpleNamespace(invoke=lambda prompt: (self.prompts.append(prompt), self.result)[1])


def gemini(result, monkeypatch) -> tuple[GeminiVocProvider, FakeModel]:
    monkeypatch.setenv("GEMINI_API_KEY", "test-key-not-real")
    provider = GeminiVocProvider()
    provider.model = FakeModel(result)
    return provider, provider.model


def test_gemini_spans_come_from_quotes_not_model_positions(monkeypatch) -> None:
    draft = GeminiVocDraft(observations=[
        GeminiVocItem(quote="포장이 터져서 왔어요", subject_type="PACKAGING", attribute="DAMAGE", polarity="NEGATIVE"),
        GeminiVocItem(quote="포장이 터져서 왔음", subject_type="PACKAGING", attribute="DAMAGE", polarity="NEGATIVE"),
    ])
    provider, model = gemini(draft, monkeypatch)
    result = provider.extract(request(COMPOUND))
    assert [(item.span_start, item.span_end, item.quote) for item in result.observations] == [
        (7, 18, "포장이 터져서 왔어요"), (None, None, "포장이 터져서 왔음")]
    prompt = model.prompts[0]
    assert "voc-taxonomy-v1" in prompt and "REPEAT_EXPLANATION" in prompt and COMPOUND in prompt
    assert "최대 10개" in prompt


def test_gemini_whole_text_mode(monkeypatch) -> None:
    provider, _ = gemini(GeminiWholeLabel(has_opinion=True, subject_type="PACKAGING", attribute="DAMAGE",
                                          polarity="NEGATIVE"), monkeypatch)
    whole = provider.extract(request(COMPOUND, maximum=1)).observations
    assert [(item.span_start, item.span_end, item.quote) for item in whole] == [(0, 18, COMPOUND)]
    provider, _ = gemini(GeminiWholeLabel(has_opinion=False), monkeypatch)
    assert provider.extract(request("네", maximum=1)).observations == []


# ── 정답셋과 평가 ────────────────────────────────────────────────────────

def test_eval_set_composition_and_gold_spans() -> None:
    cases = json.loads(DEFAULT_CASES.read_text(encoding="utf-8"))
    taxonomy = Taxonomy.model_validate(TAXONOMY)
    assert len(cases) == 30
    composition = {}
    for case in cases:
        key = (case["split"], case["category"])
        composition[key] = composition.get(key, 0) + 1
        for item in gold(case):  # 모든 정답 quote가 원문에 있어야 한다
            assert taxonomy.valid(item["subjectType"], item["attribute"], item["polarity"]), case["id"]
            assert case_text(case)[item["spanStart"]:item["spanEnd"]] == item["quote"]
    assert composition == {("dev", "compound"): 10, ("dev", "single"): 7, ("dev", "none"): 2, ("dev", "edge"): 1,
                           ("holdout", "compound"): 5, ("holdout", "single"): 3, ("holdout", "none"): 1,
                           ("holdout", "edge"): 1}
    for split in ("dev", "holdout"):  # 메시지 경계를 넘는 의견이 양쪽에 있다
        assert any("\n\n" in item["quote"] for case in cases if case["split"] == split for item in case["expected"])


def test_java_checks_mirror_contract_9_3() -> None:
    taxonomy = Taxonomy.model_validate(TAXONOMY)
    proposal = lambda start, end, quote, attribute="DAMAGE": {  # noqa: E731
        "spanStart": start, "spanEnd": end, "quote": quote, "subjectType": "PACKAGING", "attribute": attribute,
        "polarity": "NEGATIVE"}
    checked = java_checks(COMPOUND, {"taxonomyVersion": "voc-taxonomy-v1", "observations": [
        proposal(7, 18, "포장이 터져서 왔어요"), proposal(7, 18, "포장이 터졌어요"), proposal(None, None, "x"),
        proposal(7, 18, "포장이 터져서 왔어요", "DELAY"), proposal(7, 18, "포장이 터져서 왔어요")]}, taxonomy, 10)
    assert checked["status"] == "PARTIAL"
    assert [item["reason"] for item in checked["rejected"]] == [
        "VOC_SPAN_MISMATCH", "VOC_SPAN_OUT_OF_RANGE", "VOC_INVALID_LABEL", "VOC_DUPLICATE"]
    assert java_checks(COMPOUND, {"taxonomyVersion": "v0", "observations": []}, taxonomy, 10)["failureCode"] \
        == "VOC_TAXONOMY_MISMATCH"


def test_matching_rule_and_metrics() -> None:
    expected = [{"spanStart": 0, "spanEnd": 10, "subjectType": "A", "attribute": "B", "polarity": "NEGATIVE"},
                {"spanStart": 12, "spanEnd": 20, "subjectType": "C", "attribute": "D", "polarity": "POSITIVE"}]
    predicted = [{"spanStart": 0, "spanEnd": 4, "subjectType": "A", "attribute": "B", "polarity": "POSITIVE"},
                 {"spanStart": 4, "spanEnd": 11, "subjectType": "A", "attribute": "B", "polarity": "NEGATIVE"},
                 {"spanStart": 19, "spanEnd": 30, "subjectType": "C", "attribute": "D", "polarity": "POSITIVE"}]
    # 0~4(겹침 4)와 4~11(겹침 6) 모두 후보지만 큰 겹침이 먼저 짝이 된다. 19~30은 겹침 1이 짧은 쪽 8의 절반 미만
    assert match(expected, predicted) == [(0, 1)]
    record = {"category": "compound", "expected": expected, "predicted": predicted, "pairs": [(0, 1)],
              "proposals": predicted + [{}], "rejected": [{}], "durationMs": 10, "status": "PARTIAL"}
    failed = {"category": "single", "expected": expected[:1], "predicted": [], "pairs": [], "proposals": [],
              "rejected": [], "durationMs": 0, "status": "PROVIDER_ERROR"}
    result = metrics([record, failed])
    assert result["M-44_omissionRate"] == round(2 / 3, 4)  # 실패한 실행의 정답도 누락으로 센다
    assert result["M-45_overSplitRate"] == round(2 / 3, 4)
    assert result["M-46_axisAgreement"] == {"subjectType": 1.0, "attribute": 1.0, "polarity": 1.0}
    assert result["rejectedProposalRate"] == 0.25


def test_harness_keeps_attempt_log_for_stopped_and_recorded_calls(tmp_path) -> None:
    from app.evaluation.support_analysis import attempt_log_path, load_results
    from app.evaluation.voc_observations import run, report
    cases = json.loads(DEFAULT_CASES.read_text(encoding="utf-8"))[:2]
    out = tmp_path / "voc-test.jsonl"
    run(FakeProvider(error=TimeoutError("read timed out")), cases, out, None, 10, lambda _: None)
    run(FakeProvider(error=OSError("429 RESOURCE_EXHAUSTED key=AIzaSyFAKEFAKEFAKEFAKE")), cases, out, None, 10,
        lambda _: None)
    run(FakeProvider(error=OutputParserException("bad json")), cases, out, None, 10, lambda _: None)
    attempts = load_results(attempt_log_path(out))
    assert [item["outcome"] for item in attempts] == ["STOPPED_TIMEOUT", "STOPPED_QUOTA", "INVALID_SCHEMA",
                                                       "INVALID_SCHEMA"]
    assert "AIza" not in attempt_log_path(out).read_text(encoding="utf-8")
    assert "시도 4회" in report(tmp_path, cases)
