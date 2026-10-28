"""상담 유형 제안(설계서 5부 3장 "첫 구현"). 모델 묶음은 시작할 때 한 번 읽고 해시를 확인한다.
확인에 실패하면 키워드 규칙으로 돌아가며 그 제안은 모두 기각(MODEL_UNAVAILABLE)으로 표시한다. 제안은 처리 경로·권한을 바꾸지 않는다."""

from __future__ import annotations

import hashlib
import json
import os
import time
from dataclasses import dataclass
from datetime import datetime, timezone
from pathlib import Path

import joblib

from app.cstype.labels import UNKNOWN
from app.cstype.train import keyword_rules, predict_keywords

DEFAULT_MODELS_DIR = Path(__file__).resolve().parents[2] / "models" / "cstype"
TAXONOMY_VERSION = "cs-route-map-v1"
RULES_VERSION = "keyword-rules-v1"


@dataclass(frozen=True)
class Bundle:
    version: str
    labels: list[str]
    threshold: float
    model: object | None
    problem: str | None = None


def load_bundle(models_dir: Path | None = None) -> Bundle:
    root = models_dir or Path(os.environ.get("RELAYOPS_CSTYPE_MODELS", DEFAULT_MODELS_DIR))
    try:
        version = (root / "ACTIVE").read_text(encoding="utf-8").strip()
        manifest = json.loads((root / version / "manifest.json").read_text(encoding="utf-8"))
        model_path = root / version / manifest["modelFile"]
        digest = hashlib.sha256(model_path.read_bytes()).hexdigest()
        if digest != manifest["modelSha256"] or manifest["modelVersion"] != version or manifest["taxonomyVersion"] != TAXONOMY_VERSION:
            return Bundle(RULES_VERSION, [], 1.0, None, "BUNDLE_MISMATCH")
        model = joblib.load(model_path)
        if list(model.classes_) != manifest["labels"]:
            return Bundle(RULES_VERSION, [], 1.0, None, "LABEL_ORDER_MISMATCH")
        return Bundle(version, manifest["labels"], float(manifest["threshold"]), model)
    except (OSError, KeyError, ValueError) as error:
        return Bundle(RULES_VERSION, [], 1.0, None, f"BUNDLE_UNREADABLE:{type(error).__name__}")


def evaluation_summary(models_dir: Path | None = None) -> dict[str, object] | None:
    """사용 중 묶음의 저장된 평가 요약(합성 데이터 시험 분할, 임계값 선택 뒤 한 번 평가). 다시 계산하거나 조정하지 않는다."""
    root = models_dir or Path(os.environ.get("RELAYOPS_CSTYPE_MODELS", DEFAULT_MODELS_DIR))
    try:
        version = (root / "ACTIVE").read_text(encoding="utf-8").strip()
        manifest = json.loads((root / version / "manifest.json").read_text(encoding="utf-8"))
        evaluation = json.loads((root / version / "evaluation.json").read_text(encoding="utf-8"))
        chosen = evaluation["selection"]["chosen"]
        test = evaluation["test"]
        rejection = test["chosenWithRejection"]
        return {
            "modelVersion": version, "synthetic": bool(manifest.get("synthetic")), "status": evaluation.get("status"),
            "testSize": evaluation["data"]["sizes"]["test"], "threshold": rejection["threshold"],
            "testAccuracy": test["byMethod"][chosen]["accuracy"], "testMacroF1": test["byMethod"][chosen]["macroF1"],
            "acceptedAccuracy": rejection["acceptedAccuracy"], "coverage": rejection["coverage"], "accepted": rejection["accepted"],
            "errorsAfterRejection": rejection["errorsAfterRejection"],
        }
    except (OSError, KeyError, ValueError):
        return None


def input_hash(source_id: str, source_revision: int, input_cutoff: str, texts: list[str]) -> str:
    payload = json.dumps([source_id, source_revision, input_cutoff, texts], ensure_ascii=False).encode("utf-8")
    return hashlib.sha256(payload).hexdigest()


@dataclass(frozen=True)
class Suggestion:
    suggested_type: str
    scores: list[tuple[str, float]]
    rejected: bool
    reason: str | None
    model_version: str
    elapsed_ms: float


def suggest(bundle: Bundle, texts: list[str], allowed_versions: list[str], taxonomy_version: str, deadline: datetime | None,
            now: datetime | None = None) -> Suggestion:
    start = time.perf_counter()
    current = now or datetime.now(timezone.utc)

    def done(suggested: str, scores: list[tuple[str, float]], reason: str | None, version: str) -> Suggestion:
        return Suggestion(suggested, scores, reason is not None, reason, version, round((time.perf_counter() - start) * 1000, 3))

    if taxonomy_version != TAXONOMY_VERSION:
        return done(UNKNOWN, [], "TAXONOMY_MISMATCH", bundle.version)
    if deadline is not None and current >= deadline:
        return done(UNKNOWN, [], "DEADLINE_PASSED", bundle.version)
    text = " ".join(t.strip() for t in texts)
    if bundle.model is None:
        return done(predict_keywords([text], keyword_rules())[0], [], "MODEL_UNAVAILABLE", bundle.version)
    if bundle.version not in allowed_versions:
        return done(UNKNOWN, [], "MODEL_NOT_ALLOWED", bundle.version)
    probabilities = bundle.model.predict_proba([text])[0]
    ranked = sorted(zip(bundle.labels, (float(p) for p in probabilities)), key=lambda item: -item[1])
    top = [(label, round(score, 4)) for label, score in ranked[:3]]
    if ranked[0][1] < bundle.threshold:
        return done(ranked[0][0], top, "LOW_CONFIDENCE", bundle.version)
    return done(ranked[0][0], top, None, bundle.version)
