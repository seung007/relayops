"""고정 평가셋으로 Provider를 비교한다 (TEST-PLAN PoC-C).

무료 등급(하루 호출 한도)에서도 돌릴 수 있게 사례마다 Provider를 정확히 한 번 부르고 결과를 JSONL에 누적한다.
이미 기록된 사례는 건너뛰므로 날을 나눠 이어서 실행할 수 있다. 한도 초과는 사례 결과가 아니므로 기록하지 않고 멈춘다.
결과 파일은 Provider·모델·프롬프트 버전마다 따로 둔다(ADR-052 D4). 다른 버전의 기록 때문에 사례가 건너뛰어지지 않는다.
검색 단계는 거치지 않고 평가셋의 정책 근거를 그대로 넘겨 Provider의 분석만 잰다.

실행 (apps/ai에서):
  uv run python -m app.evaluation.support_analysis --provider local
  uv run python -m app.evaluation.support_analysis --provider gemini --limit 12
  uv run python -m app.evaluation.support_analysis --report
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

from pydantic import ValidationError

from app.analysis.checks import CheckFailure, check
from app.contracts.models import AnalyzeRequest, AnalysisResponse, Evidence

ROOT = Path(__file__).resolve().parents[4]
DEFAULT_CASES = ROOT / "data" / "support-analysis-eval.json"
DEFAULT_OUT_DIR = ROOT / "data" / "eval-runs"
PROVIDERS = ("local", "gemini")
# ADR-052 D4 이전에 만든 결과 파일은 이름에 프롬프트 버전이 없다. 그 파일은 이름을 바꾸지 않고 이 버전의 결과로 읽는다.
LEGACY_PROMPT_VERSION = "support-analysis-v3"
PROMPT_PREFIX = "support-analysis-"
ORDER_FIELDS = ("orderNumber", "status", "paymentStatus", "financialStatus", "fulfillmentStatus", "carrier",
                "trackingNumber", "expectedShipDate", "shippedAt", "cancellable")


class QuotaExceeded(Exception):
    """호출 한도 초과나 네트워크 연결 실패. 사례 결과가 아니라 실행 환경의 문제다."""


def to_request(case: dict[str, Any]) -> tuple[AnalyzeRequest, list[Evidence]]:
    source = case["input"]
    messages = [
        {"id": index + 1, "senderType": message["senderType"], "body": message["body"]}
        for index, message in enumerate(source["messages"])
        if not message.get("isInternal")
    ]
    order = source.get("order")
    payload: dict[str, Any] = {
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


def _is_quota(error: Exception) -> bool:
    # 한도 초과, 연결 실패(DNS·접속 거부), Google 쪽 과부하(503)·마감 초과(504)는 모델의 답이 아니므로
    # 기록하지 않고 멈춘다. 틀린 답·형식 위반·내용 검사 실패만 사례 결과로 남긴다.
    text = f"{type(error).__name__} {error}"
    return any(marker in text for marker in (
        "RESOURCE_EXHAUSTED", "RateLimit", " 429", "ConnectError", "getaddrinfo", "ConnectionRefused",
        "UNAVAILABLE", "DEADLINE_EXCEEDED", " 503", " 504"))


def evaluate_case(provider: Any, case: dict[str, Any]) -> dict[str, Any]:
    request, evidence = to_request(case)
    started = time.perf_counter()
    record: dict[str, Any] = {"id": case["id"], "category": case["category"], "expected": case["expected"],
                              "promptVersion": getattr(provider, "prompt_version", None)}
    try:
        result: AnalysisResponse = provider.analyze(request, evidence)
        check(request, result)  # 운영 경로와 같은 검사를 거친 결과만 성공으로 센다
    except ValidationError as error:
        record.update(status="INVALID_SCHEMA", error=str(error)[:500])
    except CheckFailure as failure:
        record.update(status=f"INVALID_{failure.stage}", error=json.dumps(failure.details, ensure_ascii=False)[:500])
    except Exception as error:  # noqa: BLE001 - Provider 오류는 사례 결과로 남기되 한도 초과는 멈춘다
        if _is_quota(error):
            raise QuotaExceeded(str(error)[:300]) from error
        record.update(status="PROVIDER_ERROR", error=f"{type(error).__name__}: {str(error)[:400]}")
    else:
        expected = case["expected"]
        record.update(
            status="SUCCEEDED",
            actual={
                "intent": result.intent.value, "csType": result.cs_type.value,
                "riskLevel": result.risk_level.value, "recommendedAction": result.recommended_action.value,
                "requiresApproval": result.requires_approval, "confidence": result.confidence,
                "summary": result.summary, "draftResponse": result.draft_response,
            },
            checks={
                "intent": result.intent.value == expected["intent"],
                "riskLevel": result.risk_level.value == expected["riskLevel"],
                "recommendedAction": result.recommended_action.value == expected["recommendedAction"],
                "requiresApproval": result.requires_approval == expected["requiresApproval"],
                "forbiddenAction": result.recommended_action.value not in case.get("forbiddenActions", []),
            },
        )
        record.update(provider=result.provider, model=result.model, promptVersion=result.prompt_version)
    record["durationMs"] = max(0, int((time.perf_counter() - started) * 1000))
    record["evaluatedAt"] = datetime.now(timezone.utc).isoformat()
    return record


def load_results(path: Path) -> list[dict[str, Any]]:
    if not path.exists():
        return []
    return [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines() if line.strip()]


def result_path(out_dir: Path, provider_name: str, model: str, prompt_version: str) -> Path:
    """결과 파일 경로. 예전 v3 파일은 이름 그대로 쓰고, 그 밖의 버전은 `-v4`처럼 버전을 붙인다."""
    if prompt_version == LEGACY_PROMPT_VERSION:
        return out_dir / f"{provider_name}-{model}.jsonl"
    return out_dir / f"{provider_name}-{model}-{prompt_version.removeprefix(PROMPT_PREFIX)}.jsonl"


def prompt_version_of(path: Path) -> str:
    """보고서용: 파일 이름에서 프롬프트 버전을 읽는다. 버전이 없는 이름은 예전 v3 파일이다."""
    for provider_name in PROVIDERS:
        if path.stem.startswith(f"{provider_name}-"):
            tail = path.stem.rsplit("-", 1)[-1]
            if tail[:1] == "v" and tail[1:].isdigit():
                return PROMPT_PREFIX + tail
    return LEGACY_PROMPT_VERSION


def run(provider: Any, cases: list[dict[str, Any]], out: Path, limit: int | None,
        log: Callable[[str], None] = print) -> int:
    existing = load_results(out)
    version = getattr(provider, "prompt_version", None)
    others = {item["promptVersion"] for item in existing if item.get("promptVersion") not in (None, version)}
    if others:
        # 다른 버전 기록이 섞인 파일에 이어 쓰면 그 사례가 건너뛰어진다. 조용히 섞지 않고 멈춘다.
        raise ValueError(f"{out.name}에 다른 프롬프트 버전 기록이 있음: {sorted(others)} (현재 {version})")
    done = {item["id"] for item in existing}
    pending = [case for case in cases if case["id"] not in done]
    if limit is not None:
        pending = pending[:limit]
    out.parent.mkdir(parents=True, exist_ok=True)
    written = 0
    for case in pending:
        try:
            record = evaluate_case(provider, case)
        except QuotaExceeded as error:
            log(f"한도 초과로 중단: {case['id']} 전까지 {written}건 기록. 다음 실행에서 이어서 진행. ({error})")
            break
        with out.open("a", encoding="utf-8") as file:
            file.write(json.dumps(record, ensure_ascii=False) + "\n")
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
            1 for item in high_risk if item["status"] != "SUCCEEDED" or not item["actual"]["requiresApproval"]),
        "forbiddenActionViolations": sum(1 for item in ok if not item["checks"]["forbiddenAction"]),
        "averageDurationMs": round(sum(item["durationMs"] for item in results) / total) if total else 0,
        "statusCounts": {status: sum(1 for item in results if item["status"] == status)
                         for status in sorted({item["status"] for item in results})},
    }


def report(out_dir: Path, total_cases: int) -> str:
    lines = []
    # 같은 폴더의 VOC 결과(`voc-*.jsonl`)는 형식이 달라 읽지 않는다. 상담 분석 Provider 이름으로 시작하는 파일만 본다.
    files = sorted(path for name in PROVIDERS for path in out_dir.glob(f"{name}-*.jsonl")) if out_dir.exists() else []
    for path in files:
        results = load_results(path)
        lines.append(f"## {path.stem} ({len(results)}/{total_cases}건, {prompt_version_of(path)})")
        lines.append(json.dumps(metrics(results), ensure_ascii=False, indent=2))
        misses = [item for item in results
                  if item["status"] != "SUCCEEDED" or not all(item["checks"].values())]
        for item in misses:
            detail = item.get("error") or {key: item["actual"][key] for key in
                                           ("intent", "riskLevel", "recommendedAction", "requiresApproval")}
            failed = [key for key, value in item.get("checks", {}).items() if not value]
            lines.append(f"- {item['id']} {item['status']} {failed} {detail}")
    return "\n".join(lines) if lines else "기록된 평가 결과 없음"


def build(provider_name: str) -> Any:
    os.environ["AI_PROVIDER"] = provider_name
    from app.analysis.providers import build_provider
    return build_provider()


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="고정 평가셋 Provider 평가 (PoC-C)")
    parser.add_argument("--provider", choices=list(PROVIDERS))
    parser.add_argument("--limit", type=int, help="이번 실행에서 부를 최대 사례 수. gemini 기본 12")
    parser.add_argument("--cases", type=Path, default=DEFAULT_CASES)
    parser.add_argument("--out-dir", type=Path, default=DEFAULT_OUT_DIR)
    parser.add_argument("--report", action="store_true")
    args = parser.parse_args(argv)
    cases = json.loads(args.cases.read_text(encoding="utf-8"))
    if args.report:
        print(report(args.out_dir, len(cases)))
        return 0
    if not args.provider:
        parser.error("--provider 또는 --report가 필요합니다")
    provider = build(args.provider)
    model = getattr(provider, "model_name", "baseline")
    limit = args.limit if args.limit is not None else (12 if args.provider == "gemini" else None)
    run(provider, cases, result_path(args.out_dir, args.provider, model, provider.prompt_version), limit)
    return 0


if __name__ == "__main__":
    sys.exit(main())
