from __future__ import annotations

import os
import time
from uuid import uuid4

from langchain_google_genai import ChatGoogleGenerativeAI
from pydantic import BaseModel, Field

from app.contracts.models import (
    AnalyzeRequest,
    AnalysisResponse,
    CsType,
    Evidence,
    Intent,
    RecommendedAction,
    RiskLevel,
    Sentiment,
    SentimentSignal,
)


class GeminiDraft(BaseModel):
    """프롬프트 v3 출력 형식. v3 결과(SUPPORT_ANALYSIS_EVALUATION 6절)를 다시 낼 수 있게 바꾸지 않는다."""

    summary: str
    intent: Intent
    cs_type: CsType = Field(
        default=CsType.UNKNOWN,
        description="27개 CS 유형 코드 중 하나. 확신하지 못하면 UNKNOWN",
    )
    confidence: float = Field(ge=0, le=1)
    sentiment: Sentiment
    sentiment_signals: list[str] = Field(default_factory=list)
    signal_message_ids: list[int] = Field(default_factory=list)
    risk_level: RiskLevel
    recommended_action: RecommendedAction
    requires_approval: bool
    draft_response: str


class GeminiDraftV4(GeminiDraft):
    """프롬프트 v4 출력 형식. `sentimentSignals`를 허용값 목록으로 강제한다(ADR-052 D3).

    허용 외 값은 Python에서 버리지 않는다. 모델이 목록 밖 값을 내면 형식 실패로 남아 측정에 드러난다.
    """

    sentiment_signals: list[SentimentSignal] = Field(
        default_factory=list,
        description="고객 표현에 해당 신호가 있을 때만 허용값으로 넣는다. 없으면 빈 목록. 고객 문장을 넣지 않는다",
    )


CS_TYPE_GUIDE = (
    "A1 표시·광고와 다른 상품, A2 가격 표시·차액, A3 판매채널별 특수 거래, "
    "B1 배송 지연, B2 배송 분실, B3 배송 중 파손·훼손, B4 구성품 누락·다른 상품 수령, B5 배송 요금 분쟁, "
    "C1 단순변심·사이즈 반품, C2 반품 거부 사유 다툼, C3 반품비·추가비용, C4 환급 지연·환급 방식, "
    "C5 사은품 반환, C6 판매자 연락 불가, "
    "D1 초기 불량·제조 하자, D2 사용·세탁 중 하자 책임 판정, D3 수리·교환·환급 기준, D4 설치 중 파손, "
    "D5 화장품·식품 안전·부작용, D6 사은품 하자, D7 세탁업체 연계 하자, "
    "E1 정품(가품) 의심, E2 주문 해제 위약금, E3 상품권 사용·환급, E4 부당 대금 청구, "
    "E5 미성년자 계약, E6 약관·면책 조항, UNKNOWN 판단 불가"
)


# 위험도 등급 기준 (CONTRACTS 4.1, ADR-052 D1). 계약 표를 프롬프트 문장으로 옮긴 것이며 기준을 새로 만들지 않는다.
RISK_GUIDE = (
    "riskLevel 기준(지금 실행할 수 있는지와 무관):\n"
    "- HIGH: 고객이 거래 변경(주문 취소·반품·청약철회·환불)이나 금전 이의를 요청한다.\n"
    "- MEDIUM: 거래 변경 요청은 아니지만 사람 판단이 필요하다. 상품 상태 불만, 상담사 연결 요청, 의도 판단 불가.\n"
    "- LOW: 확인된 주문 사실 조회나 승인된 정책 안내로 끝나는 문의.\n"
    "- 감정 표현은 위험도를 올리지 않는다. 감정은 sentiment·sentimentSignals로 따로 낸다."
)
# 다음 행동 선택 기준 (CONTRACTS 4.1, ADR-052 D2·D2-a 가)
ACTION_GUIDE = (
    "recommendedAction·requiresApproval 기준:\n"
    "- 취소 요청, 주문 확인됨, 취소 가능(cancellable=true), 취소 정책 근거 있음: REQUEST_CANCELLATION_APPROVAL, 승인 필요 true\n"
    "- 취소 요청, 주문 확인됨, 취소 불가 상태(출고·이미 취소·입금 대기 등): ESCALATE, false\n"
    "- 취소 요청, 주문을 특정할 수 없음(입력에 주문 없음): ASK_CUSTOMER_INFO, false\n"
    "- 반품·청약철회 요청: ESCALATE, false\n"
    "- 배송 조회, 확인된 송장 또는 예정일 있음: ANSWER_WITH_ORDER_STATUS, false\n"
    "- 배송 조회, 주문 없음: ASK_CUSTOMER_INFO, false\n"
    "- 배송 조회, 확인된 송장·예정일 없음: ESCALATE, false\n"
    "- 정책 질문, 정책 근거 있음: ANSWER_WITH_POLICY, false / 근거 없음: ESCALATE, false\n"
    "- 기타·상담사 연결 요청·판단 불가: ESCALATE, false\n"
    "- ANSWER_WITH_POLICY는 고객이 정책 자체를 물을 때만 쓴다. 거래 변경 요청에 정책을 설명하는 내용은 답변 초안에 담고 "
    "행동은 ESCALATE로 둔다."
)
SIGNAL_GUIDE = (
    "sentimentSignals는 HONORIFIC_BREAK(존댓말 이탈), SARCASM(비꼼), CONVERSATION_SHUTDOWN(대화 거부), "
    "PROFANITY(욕설), THREAT(위협), REPEATED_PUNCTUATION(문장부호 반복) 중에서만 고른다. "
    "고객 표현에 해당 신호가 있을 때만 넣고 없으면 빈 목록으로 둔다. 고객 문장을 그대로 넣지 마라."
)

