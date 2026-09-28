from __future__ import annotations

from typing import Protocol

from app.contracts.models import AnalyzeRequest, AnalysisResponse, Evidence


class AnalysisProvider(Protocol):
    def analyze(self, request: AnalyzeRequest, evidence: list[Evidence]) -> AnalysisResponse:
        ...
