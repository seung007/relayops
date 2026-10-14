"""고객 누적 요약 Gemini Provider(D59, CONTRACTS 10.3·10.7). 실제 Gemini는 부르지 않고 가짜 모델 응답으로
형식 검사(422)·장애(503)·인용이 입력 ID만 쓰도록 한 입력 구성을 확인한다. 인용 범위 거부는 Java 시험(CustomerSummaryValidateTest·Stage2IntegrationTest)."""

import pytest
from fastapi.testclient import TestClient

from app.main import app, summary_provider
from app.summary.gemini import GeminiSummaryProvider

BODY = {"customerRef": "김*수", "asOf": "2026-03-01T00:00:00+09:00",
        "cases": [{"caseId": 7, "closedAt": "2026-02-01T00:00:00Z", "summary": "배송 지연 안내", "resolution": "CONFIRMED_RESOLVED"}],
        "observations": [{"sourceId": 3, "sourceType": "PRODUCT_REVIEW", "quote": "전원이 안 켜져요", "subject": "PRODUCT",
                          "attribute": "DEFECT", "sentiment": "NEGATIVE"}]}


class FakeModel:
    """`with_structured_output(schema).invoke(prompt)`만 흉내 낸다. 받은 프롬프트를 남긴다."""

    def __init__(self, reply):
        self.reply = reply
        self.prompts: list[str] = []

    def with_structured_output(self, schema):
        fake = self

        class Bound:
            def invoke(self, prompt):
                fake.prompts.append(prompt)
                if isinstance(fake.reply, Exception):
                    raise fake.reply
                return schema.model_validate(fake.reply)

        return Bound()


def call(reply):
    model = FakeModel(reply)
    app.dependency_overrides[summary_provider] = lambda: GeminiSummaryProvider(model=model, model_name="fake-gemini")
    try:
        return TestClient(app).post("/ai/customers/summary", json=BODY), model
    finally:
        app.dependency_overrides.clear()


def line(text="배송 지연 문의 뒤 해결 확인", citations=("case:7",)):
    return {"text": text, "citations": list(citations)}


def test_valid_reply_is_returned_with_gemini_metadata_and_prompt_lists_only_input_ids():
    response, model = call({"situation": [line()], "problems": [line("전원 불량 후기", ["source:3"])], "outcomes": [line()]})
    assert response.status_code == 200
    payload = response.json()
    assert (payload["provider"], payload["model"], payload["promptVersion"]) == ("gemini", "fake-gemini", "customer-summary-v1")
    assert payload["problems"][0]["citations"] == ["source:3"] and payload["needs"] == []
    prompt = model.prompts[0]
    assert "case:7" in prompt and "source:3" in prompt
    for forbidden in ("VIP", "세그먼트", "고객 가치 점수"):
        assert forbidden not in prompt.split("고객 의견 조각")[1]


def test_more_than_five_lines_is_schema_error_422():
    response, _ = call({"situation": [line() for _ in range(6)]})
    assert response.status_code == 422
    assert response.json()["error"]["code"] == "INVALID_AI_OUTPUT"


def test_blank_text_is_schema_error_422():
    response, _ = call({"needs": [line("   ")]})
    assert response.status_code == 422


def test_malformed_reply_is_schema_error_422():
    response, _ = call({"situation": [{"citations": ["case:7"]}]})
    assert response.status_code == 422


def test_out_of_input_citation_passes_python_and_is_left_to_java():
    response, _ = call({"situation": [line(citations=["case:999"])]})
    assert response.status_code == 200 and response.json()["situation"][0]["citations"] == ["case:999"]


def test_provider_failure_is_503():
    response, _ = call(TimeoutError("deadline"))
    assert response.status_code == 503 and response.json()["detail"]["error"]["code"] == "PROVIDER_FAILURE"


def test_gemini_without_key_is_503(monkeypatch):
    monkeypatch.setenv("VOC_AI_PROVIDER", "gemini")
    monkeypatch.delenv("GEMINI_API_KEY", raising=False)
    response = TestClient(app).post("/ai/customers/summary", json=BODY)
    assert response.status_code == 503


@pytest.mark.parametrize("provider,expected", [("local", "RuleSummary"), ("world-gold", "RuleSummary")])
def test_non_gemini_settings_keep_rule_baseline(monkeypatch, provider, expected):
    from app.summary.rules import build_summary_provider
    monkeypatch.setenv("VOC_AI_PROVIDER", provider)
    assert type(build_summary_provider()).__name__ == expected
