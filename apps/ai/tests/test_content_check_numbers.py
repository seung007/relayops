"""답변 내용 검사의 번호 판정 경계 (content-check-v3, FR-106).

v2까지는 긴 번호 검사식이 ISO 날짜(2026-09-30)를 송장번호로 잡았다(SUPPORT_ANALYSIS_EVALUATION 6.6, 배송 조회 실패 4건).
날짜는 번호 검사에서 빼고 날짜 검사가 따로 본다. 전화번호처럼 송장번호가 아닌 긴 번호는 계속 막는다.
"""

import pytest

from app.analysis.checks import CheckFailure, check
from app.contracts.models import AnalysisResponse, AnalyzeRequest

READY = {"id": 8, "orderNumber": "ORD-1002", "status": "PAID", "fulfillmentStatus": "READY",
         "expectedShipDate": "2026-09-30", "cancellable": True}
SHIPPED = {"id": 7, "orderNumber": "ORD-1001", "status": "SHIPPED", "fulfillmentStatus": "SHIPPED",
           "carrier": "대한택배", "trackingNumber": "123456789", "shippedAt": "2026-09-25T16:00:00Z"}  # 한국 9월 26일
NUMBER = "확인된 송장번호와 다른 번호"
DATE = "확인되지 않은 날짜"


def run_check(order: dict, draft: str) -> None:
    request = AnalyzeRequest.model_validate({
        "organizationId": "1", "conversationId": 1, "customer": {"id": 1}, "order": order,
        "messages": [{"id": 1, "senderType": "CUSTOMER", "body": "배송 언제 와요?"}]})
    result = AnalysisResponse.model_validate({
        "runId": "r", "summary": "배송 문의", "intent": "SHIPPING_STATUS", "confidence": 0.9, "sentiment": "NEUTRAL",
        "riskLevel": "LOW", "recommendedAction": "ANSWER_WITH_ORDER_STATUS", "requiresApproval": False,
        "draftResponse": draft, "provider": "test", "model": "test", "promptVersion": "t", "durationMs": 0})
    check(request, result)


@pytest.mark.parametrize("order, draft", [
    (READY, "주문하신 상품의 발송 예정일은 2026-09-30입니다."),  # v2에서 송장번호로 잘못 막던 사례
    (READY, "발송 예정일(2026-09-30) 기준으로 준비하고 있습니다."),
    (SHIPPED, "2026-09-26에 출고되었고 송장번호 123456789로 조회하실 수 있습니다."),
    (SHIPPED, "송장번호 123-456-789로 조회하실 수 있습니다."),  # 하이픈만 다른 같은 번호
])
def test_confirmed_iso_date_and_same_tracking_number_pass(order, draft):
    run_check(order, draft)


@pytest.mark.parametrize("order, draft, reason", [
    (READY, "발송 예정일은 2026-10-02입니다.", DATE),  # 날짜는 번호 검사 대신 날짜 검사가 막는다
    (SHIPPED, "송장번호 987654321로 조회하실 수 있습니다.", NUMBER),
    (SHIPPED, "고객센터 010-1234-5678로 연락 주세요.", NUMBER),  # 전화번호는 송장번호가 아니다. v2와 같은 판정
    (SHIPPED, "송장번호 2026-09-30-1234로 조회하세요.", NUMBER),  # 날짜 모양으로 시작하는 더 긴 번호
    (SHIPPED, "송장번호 12026-09-301로 조회하세요.", NUMBER),  # 앞뒤에 숫자가 붙으면 날짜로 보지 않는다
    (SHIPPED, "2026-13-40 기준입니다.", NUMBER),  # 있을 수 없는 월·일은 날짜가 아니다
])
def test_other_numbers_and_unconfirmed_dates_still_fail(order, draft, reason):
    with pytest.raises(CheckFailure) as failure:
        run_check(order, draft)
    assert failure.value.stage == "CONTENT"
    assert any(reason in detail["reason"] for detail in failure.value.details), failure.value.details


def test_iso_date_is_not_reported_as_tracking_number_even_when_unconfirmed():
    with pytest.raises(CheckFailure) as failure:
        run_check(READY, "발송 예정일은 2026-10-02입니다.")
    assert not any(NUMBER in detail["reason"] for detail in failure.value.details)


def test_eight_digit_number_is_below_long_number_length():
    # 알려진 한계(v2와 같음): 긴 번호 검사는 9자 이상만 본다. 구분자 없는 8자리(20260926)는 번호로도 날짜로도 잡지 않는다
    run_check(SHIPPED, "20260926 출고분입니다.")
