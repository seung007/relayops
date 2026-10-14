"""개선 제안 초안(D42, CONTRACTS 10.3). 실제 Gemini는 부르지 않고 가짜 모델로 형식·장애 처리를 확인한다."""

from fastapi.testclient import TestClient

from app.improvement.providers import GeminiDraft, TemplateDraft
from app.main import app, draft_provider

BODY = {
    "issue": {"subjectType": "PRODUCT", "attribute": "DEFECT", "productName": "미니 블렌더", "title": "미니 블렌더 · DEFECT",
              "sourceCount": 6, "customerCount": 6, "window": {"from": "2026-02-01T00:00:00Z", "to": "2026-03-01T00:00:00Z"},
              "sourceBreakdown": {"PRODUCT_REVIEW": 5}, "severityMax": "MEDIUM"},
    "excerpts": [{"observationId": 11, "quote": "전원이 안 켜져요", "sourceType": "PRODUCT_REVIEW"},
                 {"observationId": 12, "quote": "모터가 멈춰요", "sourceType": "RETURN_REASON"},
                 {"observationId": 13, "quote": "소리가 나요", "sourceType": "PRODUCT_REVIEW"},
                 {"observationId": 14, "quote": "또 고장", "sourceType": "PRODUCT_REVIEW"}],
    "impact": {"complainants": {"count": 6}, "exposed": {"count": 11}},
    "evidence": [{"id": 3, "type": "BENCHMARK", "title": "벤더 사례", "claim": "재구매 83% 증가"}],
    "ltvDrivers": ["RETENTION", "SERVICE_COST", "AOV"],
    "metrics": [{"code": "PRODUCT_RETURN_RATE", "name": "상품 반품률", "definition": "배송 완료 주문 중 반품 요청 비율"},
                {"code": "ISSUE_SOURCES_PER_1000_ORDERS", "name": "주문 1000건당", "definition": "-"}],
}


class Fake:
    def __init__(self, reply):
        self.reply = reply

    def with_structured_output(self, schema):
        reply = self.reply

        class Bound:
            def invoke(self, prompt):
                if isinstance(reply, Exception):
                    raise reply
                return schema.model_validate(reply)

        return Bound()


def post(provider):
    app.dependency_overrides[draft_provider] = lambda: provider
    try:
        return TestClient(app).post("/ai/improvements/proposals", json=BODY)
    finally:
        app.dependency_overrides.clear()


def test_template_baseline_cites_top_three_and_uses_product_return_rate():
    response = post(TemplateDraft())
    assert response.status_code == 200
    body = response.json()
    assert body["citedObservationIds"] == [11, 12, 13]
    assert body["metricCode"] == "PRODUCT_RETURN_RATE" and body["promptVersion"] == "proposal-template-v1"
    assert "83%" not in body["businessImpactHypothesis"]


def test_gemini_shape_is_returned_and_bad_shape_is_422_and_failure_503():
    good = {"problem": "p", "scope": "s", "root_cause_hypothesis": "r", "proposed_action": "a", "ltv_drivers": ["RETENTION"],
            "business_impact_hypothesis": "b", "metric_code": "PRODUCT_RETURN_RATE", "cited_observation_ids": [11], "cited_evidence_ids": [3]}
    ok = post(GeminiDraft(model=Fake(good), model_name="fake"))
    assert ok.status_code == 200 and ok.json()["provider"] == "gemini" and ok.json()["citedEvidenceIds"] == [3]
    assert post(GeminiDraft(model=Fake({"problem": "only"}), model_name="fake")).status_code == 422
    assert post(GeminiDraft(model=Fake(TimeoutError("x")), model_name="fake")).status_code == 503
