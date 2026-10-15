"""Local Baseline `summary-rules-v1`: 받은 Case 요약과 의견 조각을 칸별 규칙으로 배치한다(설계 v6 D59).

인용은 받은 입력의 ID만 쓴다(Case는 `case:{id}`, VOC 원천은 `source:{id}`). Java가 입력 밖 인용을 다시 검사한다.
"""

from __future__ import annotations

import os
from collections import OrderedDict
from typing import Protocol

from app.labels import attribute_name, subject_name

from .models import SummaryLine, SummaryRequest, SummaryResponse

RESOLUTION_LABEL = {
    "CONFIRMED_RESOLVED": "고객이 해결을 확인함", "ASSUMED_RESOLVED": "응답 없이 해결로 종결",
    "ABANDONED_NO_RESPONSE": "고객 무응답으로 종결", "FAILED": "해결하지 못하고 종결", "ESCALATED": "이관 후 종결",
}


class SummaryProvider(Protocol):
    def summarize(self, request: SummaryRequest) -> SummaryResponse:
        ...


class RuleSummary:
    def summarize(self, request: SummaryRequest) -> SummaryResponse:
        cases = sorted(request.cases, key=lambda c: c.closed_at or "", reverse=True)
        situation = [SummaryLine(text=f"종료 상담 {len(cases)}건, 의견 {len(request.observations)}개 기준",
                                 citations=[f"case:{c.case_id}" for c in cases[:3]] or
                                 [f"source:{o.source_id}" for o in request.observations[:3]])] \
            if cases or request.observations else []
        needs = [SummaryLine(text=f"요청: {o.quote}", citations=[f"source:{o.source_id}"])
                 for o in request.observations if o.sentiment == "NEUTRAL"][:5]
        grouped: OrderedDict[tuple[str, str], list[int]] = OrderedDict()
        for o in request.observations:
            if o.sentiment == "NEGATIVE":
                grouped.setdefault((o.subject, o.attribute), []).append(o.source_id)
        problems = [SummaryLine(text=f"{subject_name(subject)}: {attribute_name(subject, attribute)} 불만 {len(ids)}건",
                                citations=[f"source:{i}" for i in dict.fromkeys(ids)])
                    for (subject, attribute), ids in list(grouped.items())[:5]]
        actions = [SummaryLine(text=f"처리: {c.summary}", citations=[f"case:{c.case_id}"]) for c in cases if c.summary][:5]
        outcomes = [SummaryLine(text=RESOLUTION_LABEL.get(c.resolution or "", c.resolution or "결과 없음"),
                                citations=[f"case:{c.case_id}"]) for c in cases][:5]
        return SummaryResponse(provider="local-baseline", model="summary-rules-v1", prompt_version="summary-rules-v1",
                               situation=situation, needs=needs, problems=problems, actions=actions, outcomes=outcomes)


def build_summary_provider() -> SummaryProvider:
    """분석기 설정은 `VOC_AI_PROVIDER`(비면 `AI_PROVIDER`, D55). `world-gold`는 의견 추출 전용이라 요약은 규칙 기준선."""
    provider = (os.getenv("VOC_AI_PROVIDER") or os.getenv("AI_PROVIDER", "local")).strip().lower()
    if provider in ("local", "world-gold"):
        return RuleSummary()
    if provider == "gemini":
        from .gemini import GeminiSummaryProvider
        return GeminiSummaryProvider()
    raise RuntimeError(f"Unsupported summary provider: {provider}")
