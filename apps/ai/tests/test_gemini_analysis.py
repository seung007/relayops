"""상담 분석 Gemini Provider 프롬프트 v3·v4 (ADR-052). 실제 Gemini는 부르지 않고 가짜 모델 응답으로
출력 형식(sentimentSignals 허용값 강제)과 프롬프트에 들어간 기준을 확인한다."""

import json

import pytest
from pydantic import ValidationError

from app.analysis.checks import ALLOWED_SIGNALS, CheckFailure, check
from app.analysis.providers.gemini import (
    PROMPT_V3, PROMPT_V4, GeminiDraft, GeminiDraftV4, GeminiProvider)
from app.evaluation.support_analysis import DEFAULT_CASES, to_request

REPLY = {"summary": "고객이 배송 상황을 물었다.", "intent": "SHIPPING_STATUS", "cs_type": "UNKNOWN", "confidence": 0.9,
         "sentiment": "NEUTRAL", "sentiment_signals": [], "signal_message_ids": [], "risk_level": "LOW",
         "recommended_action": "ESCALATE", "requires_approval": False, "draft_response": "확인 후 안내드리겠습니다."}


class FakeModel:
    """`with_structured_output(schema).invoke(prompt)`만 흉내 낸다. 받은 스키마와 프롬프트를 남긴다."""

    def __init__(self, reply):
        self.reply = reply
        self.prompts: list[str] = []
        self.schemas: list[type] = []

    def with_structured_output(self, schema):
        fake = self
        fake.schemas.append(schema)

        class Bound:
            def invoke(self, prompt):
                fake.prompts.append(prompt)
                return schema.model_validate(fake.reply)

        return Bound()


def provider(monkeypatch, version, reply=REPLY):
    monkeypatch.setenv("GEMINI_API_KEY", "test-key-not-real")
    monkeypatch.delenv("GEMINI_PROMPT_VERSION", raising=False)
    built = GeminiProvider(prompt_version=version)
    built.model = FakeModel(reply)
    return built


def first_case(case_id="SHIP-01"):
    cases = json.loads(DEFAULT_CASES.read_text(encoding="utf-8"))
    return to_request(next(case for case in cases if case["id"] == case_id))


def test_default_prompt_stays_v3_and_env_selects_v4(monkeypatch):
    monkeypatch.setenv("GEMINI_API_KEY", "test-key-not-real")
    monkeypatch.delenv("GEMINI_PROMPT_VERSION", raising=False)
    assert GeminiProvider().prompt_version == PROMPT_V3
    monkeypatch.setenv("GEMINI_PROMPT_VERSION", PROMPT_V4)
    assert GeminiProvider().prompt_version == PROMPT_V4
    monkeypatch.setenv("GEMINI_PROMPT_VERSION", "support-analysis-v9")
    with pytest.raises(RuntimeError):
        GeminiProvider()


def test_v3_keeps_free_text_signal_schema_and_prompt(monkeypatch):
    # v3 결과를 다시 낼 수 있게 v3 출력 형식·프롬프트는 바꾸지 않는다
    built = provider(monkeypatch, PROMPT_V3)
    result = built.analyze(*first_case())
    assert built.model.schemas == [GeminiDraft]
    assert result.prompt_version == PROMPT_V3
    prompt = built.model.prompts[0]
    assert "riskLevel 기준" not in prompt and "REPEATED_PUNCTUATION" not in prompt


def test_v4_prompt_carries_risk_action_and_signal_criteria(monkeypatch):
    built = provider(monkeypatch, PROMPT_V4)
    result = built.analyze(*first_case())
    assert built.model.schemas == [GeminiDraftV4]
    assert result.prompt_version == PROMPT_V4
    prompt = built.model.prompts[0]
    # ADR-052 D1 위험도 3등급, D2 행동 기준(D2-a: 주문을 특정할 수 없는 취소 요청은 ASK_CUSTOMER_INFO), D3 신호 허용값
    for text in ("HIGH: 고객이 거래 변경", "MEDIUM:", "LOW:", "감정 표현은 위험도를 올리지 않는다",
                 "취소 요청, 주문을 특정할 수 없음(입력에 주문 없음): ASK_CUSTOMER_INFO",
                 "취소 불가 상태(출고·이미 취소·입금 대기 등): ESCALATE",
                 "ANSWER_WITH_POLICY는 고객이 정책 자체를 물을 때만 쓴다", "없으면 빈 목록"):
        assert text in prompt
    for signal in ALLOWED_SIGNALS:
        assert signal in prompt


def test_v4_output_schema_enforces_signal_enum():
    schema = GeminiDraftV4.model_json_schema()
    items = schema["properties"]["sentiment_signals"]["items"]
    enum = schema["$defs"][items["$ref"].rsplit("/", 1)[-1]]["enum"]
    assert set(enum) == ALLOWED_SIGNALS
    # v3 형식은 자유 문자열이었다(형식 실패 2건의 원인, SUPPORT_ANALYSIS_EVALUATION 6.3)
    assert GeminiDraft.model_json_schema()["properties"]["sentiment_signals"]["items"] == {"type": "string"}


def test_v4_rejects_customer_sentence_as_signal_instead_of_dropping_it(monkeypatch):
    # 허용 외 값은 조용히 버리지 않고 형식 실패로 드러낸다(ADR-052 D3 기각안)
    built = provider(monkeypatch, PROMPT_V4, {**REPLY, "sentiment_signals": ["왜 아직도 안 와요"]})
    with pytest.raises(ValidationError):
        built.analyze(*first_case())


def test_v4_allowed_signals_pass_contract_checks(monkeypatch):
    request, evidence = first_case()
    reply = {**REPLY, "sentiment_signals": ["REPEATED_PUNCTUATION"], "signal_message_ids": [request.messages[0].id]}
    result = provider(monkeypatch, PROMPT_V4, reply).analyze(request, evidence)
    assert result.sentiment_signals == ["REPEATED_PUNCTUATION"]
    check(request, result)


def test_v3_free_text_signal_still_fails_schema_check(monkeypatch):
    request, evidence = first_case()
    result = provider(monkeypatch, PROMPT_V3, {**REPLY, "sentiment_signals": ["왜 아직도 안 와요"]}).analyze(
        request, evidence)
    with pytest.raises(CheckFailure) as failure:
        check(request, result)
    assert failure.value.stage == "SCHEMA"


def test_v4_request_to_gemini_carries_signal_enum(monkeypatch):
    # 네트워크 없이 LangChain이 Gemini에 보낼 응답 스키마(response_json_schema)를 확인한다
    monkeypatch.setenv("GEMINI_API_KEY", "test-key-not-real")
    bound = GeminiProvider(prompt_version=PROMPT_V4).model.with_structured_output(GeminiDraftV4)
    schema = json.dumps(bound.first.kwargs["response_json_schema"], ensure_ascii=False)
    assert all(signal in schema for signal in ALLOWED_SIGNALS)
