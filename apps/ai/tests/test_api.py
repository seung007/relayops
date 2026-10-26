from pathlib import Path

from fastapi.testclient import TestClient

from app.analysis.checks import CHECKER_VERSION
from app.main import app, policy_index
from app.retrieval import PolicyIndex


def client(tmp_path: Path) -> TestClient:
    app.dependency_overrides[policy_index] = lambda: PolicyIndex(str(tmp_path / "policy.db"))
    return TestClient(app)


def sync_policy(test_client: TestClient) -> None:
    response = test_client.put(
        "/ai/policies",
        json={
            "organizationId": "1",
            "indexVersion": "policy-index-v1",
            "policies": [
                {
                    "policyId": 1,
                    "policyVersionId": 10,
                    "version": "v1",
                    "title": "출고 전 주문 취소 정책",
                    "body": "출고 전 결제 완료 주문은 담당자 승인 후 전체 취소할 수 있습니다.",
                    "sourceRef": "policy://cancel/v1#before-shipping",
                },
                {
                    "policyId": 2,
                    "policyVersionId": 20,
                    "version": "v1",
                    "title": "배송 조회 정책",
                    "body": "배송 중인 주문은 택배사와 송장번호를 확인해 안내합니다.",
                    "sourceRef": "policy://shipping/v1#tracking",
                },
            ],
        },
    )
    assert response.status_code == 200
    assert response.json()["count"] == 2


def base_request(message: str, order: dict | None, query: str) -> dict:
    return {
        "organizationId": "1",
        "conversationId": 42,
        "messages": [{"id": 101, "senderType": "CUSTOMER", "body": message}],
        "customer": {"id": 1, "tier": "STANDARD", "authenticated": True},
        "order": order,
        "legalJudgment": {},
        "policyQuery": query,
    }


def test_shipping_query_returns_structured_low_risk_answer(tmp_path: Path) -> None:
    test_client = client(tmp_path)
    sync_policy(test_client)
    response = test_client.post(
        "/ai/analyze",
        json=base_request(
            "택배 송장번호 알려주세요.",
            {
                "id": 7,
                "orderNumber": "ORD-1001",
                "status": "SHIPPED",
                "paymentStatus": "PAID",
                "fulfillmentStatus": "SHIPPED",
                "carrier": "대한택배",
                "trackingNumber": "123456789",
                "shippedAt": "2026-09-20T10:00:00+09:00",
                "cancellable": False,
            },
            "배송 조회",
        ),
    )
    assert response.status_code == 200
    result = response.json()
    assert result["intent"] == "SHIPPING_STATUS"
    assert result["recommendedAction"] == "ANSWER_WITH_ORDER_STATUS"
    assert result["requiresApproval"] is False
    assert result["evidence"][0]["policyVersionId"] == 20


def test_cancellation_is_only_an_approval_proposal(tmp_path: Path) -> None:
    test_client = client(tmp_path)
    sync_policy(test_client)
    response = test_client.post(
        "/ai/analyze",
        json=base_request(
            "방금 주문한 가방을 취소해 주세요.",
            {
                "id": 7,
                "orderNumber": "ORD-1001",
                "status": "PAID",
                "paymentStatus": "PAID",
                "fulfillmentStatus": "READY",
                "cancellable": True,
            },
            "주문 취소",
        ),
    )
    assert response.status_code == 200
    result = response.json()
    assert result["intent"] == "ORDER_CANCELLATION"
    assert result["riskLevel"] == "HIGH"
    assert result["recommendedAction"] == "REQUEST_CANCELLATION_APPROVAL"
    assert result["requiresApproval"] is True
    assert "완료" not in result["draftResponse"]


def test_missing_order_asks_once_instead_of_inventing_context(tmp_path: Path) -> None:
    test_client = client(tmp_path)
    sync_policy(test_client)
    response = test_client.post(
        "/ai/analyze",
        json=base_request("취소하고 싶은데 주문번호를 모르겠어요.", None, "주문 취소"),
    )
    assert response.status_code == 200
    result = response.json()
    assert result["recommendedAction"] == "ASK_CUSTOMER_INFO"
    assert result["requiresApproval"] is False


