"""정답 분석기 `world-gold`(설계 v6 D6·D55, CONTRACTS 10.3).

원문 SHA-256으로 세계 정답 조각을 찾아 그대로 돌려준다. 규칙 평가에서 분석 단계를 정답으로 고정하려는 용도이며
의견 추출에만 쓴다(MVP 1 상담 분석·개선 보고서 초안에는 쓰지 않는다). 운영 경로에서 쓰지 않는다.
정답 파일 형식: {"<원문 SHA-256>": [{"quote", "subjectType", "attribute", "polarity", "severity"?}], ...}
"""

from __future__ import annotations

import hashlib
import json
import os
from pathlib import Path

from .models import VocObservation, VocRequest, VocResponse
from .spans import locate


class WorldGoldProvider:
    def __init__(self, path: str | None = None) -> None:
        location = path or os.getenv("WORLD_GOLD_PATH")
        if not location:
            raise RuntimeError("VOC_AI_PROVIDER=world-gold에는 WORLD_GOLD_PATH가 필요합니다.")
        self.gold: dict[str, list[dict]] = json.loads(Path(location).read_text(encoding="utf-8"))

    def extract(self, request: VocRequest) -> VocResponse:
        key = hashlib.sha256(request.text.encode("utf-8")).hexdigest()
        items = self.gold.get(key, [])
        spans = locate(request.text, [item["quote"] for item in items])
        observations = []
        for item, span in zip(items, spans):
            start, end = span if span else (None, None)
            observations.append(VocObservation(span_start=start, span_end=end, quote=item["quote"],
                                               subject_type=item["subjectType"], attribute=item["attribute"],
                                               polarity=item["polarity"], confidence=1.0, severity=item.get("severity")))
        return VocResponse(provider="world-gold", model="world-v1", prompt_version="gold",
                           taxonomy_version=request.taxonomy.version, observations=observations)
