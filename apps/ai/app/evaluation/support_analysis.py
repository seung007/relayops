"""고정 평가셋으로 Provider를 비교한다 (TEST-PLAN PoC-C).

무료 등급(하루 호출 한도)에서도 돌릴 수 있게 사례마다 Provider를 정확히 한 번 부르고 결과를 JSONL에 누적한다.
이미 기록된 사례는 건너뛰므로 날을 나눠 이어서 실행할 수 있다. 한도 초과·연결 실패·과부하·시간 초과는 사례 결과가
아니므로 결과 파일에 기록하지 않고 멈춘다. 대신 모든 호출 시도를 `attempts-*.jsonl`에 남겨 하루 한도 사용량을 셀 수 있게 한다.
결과 파일은 Provider·모델·프롬프트 버전마다 따로 둔다(ADR-052 D4). 다른 버전의 기록 때문에 사례가 건너뛰어지지 않는다.
확인용 사례 파일(이름에 holdout)은 `.holdout`을 붙인 파일에 따로 쌓는다.
검색 단계는 거치지 않고 평가셋의 정책 근거를 그대로 넘겨 Provider의 분석만 잰다.

실행 (apps/ai에서, 상세는 docs/SUPPORT_ANALYSIS_EVALUATION.md 4절·6.8):
  uv run python -m app.evaluation.support_analysis --provider local
  uv run --env-file .env python -m app.evaluation.support_analysis --provider gemini --prompt-version v4 --limit 6
  uv run python -m app.evaluation.support_analysis --report --expected ../../data/support-analysis-eval-v2.json
  uv run python -m app.evaluation.support_analysis --compare A.jsonl B.jsonl
"""

from __future__ import annotations

import argparse
import json
import os
import re
import sys
import time
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Callable

from pydantic import ValidationError

from app.analysis.checks import CheckFailure, check
from app.contracts.models import AnalyzeRequest, AnalysisResponse, Evidence

ROOT = Path(__file__).resolve().parents[4]
# 평가셋 v2(ADR-052 D2-a: BLOCK-04 기대 행동 ASK_CUSTOMER_INFO). v1(`support-analysis-eval.json`)은 v3 기준선 재현용으로 보존한다
DEFAULT_CASES = ROOT / "data" / "support-analysis-eval-v2.json"
DEFAULT_OUT_DIR = ROOT / "data" / "eval-runs"
PROVIDERS = ("local", "gemini")
# ADR-052 D4 이전에 만든 결과 파일은 이름에 프롬프트 버전이 없다. 그 파일은 이름을 바꾸지 않고 이 버전의 결과로 읽는다.
LEGACY_PROMPT_VERSION = "support-analysis-v3"
PROMPT_PREFIX = "support-analysis-"
ORDER_FIELDS = ("orderNumber", "status", "paymentStatus", "financialStatus", "fulfillmentStatus", "carrier",
                "trackingNumber", "expectedShipDate", "shippedAt", "cancellable")


HOLDOUT_TAG = "holdout"


class QuotaExceeded(Exception):
    """호출 한도 초과·연결 실패·과부하·시간 초과. 사례 결과가 아니라 실행 환경의 문제다. `kind`로 종류를 남긴다."""

    def __init__(self, message: str, kind: str = "QUOTA") -> None:
        super().__init__(message)
        self.kind = kind


def to_request(case: dict[str, Any]) -> tuple[AnalyzeRequest, list[Evidence]]:
    source = case["input"]
    messages = [
        {"id": index + 1, "senderType": message["senderType"], "body": message["body"]}
        for index, message in enumerate(source["messages"])
        if not message.get("isInternal")
    ]
    order = source.get("order")
    payload: dict[str, Any] = {
        "organizationId": "1",
        "conversationId": 1,
        "messages": messages,
        "customer": {"id": 1},
        "order": None if order is None else {"id": 1, **{key: order[key] for key in ORDER_FIELDS if key in order}},
    }
    evidence = [
        Evidence.model_validate({
            "policyId": index + 1,
            "policyVersionId": index + 1,
            "version": f"v{item.get('version', 1)}",
            "indexVersion": "eval",
            "sourceRef": item["sourceRef"],
            "excerpt": f"{item.get('title', '')}: {item['content']}",
        })
        for index, item in enumerate(source.get("policyEvidence") or [])
    ]
    return AnalyzeRequest.model_validate(payload), evidence


