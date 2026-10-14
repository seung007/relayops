"""고객 누적 요약 summary-rules-v1(D59)과 정답 분석기 world-gold(D55)."""

import hashlib
import json

from fastapi.testclient import TestClient

from app.main import app
from app.voc.models import VocRequest
from app.voc.world_gold import WorldGoldProvider

client = TestClient(app)


def test_summary_cites_only_given_inputs_and_has_five_fields():
    body = {"customerRef": "김*수", "asOf": "2026-03-01T00:00:00+09:00",
            "cases": [{"caseId": 7, "closedAt": "2026-02-01T00:00:00Z", "summary": "배송 지연 안내", "resolution": "CONFIRMED_RESOLVED"}],
            "observations": [{"sourceId": 3, "sourceType": "PRODUCT_REVIEW", "quote": "전원이 안 켜져요", "subject": "PRODUCT",
                              "attribute": "DEFECT", "sentiment": "NEGATIVE"}]}
    response = client.post("/ai/customers/summary", json=body)
    assert response.status_code == 200
    payload = response.json()
    for field in ("situation", "needs", "problems", "actions", "outcomes"):
        assert field in payload and len(payload[field]) <= 5
        for line in payload[field]:
            assert line["citations"] and set(line["citations"]) <= {"case:7", "source:3"}
    assert payload["model"] == "summary-rules-v1"


def test_world_gold_returns_gold_observations_by_text_hash(tmp_path, monkeypatch):
    text = "맛은 좋은데 포장이 터져서 왔어요"
    gold = {hashlib.sha256(text.encode()).hexdigest(): [
        {"quote": "포장이 터져서 왔어요", "subjectType": "PACKAGING", "attribute": "DAMAGE", "polarity": "NEGATIVE", "severity": "MEDIUM"}]}
    path = tmp_path / "gold.json"
    path.write_text(json.dumps(gold, ensure_ascii=False), encoding="utf-8")
    request = VocRequest.model_validate({"text": text, "taxonomy": {"version": "voc-taxonomy-v1", "subjects": [
        {"code": "PACKAGING", "attributes": ["DAMAGE"]}], "polarities": ["NEGATIVE"]}})
    result = WorldGoldProvider(str(path)).extract(request)
    assert result.provider == "world-gold"
    item = result.observations[0]
    assert text[item.span_start:item.span_end] == "포장이 터져서 왔어요" and item.severity == "MEDIUM"
    monkeypatch.setenv("VOC_AI_PROVIDER", "world-gold")
    monkeypatch.setenv("WORLD_GOLD_PATH", str(path))
    from app.voc.providers import build_voc_provider
    assert isinstance(build_voc_provider(), WorldGoldProvider)
