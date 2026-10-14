"""고객 누적 요약 (FR-220, CONTRACTS 10.3·10.7, 설계 v6 D59)."""

from .models import SummaryRequest, SummaryResponse
from .rules import build_summary_provider

__all__ = ["SummaryRequest", "SummaryResponse", "build_summary_provider"]