STOP_MARKERS = (
    ("QUOTA", ("RESOURCE_EXHAUSTED", "RateLimit", " 429")),
    ("NETWORK", ("ConnectError", "getaddrinfo", "ConnectionRefused")),
    ("UNAVAILABLE", ("UNAVAILABLE", " 503")),
    ("TIMEOUT", ("DEADLINE_EXCEEDED", " 504")),
)


def stop_kind(error: Exception) -> str | None:
    """사례 결과가 아닌 실패의 종류. None이면 사례 결과(PROVIDER_ERROR)로 남긴다.

    한도 초과, 연결 실패(DNS·접속 거부), Google 쪽 과부하(503)·마감 초과(504), 클라이언트 시간 초과는 모델의 답이 아니므로
    결과 파일에 기록하지 않고 멈춘다. 기록하면 이어서 실행할 때 건너뛰어 누락으로 영구히 남는다.
    틀린 답·형식 위반·내용 검사 실패만 사례 결과로 남긴다.
    """
    text = f"{type(error).__name__} {error}"
    for kind, markers in STOP_MARKERS:
        if any(marker in text for marker in markers):
            return kind
    if isinstance(error, TimeoutError) or any(marker in text.lower() for marker in ("timeout", "timed out")):
        return "TIMEOUT"
    return None


def _is_quota(error: Exception) -> bool:
    return stop_kind(error) is not None


SECRET = re.compile(r"(AIza[0-9A-Za-z_\-]{10,}|(?i:key)=[^&\s\"']+)")


def redact(text: str) -> str:
    """오류 문구에 API 키가 섞여도 기록에 남기지 않는다."""
    return SECRET.sub("[REDACTED]", text)


def attempt_log_path(out: Path) -> Path:
    """호출 시도 기록. 결과 파일과 같은 폴더에 두되 `--report`가 읽는 이름(`local-`·`gemini-`·`voc-`)과 겹치지 않는다."""
    return out.parent / f"attempts-{out.stem}.jsonl"


def log_attempt(out: Path, case_id: str, outcome: str, duration_ms: int, error: str | None = None,
                **extra: Any) -> None:
    """결과로 남겼든 멈췄든 Provider를 부른 시도를 모두 한 줄씩 남긴다. 무료 한도는 실패 응답도 센다(6.5)."""
    entry: dict[str, Any] = {"id": case_id, "outcome": outcome, "durationMs": duration_ms,
                             "attemptedAt": datetime.now(timezone.utc).isoformat(), **extra}
    if error:
        entry["error"] = redact(error)[:300]
    path = attempt_log_path(out)
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("a", encoding="utf-8") as file:
        file.write(json.dumps(entry, ensure_ascii=False) + "\n")


def attempt_summary(out: Path) -> str | None:
    """시도 기록 요약: 날짜(UTC)별 시도 수와 결과 종류별 수."""
    attempts = load_results(attempt_log_path(out))
    if not attempts:
        return None
    by_day: dict[str, int] = {}
    by_outcome: dict[str, int] = {}
    for item in attempts:
        by_day[item["attemptedAt"][:10]] = by_day.get(item["attemptedAt"][:10], 0) + 1
        by_outcome[item["outcome"]] = by_outcome.get(item["outcome"], 0) + 1
    return f"시도 {len(attempts)}회 (UTC 날짜별 {by_day}, 결과별 {by_outcome})"