def test_policy_delete_removes_retrieval_evidence(tmp_path: Path) -> None:
    test_client = client(tmp_path)
    sync_policy(test_client)
    assert test_client.delete("/ai/policies/1/1").json()["deleted"] == 1
    response = test_client.post(
        "/ai/analyze",
        json=base_request("취소 정책이 궁금합니다.", None, "주문 취소 정책"),
    )
    assert response.status_code == 200
    assert response.json()["evidence"] == []


def test_cs_type_is_returned_and_ambiguous_text_stays_unknown(tmp_path: Path) -> None:
    test_client = client(tmp_path)
    sync_policy(test_client)
    shipped = {
        "id": 7,
        "orderNumber": "ORD-1001",
        "status": "SHIPPED",
        "paymentStatus": "PAID",
        "fulfillmentStatus": "SHIPPED",
        "cancellable": False,
    }
    cases = [
        ("택배 송장번호 알려주세요.", shipped, "배송 조회", "B1"),
        ("주문한 상품 언제 발송되나요?", shipped, "배송", "B1"),
        ("크림 바르고 부작용이 생겼어요.", None, "", "D5"),
        ("택 뗐다고 반품 거부당했어요.", None, "반품 교환", "C2"),
        ("방금 주문한 가방을 취소해 주세요.", shipped, "주문 취소", "UNKNOWN"),
        ("안녕하세요 문의 드립니다.", None, "", "UNKNOWN"),
    ]
    for message, order, query, expected in cases:
        response = test_client.post("/ai/analyze", json=base_request(message, order, query))
        assert response.status_code == 200
        assert response.json()["csType"] == expected, message


def test_analysis_response_defaults_cs_type_to_unknown() -> None:
    from app.contracts.models import AnalysisResponse, CsType

    response = AnalysisResponse(
        run_id="r1",
        summary="s",
        intent="OTHER",
        confidence=0.1,
        sentiment="NEUTRAL",
        risk_level="LOW",
        recommended_action="ESCALATE",
        requires_approval=False,
        draft_response="d",
        provider="p",
        model="m",
        prompt_version="v",
        duration_ms=0,
    )
    assert response.cs_type == CsType.UNKNOWN
    assert len([value for value in CsType if value != CsType.UNKNOWN]) == 27


class _FixedProvider:
    """검사 로직을 시험하려고 정해진 분석을 돌려주는 Provider."""

    def __init__(self, **overrides) -> None:
        self.overrides = overrides

    def analyze(self, request, evidence):
        from app.contracts.models import AnalysisResponse

        values = {
            "run_id": "fixed-1",
            "summary": "고객이 배송 상태를 문의했다.",
            "intent": "SHIPPING_STATUS",
            "cs_type": "B1",
            "confidence": 0.9,
            "sentiment": "NEUTRAL",
            "risk_level": "LOW",
            "recommended_action": "ANSWER_WITH_ORDER_STATUS",
            "requires_approval": False,
            "draft_response": "송장번호 123456789로 배송 위치를 확인하실 수 있습니다.",
            "evidence": evidence,
            "provider": "fixed",
            "model": "fixed",
            "prompt_version": "test",
            "duration_ms": 0,
        }
        values.update(self.overrides)
        if values.pop("raise_error", False):
            raise TimeoutError("provider timeout")
        return AnalysisResponse(**values)


def fixed_client(tmp_path: Path, **overrides) -> TestClient:
    from app.main import workflow
    from app.workflow import AnalysisWorkflow

    index = PolicyIndex(str(tmp_path / "policy.db"))
    app.dependency_overrides[policy_index] = lambda: index
    app.dependency_overrides[workflow] = lambda: AnalysisWorkflow(_FixedProvider(**overrides), index)
    return TestClient(app)


SHIPPED_ORDER = {
    "id": 7,
    "orderNumber": "ORD-1001",
    "status": "SHIPPED",
    "fulfillmentStatus": "SHIPPED",
    "trackingNumber": "123456789",
    "cancellable": False,
}


