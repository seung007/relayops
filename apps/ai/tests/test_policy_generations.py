"""정책 색인 판(설계서 3부 "회사 정책 색인 새 약속", 부록 B-8 "정책 색인 판 첫 구현").
격리 빌드·검사, 같은 판 멱등·다른 요약값 409, 판 지정 검색이 다른 판·옛 경로로 돌아가지 않음, 서비스 자격증명과 허용 회사."""

from __future__ import annotations

from pathlib import Path

import pytest
from fastapi.testclient import TestClient

from app.contracts.models import PolicyDocument
from app.main import app, policy_index
from app.retrieval import GenerationConflict, GenerationUnavailable, PolicyIndex, manifest_digest

TOKEN = "service-token-for-tests-0001"
HEADERS = {"X-RelayOps-Service-Token": TOKEN}


def doc(policy_id: int, body: str, version: str = "v1") -> PolicyDocument:
    return PolicyDocument(policy_id=policy_id, policy_version_id=policy_id * 10, version=version, title="취소 정책", body=body,
                          source_ref=f"policy://{policy_id}/{version}")


def test_the_digest_rule_matches_the_java_side() -> None:
    # Java PolicyIndexGenerationsTest와 같은 입력·같은 값(두 스택 규칙이 어긋나면 둘 중 하나가 깨진다)
    assert manifest_digest([doc(1, "출고 전 주문은 취소합니다.")]) == "fd8567f5e75ddcdf6d5bb495e3a94c11810e7dd4de713e2ba0e70b0b033baabb"
    one = manifest_digest([doc(2, "b"), doc(1, "a")])
    assert one == manifest_digest([doc(1, "a"), doc(2, "b")]), "순서와 무관"
    assert one != manifest_digest([doc(1, "a"), doc(2, "b", "v2")])


def test_a_generation_is_built_in_isolation_and_checked(tmp_path: Path) -> None:
    index = PolicyIndex(str(tmp_path / "p.db"))
    index.replace_all("1", "legacy", [doc(9, "옛 경로 출고 전 취소")])
    policies = [doc(1, "출고 전 주문은 담당자 승인 후 취소합니다.")]
    built = index.build_generation("1", "g1", manifest_digest(policies), 1, policies)
    assert built.status == "READY" and built.document_count == 1
    assert [e.policy_id for e in index.search("1", "출고 취소", generation_id="g1")] == [1]
    assert [e.index_version for e in index.search("1", "출고 취소", generation_id="g1")] == ["g1"]
    assert [e.policy_id for e in index.search("1", "출고 취소")] == [9], "옛 경로는 그대로"

    assert index.build_generation("1", "g1", manifest_digest(policies), 1, policies).status == "READY", "같은 판·같은 요약값은 멱등"
    with pytest.raises(GenerationConflict):
        index.build_generation("1", "g1", manifest_digest([doc(1, "다른 본문")]), 1, [doc(1, "다른 본문")])

    bad = index.build_generation("1", "g2", manifest_digest(policies), 2, policies)
    assert (bad.status, bad.failure_code) == ("FAILED", "DOCUMENT_COUNT_MISMATCH")
    with pytest.raises(GenerationUnavailable):
        index.search("1", "출고 취소", generation_id="g2")
    tampered = index.build_generation("1", "g3", "0" * 64, 1, policies)
    assert tampered.failure_code == "MANIFEST_DIGEST_MISMATCH"
    with pytest.raises(GenerationUnavailable):
        index.search("2", "출고 취소", generation_id="g1")  # 다른 회사의 같은 판 번호는 없음
    with pytest.raises(GenerationUnavailable):
        index.search("1", "출고 취소", generation_id="missing")


@pytest.fixture()
def api(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> TestClient:
    monkeypatch.setenv("RELAYOPS_AI_INTERNAL_CREDENTIALS", f"{TOKEN}=1;short=2")
    index = PolicyIndex(str(tmp_path / "api.db"))
    app.dependency_overrides[policy_index] = lambda: index
    yield TestClient(app)
    app.dependency_overrides.clear()


def body(policies: list[PolicyDocument], count: int | None = None, digest: str | None = None) -> dict:
    return {
        "manifestDigest": digest or manifest_digest(policies),
        "expectedDocumentCount": len(policies) if count is None else count,
        "policies": [p.model_dump(by_alias=True) for p in policies],
    }


def test_the_generation_route_needs_a_service_credential_for_that_company(api: TestClient, monkeypatch: pytest.MonkeyPatch) -> None:
    policies = [doc(1, "출고 전 주문은 담당자 승인 후 취소합니다.")]
    assert api.put("/ai/policy-generations/1/g1", json=body(policies)).status_code == 401
    assert api.put("/ai/policy-generations/1/g1", json=body(policies), headers={"X-RelayOps-Service-Token": "short"}).status_code == 401, "짧은 토큰은 무시"
    assert api.put("/ai/policy-generations/2/g1", json=body(policies), headers=HEADERS).status_code == 403
    ok = api.put("/ai/policy-generations/1/g1", json=body(policies), headers=HEADERS)
    assert ok.status_code == 200 and ok.json()["status"] == "READY"
    conflict = api.put("/ai/policy-generations/1/g1", json=body([doc(1, "바뀐 본문")]), headers=HEADERS)
    assert conflict.status_code == 409
    failed = api.put("/ai/policy-generations/1/g2", json=body(policies, count=3), headers=HEADERS)
    assert failed.json()["status"] == "FAILED" and failed.json()["failureCode"] == "DOCUMENT_COUNT_MISMATCH"

    monkeypatch.delenv("RELAYOPS_AI_INTERNAL_CREDENTIALS")
    assert api.put("/ai/policy-generations/1/g9", json=body(policies), headers=HEADERS).status_code == 503, "설정이 없으면 닫힘"


def test_analyze_with_a_generation_refuses_instead_of_falling_back(api: TestClient) -> None:
    request = {
        "organizationId": "1", "conversationId": 42,
        "messages": [{"id": 101, "senderType": "CUSTOMER", "body": "배송 조회 부탁해요"}],
        "customer": {"id": 1, "tier": "STANDARD", "authenticated": True}, "order": None, "legalJudgment": {},
        "policyQuery": "배송 조회", "indexGenerationId": "missing",
    }
    refused = api.post("/ai/analyze", json=request)
    assert refused.status_code == 409
    assert refused.json()["detail"]["error"]["code"] == "INDEX_GENERATION_UNAVAILABLE"