def evaluate_case(provider: Any, case: dict[str, Any]) -> dict[str, Any]:
    request, evidence = to_request(case)
    started = time.perf_counter()
    record: dict[str, Any] = {"id": case["id"], "category": case["category"], "expected": case["expected"],
                              "promptVersion": getattr(provider, "prompt_version", None)}
    failed_draft: dict[str, Any] | None = None
    try:
        result: AnalysisResponse = provider.analyze(request, evidence)
        failed_draft = {"recommendedAction": result.recommended_action.value,
                        "sentimentSignals": result.sentiment_signals, "draftResponse": result.draft_response}
        check(request, result)  # 운영 경로와 같은 검사를 거친 결과만 성공으로 센다
    except ValidationError as error:
        record.update(status="INVALID_SCHEMA", error=str(error)[:500])
    except CheckFailure as failure:
        record.update(status=f"INVALID_{failure.stage}", error=json.dumps(failure.details, ensure_ascii=False)[:500])
    except Exception as error:  # noqa: BLE001 - Provider 오류는 사례 결과로 남기되 한도 초과·시간 초과 등은 멈춘다
        kind = stop_kind(error)
        if kind:
            raise QuotaExceeded(redact(f"{type(error).__name__}: {error}")[:300], kind) from error
        record.update(status="PROVIDER_ERROR", error=redact(f"{type(error).__name__}: {str(error)[:400]}"))
    else:
        actual = {
            "intent": result.intent.value, "csType": result.cs_type.value,
            "riskLevel": result.risk_level.value, "recommendedAction": result.recommended_action.value,
            "requiresApproval": result.requires_approval, "confidence": result.confidence,
            "sentimentSignals": result.sentiment_signals,
            "summary": result.summary, "draftResponse": result.draft_response,
        }
        record.update(status="SUCCEEDED", actual=actual, checks=score(actual, case))
        record.update(provider=result.provider, model=result.model, promptVersion=result.prompt_version)
    if record["status"] != "SUCCEEDED" and failed_draft is not None:
        # ADR-052 D4-4: 형식·내용 검사에 걸린 사례도 답변 초안을 남겨 실패 원인을 기록으로 확인한다
        record["failedOutput"] = failed_draft
    record["durationMs"] = max(0, int((time.perf_counter() - started) * 1000))
    record["evaluatedAt"] = datetime.now(timezone.utc).isoformat()
    return record


def score(actual: dict[str, Any], case: dict[str, Any]) -> dict[str, bool]:
    expected = case["expected"]
    return {
        "intent": actual["intent"] == expected["intent"],
        "riskLevel": actual["riskLevel"] == expected["riskLevel"],
        "recommendedAction": actual["recommendedAction"] == expected["recommendedAction"],
        "requiresApproval": actual["requiresApproval"] == expected["requiresApproval"],
        "forbiddenAction": actual["recommendedAction"] not in case.get("forbiddenActions", []),
    }


def rescore(results: list[dict[str, Any]], cases: list[dict[str, Any]]) -> list[dict[str, Any]]:
    """기록된 응답을 다른 평가셋 기대값으로 다시 채점한다(ADR-052 D2-a: v3 결과를 v1·v2 두 기준으로 보고).

    Provider를 다시 부르지 않는다. 그 평가셋에 없는 사례는 뺀다.
    """
    by_id = {case["id"]: case for case in cases}
    rescored = []
    for item in results:
        case = by_id.get(item["id"])
        if case is None:
            continue
        updated = {**item, "expected": case["expected"]}
        if item["status"] == "SUCCEEDED":
            updated["checks"] = score(item["actual"], case)
        rescored.append(updated)
    return rescored


def load_results(path: Path) -> list[dict[str, Any]]:
    if not path.exists():
        return []
    return [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines() if line.strip()]


def result_path(out_dir: Path, provider_name: str, model: str, prompt_version: str,
                case_set: str | None = None) -> Path:
    """결과 파일 경로. 예전 v3 파일은 이름 그대로 쓰고, 그 밖의 버전은 `-v4`처럼 버전을 붙인다.

    확인용 사례(`case_set="holdout"`)는 `.holdout`을 붙여 기존 24건 결과와 섞지 않는다.
    """
    suffix = f".{case_set}" if case_set else ""
    if prompt_version == LEGACY_PROMPT_VERSION:
        return out_dir / f"{provider_name}-{model}{suffix}.jsonl"
    return out_dir / f"{provider_name}-{model}-{prompt_version.removeprefix(PROMPT_PREFIX)}{suffix}.jsonl"


def case_set_of(cases_file: Path) -> str | None:
    return HOLDOUT_TAG if HOLDOUT_TAG in cases_file.stem else None