def test_content_check_rejects_completion_claims_and_wrong_tracking(tmp_path: Path) -> None:
    try:
        cases = [
            {"draft_response": "주문 취소가 완료되었습니다.", "recommended_action": "ESCALATE"},
            {"draft_response": "송장번호 987654321로 확인하실 수 있습니다."},
            {"draft_response": "경로 R1_AUTO로 처리합니다."},
        ]
        for overrides in cases:
            response = fixed_client(tmp_path, **overrides).post(
                "/ai/analyze", json=base_request("배송 어디쯤이에요?", SHIPPED_ORDER, "배송 조회")
            )
            assert response.status_code == 422, overrides
            error = response.json()["error"]
            assert error["code"] == "INVALID_AI_OUTPUT"
            assert error["stage"] == "CONTENT"
            assert error["checkerVersion"] == CHECKER_VERSION
            assert error["details"]
    finally:
        app.dependency_overrides.clear()


READY_ORDER = {
    "id": 8,
    "orderNumber": "ORD-1002",
    "status": "PAID",
    "fulfillmentStatus": "READY",
    "expectedShipDate": "2026-09-30",
    "cancellable": True,
}
SHIPPED_WITH_DATE = {**SHIPPED_ORDER, "carrier": "대한택배", "shippedAt": "2026-09-25T16:00:00Z"}  # 한국 9월 26일


def test_content_check_rejects_status_contradiction_unconfirmed_date_and_arrival_promise(tmp_path: Path) -> None:
    # TEST-PLAN "AI 검사 경계"와 ADR-045: 프로그램으로 대조할 수 있는 사실만 막는다
    cases = [
        (SHIPPED_WITH_DATE, "아직 출고 전이라 발송 예정일을 안내드립니다.", "출고 전"),
        (READY_ORDER, "주문하신 상품은 오늘 출고되었습니다.", "출고됐다고"),
        (READY_ORDER, "발송 예정일은 10월 2일입니다.", "확인되지 않은 날짜"),
        (SHIPPED_WITH_DATE, "송장번호 123456789로 확인하실 수 있고 내일 도착합니다.", "도착일"),
        (READY_ORDER, "도착 예정일은 확인 후 안내드리겠습니다.", "도착일"),
    ]
    try:
        for order, draft, reason in cases:
            response = fixed_client(tmp_path, draft_response=draft).post(
                "/ai/analyze", json=base_request("배송 언제 와요?", order, "배송 조회")
            )
            assert response.status_code == 422, draft
            details = response.json()["error"]["details"]
            assert any(reason in detail["reason"] for detail in details), (draft, details)
    finally:
        app.dependency_overrides.clear()


def test_local_baseline_announces_ship_date_in_korean_time(tmp_path: Path) -> None:
    test_client = client(tmp_path)
    sync_policy(test_client)
    response = test_client.post(
        "/ai/analyze", json=base_request("배송 어디쯤 왔나요?", SHIPPED_WITH_DATE, "배송 조회")
    )
    assert response.status_code == 200
    assert "9월 26일에 출고" in response.json()["draftResponse"]  # UTC 9월 25일 16시 = 한국 9월 26일 1시


def test_content_check_passes_confirmed_facts_in_customer_time(tmp_path: Path) -> None:
    allowed = [
        (READY_ORDER, "주문하신 상품의 발송 예정일은 9월 30일입니다. 발송이 완료되면 송장번호로 배송 상태를 확인하실 수 있습니다."),
        # Java가 UTC로 보낸 출고 시각도 한국 날짜로 안내하면 확인된 날짜로 본다
        (SHIPPED_WITH_DATE, "주문하신 상품은 9월 26일에 출고되었습니다. 대한택배 송장번호 123456789로 현재 배송 위치를 확인하실 수 있습니다."),
    ]
    try:
        for order, draft in allowed:
            response = fixed_client(tmp_path, draft_response=draft).post(
                "/ai/analyze", json=base_request("배송 언제 와요?", order, "배송 조회")
            )
            assert response.status_code == 200, (draft, response.json())
    finally:
        app.dependency_overrides.clear()