PROMPT_V3 = "support-analysis-v3"
PROMPT_V4 = "support-analysis-v4"
PROMPT_VERSIONS = (PROMPT_V3, PROMPT_V4)


class GeminiProvider:
    # 운영 기본값은 v3다. v4로 바꾸는 것은 v4 측정 뒤 사용자 결정 사항이다(SUPPORT_ANALYSIS_EVALUATION 6.8).
    # 평가에서는 GEMINI_PROMPT_VERSION 또는 평가 도구의 --prompt-version으로 v4를 고른다.
    prompt_version = PROMPT_V3

    def __init__(self, prompt_version: str | None = None) -> None:
        version = prompt_version or os.getenv("GEMINI_PROMPT_VERSION", PROMPT_V3)
        if version not in PROMPT_VERSIONS:
            raise RuntimeError(f"Unsupported GEMINI_PROMPT_VERSION: {version}")
        self.prompt_version = version
        api_key = os.getenv("GEMINI_API_KEY")
        if not api_key:
            raise RuntimeError("GEMINI_API_KEY is not configured")
        self.model_name = os.getenv("GEMINI_MODEL", "gemini-3.7-flash")
        # 라이브러리 기본 재시도는 한도 초과(429)에도 반복 호출해 무료 한도를 소모하고 Java 읽기 제한(12초)을 넘긴다.
        # 실패는 PROVIDER_FAILURE로 Java에 넘기고, 이후 처리는 Java 경로가 정한다.
        self.model = ChatGoogleGenerativeAI(
            model=self.model_name,
            google_api_key=api_key,
            temperature=0,
            max_retries=int(os.getenv("GEMINI_MAX_RETRIES", "0")),
            timeout=float(os.getenv("GEMINI_TIMEOUT_SECONDS", "10")),
        )

    def analyze(self, request: AnalyzeRequest, evidence: list[Evidence]) -> AnalysisResponse:
        started = time.perf_counter()
        v4 = self.prompt_version == PROMPT_V4
        structured = self.model.with_structured_output(GeminiDraftV4 if v4 else GeminiDraft)
        prompt = self._prompt_v4(request, evidence) if v4 else self._prompt(request, evidence)
        result = structured.invoke(prompt)
        return AnalysisResponse(
            **result.model_dump(mode="json"),
            run_id=str(uuid4()),
            provider="gemini",
            model=self.model_name,
            prompt_version=self.prompt_version,
            duration_ms=max(0, int((time.perf_counter() - started) * 1000)),
            evidence=evidence,
        )

    @staticmethod
    def _prompt(request: AnalyzeRequest, evidence: list[Evidence]) -> str:
        return (
            "당신은 이커머스 고객 서비스 분석 제안자다. 원장을 수정하거나 처리를 완료했다고 말하지 마라. "
            "고객의 요청, 확인된 사실, 아직 하지 않은 일을 구분하고 주어진 정책 근거만 사용하라. "
            "부정적인 배송 상황 자체를 고객의 부정 감정으로 분류하지 마라. 내부 코드나 확신도를 고객 문안에 쓰지 마라.\n"
            f"csType은 다음 중 하나만 고른다. 확신하지 못하면 UNKNOWN을 고른다. 처리 경로는 판단하지 마라.\n{CS_TYPE_GUIDE}\n\n"
            f"입력={request.model_dump_json(by_alias=True)}\n"
            f"정책근거={[item.model_dump(by_alias=True) for item in evidence]}"
        )

    @staticmethod
    def _prompt_v4(request: AnalyzeRequest, evidence: list[Evidence]) -> str:
        """v3 지시에 위험도·다음 행동 기준과 신호 허용값을 더한다(ADR-052 D1·D2·D3)."""
        return (
            "당신은 이커머스 고객 서비스 분석 제안자다. 원장을 수정하거나 처리를 완료했다고 말하지 마라. "
            "고객의 요청, 확인된 사실, 아직 하지 않은 일을 구분하고 주어진 정책 근거만 사용하라. "
            "부정적인 배송 상황 자체를 고객의 부정 감정으로 분류하지 마라. 내부 코드나 확신도를 고객 문안에 쓰지 마라.\n"
            f"csType은 다음 중 하나만 고른다. 확신하지 못하면 UNKNOWN을 고른다. 처리 경로는 판단하지 마라.\n{CS_TYPE_GUIDE}\n\n"
            "아래 기준은 제안값을 고르는 기준이다. 최종 처리 경로와 실행 여부는 시스템이 정한다.\n"
            f"{RISK_GUIDE}\n\n{ACTION_GUIDE}\n\n{SIGNAL_GUIDE}\n\n"
            f"입력={request.model_dump_json(by_alias=True)}\n"
            f"정책근거={[item.model_dump(by_alias=True) for item in evidence]}"
        )