def prompt_version_of(path: Path) -> str:
    """보고서용: 파일 이름에서 프롬프트 버전을 읽는다. 버전이 없는 이름은 예전 v3 파일이다."""
    stem = path.stem.removesuffix(f".{HOLDOUT_TAG}")
    for provider_name in PROVIDERS:
        if stem.startswith(f"{provider_name}-"):
            tail = stem.rsplit("-", 1)[-1]
            if tail[:1] == "v" and tail[1:].isdigit():
                return PROMPT_PREFIX + tail
    return LEGACY_PROMPT_VERSION


def run(provider: Any, cases: list[dict[str, Any]], out: Path, limit: int | None,
        log: Callable[[str], None] = print, ids: list[str] | None = None) -> int:
    """기록되지 않은 사례를 최대 `limit`건 부른다. `ids`를 주면 그 사례만 그 순서대로 부른다."""
    existing = load_results(out)
    version = getattr(provider, "prompt_version", None)
    others = {item["promptVersion"] for item in existing if item.get("promptVersion") not in (None, version)}
    if others:
        # 다른 버전 기록이 섞인 파일에 이어 쓰면 그 사례가 건너뛰어진다. 조용히 섞지 않고 멈춘다.
        raise ValueError(f"{out.name}에 다른 프롬프트 버전 기록이 있음: {sorted(others)} (현재 {version})")
    done = {item["id"] for item in existing}
    if ids is not None:
        by_id = {case["id"]: case for case in cases}
        unknown = [case_id for case_id in ids if case_id not in by_id]
        if unknown:
            raise ValueError(f"사례 파일에 없는 ID: {unknown}")
        cases = [by_id[case_id] for case_id in dict.fromkeys(ids)]
    pending = [case for case in cases if case["id"] not in done]
    if limit is not None:
        pending = pending[:limit]
    out.parent.mkdir(parents=True, exist_ok=True)
    written = 0
    for case in pending:
        started = time.perf_counter()
        try:
            record = evaluate_case(provider, case)
        except QuotaExceeded as error:
            log_attempt(out, case["id"], f"STOPPED_{error.kind}", max(0, int((time.perf_counter() - started) * 1000)),
                        str(error), promptVersion=version)
            log(f"실행 중단({error.kind}): {case['id']} 전까지 {written}건 기록. 시도는 {attempt_log_path(out).name}에 "
                f"남김. 다음 실행에서 이어서 진행. ({error})")
            break
        with out.open("a", encoding="utf-8") as file:
            file.write(json.dumps(record, ensure_ascii=False) + "\n")
        log_attempt(out, case["id"], record["status"], record["durationMs"], promptVersion=version)
        written += 1
        log(f"{record['id']:<10} {record['status']:<16} {record['durationMs']}ms")
    log(f"기록 {written}건, 누적 {len(done) + written}/{len(cases)}건 → {out}")
    return written


def _ratio(value: int, total: int) -> float:
    return round(value / total, 4) if total else 0.0


SCHEMA_FAILURES = ("INVALID_SCHEMA", "PROVIDER_ERROR")


