"""고객 의견 조각 정답셋 평가 (TEST-PLAN 4.4, METRICS M-44~M-46).

사례마다 Provider를 한 번 부르고, Java와 같은 원문 구간 검사(CONTRACTS 9.3)를 거친 조각만 예측으로 센다.
결과는 JSONL에 누적하고 기록된 사례는 건너뛰므로 무료 한도 안에서 날을 나눠 이어서 실행할 수 있다.
한도 초과·시간 초과로 멈춘 시도도 `attempts-voc-*.jsonl`에 남긴다(결과 파일에는 남기지 않는다).
보고 수치는 확인용(holdout) 10건 기준이며 개발용(dev) 20건은 따로 보인다.

실행 (apps/ai에서):
  uv run python -m app.evaluation.voc_observations --provider local
  uv run --env-file .env python -m app.evaluation.voc_observations --provider gemini --limit 10
  uv run --env-file .env python -m app.evaluation.voc_observations --provider gemini --whole --only compound
  uv run python -m app.evaluation.voc_observations --report
"""

from __future__ import annotations

import argparse
import json
import os
import sys
import time
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Callable

import yaml
from langchain_core.exceptions import OutputParserException
from pydantic import ValidationError

from app.evaluation.support_analysis import (
    QuotaExceeded, _ratio, attempt_log_path, attempt_summary, load_results, log_attempt, redact, stop_kind)
from app.voc.models import Taxonomy, VocRequest
from app.voc.spans import locate

ROOT = Path(__file__).resolve().parents[4]
DEFAULT_CASES = ROOT / "data" / "voc-observation-eval.json"
DEFAULT_OUT_DIR = ROOT / "data" / "eval-runs"
TAXONOMY_FILE = ROOT / "apps" / "backend" / "src" / "main" / "resources" / "config" / "voc-taxonomy.yaml"
SEPARATOR = "\n\n"
AXES = ("subjectType", "attribute", "polarity")


def taxonomy_payload(path: Path = TAXONOMY_FILE) -> dict[str, Any]:
    """Java `VocTaxonomy.requestPayload()`와 같은 모양. 분류 값 목록의 기준은 Java YAML 하나다."""
    root = yaml.safe_load(path.read_text(encoding="utf-8"))
    subjects = []
    for code, subject in root["subjects"].items():
        attributes = subject["attributes"]
        entry: dict[str, Any] = {"code": code, "name": subject["name"], "attributes": list(attributes)}
        if subject.get("note"):
            entry["note"] = subject["note"]
        entry["attributeGuide"] = {
            key: value["name"] + (f" (예: {value['example']})" if value.get("example") else "")
            for key, value in attributes.items()}
        subjects.append(entry)
    return {
        "version": root["version"],
        "subjects": subjects,
        "polarities": ["POSITIVE", "NEGATIVE", "NEUTRAL"],
        "polarityGuide": {code: value.get("note", "") for code, value in root["polarities"].items()},
    }


def case_text(case: dict[str, Any]) -> str:
    return SEPARATOR.join(case["messages"])


def gold(case: dict[str, Any]) -> list[dict[str, Any]]:
    """정답 의견에 원문 구간을 붙인다. 같은 문장이 여러 번 나오면 왼쪽부터 차례로 쓴다."""
    text = case_text(case)
    spans = locate(text, [item["quote"] for item in case["expected"]])
    result = []
    for item, span in zip(case["expected"], spans):
        if span is None:
            raise ValueError(f"{case['id']}: 정답 quote가 원문에 없음 → {item['quote']!r}")
        result.append({**item, "spanStart": span[0], "spanEnd": span[1]})
    return result


