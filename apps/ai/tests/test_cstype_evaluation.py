"""저장된 합성 평가 요약을 그대로 돌려주는지(재계산·재조정 없음), 서비스 자격증명 없이는 막히는지."""
from fastapi.testclient import TestClient

from app import main


def test_evaluation_summary_is_the_stored_synthetic_test_result(monkeypatch):
    monkeypatch.setenv("RELAYOPS_AI_INTERNAL_CREDENTIALS", "evaluation-test-token-0001=*")
    main.cstype_bundle.cache_clear()
    body = TestClient(main.app).get("/ai/cstype/evaluation", headers={"X-RelayOps-Service-Token": "evaluation-test-token-0001"}).json()
    assert body["synthetic"] is True
    assert body["testSize"] == 1120
    assert body["testAccuracy"] == 0.567
    assert body["testMacroF1"] == 0.4803
    assert body["acceptedAccuracy"] == 0.9462
    assert body["coverage"] == 0.083
    assert body["accepted"] == 93
    assert body["errorsAfterRejection"] == 5


def test_evaluation_summary_needs_the_service_credential(monkeypatch):
    monkeypatch.setenv("RELAYOPS_AI_INTERNAL_CREDENTIALS", "evaluation-test-token-0001=*")
    assert TestClient(main.app).get("/ai/cstype/evaluation").status_code in (401, 403)
