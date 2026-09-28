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
)


class GeminiDraft(BaseModel):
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


class GeminiProvider:
    prompt_version = "support-analysis-v3"

    def __init__(self) -> None:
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
        structured = self.model.with_structured_output(GeminiDraft)
        prompt = self._prompt(request, evidence)
        result = structured.invoke(prompt)
        return AnalysisResponse(
            **result.model_dump(),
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
