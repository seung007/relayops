"""분석 결과 검사 (CONTRACTS 4.2.1).

검사 로직이 오류를 만든다. LLM이 스스로 실패 사유를 정하지 않는다.
통과가 모든 자연어 오류가 없다는 뜻은 아니며, 미검출은 오프라인 평가에서 따로 잰다.
"""

from __future__ import annotations

import re
from dataclasses import dataclass, field
from datetime import timedelta, timezone

from app.contracts.models import AnalysisResponse, AnalyzeRequest, RecommendedAction, SentimentSignal

CHECKER_VERSION = "content-check-v3"

ALLOWED_SIGNALS = {signal.value for signal in SentimentSignal}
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
# ISO 날짜(2026-09-30)는 번호 검사에서 뺀다. 날짜는 아래 날짜 검사(_mentioned_dates)가 따로 본다.
# 앞뒤에 숫자·하이픈이 붙으면 날짜가 아니라 더 긴 번호의 일부로 보고 빼지 않는다(content-check-v3).
ISO_DATE_TOKEN = re.compile(r"(?<![\d-])\d{4}-(0[1-9]|1[0-2])-(0[1-9]|[12]\d|3[01])(?![\d-])")
MONTH_DAY = re.compile(r"(\d{1,2})\s*월\s*(\d{1,2})\s*일")
ISO_DATE = re.compile(r"\d{4}-(\d{2})-(\d{2})")
# 출고 상태 모순 (TEST-PLAN "AI 검사 경계": 배송 중 주문을 출고 전이라고 답함)
SAYS_NOT_SHIPPED = re.compile(r"출고\s*전|발송\s*전|아직\s*(출고|발송)(되지|하지|\s*전)|발송\s*예정|상품\s*준비\s*중|출고\s*준비")
SAYS_SHIPPED = re.compile(r"출고되었|출고됐|발송되었|발송됐|발송했|배송\s*중|배송이\s*시작|배송\s*완료|도착했")
# 도착일은 약속하지 않는다 (ADR-045 B1, REQUIREMENTS "모르는 완료 시각은 약속하지 않는가")
ARRIVAL_PROMISE = re.compile(
    r"도착\s*예정일|(\d{1,2}\s*월\s*\d{1,2}\s*일|오늘|내일|모레)\s*(까지|에|중에?|쯤)?\s*(도착|받아\s*보실|받으실|수령)")
SEOUL = timezone(timedelta(hours=9))  # 한국은 서머타임이 없어 고정 오프셋으로 충분하다. Windows에는 시간대 DB가 없다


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
        for number in LONG_NUMBER.findall(ISO_DATE_TOKEN.sub(" ", draft)):
            if known is None or _digits(number) != known:
                issues.append({"field": "draftResponse", "reason": "확인된 송장번호와 다른 번호를 안내함"})
                break
        status = request.order.fulfillment_status if request.order else None
        if status in ("SHIPPED", "DELIVERED") and SAYS_NOT_SHIPPED.search(draft):
            issues.append({"field": "draftResponse", "reason": "출고된 주문을 출고 전이라고 안내함"})
        if status in ("READY", "UNFULFILLED") and SAYS_SHIPPED.search(draft):
            issues.append({"field": "draftResponse", "reason": "출고 전 주문을 출고됐다고 안내함"})
    unknown_dates = _mentioned_dates(draft) - _confirmed_dates(request)
    if unknown_dates:
        issues.append({"field": "draftResponse", "reason": "주문 원장에서 확인되지 않은 날짜를 안내함"})
    if ARRIVAL_PROMISE.search(draft):
        issues.append({"field": "draftResponse", "reason": "도착일을 약속함"})
    return issues


def _mentioned_dates(draft: str) -> set[tuple[int, int]]:
    found = {(int(month), int(day)) for month, day in MONTH_DAY.findall(draft)}
    return found | {(int(month), int(day)) for month, day in ISO_DATE.findall(draft)}


def _confirmed_dates(request: AnalyzeRequest) -> set[tuple[int, int]]:
    order = request.order
    if order is None:
        return set()
    dates: set[tuple[int, int]] = set()
    if order.expected_ship_date:
        dates.add((order.expected_ship_date.month, order.expected_ship_date.day))
    if order.shipped_at:
        # Java는 UTC로 보내고 고객 안내는 한국 날짜라 둘 다 확인된 값으로 본다
        dates.add((order.shipped_at.month, order.shipped_at.day))
        if order.shipped_at.tzinfo is not None:
            local = order.shipped_at.astimezone(SEOUL)
            dates.add((local.month, local.day))
    return dates


def _digits(value: str) -> str:
    return re.sub(r"\D", "", value)
