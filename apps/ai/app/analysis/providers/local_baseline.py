from __future__ import annotations

import time
from datetime import datetime
from uuid import uuid4

from app.analysis.checks import SEOUL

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


GUIDE_TYPES = {CsType.B5, CsType.C1, CsType.C3, CsType.C4}
DISPUTE_WORDS = ("왜", "잘못", "이중", "두 번", "과다", "아직 안", "안 됐", "안됐")


def _month_day(value) -> str:
    # Java는 출고 시각을 UTC로 보낸다. 고객에게는 한국 날짜로 안내한다
    if isinstance(value, datetime) and value.tzinfo is not None:
        value = value.astimezone(SEOUL)
    return f"{value.month}월 {value.day}일"


class LocalBaselineProvider:
    name = "local-baseline"
    model = "deterministic-rules-v2"
    prompt_version = "support-analysis-v3"

    def analyze(self, request: AnalyzeRequest, evidence: list[Evidence]) -> AnalysisResponse:
        started = time.perf_counter()
        customer_messages = [message for message in request.messages if message.sender_type == "CUSTOMER"]
        text = " ".join(message.body for message in customer_messages).strip()
        intent = self._intent(text)
        cs_type = self._cs_type(text, intent)
        if cs_type in GUIDE_TYPES and intent == Intent.SHIPPING_STATUS:
            intent = Intent.POLICY_QUESTION  # 배송비·반품비 문의는 주문 상태가 아니라 정책 안내 대상
        sentiment, signals = self._sentiment(text)
        action, risk, approval = self._action(intent, request, evidence)
        if cs_type in GUIDE_TYPES and any(word in text for word in DISPUTE_WORDS):
            action = RecommendedAction.ESCALATE  # 청구액·지연 이의는 이 주문의 사실을 사람이 확인해야 한다
        draft = self._draft(intent, action, request, evidence, sentiment)
        signal_ids = [message.id for message in customer_messages if message.id is not None] if signals else []
        return AnalysisResponse(
            run_id=str(uuid4()),
            summary=self._summary(intent, request),
            intent=intent,
            cs_type=cs_type,
            confidence=0.91 if intent != Intent.OTHER else 0.45,
            sentiment=sentiment,
            sentiment_signals=signals,
            signal_message_ids=signal_ids,
            risk_level=risk,
            recommended_action=action,
            requires_approval=approval,
            draft_response=draft,
            evidence=evidence,
            provider=self.name,
            model=self.model,
            prompt_version=self.prompt_version,
            duration_ms=max(0, int((time.perf_counter() - started) * 1000)),
        )

    @staticmethod
    def _intent(text: str) -> Intent:
        cancellation = ("취소", "없던 일", "안 받게", "결제 취소")
        return_words = ("반품", "교환", "철회")
        shipping = ("배송", "택배", "송장", "도착", "언제 와", "어디쯤", "발송", "출고")
        policy = ("정책", "규정", "기준", "기간", "가능한가", "가능한지")
        if any(word in text for word in return_words):
            return Intent.RETURN_WITHDRAWAL
        if any(word in text for word in cancellation):
            if any(word in text for word in policy) and not any(word in text for word in ("해 주세요", "해주세요", "부탁")):
                return Intent.POLICY_QUESTION
            return Intent.ORDER_CANCELLATION
        if any(word in text for word in shipping):
            return Intent.SHIPPING_STATUS
        if any(word in text for word in policy):
            return Intent.POLICY_QUESTION
        return Intent.OTHER

    @staticmethod
    def _cs_type(text: str, intent: Intent) -> CsType:
        """확실한 표현만 유형으로 고른다. 애매하면 UNKNOWN을 돌려 Java가 자동 처리를 막게 한다."""
        if intent == Intent.ORDER_CANCELLATION:
            return CsType.UNKNOWN  # 거래 변경은 경로 표보다 먼저 사람 결정으로 간다
        rules: tuple[tuple[CsType, tuple[str, ...]], ...] = (
            (CsType.D5, ("부작용", "배탈", "알레르기", "두드러기")),
            (CsType.E1, ("가품", "짝퉁", "정품 맞", "정품인지")),
            (CsType.C2, ("반품 거부", "반품을 거부", "반품 거절", "반품을 거절")),
            (CsType.B2, ("분실", "배송완료인데", "배송 완료인데")),
            (CsType.B3, ("파손", "찢어져", "깨져")),
            (CsType.B4, ("누락", "빠졌", "다른 상품이 왔", "오배송")),
            (CsType.B5, ("배송비", "배송 요금")),
            (CsType.C3, ("반품비", "왕복 배송", "반품 비용")),
            (CsType.C4, ("환불", "환급")),
            (CsType.C1, ("단순변심", "단순 변심", "사이즈", "반품")),
        )
        for cs_type, words in rules:
            if any(word in text for word in words):
                return cs_type
        if intent == Intent.SHIPPING_STATUS:
            return CsType.B1
        return CsType.UNKNOWN

    @staticmethod
    def _sentiment(text: str) -> tuple[Sentiment, list[str]]:
        signals: list[str] = []
        if any(word in text for word in ("장난하", "말이 안 통", "어이없", "가만 안", "이딴")):
            signals.append("CONVERSATION_SHUTDOWN")
        if any(word in text for word in ("씨발", "ㅅㅂ", "개같")):
            signals.append("PROFANITY")
        if any(word in text for word in ("신고하", "가만 안", "찾아간다")):
            signals.append("THREAT")
        if "ㅡㅡ" in text or "!!" in text or "??" in text:
            signals.append("REPEATED_PUNCTUATION")
        if signals or any(word in text for word in ("답답", "화나", "실망")):
            return Sentiment.NEGATIVE, sorted(set(signals))
        if any(word in text for word in ("고마워", "감사", "좋아요")):
            return Sentiment.POSITIVE, []
        return Sentiment.NEUTRAL, []

    @staticmethod
    def _action(intent: Intent, request: AnalyzeRequest, evidence: list[Evidence]) -> tuple[RecommendedAction, RiskLevel, bool]:
        if intent == Intent.ORDER_CANCELLATION:
            if request.order is None:
                return RecommendedAction.ASK_CUSTOMER_INFO, RiskLevel.HIGH, False
            if request.order.cancellable and evidence:
                return RecommendedAction.REQUEST_CANCELLATION_APPROVAL, RiskLevel.HIGH, True
            return RecommendedAction.ESCALATE, RiskLevel.HIGH, False
        if intent == Intent.SHIPPING_STATUS:
            if request.order is None:
                return RecommendedAction.ASK_CUSTOMER_INFO, RiskLevel.LOW, False
            if LocalBaselineProvider._shipping_sentence(request) is None:
                return RecommendedAction.ESCALATE, RiskLevel.LOW, False  # 확인된 예정일·송장이 없으면 날짜를 약속하지 않는다
            return RecommendedAction.ANSWER_WITH_ORDER_STATUS, RiskLevel.LOW, False
        if intent == Intent.POLICY_QUESTION:
            action = RecommendedAction.ANSWER_WITH_POLICY if evidence else RecommendedAction.ESCALATE
            return action, RiskLevel.LOW, False
        return RecommendedAction.ESCALATE, RiskLevel.MEDIUM, False

    @staticmethod
    def _shipping_sentence(request: AnalyzeRequest) -> str | None:
        """POL-SHIP-01 문구. 확인된 값이 있을 때만 만들고, 도착일은 약속하지 않는다."""
        order = request.order
        if order is None:
            return None
        if order.fulfillment_status == "SHIPPED" and order.shipped_at and order.carrier and order.tracking_number:
            return (f"주문하신 상품은 {_month_day(order.shipped_at)}에 출고되었습니다. "
                    f"{order.carrier} 송장번호 {order.tracking_number}로 현재 배송 위치를 확인하실 수 있습니다.")
        if order.fulfillment_status == "READY" and order.expected_ship_date:
            return (f"주문하신 상품의 발송 예정일은 {_month_day(order.expected_ship_date)}입니다. "
                    "발송이 완료되면 송장번호로 배송 상태를 확인하실 수 있습니다.")
        return None

    @staticmethod
    def _summary(intent: Intent, request: AnalyzeRequest) -> str:
        order = request.order.order_number if request.order and request.order.order_number else "주문 미확인"
        labels = {
            Intent.ORDER_CANCELLATION: "주문 취소를 요청했다",
            Intent.SHIPPING_STATUS: "배송 상태를 문의했다",
            Intent.POLICY_QUESTION: "적용 정책을 문의했다",
            Intent.RETURN_WITHDRAWAL: "반품 또는 교환을 요청했다",
            Intent.OTHER: "지원 범위 밖의 문의를 남겼다",
        }
        return f"고객이 {order}에 대해 {labels[intent]}. 실제 처리는 아직 확정되지 않았다."

    @staticmethod
    def _draft(intent: Intent, action: RecommendedAction, request: AnalyzeRequest,
               evidence: list[Evidence], sentiment: Sentiment) -> str:
        prefix = "불편을 드려 죄송합니다. " if sentiment == Sentiment.NEGATIVE else ""
        if action == RecommendedAction.ASK_CUSTOMER_INFO:
            return prefix + "확인을 위해 주문번호를 알려주세요."
        if action == RecommendedAction.REQUEST_CANCELLATION_APPROVAL:
            return prefix + "출고 전 주문으로 확인했습니다. 취소는 담당자 승인 후 처리 결과를 안내드리겠습니다."
        if action == RecommendedAction.ANSWER_WITH_ORDER_STATUS and request.order:
            sentence = LocalBaselineProvider._shipping_sentence(request)
            if sentence:
                return prefix + sentence
        if action == RecommendedAction.ANSWER_WITH_POLICY and evidence:
            return prefix + evidence[0].excerpt
        return prefix + "확인이 필요한 문의라 담당 상담사에게 맥락과 함께 전달하겠습니다."
