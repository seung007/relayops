from __future__ import annotations

from datetime import date, datetime
from enum import StrEnum
from typing import Any

from pydantic import BaseModel, ConfigDict, Field
from pydantic.alias_generators import to_camel


class ContractModel(BaseModel):
    model_config = ConfigDict(alias_generator=to_camel, populate_by_name=True)


class Intent(StrEnum):
    ORDER_CANCELLATION = "ORDER_CANCELLATION"
    SHIPPING_STATUS = "SHIPPING_STATUS"
    POLICY_QUESTION = "POLICY_QUESTION"
    RETURN_WITHDRAWAL = "RETURN_WITHDRAWAL"
    OTHER = "OTHER"


class CsType(StrEnum):
    """CS 처리 분류 27유형 + UNKNOWN. 경로는 Java가 cs-route-map.yaml로 정한다."""

    A1 = "A1"
    A2 = "A2"
    A3 = "A3"
    B1 = "B1"
    B2 = "B2"
    B3 = "B3"
    B4 = "B4"
    B5 = "B5"
    C1 = "C1"
    C2 = "C2"
    C3 = "C3"
    C4 = "C4"
    C5 = "C5"
    C6 = "C6"
    D1 = "D1"
    D2 = "D2"
    D3 = "D3"
    D4 = "D4"
    D5 = "D5"
    D6 = "D6"
    D7 = "D7"
    E1 = "E1"
    E2 = "E2"
    E3 = "E3"
    E4 = "E4"
    E5 = "E5"
    E6 = "E6"
    UNKNOWN = "UNKNOWN"


class Sentiment(StrEnum):
    POSITIVE = "POSITIVE"
    NEUTRAL = "NEUTRAL"
    NEGATIVE = "NEGATIVE"


class SentimentSignal(StrEnum):
    """`sentimentSignals` 허용값 (CONTRACTS 4.1). 프롬프트 v4부터 Gemini 출력 형식에서 강제한다(ADR-052 D3)."""

    HONORIFIC_BREAK = "HONORIFIC_BREAK"
    SARCASM = "SARCASM"
    CONVERSATION_SHUTDOWN = "CONVERSATION_SHUTDOWN"
    PROFANITY = "PROFANITY"
    THREAT = "THREAT"
    REPEATED_PUNCTUATION = "REPEATED_PUNCTUATION"


class RiskLevel(StrEnum):
    LOW = "LOW"
    MEDIUM = "MEDIUM"
    HIGH = "HIGH"


class RecommendedAction(StrEnum):
    ANSWER_WITH_ORDER_STATUS = "ANSWER_WITH_ORDER_STATUS"
    ANSWER_WITH_POLICY = "ANSWER_WITH_POLICY"
    ASK_CUSTOMER_INFO = "ASK_CUSTOMER_INFO"
    REQUEST_CANCELLATION_APPROVAL = "REQUEST_CANCELLATION_APPROVAL"
    ESCALATE = "ESCALATE"


class Message(ContractModel):
    id: int
    sender_type: str
    body: str = Field(min_length=1, max_length=4000)
    created_at: datetime | None = None


class CustomerContext(ContractModel):
    id: int
    tier: str = "STANDARD"
    authenticated: bool = False
    automation_excluded: bool = False


class OrderContext(ContractModel):
    id: int | None = None
    order_number: str | None = None
    status: str | None = None
    financial_status: str | None = None
    payment_status: str | None = None
    fulfillment_status: str | None = None
    carrier: str | None = None
    tracking_number: str | None = None
    expected_ship_date: date | None = None
    shipped_at: datetime | None = None
    cancellable: bool = False


class AnalyzeRequest(ContractModel):
    organization_id: str = Field(min_length=1, max_length=40)
    conversation_id: int
    messages: list[Message] = Field(min_length=1)
    customer: CustomerContext
    order: OrderContext | None = None
    legal_judgment: dict[str, Any] = Field(default_factory=dict)
    policy_query: str = ""
    # 지정하면 그 회사의 READY 판만 검색한다(부록 B-8 "정책 색인 판 첫 구현"). 비우면 옛 회사 단위 색인(기본 설정 호환).
    index_generation_id: str | None = Field(default=None, min_length=1, max_length=80)


class Evidence(ContractModel):
    policy_id: int
    policy_version_id: int
    version: str
    index_version: str
    source_ref: str
    excerpt: str


class AnalysisResponse(ContractModel):
    run_id: str
    summary: str = Field(min_length=1)
    intent: Intent
    cs_type: CsType = CsType.UNKNOWN
    confidence: float = Field(ge=0, le=1)
    sentiment: Sentiment
    sentiment_signals: list[str] = Field(default_factory=list)
    signal_message_ids: list[int] = Field(default_factory=list)
    risk_level: RiskLevel
    recommended_action: RecommendedAction
    requires_approval: bool
    draft_response: str
    evidence: list[Evidence] = Field(default_factory=list)
    provider: str
    model: str
    prompt_version: str
    duration_ms: int = Field(ge=0)


class PolicyDocument(ContractModel):
    policy_id: int
    policy_version_id: int
    version: str
    title: str
    body: str
    source_ref: str


class PolicyGenerationRequest(ContractModel):
    manifest_digest: str = Field(min_length=64, max_length=64)
    expected_document_count: int = Field(ge=0)
    policies: list[PolicyDocument]


class PolicyGenerationResponse(ContractModel):
    organization_id: str
    generation_id: str
    status: str
    document_count: int
    failure_code: str | None = None


class PolicySearchRequest(ContractModel):
    organization_id: str = Field(min_length=1, max_length=40)
    generation_id: str = Field(min_length=1, max_length=80)
    query: str = Field(min_length=1, max_length=500)
    limit: int = Field(default=3, ge=1, le=10)


class PolicySearchHit(ContractModel):
    policy_id: int
    policy_version_id: int
    version: str
    generation_id: str
    source_ref: str
    chunk_number: int
    span_start: int
    span_end: int
    chunk_sha256: str
    coverage: float
    excerpt: str


class PolicySearchResponse(ContractModel):
    generation_id: str
    evidence: list[PolicySearchHit]
    rejected_count: int
    rejected_reason: str | None = None


class PolicySyncRequest(ContractModel):
    organization_id: str = Field(min_length=1, max_length=40)
    index_version: str
    policies: list[PolicyDocument]
