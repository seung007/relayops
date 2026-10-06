from __future__ import annotations

import os
from typing import Protocol

from .models import VocRequest, VocResponse


class VocProvider(Protocol):
    def extract(self, request: VocRequest) -> VocResponse:
        ...


def build_voc_provider() -> VocProvider:
    """MVP 1 분석과 같은 `AI_PROVIDER`를 따른다."""
    provider = os.getenv("AI_PROVIDER", "local").strip().lower()
    if provider == "local":
        from .local_baseline import LocalVocBaseline
        return LocalVocBaseline()
    if provider == "gemini":
        from .gemini import GeminiVocProvider
        return GeminiVocProvider()
    raise RuntimeError(f"Unsupported AI_PROVIDER: {provider}")