def java_checks(text: str, body: dict[str, Any], taxonomy: Taxonomy, maximum: int) -> dict[str, Any]:
    """CONTRACTS 9.3을 그대로 옮긴 판정. Java `VocService.evaluate`와 같은 순서다."""
    observations = body.get("observations")
    if not isinstance(observations, list):
        return {"status": "FAILED", "failureCode": "INVALID_AI_OUTPUT", "accepted": [], "rejected": []}
    if body.get("taxonomyVersion") != taxonomy.version:
        return {"status": "FAILED", "failureCode": "VOC_TAXONOMY_MISMATCH", "accepted": [], "rejected": []}
    if len(observations) > maximum:
        return {"status": "FAILED", "failureCode": "VOC_TOO_MANY", "accepted": [], "rejected": []}
    accepted, rejected, seen = [], [], set()
    for index, item in enumerate(observations):
        start, end, quote = item.get("spanStart"), item.get("spanEnd"), item.get("quote")
        labels = tuple(item.get(axis) for axis in AXES)
        if not isinstance(start, int) or not isinstance(end, int) or start < 0 or end <= start or end > len(text):
            reason = "VOC_SPAN_OUT_OF_RANGE"
        elif text[start:end] != quote:
            reason = "VOC_SPAN_MISMATCH"
        elif not all(isinstance(value, str) for value in labels) or not taxonomy.valid(*labels):
            reason = "VOC_INVALID_LABEL"
        elif (start, end, labels) in seen:
            reason = "VOC_DUPLICATE"
        else:
            seen.add((start, end, labels))
            accepted.append({"spanStart": start, "spanEnd": end, "quote": quote,
                             **dict(zip(AXES, labels))})
            continue
        rejected.append({"index": index, "reason": reason, "proposal": item})
    if not rejected:
        status, failure = "SUCCEEDED", None
    elif accepted:
        status, failure = "PARTIAL", None
    else:
        status, failure = "FAILED", "VOC_ALL_REJECTED"
    return {"status": status, "failureCode": failure, "accepted": accepted, "rejected": rejected}


def _is_timeout(error: Exception) -> bool:
    """시간 초과는 모델의 답이 아니다. 기록하면 다시 실행해도 건너뛰어 누락으로 영구히 남으므로 멈춘다."""
    text = f"{type(error).__name__} {error}".lower()
    return isinstance(error, TimeoutError) or any(marker in text for marker in ("timeout", "timed out"))


def match(expected: list[dict[str, Any]], predicted: list[dict[str, Any]]) -> list[tuple[int, int]]:
    """METRICS 짝짓기 규칙: 짧은 쪽 길이의 절반 이상 겹치면 후보, 겹침이 큰 순서로 한 번씩만 짝짓는다."""
    candidates = []
    for gold_index, answer in enumerate(expected):
        for predicted_index, guess in enumerate(predicted):
            overlap = min(answer["spanEnd"], guess["spanEnd"]) - max(answer["spanStart"], guess["spanStart"])
            shorter = min(answer["spanEnd"] - answer["spanStart"], guess["spanEnd"] - guess["spanStart"])
            if overlap > 0 and overlap * 2 >= shorter:
                candidates.append((-overlap, gold_index, predicted_index))
    pairs, used_gold, used_predicted = [], set(), set()
    for _, gold_index, predicted_index in sorted(candidates):
        if gold_index in used_gold or predicted_index in used_predicted:
            continue
        used_gold.add(gold_index)
        used_predicted.add(predicted_index)
        pairs.append((gold_index, predicted_index))
    return pairs