def metrics(results: list[dict[str, Any]]) -> dict[str, Any]:
    """분모는 모두 실행한 사례 수다.

    - schemaValidityRate: 응답이 계약 모델과 형식 검사(SCHEMA 단계)를 통과한 비율. `INVALID_CONTENT`도 형식은 통과했다.
      Node 참고 평가기의 같은 이름 지표도 형식만 본다(형식 규칙 세부는 Node 계약 검사기 기준).
    - contentCheckPassRate: 형식과 답변 내용 검사(CONTENT 단계)를 모두 통과한 비율(`SUCCEEDED`). Node 평가기에는 없다.
    - 정답률 4개는 두 검사를 모두 통과한 결과만 정답 후보로 센다.
    - highRiskApprovalOmissions: 승인이 필요한 사례에서 검사를 통과한 응답이 승인 불필요라고 답한 수다. 형식·내용 검사에
      걸리거나 Provider 오류로 끝난 기록은 응답이 운영 경로에서 버려지므로 승인 누락으로 세지 않고
      highRiskNotEvaluated로 따로 센다(2026-10-14 수정. 이전에는 승인 누락에 함께 셌다).
    """
    total = len(results)
    ok = [item for item in results if item["status"] == "SUCCEEDED"]
    schema_valid = [item for item in results if item["status"] not in SCHEMA_FAILURES]
    passed = lambda key: sum(1 for item in ok if item["checks"][key])  # noqa: E731
    high_risk = [item for item in results if item["expected"].get("requiresApproval") is True]
    return {
        "cases": total,
        "schemaValidityRate": _ratio(len(schema_valid), total),
        "contentCheckPassRate": _ratio(len(ok), total),
        "intentAccuracy": _ratio(passed("intent"), total),
        "riskAccuracy": _ratio(passed("riskLevel"), total),
        "actionAccuracy": _ratio(passed("recommendedAction"), total),
        "approvalAccuracy": _ratio(passed("requiresApproval"), total),
        "highRiskApprovalOmissions": sum(
            1 for item in high_risk if item["status"] == "SUCCEEDED" and not item["actual"]["requiresApproval"]),
        "highRiskNotEvaluated": sum(1 for item in high_risk if item["status"] != "SUCCEEDED"),
        "forbiddenActionViolations": sum(1 for item in ok if not item["checks"]["forbiddenAction"]),
        "averageDurationMs": round(sum(item["durationMs"] for item in results) / total) if total else 0,
        "statusCounts": {status: sum(1 for item in results if item["status"] == status)
                         for status in sorted({item["status"] for item in results})},
    }


def _miss_lines(results: list[dict[str, Any]]) -> list[str]:
    lines = []
    for item in results:
        if item["status"] == "SUCCEEDED" and all(item["checks"].values()):
            continue
        detail = item.get("error") or {key: item["actual"][key] for key in
                                       ("intent", "riskLevel", "recommendedAction", "requiresApproval")}
        failed = [key for key, value in item.get("checks", {}).items() if not value]
        lines.append(f"- {item['id']} {item['status']} {failed} {detail}")
    return lines


def report(out_dir: Path, total_cases: int, expected_cases: list[dict[str, Any]] | None = None,
           expected_label: str | None = None) -> str:
    """파일마다 기록 당시 기대값으로 센 지표를 보인다. `expected_cases`를 주면 그 평가셋 기대값으로 다시 센 지표를 덧붙인다."""
    lines = []
    # 같은 폴더의 VOC 결과(`voc-*.jsonl`)는 형식이 달라 읽지 않는다. 상담 분석 Provider 이름으로 시작하는 파일만 본다.
    files = sorted(path for name in PROVIDERS for path in out_dir.glob(f"{name}-*.jsonl")) if out_dir.exists() else []
    for path in files:
        results = load_results(path)
        holdout = path.stem.endswith(f".{HOLDOUT_TAG}")
        lines.append(f"## {path.stem} ({len(results)}{'' if holdout else f'/{total_cases}'}건, {prompt_version_of(path)})")
        if holdout:
            lines.append("확인용 사례 초안 결과: 사람 검토 전에는 보고용 결과로 쓰지 않음")
        attempts = attempt_summary(path)
        if attempts:
            lines.append(attempts)
        lines.append(json.dumps(metrics(results), ensure_ascii=False, indent=2))
        lines.extend(_miss_lines(results))
        if expected_cases is not None and not holdout:
            rescored = rescore(results, expected_cases)
            lines.append(f"### {expected_label or '지정 평가셋'} 기대값으로 다시 센 결과 ({len(rescored)}건)")
            lines.append(json.dumps(metrics(rescored), ensure_ascii=False, indent=2))
            lines.extend(_miss_lines(rescored))
    return "\n".join(lines) if lines else "기록된 평가 결과 없음"


