"""상태 확인이 모델 묶음 적재 여부를 알리는지(배포 묶음에서 모델이 빠지면 드러나야 함)."""
from pathlib import Path

from fastapi.testclient import TestClient

from app import main


def test_health_reports_the_loaded_model_bundle():
    main.cstype_bundle.cache_clear()
    body = TestClient(main.app).get("/health").json()
    assert body["status"] == "ok"
    active = (Path(__file__).resolve().parents[1] / "models" / "cstype" / "ACTIVE").read_text(encoding="utf-8").strip()
    assert body["cstypeModel"] == {"version": active, "loaded": True, "problem": None}


def test_health_shows_the_rule_fallback_when_the_bundle_is_missing(monkeypatch, tmp_path):
    monkeypatch.setenv("RELAYOPS_CSTYPE_MODELS", str(tmp_path))
    main.cstype_bundle.cache_clear()
    try:
        body = TestClient(main.app).get("/health").json()
        assert body["cstypeModel"]["loaded"] is False
        assert body["cstypeModel"]["problem"].startswith("BUNDLE_UNREADABLE")
    finally:
        main.cstype_bundle.cache_clear()