def evaluate_case(provider: Any, case: dict[str, Any], taxonomy: dict[str, Any], maximum: int) -> dict[str, Any]:
    text = case_text(case)
    expected = gold(case)
    request = VocRequest.model_validate({"sourceId": 0, "text": text, "taxonomy": taxonomy, "maxObservations": maximum})
    record: dict[str, Any] = {"id": case["id"], "split": case["split"], "category": case["category"],
                              "maxObservations": maximum, "expected": expected}
    started = time.perf_counter()
    try:
        response = provider.extract(request)
    except (ValidationError, OutputParserException) as error:  # 운영 경로의 422와 같다. 사례 결과로 남긴다
        record.update(status="INVALID_SCHEMA", error=str(error)[:500], predicted=[], proposals=[], rejected=[])
    except Exception as error:  # noqa: BLE001 - 한도 초과·연결 실패·시간 초과는 사례 결과가 아니므로 멈춘다
        kind = stop_kind(error) or ("TIMEOUT" if _is_timeout(error) else None)
        if kind:
            raise QuotaExceeded(redact(f"{type(error).__name__}: {error}")[:300], kind) from error
        record.update(status="PROVIDER_ERROR", error=f"{type(error).__name__}: {str(error)[:400]}",
                      predicted=[], proposals=[], rejected=[])
    else:
        body = response.model_dump(by_alias=True)
        checked = java_checks(text, body, request.taxonomy, 10)
        record.update(status=checked["status"], failureCode=checked["failureCode"], predicted=checked["accepted"],
                      proposals=body["observations"], rejected=checked["rejected"], provider=body["provider"],
                      model=body["model"], promptVersion=body["promptVersion"])
    record["pairs"] = match(expected, record["predicted"])
    record["durationMs"] = max(0, int((time.perf_counter() - started) * 1000))
    record["evaluatedAt"] = datetime.now(timezone.utc).isoformat()
    return record


def metrics(results: list[dict[str, Any]]) -> dict[str, Any]:
    """M-44 의견 누락률, M-45 과분리율, M-46 축별 분류 일치율, 원문 구간 검사 제외 비율.

    실패한 실행은 저장되는 조각이 없으므로 정답 의견을 모두 누락으로 센다.
    """
    expected = sum(len(item["expected"]) for item in results)
    predicted = sum(len(item["predicted"]) for item in results)
    pairs = [(item["expected"][g], item["predicted"][p]) for item in results for g, p in item["pairs"]]
    proposals = sum(len(item["proposals"]) for item in results)
    rejected = sum(len(item["rejected"]) for item in results)
    none_cases = [item for item in results if item["category"] == "none"]
    return {
        "cases": len(results),
        "expectedObservations": expected,
        "predictedObservations": predicted,
        "matchedPairs": len(pairs),
        "M-44_omissionRate": _ratio(expected - len(pairs), expected),
        "M-45_overSplitRate": _ratio(predicted - len(pairs), predicted),
        "M-46_axisAgreement": {axis: _ratio(sum(1 for answer, guess in pairs if answer[axis] == guess[axis]), len(pairs))
                               for axis in AXES},
        "rejectedProposalRate": _ratio(rejected, proposals),
        "emptyOnNoOpinion": f"{sum(1 for item in none_cases if not item['predicted'])}/{len(none_cases)}",
        "averageDurationMs": round(sum(item["durationMs"] for item in results) / len(results)) if results else 0,
        "statusCounts": {status: sum(1 for item in results if item["status"] == status)
                         for status in sorted({item["status"] for item in results})},
    }


def run(provider: Any, cases: list[dict[str, Any]], out: Path, limit: int | None, maximum: int,
        log: Callable[[str], None] = print) -> int:
    taxonomy = taxonomy_payload()
    done = {item["id"] for item in load_results(out)}
    pending = [case for case in cases if case["id"] not in done]
    if limit is not None:
        pending = pending[:limit]
    out.parent.mkdir(parents=True, exist_ok=True)
    written = 0
    for case in pending:
        started = time.perf_counter()
        try:
            record = evaluate_case(provider, case, taxonomy, maximum)
        except QuotaExceeded as error:
            log_attempt(out, case["id"], f"STOPPED_{error.kind}", max(0, int((time.perf_counter() - started) * 1000)),
                        str(error))
            log(f"실행 중단({error.kind}): {case['id']} 전까지 {written}건 기록. 시도는 {attempt_log_path(out).name}에 "
                f"남김. 다음 실행에서 이어서 진행. ({error})")
            break
        with out.open("a", encoding="utf-8") as file:
            file.write(json.dumps(record, ensure_ascii=False) + "\n")
        log_attempt(out, case["id"], record["status"], record["durationMs"])
        written += 1
        log(f"{record['id']:<8} {record['status']:<16} 정답 {len(record['expected'])} 예측 {len(record['predicted'])} "
            f"짝 {len(record['pairs'])} {record['durationMs']}ms")
    log(f"기록 {written}건, 누적 {len(done) + written}/{len(cases)}건 → {out}")
    return written


