"""상담 유형 모델(설계서 5부 3장 "첫 구현"): 유형 목록이 Java 표와 같은지, 데이터 분할·섞임, 묶음 해시 확인과 규칙 대체,
/ai/classify 계약과 기각 이유. 합성 데이터 성능은 실제 상담 성능이 아니다."""

from __future__ import annotations

import json
import shutil
from datetime import datetime, timedelta, timezone
from pathlib import Path

import yaml
from fastapi.testclient import TestClient

from app.cstype.labels import LABELS, TYPE_NAMES, UNKNOWN
from app.cstype.model import DEFAULT_MODELS_DIR, load_bundle, suggest
from app.cstype.synthetic import generate, leakage, split_by_family
from app.main import app, cstype_bundle

ROUTE_MAP = Path(__file__).resolve().parents[2] / "backend" / "src" / "main" / "resources" / "config" / "cs-route-map.yaml"


def test_types_match_the_java_route_map():
    routes = yaml.safe_load(ROUTE_MAP.read_text(encoding="utf-8"))["types"]
    assert {code: value["name"] for code, value in routes.items()} == TYPE_NAMES
    assert LABELS[-1] == UNKNOWN and len(LABELS) == 28


def test_generation_is_deterministic_and_families_do_not_cross_splits():
    first, second = generate(), generate()
    assert first == second
    parts = split_by_family(first)
    families = {split: {e.family for e in examples} for split, examples in parts.items()}
    assert not (families["train"] & families["validation"]) and not (families["train"] & families["test"])
    assert not (families["validation"] & families["test"])
    assert leakage(parts) == {"exactDuplicates": 0, "nearDuplicateTestItems": 0}
    assert all(e.synthetic for e in first)


def test_the_active_bundle_verifies_and_suggests_with_rejection():
    bundle = load_bundle()
    assert bundle.model is not None, bundle.problem
    manifest = json.loads((DEFAULT_MODELS_DIR / bundle.version / "manifest.json").read_text(encoding="utf-8"))
    assert manifest["synthetic"] is True and manifest["labels"] == bundle.labels
    result = suggest(bundle, ["주문한 지 일주일인데 배송이 아직도 안 와요"], [bundle.version], "cs-route-map-v1", None)
    assert result.suggested_type in LABELS and len(result.scores) == 3
    assert result.rejected == (result.scores[0][1] < bundle.threshold)
    assert suggest(bundle, ["x"], ["other-model"], "cs-route-map-v1", None).reason == "MODEL_NOT_ALLOWED"
    assert suggest(bundle, ["x"], [bundle.version], "other", None).reason == "TAXONOMY_MISMATCH"
    past = datetime.now(timezone.utc) - timedelta(seconds=1)
    assert suggest(bundle, ["x"], [bundle.version], "cs-route-map-v1", past).reason == "DEADLINE_PASSED"


def test_a_tampered_bundle_falls_back_to_rules_and_rejects(tmp_path):
    version = (DEFAULT_MODELS_DIR / "ACTIVE").read_text(encoding="utf-8").strip()
    shutil.copytree(DEFAULT_MODELS_DIR / version, tmp_path / version)
    (tmp_path / "ACTIVE").write_text(version, encoding="utf-8")
    with open(tmp_path / version / "model.joblib", "ab") as model:
        model.write(b"tampered")
    bundle = load_bundle(tmp_path)
    assert bundle.model is None and bundle.problem == "BUNDLE_MISMATCH"
    result = suggest(bundle, ["배송 지연이 심해요"], ["keyword-rules-v1"], "cs-route-map-v1", None)
    assert result.rejected and result.reason == "MODEL_UNAVAILABLE" and result.model_version == "keyword-rules-v1"


def test_classify_endpoint_contract():
    client = TestClient(app)
    version = cstype_bundle().version
    body = {"requestId": "r-1", "organizationId": "1", "sourceId": "conversation:9", "sourceRevision": 2,
            "texts": ["받자마자 전원이 안 켜져요", "불량인 것 같아요"], "inputCutoff": "2026-10-26T00:00:00Z",
            "taxonomyVersion": "cs-route-map-v1", "allowedModelVersions": [version]}
    response = client.post("/ai/classify", json=body)
    assert response.status_code == 200
    data = response.json()
    assert set(data) == {"requestId", "suggestedType", "scores", "rejected", "reason", "modelVersion", "inputHash", "elapsedMs"}
    assert data["modelVersion"] == version and len(data["inputHash"]) == 64
    assert client.post("/ai/classify", json={**body, "texts": []}).status_code == 422
    assert client.post("/ai/classify", json={**body, "texts": ["a", "b", "c", "d"]}).status_code == 422
    again = client.post("/ai/classify", json={**body, "sourceRevision": 3}).json()
    assert again["inputHash"] != data["inputHash"]


def test_input_hash_matches_the_java_side() -> None:
    # Java TypeSuggestionApiTest와 같은 입력·같은 값(따옴표·줄바꿈·탭·제어 문자·역빗금 포함)
    from app.cstype.model import input_hash
    texts = ['배송이 "아직" 안 와요\n언제 와요?', "tab\there \x01 끝\\"]
    assert input_hash("42", 7, "2026-10-26T01:02:03Z", texts) == "226666915f9cb304f9aa83d319f3443d52c3bd319977bb99aa32306b5508ec3f"