def test_schema_check_rejects_signal_ids_outside_customer_messages(tmp_path: Path) -> None:
    try:
        response = fixed_client(tmp_path, signal_message_ids=[999], sentiment="NEGATIVE").post(
            "/ai/analyze", json=base_request("배송 어디쯤이에요?", SHIPPED_ORDER, "배송 조회")
        )
        assert response.status_code == 422
        assert response.json()["error"]["stage"] == "SCHEMA"
    finally:
        app.dependency_overrides.clear()


def test_valid_analysis_passes_and_provider_failure_is_503(tmp_path: Path) -> None:
    try:
        ok = fixed_client(tmp_path).post(
            "/ai/analyze", json=base_request("배송 어디쯤이에요?", SHIPPED_ORDER, "배송 조회")
        )
        assert ok.status_code == 200
        assert ok.json()["summary"]

        failed = fixed_client(tmp_path, raise_error=True).post(
            "/ai/analyze", json=base_request("배송 어디쯤이에요?", SHIPPED_ORDER, "배송 조회")
        )
        assert failed.status_code == 503
        assert failed.json()["detail"]["error"]["code"] == "PROVIDER_FAILURE"
    finally:
        app.dependency_overrides.clear()


def test_message_id_is_required_in_request(tmp_path: Path) -> None:
    request = base_request("배송 어디쯤이에요?", SHIPPED_ORDER, "배송 조회")
    del request["messages"][0]["id"]
    response = client(tmp_path).post("/ai/analyze", json=request)
    assert response.status_code == 422
    assert "error" not in response.json()  # 요청 검증 오류는 답변 오류 형식이 아니다


def test_shipping_answer_uses_confirmed_values_and_never_promises_arrival(tmp_path: Path) -> None:
    test_client = client(tmp_path)
    sync_policy(test_client)
    shipped = {"id": 7, "status": "PAID", "fulfillmentStatus": "SHIPPED", "carrier": "대한택배",
               "trackingNumber": "123456789", "shippedAt": "2026-09-20T10:00:00+09:00"}
    ready = {"id": 7, "status": "PAID", "fulfillmentStatus": "READY", "expectedShipDate": "2026-09-30"}
    unknown = {"id": 7, "status": "PAID", "fulfillmentStatus": "READY"}

    in_transit = test_client.post("/ai/analyze", json=base_request("배송 어디쯤이에요?", shipped, "배송 조회")).json()
    assert in_transit["recommendedAction"] == "ANSWER_WITH_ORDER_STATUS"
    assert "9월 20일에 출고" in in_transit["draftResponse"] and "대한택배 송장번호 123456789" in in_transit["draftResponse"]
    assert "도착" not in in_transit["draftResponse"]

    before = test_client.post("/ai/analyze", json=base_request("언제 보내 주세요? 배송 궁금해요", ready, "배송 조회")).json()
    assert "발송 예정일은 9월 30일" in before["draftResponse"]

    none = test_client.post("/ai/analyze", json=base_request("배송 언제 와요?", unknown, "배송 조회")).json()
    assert none["recommendedAction"] == "ESCALATE"


def test_shipping_fee_dispute_is_escalated_but_general_question_is_guided(tmp_path: Path) -> None:
    test_client = client(tmp_path)
    sync_policy(test_client)
    order = {"id": 7, "status": "PAID", "fulfillmentStatus": "SHIPPED"}
    dispute = test_client.post("/ai/analyze", json=base_request("배송비가 왜 이중으로 붙었죠?", order, "배송비")).json()
    assert dispute["csType"] == "B5" and dispute["recommendedAction"] == "ESCALATE"
    general = test_client.post("/ai/analyze", json=base_request("배송비 기준이 궁금해요", order, "배송비")).json()
    assert general["csType"] == "B5" and general["intent"] == "POLICY_QUESTION"