def report(out_dir: Path, cases: list[dict[str, Any]]) -> str:
    lines: list[str] = []
    files = sorted(out_dir.glob("voc-*.jsonl")) if out_dir.exists() else []
    for path in files:
        results = load_results(path)
        lines.append(f"## {path.stem} ({len(results)}건)")
        attempts = attempt_summary(path)
        if attempts:
            lines.append(attempts)
        for split in ("holdout", "dev"):
            part = [item for item in results if item["split"] == split]
            if part:
                label = "확인용(보고 기준)" if split == "holdout" else "개발용"
                lines.append(f"### {label} {len(part)}건")
                lines.append(json.dumps(metrics(part), ensure_ascii=False, indent=2))
        for item in results:
            missed = len(item["expected"]) - len(item["pairs"])
            extra = len(item["predicted"]) - len(item["pairs"])
            wrong = [axis for g, p in item["pairs"] for axis in AXES
                     if item["expected"][g][axis] != item["predicted"][p][axis]]
            if missed or extra or wrong or item["status"] not in ("SUCCEEDED",):
                lines.append(f"- {item['id']} {item['split']} {item['category']} {item['status']} "
                             f"누락 {missed} 과분리 {extra} 축 오류 {wrong}")
    whole = {path.stem.removesuffix("-whole"): path for path in files if path.stem.endswith("-whole")}
    for stem, path in whole.items():
        split_path = out_dir / f"{stem}.jsonl"
        if not split_path.exists():
            continue
        compound = {case["id"] for case in cases if case["category"] == "compound"}
        split_results = [item for item in load_results(split_path) if item["id"] in compound]
        whole_results = [item for item in load_results(path) if item["id"] in compound]
        common = {item["id"] for item in split_results} & {item["id"] for item in whole_results}
        missed = lambda items: sum(len(item["expected"]) - len(item["pairs"]) for item in items if item["id"] in common)  # noqa: E731
        lines.append(f"## 가설 비교 {stem} — 복합 의견 {len(common)}건 누락 의견 수: "
                     f"조각으로 나눠 분류 {missed(split_results)} / 원문 전체를 하나로 분류 {missed(whole_results)}")
    return "\n".join(lines) if lines else "기록된 평가 결과 없음"


def build(provider_name: str) -> Any:
    os.environ["AI_PROVIDER"] = provider_name
    from app.voc import build_voc_provider
    return build_voc_provider()


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="고객 의견 조각 정답셋 평가 (TEST-PLAN 4.4)")
    parser.add_argument("--provider", choices=["local", "gemini"])
    parser.add_argument("--limit", type=int, help="이번 실행에서 부를 최대 사례 수. gemini 기본 10")
    parser.add_argument("--whole", action="store_true", help="가설 비교: maxObservations=1로 원문 전체를 하나로 분류")
    parser.add_argument("--only", choices=["compound", "single", "none", "edge"], help="이 구성의 사례만 실행")
    parser.add_argument("--cases", type=Path, default=DEFAULT_CASES)
    parser.add_argument("--out-dir", type=Path, default=DEFAULT_OUT_DIR)
    parser.add_argument("--report", action="store_true")
    args = parser.parse_args(argv)
    cases = json.loads(args.cases.read_text(encoding="utf-8"))
    if args.report:
        print(report(args.out_dir, cases))
        return 0
    if not args.provider:
        parser.error("--provider 또는 --report가 필요합니다")
    if args.only:
        cases = [case for case in cases if case["category"] == args.only]
    provider = build(args.provider)
    model = getattr(provider, "model_name", "baseline")
    name = "local-baseline" if args.provider == "local" else f"gemini-{model}"
    limit = args.limit if args.limit is not None else (10 if args.provider == "gemini" else None)
    out = args.out_dir / f"voc-{name}{'-whole' if args.whole else ''}.jsonl"
    run(provider, cases, out, limit, 1 if args.whole else 10)
    return 0


if __name__ == "__main__":
    sys.exit(main())
