"""분석 결과 검사 (CONTRACTS 4.2.1).

검사 로직이 오류를 만든다. LLM이 스스로 실패 사유를 정하지 않는다.
통과가 모든 자연어 오류가 없다는 뜻은 아니며, 미검출은 오프라인 평가에서 따로 잰다.
"""

from __future__ import annotations

import re
from dataclasses import dataclass, field

from app.contracts.models import AnalysisResponse, AnalyzeRequest, RecommendedAction

CHECKER_VERSION = "content-check-v1"

ALLOWED_SIGNALS = {
    "HONORIFIC_BREAK",
    "SARCASM",
    "CONVERSATION_SHUTDOWN",
    "PROFANITY",
    "THREAT",
    "REPEATED_PUNCTUATION",
}
DRAFT_REQUIRED = {
    RecommendedAction.ANSWER_WITH_ORDER_STATUS,
    RecommendedAction.ANSWER_WITH_POLICY,
    RecommendedAction.ASK_CUSTOMER_INFO,
}
# AI는 거래를 실행하지 않는다. 처리가 끝났다고 말하는 문장은 내보내지 않는다.
COMPLETION_CLAIM = re.compile(
    r"(취소|환불|반품|교환|보상|처리|접수)\s*(가|이|를|을)?\s*(완료\s*(되었|됐|했|하였)|되었습니다|됐습니다|해\s*드렸습니다|처리해\s*드렸)"
)
# 내부 경로·사유 코드나 확신도를 고객 문안에 쓰지 않는다
INTERNAL_CODE = re.compile(
    r"(?<![A-Za-z0-9_])(R[1-4]_[A-Z]+|[A-Z]{2,}_[A-Z]{2,}(_[A-Z]+)*)(?![A-Za-z0-9_])|확신도|confidence"
)
LONG_NUMBER = re.compile(r"\d[\d-]{7,}\d")


@dataclass
class CheckFailure(Exception):
    stage: str  # SCHEMA | CONTENT
    details: list[dict[str, str]] = field(default_factory=list)

    def body(self) -> dict:
        return {
            "error": {
                "code": "INVALID_AI_OUTPUT",
                "stage": self.stage,
                "checkerVersion": CHECKER_VERSION,
                "details": self.details,
            }
        }


def check(request: AnalyzeRequest, result: AnalysisResponse) -> None:
    schema = _schema_issues(request, result)
    if schema:
        raise CheckFailure("SCHEMA", schema)
    content = _content_issues(request, result)
    if content:
        raise CheckFailure("CONTENT", content)


def _schema_issues(request: AnalyzeRequest, result: AnalysisResponse) -> list[dict[str, str]]:
    issues: list[dict[str, str]] = []
    if not result.summary.strip():
        issues.append({"field": "summary", "reason": "요약이 비어 있음"})
    if result.recommended_action in DRAFT_REQUIRED and not result.draft_response.strip():
        issues.append({"field": "draftResponse", "reason": "답변 초안이 필요한 행동인데 비어 있음"})
    unknown = set(result.sentiment_signals) - ALLOWED_SIGNALS
    if unknown:
        issues.append({"field": "sentimentSignals", "reason": f"허용되지 않은 신호: {sorted(unknown)}"})
    if len(set(result.sentiment_signals)) != len(result.sentiment_signals):
        issues.append({"field": "sentimentSignals", "reason": "중복 신호"})
    customer_ids = {message.id for message in request.messages if message.sender_type == "CUSTOMER"}
    foreign = [value for value in result.signal_message_ids if value not in customer_ids]
    if foreign or len(set(result.signal_message_ids)) != len(result.signal_message_ids):
        issues.append({"field": "signalMessageIds", "reason": "입력의 고객 메시지가 아닌 ID를 근거로 씀"})
    return issues


def _content_issues(request: AnalyzeRequest, result: AnalysisResponse) -> list[dict[str, str]]:
    issues: list[dict[str, str]] = []
    draft = result.draft_response
    if COMPLETION_CLAIM.search(draft):
        issues.append({"field": "draftResponse", "reason": "처리하지 않은 거래를 완료했다고 말함"})
    if INTERNAL_CODE.search(draft):
        issues.append({"field": "draftResponse", "reason": "내부 코드나 확신도를 고객 문안에 씀"})
    if result.recommended_action == RecommendedAction.ANSWER_WITH_ORDER_STATUS:
        known = _digits(request.order.tracking_number) if request.order and request.order.tracking_number else None
        for number in LONG_NUMBER.findall(draft):
            if known is None or _digits(number) != known:
                issues.append({"field": "draftResponse", "reason": "확인된 송장번호와 다른 번호를 안내함"})
                break
    return issues


def _digits(value: str) -> str:
    return re.sub(r"\D", "", value)
