"""상담 유형 모델 학습·평가·묶음(설계서 5부 3장 "비교할 방법·평가와 기각·운영").

순서: 합성 데이터 생성 → 계열 단위 분할·섞임 검사 → 후보 학습(학습 분할만으로 fit) → 검증 분할로 후보 선택·기각 임계값 결정
→ 시험 분할은 마지막에 한 번 평가 → 모델 묶음(모델 파일·유형 순서·임계값·데이터 요약값·코드 판·해시) 저장.

    uv run python -m app.cstype.train --out models/cstype --code-version <git sha>
"""

from __future__ import annotations

import argparse
import hashlib
import json
import platform
import time
from collections import Counter
from datetime import datetime, timezone
from pathlib import Path

import joblib
import numpy as np
import sklearn
from sklearn.calibration import CalibratedClassifierCV
from sklearn.feature_extraction.text import TfidfVectorizer
from sklearn.linear_model import LogisticRegression
from sklearn.metrics import confusion_matrix, f1_score, precision_recall_fscore_support
from sklearn.pipeline import Pipeline
from sklearn.svm import LinearSVC

from app.cstype.labels import LABELS, TYPE_NAMES, UNKNOWN
from app.cstype.synthetic import GENERATOR_VERSION, Example, fingerprint, generate, leakage, split_by_family

SEED = 20261026
# 기각 임계값 시작 가설: 검증 분할에서 받아들인 제안의 정확도가 이 값 이상이 되는 가장 낮은 확률 문턱(채택 범위 최대).
TARGET_ACCEPTED_PRECISION = 0.95
THRESHOLD_GRID = [round(x, 2) for x in np.arange(0.0, 1.0, 0.05)]


def keyword_rules() -> dict[str, list[str]]:
    rules: dict[str, list[str]] = {}
    for code, name in TYPE_NAMES.items():
        words = [w for part in name.replace("(", " ").replace(")", " ").replace("·", " ").split() for w in [part] if len(w) >= 2]
        rules[code] = words
    return rules


def predict_keywords(texts: list[str], rules: dict[str, list[str]]) -> list[str]:
    out = []
    for text in texts:
        compact = text.replace(" ", "")
        scores = {code: sum(1 for w in words if w.replace(" ", "") in compact) for code, words in rules.items()}
        best = max(scores, key=lambda code: (scores[code], -LABELS.index(code)))
        out.append(best if scores[best] > 0 else UNKNOWN)
    return out


def candidates() -> dict[str, Pipeline]:
    return {
        "char_tfidf_lr": Pipeline([
            ("tfidf", TfidfVectorizer(analyzer="char_wb", ngram_range=(2, 5), min_df=2, sublinear_tf=True, max_features=40000)),
            ("clf", LogisticRegression(max_iter=2000, C=10.0, random_state=SEED)),
        ]),
        "word_tfidf_lr": Pipeline([
            ("tfidf", TfidfVectorizer(analyzer="word", ngram_range=(1, 2), min_df=1, sublinear_tf=True)),
            ("clf", LogisticRegression(max_iter=2000, C=10.0, random_state=SEED)),
        ]),
        "char_tfidf_svm_calibrated": Pipeline([
            ("tfidf", TfidfVectorizer(analyzer="char_wb", ngram_range=(2, 5), min_df=2, sublinear_tf=True, max_features=40000)),
            ("clf", CalibratedClassifierCV(LinearSVC(C=1.0, random_state=SEED), cv=3)),
        ]),
    }


def metrics(y_true: list[str], y_pred: list[str]) -> dict:
    precision, recall, f1, support = precision_recall_fscore_support(y_true, y_pred, labels=LABELS, zero_division=0)
    matrix = confusion_matrix(y_true, y_pred, labels=LABELS)
    confusions = [
        {"true": LABELS[i], "predicted": LABELS[j], "count": int(matrix[i][j])}
        for i in range(len(LABELS)) for j in range(len(LABELS)) if i != j and matrix[i][j] > 0
    ]
    confusions.sort(key=lambda c: -c["count"])
    return {
        "accuracy": round(float(np.mean([t == p for t, p in zip(y_true, y_pred)])), 4),
        "macroF1": round(float(f1_score(y_true, y_pred, labels=LABELS, average="macro", zero_division=0)), 4),
        "perClass": {label: {"precision": round(float(precision[i]), 4), "recall": round(float(recall[i]), 4),
                             "f1": round(float(f1[i]), 4), "support": int(support[i])} for i, label in enumerate(LABELS)},
        "topConfusions": confusions[:10],
    }


def with_rejection(y_true: list[str], probabilities: np.ndarray, classes: list[str], threshold: float) -> dict:
    top = probabilities.argmax(axis=1)
    confidence = probabilities.max(axis=1)
    accepted = confidence >= threshold
    predicted = [classes[i] for i in top]
    kept = [(t, p) for t, p, a in zip(y_true, predicted, accepted) if a]
    return {
        "threshold": threshold,
        "coverage": round(float(accepted.mean()), 4),
        "rejectionRate": round(float(1 - accepted.mean()), 4),
        "acceptedAccuracy": round(float(np.mean([t == p for t, p in kept])), 4) if kept else None,
        "errorsAfterRejection": int(sum(1 for t, p in kept if t != p)),
        "accepted": int(accepted.sum()),
    }


def choose_threshold(y_val: list[str], probabilities: np.ndarray, classes: list[str]) -> dict:
    for threshold in THRESHOLD_GRID:
        result = with_rejection(y_val, probabilities, classes, threshold)
        if result["acceptedAccuracy"] is not None and result["acceptedAccuracy"] >= TARGET_ACCEPTED_PRECISION:
            return result
    return with_rejection(y_val, probabilities, classes, THRESHOLD_GRID[-1])


