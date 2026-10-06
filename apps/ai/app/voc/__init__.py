"""MVP 2 첫 조각: 종료 상담 고객 글의 의견 조각 분석 (ADR-051, CONTRACTS 9.2)."""

from .models import VocObservation, VocRequest, VocResponse
from .providers import build_voc_provider

__all__ = ["VocObservation", "VocRequest", "VocResponse", "build_voc_provider"]