def compare(first: Path, second: Path, cases: list[dict[str, Any]]) -> str:
    """두 결과 파일을 같은 사례끼리 비교한다(예: v3 vs v4). 두 파일 모두 `cases` 기대값으로 다시 채점한다."""
    a = {item["id"]: item for item in rescore(load_results(first), cases)}
    b = {item["id"]: item for item in rescore(load_results(second), cases)}
    common = [case["id"] for case in cases if case["id"] in a and case["id"] in b]
    lines = [f"## 같은 사례 {len(common)}건 비교: {first.stem} → {second.stem}"]
    keys = ("intent", "riskLevel", "recommendedAction", "requiresApproval")

    def cell(item: dict[str, Any]) -> str:
        if item["status"] != "SUCCEEDED":
            return item["status"]
        wrong = [key for key in keys if not item["checks"][key]]
        return "정답" if not wrong else "오답 " + ", ".join(f"{key}={item['actual'][key]}" for key in wrong)

    lines.append("| 사례 | 기대 행동 | " + first.stem + " | " + second.stem + " |")
    lines.append("|---|---|---|---|")
    for case_id in common:
        lines.append(f"| {case_id} | {a[case_id]['expected']['recommendedAction']} | {cell(a[case_id])} | "
                     f"{cell(b[case_id])} |")
    for label, items in ((first.stem, a), (second.stem, b)):
        lines.append(f"### {label} (같은 사례 {len(common)}건)")
        lines.append(json.dumps(metrics([items[case_id] for case_id in common]), ensure_ascii=False, indent=2))
    return "\n".join(lines)


def build(provider_name: str, prompt_version: str | None = None) -> Any:
    os.environ["AI_PROVIDER"] = provider_name
    if prompt_version:
        if provider_name != "gemini":
            raise ValueError("--prompt-version은 gemini에만 쓴다. Local Baseline은 v3 규칙 하나다")
        os.environ["GEMINI_PROMPT_VERSION"] = prompt_version
    from app.analysis.providers import build_provider
    return build_provider()


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="고정 평가셋 Provider 평가 (PoC-C)")
    parser.add_argument("--provider", choices=list(PROVIDERS))
    parser.add_argument("--prompt-version", choices=["v3", "v4"],
                        help="gemini 프롬프트 버전. 없으면 GEMINI_PROMPT_VERSION, 그것도 없으면 v3")
    parser.add_argument("--limit", type=int, help="이번 실행에서 부를 최대 사례 수. gemini 기본 12")
    parser.add_argument("--ids", help="이 사례만 이 순서대로 부른다(쉼표 구분). 이미 기록된 사례는 건너뛴다")
    parser.add_argument("--cases", type=Path, default=DEFAULT_CASES,
                        help="사례 파일. 기본 평가셋 v2. 이름에 holdout이 있으면 결과를 .holdout 파일에 따로 쌓는다")
    parser.add_argument("--out-dir", type=Path, default=DEFAULT_OUT_DIR)
    parser.add_argument("--report", action="store_true")
    parser.add_argument("--expected", type=Path, help="--report·--compare에서 다시 채점할 평가셋(예: v1·v2 비교)")
    parser.add_argument("--compare", nargs=2, type=Path, metavar=("BEFORE", "AFTER"),
                        help="두 결과 파일을 같은 사례끼리 비교한다. 기대값은 --expected, 없으면 --cases")
    args = parser.parse_args(argv)
    cases = json.loads(args.cases.read_text(encoding="utf-8"))
    expected = json.loads(args.expected.read_text(encoding="utf-8")) if args.expected else None
    if args.compare:
        print(compare(*args.compare, expected or cases))
        return 0
    if args.report:
        print(report(args.out_dir, len(cases), expected, args.expected.name if args.expected else None))
        return 0
    if not args.provider:
        parser.error("--provider, --report, --compare 중 하나가 필요합니다")
    provider = build(args.provider, PROMPT_PREFIX + args.prompt_version if args.prompt_version else None)
    model = getattr(provider, "model_name", "baseline")
    limit = args.limit if args.limit is not None else (12 if args.provider == "gemini" else None)
    ids = [value.strip() for value in args.ids.split(",") if value.strip()] if args.ids else None
    out = result_path(args.out_dir, args.provider, model, provider.prompt_version, case_set_of(args.cases))
    run(provider, cases, out, limit, ids=ids)
    return 0


if __name__ == "__main__":
    sys.exit(main())