def latency_ms(model: Pipeline, texts: list[str], repeat: int = 200) -> dict:
    timings = []
    for i in range(repeat):
        start = time.perf_counter()
        model.predict_proba([texts[i % len(texts)]])
        timings.append((time.perf_counter() - start) * 1000)
    timings.sort()
    return {"p50": round(timings[len(timings) // 2], 3), "p95": round(timings[int(len(timings) * 0.95)], 3), "items": repeat}


def run(out: Path, code_version: str) -> dict:
    examples = generate(seed=SEED)
    parts = split_by_family(examples)
    leak = leakage(parts)
    texts = {k: [e.text for e in v] for k, v in parts.items()}
    labels = {k: [e.label for e in v] for k, v in parts.items()}

    report: dict = {
        "status": "합성 데이터 실행 결과. 실제 상담 성능이 아님(설계서 5부 3장).",
        "data": {"generator": GENERATOR_VERSION, "seed": SEED, "fingerprint": fingerprint(examples), "synthetic": True,
                 "sizes": {k: len(v) for k, v in parts.items()}, "perLabel": dict(Counter(e.label for e in examples)),
                 "split": "계열(상황) 단위: 계열 0~3 학습, 4 검증, 5 시험", "leakage": leak},
        "environment": {"python": platform.python_version(), "sklearn": sklearn.__version__, "numpy": np.__version__},
        "baselines": {}, "candidates": {},
    }

    majority = Counter(labels["train"]).most_common(1)[0][0]
    rules = keyword_rules()
    report["baselines"]["majority"] = {"validation": metrics(labels["validation"], [majority] * len(texts["validation"]))}
    report["baselines"]["keyword_rules"] = {"validation": metrics(labels["validation"], predict_keywords(texts["validation"], rules))}

    fitted: dict[str, Pipeline] = {}
    for name, pipeline in candidates().items():
        start = time.perf_counter()
        pipeline.fit(texts["train"], labels["train"])
        fit_seconds = time.perf_counter() - start
        fitted[name] = pipeline
        report["candidates"][name] = {"fitSeconds": round(fit_seconds, 2),
                                      "validation": metrics(labels["validation"], list(pipeline.predict(texts["validation"])))}

    chosen = max(fitted, key=lambda n: report["candidates"][n]["validation"]["macroF1"])
    model = fitted[chosen]
    classes = list(model.classes_)
    val_probabilities = model.predict_proba(texts["validation"])
    rejection = choose_threshold(labels["validation"], val_probabilities, classes)
    report["selection"] = {"chosen": chosen, "by": "검증 분할 macro F1", "threshold": rejection,
                           "thresholdRule": f"검증 분할에서 받아들인 제안 정확도 ≥ {TARGET_ACCEPTED_PRECISION}이 되는 가장 낮은 문턱(시작 가설)"}

    # 시험 분할: 선택·임계값을 정한 뒤 한 번만 평가한다. 모든 방법을 같은 시험지로 비교해 기록한다.
    test = {"majority": metrics(labels["test"], [majority] * len(texts["test"])),
            "keyword_rules": metrics(labels["test"], predict_keywords(texts["test"], rules))}
    for name, pipeline in fitted.items():
        test[name] = metrics(labels["test"], list(pipeline.predict(texts["test"])))
    test_rejection = with_rejection(labels["test"], model.predict_proba(texts["test"]), classes, rejection["threshold"])
    report["test"] = {"note": "선택·임계값 결정 뒤 한 번 평가", "byMethod": test, "chosenWithRejection": test_rejection,
                      "latencyMs": latency_ms(model, texts["test"])}

    model_version = f"cstype-{chosen}-{datetime.now(timezone.utc):%Y%m%d}-{report['data']['fingerprint'][:8]}"
    bundle_dir = out / model_version
    bundle_dir.mkdir(parents=True, exist_ok=True)
    model_path = bundle_dir / "model.joblib"
    joblib.dump(model, model_path, compress=3)
    model_hash = hashlib.sha256(model_path.read_bytes()).hexdigest()
    manifest = {
        "modelVersion": model_version, "taxonomyVersion": "cs-route-map-v1", "labels": classes, "method": chosen,
        "threshold": rejection["threshold"], "modelFile": "model.joblib", "modelSha256": model_hash,
        "modelBytes": model_path.stat().st_size, "dataFingerprint": report["data"]["fingerprint"], "generator": GENERATOR_VERSION,
        "seed": SEED, "codeVersion": code_version, "sklearn": sklearn.__version__, "synthetic": True,
        "trainedAt": datetime.now(timezone.utc).isoformat(timespec="seconds"),
    }
    report["bundle"] = {"dir": str(bundle_dir), **{k: manifest[k] for k in ("modelVersion", "modelSha256", "modelBytes")}}
    (bundle_dir / "manifest.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    (bundle_dir / "evaluation.json").write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    return report


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--out", type=Path, default=Path("models/cstype"))
    parser.add_argument("--code-version", default="unknown")
    args = parser.parse_args()
    report = run(args.out, args.code_version)
    summary = {
        "chosen": report["selection"]["chosen"], "validationThreshold": report["selection"]["threshold"],
        "testMacroF1": {k: v["macroF1"] for k, v in report["test"]["byMethod"].items()},
        "testWithRejection": report["test"]["chosenWithRejection"], "latencyMs": report["test"]["latencyMs"],
        "bundle": report["bundle"], "leakage": report["data"]["leakage"],
    }
    print(json.dumps(summary, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
