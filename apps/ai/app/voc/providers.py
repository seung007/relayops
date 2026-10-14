from __future__ import annotations

import os
from typing import Protocol

from .models import VocRequest, VocResponse


class VocProvider(Protocol):
    def extract(self, request: VocRequest) -> VocResponse:
        ...


def build_voc_provider() -> VocProvider:
    """`VOC_AI_PROVIDER`가 비어 있으면 MVP 1 분석과 같은 `AI_PROVIDER`를 따른다(설계 v6 D55).
    `world-gold`는 이 설정에만 허용한다(MVP 1 상담 분석이 장애로 넘어가지 않게)."""
    provider = (os.getenv("VOC_AI_PROVIDER") or os.getenv("AI_PROVIDER", "local")).strip().lower()
    if provider == "world-gold":
        from .world_gold import WorldGoldProvider
        return WorldGoldProvider()
    if provider == "local":
        from .local_baseline import LocalVocBaseline
        return LocalVocBaseline()
    if provider == "gemini":
        from .gemini import GeminiVocProvider
        return GeminiVocProvider()
    raise RuntimeError(f"Unsupported AI_PROVIDER: {provider}")
